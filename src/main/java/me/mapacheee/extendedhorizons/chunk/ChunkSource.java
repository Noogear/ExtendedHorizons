package me.mapacheee.extendedhorizons.chunk;

import ca.spottedleaf.concurrentutil.executor.Cancellable;
import ca.spottedleaf.concurrentutil.util.Priority;
import ca.spottedleaf.moonrise.patches.chunk_system.io.MoonriseRegionFileIO;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.collect.MapMaker;
import me.mapacheee.extendedhorizons.config.Config;
import me.mapacheee.extendedhorizons.compat.LightPacketAccess;
import me.mapacheee.extendedhorizons.compat.PacketAccess;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.logging.Level;

public final class ChunkSource implements AutoCloseable {

  private final Plugin plugin;
  private final ThreadPoolExecutor workers;
  private final Semaphore permits;
  private final Semaphore lightLoads = new Semaphore(2);
  private final EnumMap<ChunkCodec.DiskIssue, LongAdder> diskIssues = new EnumMap<>(ChunkCodec.DiskIssue.class);
  private final LongAdder missingOnDisk = new LongAdder();
  private final LongAdder recoveredLight = new LongAdder();
  private final long maxCacheBytes;
  private final long ttlNanos;
  private final ConcurrentHashMap<UUID, ChunkCache[]> worldCaches = new ConcurrentHashMap<>();
  private final AtomicLong cacheEntryCount = new AtomicLong();
  private final ConcurrentHashMap<Key, Job> pending = new ConcurrentHashMap<>();
  private final Map<Key, ChunkData.Revision> revisions;
  private final Cache<ChunkData.Signature, ChunkData> updateBaselines;
  private final DiskBorderCache diskBorders = new DiskBorderCache();
  private final ConcurrentHashMap<UUID, RegionPresenceIndex> regionIndexes = new ConcurrentHashMap<>();
  private final ConcurrentHashMap<UUID, DirtyPolicy> dirtyPolicies = new ConcurrentHashMap<>();
  private final Set<Block> hiddenBlocks;
  private final boolean surfaceShell;
  private final boolean stripNonRenderedContainers;
  private final Map<ServerLevel, ChunkMask> masks = new ConcurrentHashMap<>();
  private final LongAdder hits = new LongAdder();
  private final LongAdder shared = new LongAdder();
  private final LongAdder reads = new LongAdder();
  private final LongAdder captures = new LongAdder();
  private final LongAdder unavailable = new LongAdder();
  private final LongAdder failures = new LongAdder();
  private final LongAdder throttled = new LongAdder();
  private final LongAdder cacheBytes = new LongAdder();
  private final AtomicLong nextWarning = new AtomicLong();
  private final AtomicInteger active = new AtomicInteger();
  private volatile boolean closed;

  public ChunkSource(Plugin plugin, Config settings) {
    this.plugin = plugin;
    int configuredWorkers = settings.workers();
    int processors = Runtime.getRuntime().availableProcessors();
    int workerCount = Math.min(configuredWorkers, Math.max(1, processors - 1));
    if (workerCount < configuredWorkers) {
      plugin.getLogger().info("Clamped chunk workers from " + configuredWorkers + " to " + workerCount
        + " (" + processors + " available processors)");
    }
    int maxInFlight = settings.globalInFlight();
    boolean updates = settings.chunkUpdates().enabled();
    Config.AntiXray antiXray = settings.antiXray();
    this.maxCacheBytes = settings.cacheBytes();
    this.ttlNanos = TimeUnit.MILLISECONDS.toNanos(settings.cacheTtlMillis());

    this.hiddenBlocks = antiXray.enabled() ? antiXray.blocks() : Set.of();
    Config.SurfaceShell shellCfg = settings.culling().surfaceShell();
    this.surfaceShell = shellCfg.enabled();
    this.stripNonRenderedContainers = this.surfaceShell && shellCfg.stripNonRenderedContainers();
    this.permits = new Semaphore(maxInFlight);
    for (var issue : ChunkCodec.DiskIssue.values()) {
      this.diskIssues.put(issue, new LongAdder());
    }
    this.revisions = updates ? new MapMaker().weakValues().makeMap() : null;
    this.updateBaselines = updates ? CacheBuilder.newBuilder().concurrencyLevel(1).maximumWeight(this.maxCacheBytes)
      .weigher((ChunkData.Signature signature, ChunkData data) -> data.bytes() + 1024).build() : null;
    AtomicInteger sequence = new AtomicInteger();
    this.workers = new ThreadPoolExecutor(workerCount, workerCount, 0, TimeUnit.MILLISECONDS,
      new ArrayBlockingQueue<>(maxInFlight), task -> {
        Thread thread = new Thread(task, "EH-chunk-" + sequence.incrementAndGet());
        thread.setDaemon(true);
        thread.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
        thread.setContextClassLoader(ChunkSource.class.getClassLoader());
        return thread;
      });
  }

