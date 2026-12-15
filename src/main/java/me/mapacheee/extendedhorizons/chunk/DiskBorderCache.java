package me.mapacheee.extendedhorizons.chunk;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Ephemeral, non-blocking, disk-path-only border cache keyed by {@code (world, ChunkPos.pack(cx, cz))}.
 * Reuses {@link ChunkCache} (16-way striped StampedLock + Clock-LRU + TTL) with zero CoordKey allocations.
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
  private final ConcurrentHashMap<UUID, ChunkCache> worlds = new ConcurrentHashMap<>();

  DiskBorderCache() {
    this(MAX_ENTRIES, TTL_SECONDS);
  }

  DiskBorderCache(int maxEntries, long ttlSeconds) {
    this.maxEntries = Math.max(64, maxEntries);
    this.ttlNanos = TimeUnit.SECONDS.toNanos(ttlSeconds);
  }

  private ChunkCache worldCache(UUID worldId) {
    ChunkCache wc = this.worlds.get(worldId);
    return wc != null ? wc : this.worlds.computeIfAbsent(worldId, ignored -> ChunkCache.forEntries(this.maxEntries));
  }

  void putAllOpen(UUID worldId, int cx, int cz) {
    this.put(worldId, cx, cz, ALL_OPEN_CHUNK);
  }

  void put(UUID worldId, int cx, int cz, ChunkFaces faces) {
    this.worldCache(worldId).put(ChunkPos.pack(cx, cz), faces, 1, System.nanoTime() + this.ttlNanos);
  }

  void putFromSections(UUID worldId, int cx, int cz, LevelChunkSection[] sections) {
    this.put(worldId, cx, cz, extractChunkFaces(sections));
  }

  void invalidate(UUID worldId, int cx, int cz) {
    ChunkCache wc = this.worlds.get(worldId);
    if (wc != null) {
      wc.remove(ChunkPos.pack(cx, cz));
    }
  }

  void invalidateAll() {
    this.worlds.clear();
  }

  private static ChunkFaces getCached(ChunkCache wc, int cx, int cz, long now) {
    Object v = wc.get(ChunkPos.pack(cx, cz), now);
    return v == ChunkCache.MISS ? null : (ChunkFaces) v;
  }

  ChunkShell.NeighborBorders lookupBorders(UUID worldId, int cx, int cz, int sectionCount) {
    if (sectionCount <= 0) {
      return null;
    }
    ChunkCache wc = this.worlds.get(worldId);
    if (wc == null) {
      return null;
    }
    long now = System.nanoTime();
    ChunkFaces xm = getCached(wc, cx - 1, cz, now);
    ChunkFaces xp = getCached(wc, cx + 1, cz, now);
    ChunkFaces zm = getCached(wc, cx, cz - 1, now);
    ChunkFaces zp = getCached(wc, cx, cz + 1, now);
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
    if (xm != null) applyCachedNeighbor(xm, ChunkShell.FACE_XM, sectionCount, openMask, allOpenMask, mixedFaces);
    if (xp != null) applyCachedNeighbor(xp, ChunkShell.FACE_XP, sectionCount, openMask, allOpenMask, mixedFaces);
    if (zm != null) applyCachedNeighbor(zm, ChunkShell.FACE_ZM, sectionCount, openMask, allOpenMask, mixedFaces);
    if (zp != null) applyCachedNeighbor(zp, ChunkShell.FACE_ZP, sectionCount, openMask, allOpenMask, mixedFaces);
    return new ChunkShell.NeighborBorders(loadedMask, openMask, allOpenMask, mixedFaces);
  }

  private static void applyCachedNeighbor(ChunkFaces neighbor, int faceBit, int sectionCount,
    byte[] openMask, byte[] allOpenMask, long[][][] mixedFaces) {
    int limit = Math.min(sectionCount, neighbor.sectionCount());
    int ownBit = switch (faceBit) {
      case ChunkShell.FACE_XM -> OWN_X15;
      case ChunkShell.FACE_XP -> OWN_X0;
      case ChunkShell.FACE_ZM -> OWN_Z15;
      default -> OWN_Z0;
    };
    short[][] faceRows = switch (faceBit) {
      case ChunkShell.FACE_XM -> neighbor.faceX15();
      case ChunkShell.FACE_XP -> neighbor.faceX0();
      case ChunkShell.FACE_ZM -> neighbor.faceZ15();
      default -> neighbor.faceZ0();
    };
    for (int s = 0; s < limit; s++) {
      if (neighbor.allOpen()[s] != 0) {
        openMask[s] |= (byte) faceBit;
        allOpenMask[s] |= (byte) faceBit;
        continue;
      }
      if ((neighbor.faceOpenMask()[s] & ownBit) == 0 || faceRows[s] == null) {
        continue;
      }
      openMask[s] |= (byte) faceBit;
      long[][] dst = mixedFaces[s];
      if (dst == null) {
        dst = new long[16][4];
        mixedFaces[s] = dst;
      }
      projectFaceToBorder(faceRows[s], faceBit, dst);
    }
    for (int s = limit; s < sectionCount; s++) {
      openMask[s] |= (byte) faceBit;
      allOpenMask[s] |= (byte) faceBit;
    }
  }

  private static void projectFaceToBorder(short[] rows, int faceBit, long[][] dst) {
    if (faceBit == ChunkShell.FACE_ZM) {
      for (int y = 0; y < 16; y++) dst[y][0] |= rows[y] & 0xFFFFL;
    } else if (faceBit == ChunkShell.FACE_ZP) {
      for (int y = 0; y < 16; y++) dst[y][3] |= (rows[y] & 0xFFFFL) << 48;
    } else {
      long bit = faceBit == ChunkShell.FACE_XM ? 1L : (1L << 15);
      for (int y = 0; y < 16; y++) {
        int mask = rows[y] & 0xFFFF;
        long[] row = dst[y];
        while (mask != 0) {
          int z = Integer.numberOfTrailingZeros(mask);
          mask &= mask - 1;
          row[z >>> 2] |= bit << ((z & 3) << 4);
        }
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
    short[][] faceX0 = new short[active][], faceX15 = new short[active][], faceZ0 = new short[active][], faceZ15 = new short[active][];
    for (int s = 0; s < active; s++) {
      LevelChunkSection sec = sections[s];
      if (sec == null || sec.hasOnlyAir() || !sec.maybeHas(st -> !ChunkShell.isOpen(st))) {
        allOpen[s] = 1;
        continue;
      }
      if (!sec.maybeHas(ChunkShell::isOpen)) {
        continue;
      }
      short[] x0 = new short[16], x15 = new short[16], z0 = new short[16], z15 = new short[16];
      int anyX0 = 0, anyX15 = 0, anyZ0 = 0, anyZ15 = 0;
      for (int y = 0; y < 16; y++) {
        int mX0 = 0, mX15 = 0, mZ0 = 0, mZ15 = 0;
        for (int i = 0; i < 16; i++) {
          if (ChunkShell.isOpen(sec.getBlockState(0, y, i))) mX0 |= 1 << i;
          if (ChunkShell.isOpen(sec.getBlockState(15, y, i))) mX15 |= 1 << i;
          if (ChunkShell.isOpen(sec.getBlockState(i, y, 0))) mZ0 |= 1 << i;
          if (ChunkShell.isOpen(sec.getBlockState(i, y, 15))) mZ15 |= 1 << i;
        }
        x0[y] = (short) mX0; x15[y] = (short) mX15; z0[y] = (short) mZ0; z15[y] = (short) mZ15;
        anyX0 |= mX0; anyX15 |= mX15; anyZ0 |= mZ0; anyZ15 |= mZ15;
      }
      int fMask = 0;
      if (anyX0 != 0) { faceX0[s] = x0; fMask |= OWN_X0; }
      if (anyX15 != 0) { faceX15[s] = x15; fMask |= OWN_X15; }
      if (anyZ0 != 0) { faceZ0[s] = z0; fMask |= OWN_Z0; }
      if (anyZ15 != 0) { faceZ15[s] = z15; fMask |= OWN_Z15; }
      faceOpenMask[s] = (byte) fMask;
    }
    return new ChunkFaces(active, allOpen, faceOpenMask, faceX0, faceX15, faceZ0, faceZ15);
  }

  record ChunkFaces(int sectionCount, byte[] allOpen, byte[] faceOpenMask,
    short[][] faceX0, short[][] faceX15, short[][] faceZ0, short[][] faceZ15) {
  }
}
