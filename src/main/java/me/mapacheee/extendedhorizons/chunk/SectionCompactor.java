package me.mapacheee.extendedhorizons.chunk;

import net.minecraft.util.BitStorage;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;

import java.util.Arrays;

/**
 * Shared palette compaction and buried-light denoising primitives used by both
 * {@link ChunkShell} (single-pass thick-shell + Anti-Xray) and standalone {@link ChunkMask}.
 *
 * <p>Compacted containers drop dead palette entries, allocate the exact minimal {@link BitStorage}
 * bit-width in a single shot (collapsing to a 0-bit single-value palette when only 1 state survives),
 * and place the most frequent state at palette index 0 to maximize zero-run compressibility under zlib.
 */
final class SectionCompactor {

  static final int SPARSE_THRESHOLD = 1536;
  static final DataLayer EMPTY_LIGHT = new DataLayer();

  private SectionCompactor() {
  }

  static final class Buffers {
    final int[] unpackBuf = new int[4096];
    final int[] keptIdx = new int[SPARSE_THRESHOLD];
    final int[] keptSlot = new int[SPARSE_THRESHOLD];
    int[] counts = new int[257];
    int[] order = new int[257];
    int[] remap = new int[257];

    int[] ensureCounts(int size) {
      if (this.counts.length < size) {
        this.counts = new int[size];
      }
      return this.counts;
    }

    int[] ensureOrder(int size) {
      if (this.order.length < size) {
        this.order = new int[size];
      }
      return this.order;
    }

    int[] ensureRemap(int size) {
      if (this.remap.length < size) {
        this.remap = new int[size];
      }
      return this.remap;
    }
  }

  /**
   * Builds a frequency-sorted, minimal-bit-width {@link PalettedContainer} from an unpacked
   * 4096-entry slot buffer where {@code slot == origSize} represents {@code host} and
   * {@code 0 <= slot < origSize} references {@code origPal.valueFor(slot)}.
   */
  static PalettedContainer<BlockState> buildCompacted(Strategy<BlockState> strategy, Palette<BlockState> origPal,
    int origSize, BlockState host, int[] buf, int[] counts, Buffers buffers) {
    int[] order = buffers.ensureOrder(origSize + 1);
    int activeCount = sortActiveByFrequency(counts, origSize, order);
    if (activeCount <= 1) {
      BlockState sole = activeCount == 0 || order[0] == origSize ? host : origPal.valueFor(order[0]);
      return new PalettedContainer<>(sole, strategy);
    }

    int[] remap = buffers.ensureRemap(origSize + 1);
    PalettedContainer<BlockState> fresh = allocateSortedContainer(
      strategy, origPal, origSize, host, order, activeCount, remap);

    BitStorage finalStorage = fresh.data.storage();
    int topId = remap[order[0]];
    if (topId == 0) {
      for (int idx = 0; idx < 4096; idx++) {
        int nid = remap[buf[idx]];
        if (nid != 0) {
          finalStorage.set(idx, nid);
        }
      }
    } else {
      for (int idx = 0; idx < 4096; idx++) {
        finalStorage.set(idx, remap[buf[idx]]);
      }
    }
    return fresh;
  }

  /**
   * Builds a frequency-sorted, minimal-bit-width {@link PalettedContainer} directly from a sparse
   * list of non-host kept voxels ({@code keptCount <= SPARSE_THRESHOLD}), avoiding a 4096-block
   * unpack and full-section repack. Because {@code 4096 - keptCount > keptCount}, {@code host}
   * is guaranteed to be palette index 0 in the fresh container.
   */
  static PalettedContainer<BlockState> buildCompactedSparse(Strategy<BlockState> strategy,
    Palette<BlockState> origPal, int origSize, int fillSlot, BlockState host,
    int keptCount, Buffers buffers) {
    if (keptCount == 0) {
      return new PalettedContainer<>(host, strategy);
    }
    int[] counts = buffers.counts;
    int[] keptIdx = buffers.keptIdx;
    int[] keptSlot = buffers.keptSlot;
    counts[fillSlot] = 4096 - keptCount;
    int[] order = buffers.ensureOrder(origSize + 1);
    int activeCount = sortActiveByFrequency(counts, origSize, order);
    if (activeCount <= 1) {
      return new PalettedContainer<>(host, strategy);
    }

    int[] remap = buffers.ensureRemap(origSize + 1);
    PalettedContainer<BlockState> fresh = allocateSortedContainer(
      strategy, origPal, origSize, host, order, activeCount, remap);

    BitStorage finalStorage = fresh.data.storage();
    for (int i = 0; i < keptCount; i++) {
      finalStorage.set(keptIdx[i], remap[keptSlot[i]]);
    }
    return fresh;
  }