  public boolean masking(World world) {
    return this.mask(((CraftWorld) world).getHandle()) != null;
  }

  private ChunkMask mask(ServerLevel level) {
    if (this.hiddenBlocks.isEmpty() && !level.paperConfig().anticheat.antiXray.enabled) {
      return null;
    }
    ChunkMask mask = this.masks.computeIfAbsent(level, key -> new ChunkMask(key, this.hiddenBlocks));
    return mask.empty() ? null : mask;
  }

  private RegionPresenceIndex regionIndex(ServerLevel level) {
    return this.regionIndexes.computeIfAbsent(level.getWorld().getUID(), id -> new RegionPresenceIndex(level));
  }

  private DirtyPolicy dirtyPolicy(UUID worldId) {
    return this.dirtyPolicies.computeIfAbsent(worldId, id -> new DirtyPolicy());
  }

  private ChunkCache chunkCache(UUID worldId, boolean shelled) {
    ChunkCache[] pair = this.worldCaches.get(worldId);
    if (pair == null) {
      pair = this.worldCaches.computeIfAbsent(worldId, id -> new ChunkCache[]{
        new ChunkCache(Math.max(1024L * 1024L, this.maxCacheBytes / 2)),
        new ChunkCache(this.maxCacheBytes)
      });
    }
    return pair[shelled ? 1 : 0];
  }

  public CompletableFuture<ChunkData> tryRead(World world, int x, int z, boolean allowShell) {
    if (this.closed) {
      return CompletableFuture.completedFuture(null);
    }
    boolean shelled = allowShell && this.surfaceShell;
    UUID worldId = world.getUID();
    long posKey = PacketAccess.chunkKey(x, z);
    long now = System.nanoTime();
    ChunkCache cache = this.chunkCache(worldId, shelled);
    // Lock-free fast path for cache hits with zero Key allocation.
    Object cached = cache.get(posKey, now);
    if (cached != ChunkCache.MISS) {
      this.hits.increment();
      return CompletableFuture.completedFuture((ChunkData) cached);
    }
    Key key = new Key(worldId, x, z, shelled);
    Job job = null;
    boolean start = false;
    synchronized (this) {
      if (this.closed) {
        return CompletableFuture.completedFuture(null);
      }
      cached = cache.get(posKey, System.nanoTime());
      if (cached == ChunkCache.MISS) {
        job = this.pending.get(key);
        if (job == null && this.permits.tryAcquire()) {
          job = new Job(key, this.revision(key), null);
          job.holdingPermit = true;
          this.pending.put(key, job);
          this.active.incrementAndGet();
          start = true;
        }
      }
    }
    if (cached != ChunkCache.MISS) {
      this.hits.increment();
      return CompletableFuture.completedFuture((ChunkData) cached);
    }
    if (job == null) {
      this.throttled.increment();
      return null;
    }
    if (start) {
      this.startRead(world, job);
    } else {
      this.shared.increment();
    }
    return job.result.copy();
  }

  static ChunkAccess getLoadedLightChunk(ServerLevel level, int x, int z) {
    LevelChunk full = level.getChunkSource().getChunkAtIfLoadedImmediately(x, z);
    if (full != null) {
      return full;
    }
    var holder = level.moonrise$getChunkTaskScheduler().chunkHolderManager.getChunkHolder(x, z);
    return holder == null ? null : holder.getChunkIfPresent(ChunkStatus.LIGHT);
  }

  private void startRead(World world, Job job) {
    int x = job.key.x();
    int z = job.key.z();
    try {
      ServerLevel level = ((CraftWorld) world).getHandle();
      if (getLoadedLightChunk(level, x, z) == null) {
        this.readDisk(level, job);
      } else if (Bukkit.isOwnedByCurrentRegion(world, x, z)) {
        this.capture(world, level, job);
      } else {
        Bukkit.getRegionScheduler().execute(this.plugin, world, x, z, () -> this.capture(world, level, job));
      }
    } catch (RuntimeException | LinkageError exception) {
      this.finish(job, null, exception);
    }
  }

