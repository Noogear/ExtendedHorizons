package me.mapacheee.extendedhorizons.chunk;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.util.BitStorage;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.StampedLock;

/**
 * Ephemeral, non-blocking, disk-path-only border cache keyed by {@code (world, ChunkPos.pack(cx, cz))}.
 * Uses per-world StampedLock + primitive Long2ObjectOpenHashMap with zero CoordKey allocations.
 */
final class DiskBorderCache {

  static final int MAX_ENTRIES = 2048;
  static final long TTL_SECONDS = 5L;

  static final int OWN_X0 = 1;
  static final int OWN_X15 = 2;
  static final int OWN_Z0 = 4;
  static final int OWN_Z15 = 8;

  private static final ChunkFaces ALL_OPEN_CHUNK = new ChunkFaces(0, new byte[0], new byte[0],
    new short[0][], new short[0][], new short[0][], new short[0][]);

  private final int maxEntries;
  private final long ttlNanos;
  private final ConcurrentHashMap<UUID, WorldCache> worlds = new ConcurrentHashMap<>();

  DiskBorderCache() {
    this(MAX_ENTRIES, TTL_SECONDS);
  }

  DiskBorderCache(int maxEntries, long ttlSeconds) {
    this.maxEntries = Math.max(64, maxEntries);
    this.ttlNanos = TimeUnit.SECONDS.toNanos(ttlSeconds);
  }

  private WorldCache worldCache(UUID worldId) {
    WorldCache wc = this.worlds.get(worldId);
    if (wc == null) {
      wc = this.worlds.computeIfAbsent(worldId, ignored -> new WorldCache(this.maxEntries, this.ttlNanos));
    }
    return wc;
  }

  void putAllOpen(UUID worldId, int cx, int cz) {
    this.worldCache(worldId).put(ChunkPos.pack(cx, cz), ALL_OPEN_CHUNK, System.nanoTime());
  }

  void put(UUID worldId, int cx, int cz, ChunkFaces faces) {
    this.worldCache(worldId).put(ChunkPos.pack(cx, cz), faces, System.nanoTime());
  }

  void putFromSections(UUID worldId, int cx, int cz, LevelChunkSection[] sections) {
    ChunkFaces faces = extractChunkFaces(sections);
    this.put(worldId, cx, cz, faces);
  }

  void invalidate(UUID worldId, int cx, int cz) {
    WorldCache wc = this.worlds.get(worldId);
    if (wc != null) {
      wc.remove(ChunkPos.pack(cx, cz));
    }
  }

  void invalidateAll() {
    this.worlds.clear();
  }

  ChunkShell.NeighborBorders lookupBorders(UUID worldId, int cx, int cz, int sectionCount) {
    if (sectionCount <= 0) {
      return null;
    }
    WorldCache wc = this.worlds.get(worldId);
    if (wc == null) {
      return null;
    }
    long now = System.nanoTime();
    ChunkFaces xm = wc.get(ChunkPos.pack(cx - 1, cz), now);
    ChunkFaces xp = wc.get(ChunkPos.pack(cx + 1, cz), now);
    ChunkFaces zm = wc.get(ChunkPos.pack(cx, cz - 1), now);
    ChunkFaces zp = wc.get(ChunkPos.pack(cx, cz + 1), now);
    int loadedMask = (xm != null ? ChunkShell.FACE_XM : 0)
      | (xp != null ? ChunkShell.FACE_XP : 0)
      | (zm != null ? ChunkShell.FACE_ZM : 0)
      | (zp != null ? ChunkShell.FACE_ZP : 0);
    if (loadedMask == 0) {
      return null;
    }
    byte[] openMask = new byte[sectionCount];
    byte[] allOpenMask = new byte[sectionCount];
    long[][][] mixedFaces = new long[sectionCount][][];
    if (xm != null) {
      applyCachedNeighbor(xm, ChunkShell.FACE_XM, sectionCount, openMask, allOpenMask, mixedFaces);
    }
    if (xp != null) {
      applyCachedNeighbor(xp, ChunkShell.FACE_XP, sectionCount, openMask, allOpenMask, mixedFaces);
    }
    if (zm != null) {
      applyCachedNeighbor(zm, ChunkShell.FACE_ZM, sectionCount, openMask, allOpenMask, mixedFaces);
    }
    if (zp != null) {
      applyCachedNeighbor(zp, ChunkShell.FACE_ZP, sectionCount, openMask, allOpenMask, mixedFaces);
    }
    return new ChunkShell.NeighborBorders(loadedMask, openMask, allOpenMask, mixedFaces);
  }

