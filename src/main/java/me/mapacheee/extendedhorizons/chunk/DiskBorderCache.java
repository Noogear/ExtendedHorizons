package me.mapacheee.extendedhorizons.chunk;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import net.minecraft.util.BitStorage;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;

import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Ephemeral, non-blocking, disk-path-only border cache keyed by {@code (world, cx, cz)}.
 *
 * <p>Never caches live loaded chunks and never keys on {@link PalettedContainer.Data} object
 * identity (which is mutated in place by {@code storage.set}). Entries expire automatically after
 * 5 seconds and are explicitly invalidated whenever a chunk is loaded, refreshed, or edited.
 */
final class DiskBorderCache {

  static final int MAX_ENTRIES = 2048;
  static final long TTL_SECONDS = 5L;

  private static final int OWN_X0 = 1;
  private static final int OWN_X15 = 2;
  private static final int OWN_Z0 = 4;
  private static final int OWN_Z15 = 8;

  private static final ChunkFaces ALL_OPEN_CHUNK = new ChunkFaces(0, new byte[0], new byte[0],
    new short[0][], new short[0][], new short[0][], new short[0][]);

  private final Cache<CoordKey, ChunkFaces> cache;

  DiskBorderCache() {
    this(MAX_ENTRIES, TTL_SECONDS);
  }

  DiskBorderCache(int maxEntries, long ttlSeconds) {
    this.cache = CacheBuilder.newBuilder()
      .maximumSize(maxEntries)
      .expireAfterWrite(ttlSeconds, TimeUnit.SECONDS)
      .build();
  }

  void putAllOpen(UUID worldId, int cx, int cz) {
    this.cache.put(new CoordKey(worldId, cx, cz), ALL_OPEN_CHUNK);
  }

  void putFromSections(UUID worldId, int cx, int cz, LevelChunkSection[] sections) {
    ChunkFaces faces = extractChunkFaces(sections);
    this.cache.put(new CoordKey(worldId, cx, cz), faces);
  }

  void invalidate(UUID worldId, int cx, int cz) {
    this.cache.invalidate(new CoordKey(worldId, cx, cz));
  }

  void invalidateAll() {
    this.cache.invalidateAll();
  }

  ChunkShell.NeighborBorders lookupBorders(UUID worldId, int cx, int cz, int sectionCount) {
    if (sectionCount <= 0) {
      return null;
    }
    ChunkFaces xm = this.cache.getIfPresent(new CoordKey(worldId, cx - 1, cz));
    ChunkFaces xp = this.cache.getIfPresent(new CoordKey(worldId, cx + 1, cz));
    ChunkFaces zm = this.cache.getIfPresent(new CoordKey(worldId, cx, cz - 1));
    ChunkFaces zp = this.cache.getIfPresent(new CoordKey(worldId, cx, cz + 1));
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

  private record CoordKey(UUID worldId, int cx, int cz) {
  }

  record ChunkFaces(int sectionCount, byte[] allOpen, byte[] faceOpenMask,
    short[][] faceX0, short[][] faceX15, short[][] faceZ0, short[][] faceZ15) {
  }
}