  public CompletableFuture<ChunkData> refresh(World world, int x, int z) {
    if (this.revisions == null || this.closed) {
      return null;
    }
    UUID worldId = world.getUID();
    this.diskBorders.invalidate(worldId, x, z);
    Key key = new Key(worldId, x, z, this.surfaceShell);
    Key altKey = this.surfaceShell ? new Key(worldId, x, z, false) : null;
    long posKey = PacketAccess.chunkKey(x, z);
    long now = System.nanoTime();
    Job job;
    long delayTicks;
    synchronized (this) {
      if (this.closed) {
        return null;
      }
      boolean hasInFlight = false;
      if (altKey != null) {
        Job altPrev = this.pending.get(altKey);
        if (altPrev != null) {
          hasInFlight = true;
        }
        if (!waitingForEdit(altPrev)) {
          this.discardEdited(altKey, altPrev);
          this.pending.remove(altKey);
        }
      }
      Job previous = this.pending.get(key);
      if (waitingForEdit(previous)) {
        return null;
      }
      if (previous != null) {
        hasInFlight = true;
      }
      long delayNanos = this.dirtyPolicy(worldId).recordDirtyAndGetDelayNanos(posKey, now, hasInFlight);
      delayTicks = Math.max(2L, (delayNanos + 49_999_999L) / 50_000_000L);
      this.discardEdited(key, previous);
      job = new Job(key, this.revision(key), world);
      this.pending.put(key, job);
    }
    this.scheduleRefresh(job, delayTicks);
    return job.result.copy();
  }

  public void rememberUpdateBaseline(ChunkData data) {
    if (!this.closed && this.updateBaselines != null && data.signature() != null) {
      this.updateBaselines.put(data.signature().withoutLight(), data);
    }
  }

  public CompletableFuture<ChunkDelta> compareUpdate(World world, ChunkData.Signature signature, ChunkData next) {
    ChunkData previous = this.updateBaselines.getIfPresent(signature.withoutLight());
    if (previous == null || next.signature() == null) {
      return CompletableFuture.completedFuture(null);
    }
    ServerLevel level = ((CraftWorld) world).getHandle();
    try {
      return CompletableFuture.supplyAsync(() -> ChunkDelta.between(level, previous, signature, next), this.workers)
        .exceptionally(error -> null);
    } catch (RejectedExecutionException ignored) {
      return CompletableFuture.completedFuture(null);
    }
  }

  public void invalidateEdited(World world, int x, int z) {
    if (this.revisions == null) {
      return;
    }
    UUID worldId = world.getUID();
    this.diskBorders.invalidate(worldId, x, z);
    RegionPresenceIndex index = this.regionIndexes.get(worldId);
    if (index != null) {
      index.observe(x, z, true, System.nanoTime());
    }
    synchronized (this) {
      if (!this.closed) {
        this.invalidateKeyLocked(new Key(worldId, x, z, false));
        if (this.surfaceShell) {
          this.invalidateKeyLocked(new Key(worldId, x, z, true));
        }
      }
    }
  }

  private void invalidateKeyLocked(Key key) {
    Job previous = this.pending.get(key);
    if (!waitingForEdit(previous)) {
      this.discardEdited(key, previous);
      this.pending.remove(key);
    }
  }

  private static boolean waitingForEdit(Job job) {
    return job != null && job.refreshWorld != null && job.attempts == 0;
  }

  private void discardEdited(Key key, Job previous) {
    var revision = this.revisions.remove(key);
    if (revision != null) {
      revision.current = false;
    }
    this.chunkCache(key.world(), key.shelled()).remove(PacketAccess.chunkKey(key.x(), key.z()));
    if (previous != null) {
      previous.invalidated = true;
    }
  }

  private ChunkData.Revision revision(Key key) {
    return this.revisions == null ? null : this.revisions.computeIfAbsent(key, ignored -> new ChunkData.Revision());
  }

  private void scheduleRefresh(Job job, long delay) {
    try {
      Bukkit.getRegionScheduler().runDelayed(this.plugin, job.refreshWorld, job.key.x(), job.key.z(),
        task -> this.refresh(job), delay);
    } catch (RuntimeException | LinkageError exception) {
      job.invalidated = true;
      this.finish(job, null, exception);
    }
  }

