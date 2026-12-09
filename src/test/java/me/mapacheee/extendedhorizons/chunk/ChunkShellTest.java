package me.mapacheee.extendedhorizons.chunk;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkShellTest {

  private static void setBit(long[][] grid, int x, int y, int z) {
    int w = z >>> 2;
    int bit = ((z & 3) << 4) | x;
    grid[y][w] |= 1L << bit;
  }

  private static boolean getBit(long[][] grid, int x, int y, int z) {
    int w = z >>> 2;
    int bit = ((z & 3) << 4) | x;
    return ((grid[y][w] >>> bit) & 1L) != 0L;
  }

  private static void fillOpenLayer(long[][] open, int y) {
    for (int w = 0; w < 4; w++) {
      open[y][w] = -1L;
    }
  }

  @Test
  void preservesTwoBlockThickSurfaceShellAndCullsDeepCore() {
    int activeSecs = 2;
    int height = activeSecs * 16;
    long[][] open = new long[height][4];

    // Open sky above y = 20 (y = 21..31 are open air; y = 0..20 are solid terrain).
    for (int y = 21; y < height; y++) {
      fillOpenLayer(open, y);
    }

    long[][] keep = ChunkShell.dilateLayers(open, activeSecs, 2, 0, true);

    assertTrue(getBit(keep, 8, 21, 8)); // open air
    assertTrue(getBit(keep, 8, 20, 8)); // layer 1 visible surface
    assertTrue(getBit(keep, 8, 19, 8)); // layer 2 physical shell thickness
    assertFalse(getBit(keep, 8, 18, 8)); // layer 3 deep core culled
    assertFalse(getBit(keep, 8, 5, 8)); // deep solid culled
  }

  @Test
  void preservesSealedUndergroundRoomAndWallsWithZeroError() {
    int activeSecs = 2;
    int height = activeSecs * 16;
    long[][] open = new long[height][4];

    // Completely sealed underground hall at x=5..10, y=6..10, z=5..10 (no sky connection).
    for (int y = 6; y <= 10; y++) {
      for (int z = 5; z <= 10; z++) {
        for (int x = 5; x <= 10; x++) {
          setBit(open, x, y, z);
        }
      }
    }

    long[][] keep = ChunkShell.dilateLayers(open, activeSecs, 2, 0, false);

    // Interior air is 100% preserved.
    assertTrue(getBit(keep, 7, 8, 7));
    // Layer 1 wall & ceiling & floor preserved.
    assertTrue(getBit(keep, 4, 8, 7));
    assertTrue(getBit(keep, 7, 11, 7));
    assertTrue(getBit(keep, 7, 5, 7));
    // Layer 2 thick wall preserved.
    assertTrue(getBit(keep, 3, 8, 7));
    assertTrue(getBit(keep, 7, 12, 7));
    // Layer 3+ deep rock culled.
    assertFalse(getBit(keep, 2, 8, 7));
    assertFalse(getBit(keep, 7, 13, 7));
  }

  @Test
  void preservesFloatingIslandThicknessOnAllSixSidesWhileCullingCore() {
    int activeSecs = 2;
    int height = activeSecs * 16;
    long[][] open = new long[height][4];

    // Everything is open air EXCEPT a 10x10x10 floating island at x=3..12, y=10..19, z=3..12.
    for (int y = 0; y < height; y++) {
      for (int z = 0; z < 16; z++) {
        for (int x = 0; x < 16; x++) {
          boolean insideIsland = x >= 3 && x <= 12 && y >= 10 && y <= 19 && z >= 3 && z <= 12;
          if (!insideIsland) {
            setBit(open, x, y, z);
          }
        }
      }
    }

    long[][] keep = ChunkShell.dilateLayers(open, activeSecs, 2, 0, true);

    // Air underneath the island is 100% preserved (zero floating-island bug).
    assertTrue(getBit(keep, 7, 9, 7));
    assertTrue(getBit(keep, 7, 0, 7));
    // Bottom, top, and side faces + 2nd-layer thickness preserved.
    assertTrue(getBit(keep, 7, 10, 7));
    assertTrue(getBit(keep, 7, 11, 7));
    assertTrue(getBit(keep, 7, 19, 7));
    assertTrue(getBit(keep, 7, 18, 7));
    assertTrue(getBit(keep, 3, 15, 7));
    assertTrue(getBit(keep, 4, 15, 7));
    // Deep center of the 10x10x10 island (distance 5 from surface) is culled.
    assertFalse(getBit(keep, 7, 15, 7));
  }

  @Test
  void adaptiveUndergroundUsesK2AboveZeroAndK1BelowZero() {
    int activeSecs = 2; // s0 = sectionY -1 (Y=-16..-1), s1 = sectionY 0 (Y=0..15)
    int height = activeSecs * 16;
    long[][] open = new long[height][4];

    // Open single-voxel pocket in deep underground (s0: y=8) and above Y=0 (s1: y=24).
    setBit(open, 8, 8, 8);
    setBit(open, 8, 24, 8);

    long[][] keep = ChunkShell.dilateLayers(open, activeSecs, 2, -1, true);

    // Below Y=0 (s0): K=1 only (distance 1 kept, distance 2 culled).
    assertTrue(getBit(keep, 8, 8, 8));
    assertTrue(getBit(keep, 9, 8, 8));
    assertFalse(getBit(keep, 10, 8, 8));

    // Above Y=0 (s1): K=2 (distance 1 and 2 kept, distance 3 culled).
    assertTrue(getBit(keep, 8, 24, 8));
    assertTrue(getBit(keep, 9, 24, 8));
    assertTrue(getBit(keep, 10, 24, 8));
    assertFalse(getBit(keep, 11, 24, 8));
  }

  @Test
  void supportsThreeBlockThickShellWhenConfigured() {
    int activeSecs = 1;
    long[][] open = new long[16][4];
    setBit(open, 8, 8, 8);

    long[][] keep = ChunkShell.dilateLayers(open, activeSecs, 3, 0, false);

    assertTrue(getBit(keep, 9, 8, 8)); // dist 1
    assertTrue(getBit(keep, 10, 8, 8)); // dist 2
    assertTrue(getBit(keep, 11, 8, 8)); // dist 3
    assertFalse(getBit(keep, 12, 8, 8)); // dist 4 culled
  }

  @Test
  void preservesFlatTopLayerFlushWithSectionCeiling() {
    int activeSecs = 2;
    int height = activeSecs * 16;
    long[][] open = new long[height][4]; // completely solid below y = height

    long[][] keep = ChunkShell.dilateLayers(open, activeSecs, 2, 0, false);

    // Top 2 layers exposed to open air above activeSecs are preserved; layer 3 below is culled.
    for (int w = 0; w < 4; w++) {
      assertEquals(-1L, keep[height - 1][w]);
      assertEquals(-1L, keep[height - 2][w]);
      assertEquals(0L, keep[height - 3][w]);
    }
  }

  @Test
  void preservesBuildLimitSolidTopWhenActiveSectionsEqualTotalSections() {
    int activeSecs = 2;
    int height = activeSecs * 16;
    long[][] open = new long[height][4];

    long[][] keep = ChunkShell.dilateLayers(open, activeSecs, 2, 0, false);

    // Space above world build limit is open sky: top 2 layers kept, 3rd layer below culled.
    for (int w = 0; w < 4; w++) {
      assertEquals(-1L, keep[height - 1][w]);
      assertEquals(-1L, keep[height - 2][w]);
      assertEquals(0L, keep[height - 3][w]);
    }
  }

  @Test
  void fillSkippedSectionsClearsStaleScratchAndPreservesAllOpenBlockEntities() {
    int activeSecs = 4;
    int height = activeSecs * 16;
    long[][] keep = new long[height][4];

    // Simulate stale ThreadLocal<Scratch> bits left over from a previous chunk.
    for (int y = 0; y < height; y++) {
      for (int w = 0; w < 4; w++) {
        keep[y][w] = 0x5555555555555555L;
      }
    }

    byte[] kind = new byte[] {
      ChunkShell.KIND_ALL_SOLID_UNIFORM,
      ChunkShell.KIND_ALL_SOLID_MIXED,
      ChunkShell.KIND_ALL_OPEN,
      ChunkShell.KIND_MIXED
    };
    boolean[] needWork = new boolean[] {false, false, false, true};

    ChunkShell.fillSkippedSections(keep, kind, needWork, activeSecs);
    var result = new ChunkShell.Result(keep, 0, height, true, height - 1);

    // Skipped KIND_ALL_SOLID_UNIFORM & collapsed KIND_ALL_SOLID_MIXED must be zeroed (no stale leakage).
    assertFalse(result.keepBlock(0, 0, 0));
    assertFalse(result.keepBlock(2, 16, 0));
    // Skipped KIND_ALL_OPEN must be all-1s so block entities (chests, signs, beds) are never dropped.
    assertTrue(result.keepBlock(1, 32, 0));
    assertTrue(result.keepBlock(15, 47, 15));
    // Active needWork section must remain untouched by fillSkippedSections.
    assertEquals(0x5555555555555555L, keep[48][0]);
  }
}