  private static void applyCachedNeighbor(ChunkFaces neighbor, int faceBit, int sectionCount,
    byte[] openMask, byte[] allOpenMask, long[][][] mixedFaces) {
    int limit = Math.min(sectionCount, neighbor.sectionCount());
    for (int s = 0; s < limit; s++) {
      if (neighbor.allOpen()[s] != 0) {
        openMask[s] |= (byte) faceBit;
        allOpenMask[s] |= (byte) faceBit;
        continue;
      }
      int ownBit = ownFaceBitForNeighbor(faceBit);
      if ((neighbor.faceOpenMask()[s] & ownBit) == 0) {
        continue;
      }
      short[] rows = selectFaceRows(neighbor, faceBit, s);
      if (rows == null) {
        continue;
      }
      openMask[s] |= (byte) faceBit;
      long[][] dst = mixedFaces[s];
      if (dst == null) {
        dst = new long[16][4];
        mixedFaces[s] = dst;
      }
      projectFaceToBorder(rows, faceBit, dst);
    }
    for (int s = limit; s < sectionCount; s++) {
      openMask[s] |= (byte) faceBit;
      allOpenMask[s] |= (byte) faceBit;
    }
  }

  private static int ownFaceBitForNeighbor(int faceBit) {
    return switch (faceBit) {
      case ChunkShell.FACE_XM -> OWN_X15;
      case ChunkShell.FACE_XP -> OWN_X0;
      case ChunkShell.FACE_ZM -> OWN_Z15;
      default -> OWN_Z0;
    };
  }

  private static short[] selectFaceRows(ChunkFaces neighbor, int faceBit, int s) {
    return switch (faceBit) {
      case ChunkShell.FACE_XM -> neighbor.faceX15()[s];
      case ChunkShell.FACE_XP -> neighbor.faceX0()[s];
      case ChunkShell.FACE_ZM -> neighbor.faceZ15()[s];
      default -> neighbor.faceZ0()[s];
    };
  }

  private static void projectFaceToBorder(short[] rows, int faceBit, long[][] dst) {
    if (faceBit == ChunkShell.FACE_XM) {
      for (int y = 0; y < 16; y++) {
        int mask = rows[y] & 0xFFFF;
        if (mask == 0) {
          continue;
        }
        long[] row = dst[y];
        while (mask != 0) {
          int z = Integer.numberOfTrailingZeros(mask);
          mask &= mask - 1;
          row[z >>> 2] |= 1L << ((z & 3) << 4);
        }
      }
    } else if (faceBit == ChunkShell.FACE_XP) {
      for (int y = 0; y < 16; y++) {
        int mask = rows[y] & 0xFFFF;
        if (mask == 0) {
          continue;
        }
        long[] row = dst[y];
        while (mask != 0) {
          int z = Integer.numberOfTrailingZeros(mask);
          mask &= mask - 1;
          row[z >>> 2] |= (1L << 15) << ((z & 3) << 4);
        }
      }
    } else if (faceBit == ChunkShell.FACE_ZM) {
      for (int y = 0; y < 16; y++) {
        dst[y][0] |= rows[y] & 0xFFFFL;
      }
    } else {
      for (int y = 0; y < 16; y++) {
        dst[y][3] |= (rows[y] & 0xFFFFL) << 48;
      }
    }
  }

  static ChunkFaces extractChunkFaces(LevelChunkSection[] sections) {
    int active = sections.length;
    while (active > 0 && (sections[active - 1] == null || sections[active - 1].hasOnlyAir())) {
      active--;
    }
    if (active == 0) {
      return ALL_OPEN_CHUNK;
    }
    byte[] allOpen = new byte[active];
    byte[] faceOpenMask = new byte[active];
    short[][] faceX0 = new short[active][];
    short[][] faceX15 = new short[active][];
    short[][] faceZ0 = new short[active][];
    short[][] faceZ15 = new short[active][];

    for (int s = 0; s < active; s++) {
      LevelChunkSection sec = sections[s];
      if (sec == null || sec.hasOnlyAir()) {
        allOpen[s] = 1;
        continue;
      }
      PalettedContainer.Data<BlockState> data = sec.getStates().data;
      Palette<BlockState> palette = data.palette();
      boolean useLut = !(palette instanceof GlobalPalette<?>);
      boolean[] lutOpen = null;
      if (useLut) {
        int sz = palette.getSize();
        boolean anyOpen = false;
        boolean anyOpaque = false;
        lutOpen = ChunkShell.ensureBorderLutOpen(sz);
        for (int i = 0; i < sz; i++) {
          boolean open = ChunkShell.isOpen(palette.valueFor(i));
          lutOpen[i] = open;
          if (open) {
            anyOpen = true;
          } else {
            anyOpaque = true;
          }
        }
        if (!anyOpaque) {
          allOpen[s] = 1;
          continue;
        }
        if (!anyOpen) {
          continue;
        }
      } else {
        if (!sec.maybeHas(ChunkShell::isOpen)) {
          continue;
        }
        if (!sec.maybeHas(st -> !ChunkShell.isOpen(st))) {
          allOpen[s] = 1;
          continue;
        }
      }

      BitStorage st = data.storage();
      short[] x0 = new short[16];
      short[] x15 = new short[16];
      short[] z0 = new short[16];
      short[] z15 = new short[16];
      int anyX0 = 0;
      int anyX15 = 0;
      int anyZ0 = 0;
      int anyZ15 = 0;

      for (int y = 0; y < 16; y++) {
        int yOff = y << 8;
        int mX0 = 0;
        int mX15 = 0;
        int mZ0 = 0;
        int mZ15 = 0;
        for (int z = 0; z < 16; z++) {
          int rowBase = yOff | (z << 4);
          boolean o0 = useLut ? lutOpen[st.get(rowBase)] : ChunkShell.isOpen(sec.getBlockState(0, y, z));
          boolean o15 = useLut ? lutOpen[st.get(rowBase | 15)] : ChunkShell.isOpen(sec.getBlockState(15, y, z));
          if (o0) {
            mX0 |= 1 << z;
          }
          if (o15) {
            mX15 |= 1 << z;
          }
        }
        int z15Base = yOff | (15 << 4);
        for (int x = 0; x < 16; x++) {
          boolean o0 = useLut ? lutOpen[st.get(yOff | x)] : ChunkShell.isOpen(sec.getBlockState(x, y, 0));
          boolean o15 = useLut ? lutOpen[st.get(z15Base | x)] : ChunkShell.isOpen(sec.getBlockState(x, y, 15));
          if (o0) {
            mZ0 |= 1 << x;
          }
          if (o15) {
            mZ15 |= 1 << x;
          }
        }
        x0[y] = (short) mX0;
        x15[y] = (short) mX15;
        z0[y] = (short) mZ0;
        z15[y] = (short) mZ15;
        anyX0 |= mX0;
        anyX15 |= mX15;
        anyZ0 |= mZ0;
        anyZ15 |= mZ15;
      }

      int fMask = 0;
      if (anyX0 != 0) {
        faceX0[s] = x0;
        fMask |= OWN_X0;
      }
      if (anyX15 != 0) {
        faceX15[s] = x15;
        fMask |= OWN_X15;
      }
      if (anyZ0 != 0) {
        faceZ0[s] = z0;
        fMask |= OWN_Z0;
      }
      if (anyZ15 != 0) {
        faceZ15[s] = z15;
        fMask |= OWN_Z15;
      }
      faceOpenMask[s] = (byte) fMask;
    }

    return new ChunkFaces(active, allOpen, faceOpenMask, faceX0, faceX15, faceZ0, faceZ15);
  }