  private void refresh(Job job) {
    boolean acquired;
    synchronized (this) {
      acquired = !this.closed && !job.invalidated && this.permits.tryAcquire();
      if (acquired) {
        job.holdingPermit = true;
        job.attempts++;
        this.active.incrementAndGet();
      }
    }
    if (this.closed || job.invalidated) {
      this.finish(job, null, null);
    } else if (acquired) {
      this.capture(job.refreshWorld, ((CraftWorld) job.refreshWorld).getHandle(), job);
    } else {
      this.scheduleRefresh(job, 2L);
    }
  }

  private void capture(World world, ServerLevel level, Job job) {
    if (this.closed || job.invalidated) {
      this.finish(job, null, null);
      return;
    }
    try {
      ChunkAccess chunk = getLoadedLightChunk(level, job.key.x(), job.key.z());
      if (chunk == null && job.recoveringLight) {
        this.finish(job, null, null);
      } else if (chunk == null) {
        this.readDisk(level, job);
      } else {
        this.captures.increment();
        this.diskBorders.invalidate(world.getUID(), job.key.x(), job.key.z());
        ChunkData emptyData = ChunkCodec.tryEmptyLoaded(level, chunk, this.revisions != null);
        if (emptyData != null) {
          if (job.recoveringLight) {
            this.recoveredLight.increment();
          }
          this.finish(job, emptyData, null);
          return;
        }
        boolean useShell = job.key.shelled();
        boolean stripContainers = useShell && this.stripNonRenderedContainers;
        ChunkMask mask = this.mask(level);
        if (chunk instanceof LevelChunk levelChunk && !ChunkCodec.needsAsyncEncode(level, mask, useShell)) {
          ChunkData data = ChunkCodec.loadedDirect(level, levelChunk, this.revisions != null);
          if (job.recoveringLight && data != null) {
            this.recoveredLight.increment();
          }
          this.finish(job, data, null);
          return;
        }
        var encodeOptions = new ChunkCodec.EncodeOptions(
          mask, useShell, stripContainers, this.revisions != null);
        ChunkCodec.LoadedSnapshot snapshot = ChunkCodec.captureLoaded(world, level, chunk, encodeOptions);
        if (snapshot == null) {
          this.finish(job, null, null);
          return;
        }
        try {
          this.workers.execute(() -> {
            try {
              if (this.closed || job.invalidated) {
                this.finish(job, null, null);
                return;
              }
              ChunkData data = ChunkCodec.encodeLoaded(level, snapshot, encodeOptions);
              if (job.recoveringLight && data != null) {
                this.recoveredLight.increment();
              }
              this.finish(job, data, null);
            } catch (RuntimeException | LinkageError exception) {
              this.finish(job, null, exception);
            }
          });
        } catch (RejectedExecutionException exception) {
          this.finish(job, null, this.closed ? null : exception);
        }
      }
    } catch (RuntimeException | LinkageError exception) {
      this.finish(job, null, exception);
    }
  }

  private void readDisk(ServerLevel level, Job job) {
    if (this.closed || job.invalidated) {
      this.finish(job, null, null);
      return;
    }
    RegionPresenceIndex index = this.regionIndex(level);
    RegionPresenceIndex.Status status = index.check(job.key.x(), job.key.z(), System.nanoTime());
    if (status == RegionPresenceIndex.Status.MISSING) {
      this.missingOnDisk.increment();
      job.diskUnavailable = true;
      this.finish(job, null, null);
      return;
    }
    if (status == RegionPresenceIndex.Status.UNKNOWN) {
      index.triggerAsyncProbe(job.key.x(), job.key.z(), this.workers);
    }
    this.issueDiskRead(level, job, index);
  }

  private void issueDiskRead(ServerLevel level, Job job, RegionPresenceIndex index) {
    if (this.closed || job.invalidated) {
      this.finish(job, null, null);
      return;
    }
    this.reads.increment();
    job.io = MoonriseRegionFileIO.loadDataAsync(level, job.key.x(), job.key.z(),
      MoonriseRegionFileIO.RegionFileType.CHUNK_DATA, (tag, failure) -> {
        if (failure != null || tag == null || this.closed || job.invalidated) {
          if (failure == null && tag == null && !this.closed && !job.invalidated) {
            this.missingOnDisk.increment();
            job.diskUnavailable = true;
          }
          this.finish(job, null, failure);
          return;
        }
        index.observe(job.key.x(), job.key.z(), true, System.nanoTime());
        try {
          this.workers.execute(() -> {
            try {
              if (this.closed || job.invalidated) {
                this.finish(job, null, null);
                return;
              }
              boolean useShell = job.key.shelled();
              var encodeOptions = new ChunkCodec.EncodeOptions(
                this.mask(level),
                useShell,
                useShell && this.stripNonRenderedContainers,
                this.revisions != null);
              var result = ChunkCodec.disk(level, job.key.x(), job.key.z(), tag, encodeOptions, this.diskBorders);
              if (result.issue() != null) {
                this.diskIssues.get(result.issue()).increment();
                job.diskUnavailable = result.issue() != ChunkCodec.DiskIssue.LIGHT;
              }
              if (result.issue() == ChunkCodec.DiskIssue.LIGHT) {
                this.recoverLight(level, job);
              } else {
                this.finish(job, result.data(), null);
              }
            } catch (RuntimeException | LinkageError exception) {
              this.finish(job, null, exception);
            }
          });
        } catch (RejectedExecutionException exception) {
          this.finish(job, null, this.closed ? null : exception);
        }
      }, false, Priority.LOW);
    if (this.closed && job.io != null) {
      job.io.cancel();
    }
  }