  private static int sortActiveByFrequency(int[] counts, int maxSlot, int[] order) {
    int activeCount = 0;
    for (int i = 0; i <= maxSlot; i++) {
      if (counts[i] > 0) {
        order[activeCount++] = i;
      }
    }
    for (int i = 1; i < activeCount; i++) {
      int key = order[i];
      int keyCount = counts[key];
      int j = i - 1;
      while (j >= 0 && counts[order[j]] < keyCount) {
        order[j + 1] = order[j];
        j--;
      }
      order[j + 1] = key;
    }
    return activeCount;
  }

  private static PalettedContainer<BlockState> allocateSortedContainer(Strategy<BlockState> strategy,
    Palette<BlockState> origPal, int origSize, BlockState host, int[] order, int activeCount, int[] remap) {
    BlockState topState = order[0] == origSize ? host : origPal.valueFor(order[0]);
    PalettedContainer<BlockState> fresh = new PalettedContainer<>(topState, strategy);

    // Resize once directly to the exact target bit-width (4..8 bits or global palette).
    int targetBits = Math.max(4, 32 - Integer.numberOfLeadingZeros(activeCount - 1));
    BlockState secondState = order[1] == origSize ? host : origPal.valueFor(order[1]);
    remap[order[1]] = fresh.onResize(targetBits, secondState);

    Palette<BlockState> finalPal = fresh.data.palette();
    remap[order[0]] = finalPal.idFor(topState, fresh);
    for (int i = 2; i < activeCount; i++) {
      int oldSlot = order[i];
      BlockState state = oldSlot == origSize ? host : origPal.valueFor(oldSlot);
      remap[oldSlot] = finalPal.idFor(state, fresh);
    }
    return fresh;
  }

  /**
   * Swaps {@code section}'s underlying {@link PalettedContainer.Data} in place without allocating
   * a new {@link LevelChunkSection} or triggering a 4096-block {@code recalcBlockCounts()} scan.
   * Safe whenever all replaced blocks and the replacement {@code host} are non-air.
   */
  static void replaceStatesInPlace(LevelChunkSection section, PalettedContainer<BlockState> compacted) {
    section.getStates().data = compacted.data;
  }

  /**
   * Zeros out light nibbles strictly inside culled solid rock ({@code ~keep}), where no visible
   * surface can ever sample them. If the resulting {@link DataLayer} becomes all-zero, returns
   * an empty {@link DataLayer} so the light packet omits the 2048-byte array completely.
   */
  static DataLayer zeroCulledLight(DataLayer layer, long[][] keep, int by) {
    if (layer == null || layer.isEmpty()) {
      return layer;
    }
    byte[] src = layer.getData();
    byte[] data = null;
    for (int y = 0; y < 16; y++) {
      long[] k = keep[by + y];
      int yByteBase = y << 7;
      for (int w = 0; w < 4; w++) {
        long cull = ~k[w];
        if (cull == 0L) {
          continue;
        }
        int wByteBase = yByteBase | (w << 5);
        if (cull == -1L) {
          if (data == null) {
            if (!hasNonZero(src, wByteBase, wByteBase + 32)) {
              continue;
            }
            data = src.clone();
          }
          Arrays.fill(data, wByteBase, wByteBase + 32, (byte) 0);
          continue;
        }
        byte[] cur = data != null ? data : src;
        for (int dz = 0; dz < 4; dz++) {
          int rowCull = (int) (cull >>> (dz << 4)) & 0xFFFF;
          if (rowCull == 0) {
            continue;
          }
          int rowByte = wByteBase | (dz << 3);
          if (rowCull == 0xFFFF) {
            if (data == null) {
              if (!hasNonZero(src, rowByte, rowByte + 8)) {
                continue;
              }
              data = src.clone();
              cur = data;
            }
            Arrays.fill(data, rowByte, rowByte + 8, (byte) 0);
            continue;
          }
          for (int bx = 0; bx < 8; bx++) {
            int pair = (rowCull >>> (bx << 1)) & 3;
            if (pair == 0) {
              continue;
            }
            int bIdx = rowByte | bx;
            int prev = cur[bIdx] & 0xFF;
            if (prev == 0) {
              continue;
            }
            int next = pair == 3 ? 0 : (pair == 1 ? (prev & 0xF0) : (prev & 0x0F));
            if (next != prev) {
              if (data == null) {
                data = src.clone();
                cur = data;
              }
              data[bIdx] = (byte) next;
            }
          }
        }
      }
    }
    if (data == null) {
      return layer;
    }
    return hasNonZero(data, 0, data.length) ? new DataLayer(data) : EMPTY_LIGHT;
  }

  private static boolean hasNonZero(byte[] data, int from, int to) {
    for (int i = from; i < to; i++) {
      if (data[i] != 0) {
        return true;
      }
    }
    return false;
  }
}
