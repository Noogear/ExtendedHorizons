package me.mapacheee.extendedhorizons.chunk;

import me.mapacheee.extendedhorizons.compat.PacketAccess;
import net.minecraft.server.level.ServerLevel;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lock-free 4KB .mca sector-table presence index for negative disk I/O pruning.
 * Hot path is a single ConcurrentHashMap lookup + bitmask test (zero synchronization, zero blocking).
 * Unknown regions are probed asynchronously via single-flight without delaying the current disk read.
 */
final class RegionPresenceIndex {

  enum Status { PRESENT, MISSING, UNKNOWN }

  private static final long TTL_NANOS = TimeUnit.SECONDS.toNanos(30);
  private static final int HEADER_BYTES = 4096;
  private static final long[] EMPTY_MASK = new long[16];
  private static final VarHandle LONG_ARRAY = MethodHandles.arrayElementVarHandle(long[].class);

  private final Path regionDir;
  private final ConcurrentHashMap<Long, Entry> regions = new ConcurrentHashMap<>();

  RegionPresenceIndex(ServerLevel level) {
    this.regionDir = level.getChunkSource().chunkMap.level.getServer().storageSource
      .getDimensionPath(level.dimension()).resolve("region");
  }

  Status check(int chunkX, int chunkZ, long now) {
    Entry entry = this.regions.get(PacketAccess.chunkKey(chunkX >> 5, chunkZ >> 5));
    if (entry == null) {
      return Status.UNKNOWN;
    }
    int localIdx = ((chunkZ & 31) << 5) | (chunkX & 31);
    if (entry.observed(localIdx)) {
      return Status.PRESENT;
    }
    if (entry.headerKnown && now - entry.probedAt < TTL_NANOS) {
      return entry.headerPresent(localIdx) ? Status.PRESENT : Status.MISSING;
    }
    return Status.UNKNOWN;
  }

  void triggerAsyncProbe(int chunkX, int chunkZ, Executor executor) {
    int rx = chunkX >> 5;
    int rz = chunkZ >> 5;
    long rKey = PacketAccess.chunkKey(rx, rz);
    Entry entry = this.regions.computeIfAbsent(rKey, k -> new Entry());
    long now = System.nanoTime();
    if (entry.headerKnown && now - entry.probedAt < TTL_NANOS) {
      return;
    }
    if (!entry.probing.compareAndSet(false, true)) {
      return;
    }
    try {
      executor.execute(() -> {
        try {
          Path file = this.regionDir.resolve("r." + rx + "." + rz + ".mca");
          long[] presentMask = readHeaderMask(file);
          entry.headerPresent = presentMask != null ? presentMask : EMPTY_MASK;
          entry.probedAt = System.nanoTime();
          entry.headerKnown = true;
        } finally {
          entry.probing.set(false);
        }
      });
    } catch (RuntimeException ignored) {
      entry.probing.set(false);
    }
  }

  void observe(int chunkX, int chunkZ, boolean present, long now) {
    long rKey = PacketAccess.chunkKey(chunkX >> 5, chunkZ >> 5);
    Entry entry = this.regions.computeIfAbsent(rKey, k -> new Entry());
    int localIdx = ((chunkZ & 31) << 5) | (chunkX & 31);
    int word = localIdx >>> 6;
    long bit = 1L << (localIdx & 63);
    synchronized (entry) {
      if (now - entry.windowStart >= TTL_NANOS) {
        entry.previous = entry.observed;
        entry.observed = new long[16];
        entry.windowStart = now;
      }
      long[] obs = entry.observed;
      if (present) {
        LONG_ARRAY.setRelease(obs, word, obs[word] | bit);
      } else {
        LONG_ARRAY.setRelease(obs, word, obs[word] & ~bit);
        long[] prev = entry.previous;
        if (prev != EMPTY_MASK) {
          LONG_ARRAY.setRelease(prev, word, prev[word] & ~bit);
        }
      }
    }
  }

  private static long[] readHeaderMask(Path file) {
    if (!Files.exists(file)) {
      return null;
    }
    ByteBuffer buf = ByteBuffer.allocate(HEADER_BYTES).order(ByteOrder.BIG_ENDIAN);
    try (FileChannel ch = FileChannel.open(file, StandardOpenOption.READ)) {
      while (buf.hasRemaining()) {
        if (ch.read(buf) < 0) {
          break;
        }
      }
      if (buf.position() < HEADER_BYTES) {
        return null;
      }
      buf.flip();
      long[] mask = new long[16];
      for (int i = 0; i < 1024; i++) {
        if (buf.getInt() != 0) {
          mask[i >>> 6] |= (1L << (i & 63));
        }
      }
      return mask;
    } catch (IOException ignored) {
      return null;
    }
  }

  private static final class Entry {
    volatile long[] headerPresent = EMPTY_MASK;
    volatile long[] observed = new long[16];
    volatile long[] previous = EMPTY_MASK;
    final AtomicBoolean probing = new AtomicBoolean();
    volatile boolean headerKnown;
    volatile long probedAt;
    long windowStart = System.nanoTime();

    boolean headerPresent(int idx) {
      return (this.headerPresent[idx >>> 6] & (1L << (idx & 63))) != 0;
    }

    boolean observed(int idx) {
      int w = idx >>> 6;
      long bit = 1L << (idx & 63);
      return (((long) LONG_ARRAY.getOpaque(this.observed, w) & bit) != 0)
        || (((long) LONG_ARRAY.getOpaque(this.previous, w) & bit) != 0);
    }
  }
}