  private void recoverLight(ServerLevel level, Job job) {
    synchronized (this) {
      if (!this.closed && !job.invalidated && !job.finished && this.lightLoads.tryAcquire()) {
        job.recoveringLight = true;
      }
    }
    if (!job.recoveringLight) {
      this.finish(job, null, null);
      return;
    }
    // Only a verified FULL chunk reaches this point. Let Paper supply its current
    // lighting without requesting generation or keeping a plugin chunk ticket.
    World world = level.getWorld();
    int x = job.key.x();
    int z = job.key.z();
    world.getChunkAtAsync(x, z, false, false).whenComplete((chunk, error) -> {
      if (chunk == null || error != null || this.closed || job.invalidated) {
        this.finish(job, null, error);
        return;
      }
      try {
        if (Bukkit.isOwnedByCurrentRegion(world, x, z)) {
          this.capture(world, level, job);
        } else {
          Bukkit.getRegionScheduler().execute(this.plugin, world, x, z, () -> this.capture(world, level, job));
        }
      } catch (RuntimeException | LinkageError exception) {
        this.finish(job, null, exception);
      }
    });
  }

  private void finish(Job job, ChunkData data, Throwable failure) {
    boolean retry;
    synchronized (this) {
      if (job.finished) {
        return;
      }
      if (job.recoveringLight) {
        job.recoveringLight = false;
        this.lightLoads.release();
      }
      if (job.holdingPermit) {
        job.holdingPermit = false;
        this.permits.release();
        this.active.decrementAndGet();
      }
      retry = data == null && !this.closed && !job.invalidated && job.refreshWorld != null && job.attempts < 4;
      if (!retry) {
        job.finished = true;
        this.pending.remove(job.key, job);
        if (!this.closed && !job.invalidated) {
          if (data != null && job.revision != null) {
            data = data.withRevision(job.revision);
          }
          this.cache(job, data);
        }
      }
    }
    if (retry) {
      this.scheduleRefresh(job, 1L << job.attempts);
    } else if (job.revision != null && !job.revision.current) {
      job.result.complete(new ChunkData(null, 0, job.revision));
    } else if (failure != null) {
      this.failures.increment();
      long now = System.nanoTime();
      long previous = this.nextWarning.get();
      if (!this.closed && now >= previous && this.nextWarning.compareAndSet(previous, now + TimeUnit.SECONDS.toNanos(30))) {
        this.plugin.getLogger().log(Level.WARNING, "Cannot prepare extended chunk " + job.key, failure);
      }
      job.result.completeExceptionally(failure);
    } else {
      if (data == null) {
        this.unavailable.increment();
      }
      job.result.complete(this.closed || job.invalidated ? null : data);
    }
  }

  private void cache(Job job, ChunkData data) {
    // Load/unload events invalidate these entries immediately. A bounded expiry
    // also picks up regions written externally without a Bukkit event.
    long duration = data != null ? this.ttlNanos : TimeUnit.SECONDS.toNanos(job.diskUnavailable ? 15 : 1);
    int weight = data == null ? 64 : data.bytes() + 512;
    ChunkCache cache = this.chunkCache(job.key.world(), job.key.shelled());
    long posKey = PacketAccess.chunkKey(job.key.x(), job.key.z());
    if (weight <= this.maxCacheBytes) {
      cache.put(posKey, data, weight, System.nanoTime() + duration, delta -> {
        this.cacheBytes.add(delta);
        this.cacheEntryCount.addAndGet(delta > 0 ? 1 : -1);
      });
    } else {
      cache.remove(posKey);
    }
  }