  private static final class WorldCache {
    private final StampedLock lock = new StampedLock();
    private final Long2ObjectOpenHashMap<Entry> map = new Long2ObjectOpenHashMap<>(256);
    private final int maxEntries;
    private final long ttlNanos;
    private Entry head;
    private Entry tail;

    WorldCache(int maxEntries, long ttlNanos) {
      this.maxEntries = maxEntries;
      this.ttlNanos = ttlNanos;
    }

    ChunkFaces get(long key, long now) {
      long stamp = this.lock.tryOptimisticRead();
      if (stamp != 0L) {
        Entry e = this.map.get(key);
        if (this.lock.validate(stamp)) {
          return (e != null && now < e.expiresAt) ? e.faces : null;
        }
      }
      stamp = this.lock.readLock();
      try {
        Entry e = this.map.get(key);
        return (e != null && now < e.expiresAt) ? e.faces : null;
      } finally {
        this.lock.unlockRead(stamp);
      }
    }

    void put(long key, ChunkFaces faces, long now) {
      long expiresAt = now + this.ttlNanos;
      long stamp = this.lock.writeLock();
      try {
        Entry existing = this.map.get(key);
        if (existing != null) {
          existing.faces = faces;
          existing.expiresAt = expiresAt;
          this.unlink(existing);
          this.linkTail(existing);
          return;
        }
        Entry entry = new Entry(key, faces, expiresAt);
        this.map.put(key, entry);
        this.linkTail(entry);
        while (this.head != null && (this.map.size() > this.maxEntries || now >= this.head.expiresAt)) {
          Entry victim = this.head;
          this.unlink(victim);
          this.map.remove(victim.key);
        }
      } finally {
        this.lock.unlockWrite(stamp);
      }
    }

    void remove(long key) {
      long stamp = this.lock.writeLock();
      try {
        Entry removed = this.map.remove(key);
        if (removed != null) {
          this.unlink(removed);
        }
      } finally {
        this.lock.unlockWrite(stamp);
      }
    }

    private void linkTail(Entry e) {
      e.prev = this.tail;
      e.next = null;
      if (this.tail != null) {
        this.tail.next = e;
      } else {
        this.head = e;
      }
      this.tail = e;
    }

    private void unlink(Entry e) {
      Entry p = e.prev;
      Entry n = e.next;
      if (p != null) {
        p.next = n;
      } else {
        this.head = n;
      }
      if (n != null) {
        n.prev = p;
      } else {
        this.tail = p;
      }
      e.prev = null;
      e.next = null;
    }
  }

  private static final class Entry {
    final long key;
    ChunkFaces faces;
    long expiresAt;
    Entry prev;
    Entry next;

    Entry(long key, ChunkFaces faces, long expiresAt) {
      this.key = key;
      this.faces = faces;
      this.expiresAt = expiresAt;
    }
  }

  record ChunkFaces(int sectionCount, byte[] allOpen, byte[] faceOpenMask,
    short[][] faceX0, short[][] faceX15, short[][] faceZ0, short[][] faceZ15) {
  }
}