  public void invalidate(World world, int x, int z) {
    UUID worldId = world.getUID();
    RegionPresenceIndex index = this.regionIndexes.get(worldId);
    if (index != null) {
      index.observe(x, z, true, System.nanoTime());
    }
    Key rawKey = new Key(worldId, x, z, false);
    Key shelledKey = this.surfaceShell ? new Key(worldId, x, z, true) : null;
    synchronized (this) {
      long posKey = PacketAccess.chunkKey(x, z);
      ChunkCache[] pair = this.worldCaches.get(worldId);
      if (pair != null) {
        pair[0].remove(posKey);
        if (shelledKey != null) {
          pair[1].remove(posKey);
        }
      }
      invalidatePending(this.pending.get(rawKey));
      if (shelledKey != null) {
        invalidatePending(this.pending.get(shelledKey));
      }
    }
  }

  private static void invalidatePending(Job job) {
    if (job != null && job.refreshWorld == null && !job.recoveringLight) {
      job.invalidated = true;
    }
  }

  public void invalidate(World world) {
    this.masks.remove(((CraftWorld) world).getHandle());
    UUID id = world.getUID();
    this.regionIndexes.remove(id);
    DirtyPolicy policy = this.dirtyPolicies.remove(id);
    if (policy != null) {
      policy.clear();
    }
    ChunkCache[] removed = this.worldCaches.remove(id);
    if (removed != null) {
      removed[0].clear();
      removed[1].clear();
    }
    var cancelled = new ArrayList<Job>();
    synchronized (this) {
      this.pending.forEach((key, job) -> {
        if (key.world().equals(id)) {
          job.invalidated = true;
          if (job.refreshWorld != null) {
            cancelled.add(job);
          }
        }
      });
    }
    cancelled.forEach(job -> this.finish(job, null, null));
  }

  public Map<String, Long> stats() {
    var stats = new HashMap<>(Map.ofEntries(
      Map.entry("cacheBytes", Math.max(0L, this.cacheBytes.sum())),
      Map.entry("cacheEntries", Math.max(0L, this.cacheEntryCount.get())),
      Map.entry("cacheHits", this.hits.sum()),
      Map.entry("sharedReads", this.shared.sum()),
      Map.entry("diskReads", this.reads.sum()),
      Map.entry("loadedCaptures", this.captures.sum()),
      Map.entry("unavailable", this.unavailable.sum()),
      Map.entry("failures", this.failures.sum()),
      Map.entry("throttled", this.throttled.sum()),
      Map.entry("inFlight", (long) this.active.get()),
      Map.entry("missingOnDisk", this.missingOnDisk.sum()),
      Map.entry("recoveredLight", this.recoveredLight.sum())
    ));
    this.diskIssues.forEach((reason, count) -> stats.put("diskRejected." + reason.name(), count.sum()));
    return stats;
  }

  @Override
  public void close() {
    Job[] jobs;
    synchronized (this) {
      this.closed = true;
      this.worldCaches.values().forEach(pair -> { pair[0].clear(); pair[1].clear(); });
      this.worldCaches.clear();
      this.cacheBytes.reset();
      jobs = this.pending.values().toArray(Job[]::new);
    }
    for (Job job : jobs) {
      job.invalidated = true;
      Cancellable io = job.io;
      if (io != null) {
        io.cancel();
      }
      this.finish(job, null, null);
    }
    this.workers.shutdownNow();
    this.regionIndexes.clear();
    this.dirtyPolicies.clear();
    if (this.updateBaselines != null) {
      this.updateBaselines.invalidateAll();
    }
    this.diskBorders.invalidateAll();
  }

  private record Key(UUID world, int x, int z, boolean shelled) {
  }

  private record Entry(ChunkData data, long expires) {
    private int weight() {
      return this.data == null ? 128 : this.data.bytes() + 1024
        + (this.data.signature() != null && LightPacketAccess.copiesData() ? this.data.signature().lightBytes() : 0);
    }
  }

  private static final class Job {
    private final Key key;
    private final ChunkData.Revision revision;
    private final World refreshWorld;
    private final CompletableFuture<ChunkData> result = new CompletableFuture<>();
    private boolean finished;
    private boolean holdingPermit;
    private volatile boolean recoveringLight;
    private boolean diskUnavailable;
    private int attempts;
    private volatile boolean invalidated;
    private volatile Cancellable io;

    private Job(Key key, ChunkData.Revision revision, World refreshWorld) {
      this.key = key;
      this.revision = revision;
      this.refreshWorld = refreshWorld;
    }
  }
}
