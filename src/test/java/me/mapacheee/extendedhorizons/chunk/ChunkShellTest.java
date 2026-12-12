package me.mapacheee.extendedhorizons.chunk;

import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMap;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.UUID;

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
  void preservesExactOneBlockSurfaceShellAndCullsSubsurfaceCore() {
    int activeSecs = 2;
    int height = activeSecs * 16;
    long[][] open = new long[height][4];

    // Open sky above y = 20 (y = 21..31 are open air; y = 0..20 are solid terrain).
    for (int y = 21; y < height; y++) {
      fillOpenLayer(open, y);
    }

    long[][] keep = ChunkShell.dilateLayers(open, activeSecs);

    assertTrue(getBit(keep, 8, 21, 8)); // open air
    assertTrue(getBit(keep, 8, 20, 8)); // layer 1 visible surface
    assertFalse(getBit(keep, 8, 19, 8)); // layer 2 subsurface culled under K=1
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

    long[][] keep = ChunkShell.dilateLayers(open, activeSecs);

    // Interior air is 100% preserved.
    assertTrue(getBit(keep, 7, 8, 7));
    // Layer 1 wall & ceiling & floor preserved.
    assertTrue(getBit(keep, 4, 8, 7));
    assertTrue(getBit(keep, 7, 11, 7));
    assertTrue(getBit(keep, 7, 5, 7));
    // Layer 2+ rock behind the walls is culled under K=1.
    assertFalse(getBit(keep, 3, 8, 7));
    assertFalse(getBit(keep, 7, 12, 7));
  }

  @Test
  void preservesFloatingIslandShellOnAllSixSidesWhileCullingCore() {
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

    long[][] keep = ChunkShell.dilateLayers(open, activeSecs);

    // Air underneath the island is 100% preserved (zero floating-island bug).
    assertTrue(getBit(keep, 7, 9, 7));
    assertTrue(getBit(keep, 7, 0, 7));
    // All 6 outer visible faces preserved.
    assertTrue(getBit(keep, 7, 10, 7));
    assertTrue(getBit(keep, 7, 19, 7));
    assertTrue(getBit(keep, 3, 15, 7));
    assertTrue(getBit(keep, 12, 15, 7));
    // Interior core of the 10x10x10 island is culled.
    assertFalse(getBit(keep, 7, 11, 7));
    assertFalse(getBit(keep, 7, 15, 7));
  }

  @Test
  void preservesFlatTopLayerFlushWithSectionCeiling() {
    int activeSecs = 2;
    int height = activeSecs * 16;
    long[][] open = new long[height][4]; // completely solid below y = height

    long[][] keep = ChunkShell.dilateLayers(open, activeSecs);

    // Top layer exposed to open air above activeSecs is preserved; layer 2 below is culled.
    for (int w = 0; w < 4; w++) {
      assertEquals(-1L, keep[height - 1][w]);
      assertEquals(0L, keep[height - 2][w]);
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

  private static Strategy<BlockState> blockStrategy;
  private static Strategy<Holder<Biome>> biomeStrategy;
  private static Holder<Biome> dummyBiome;

  @BeforeAll
  static void initRegistries() {
    SharedConstants.tryDetectVersion();
    Bootstrap.bootStrap();
    blockStrategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
    dummyBiome = Holder.direct(null);
    List<Holder<Biome>> biomes = List.of(dummyBiome);
    biomeStrategy = Strategy.createForBiomes(new IdMap<>() {
      @Override
      public int getId(Holder<Biome> value) {
        return value == dummyBiome ? 0 : -1;
      }

      @Override
      public Holder<Biome> byId(int index) {
        return index == 0 ? dummyBiome : null;
      }

      @Override
      public int size() {
        return 1;
      }

      @Override
      public Iterator<Holder<Biome>> iterator() {
        return biomes.iterator();
      }
    });
  }

  private static LevelChunkSection makeSection(BlockState fill) {
    return new LevelChunkSection(
      new PalettedContainer<>(fill, blockStrategy),
      new PalettedContainer<>(dummyBiome, biomeStrategy));
  }

  @Test
  void sectionCompactorShrinksBitWidthAndPlacesDominantStateAtZero() {
    LevelChunkSection section = makeSection(Blocks.STONE.defaultBlockState());
    // Force a 5-bit palette (>16 distinct block states) in a section that is mostly STONE.
    Block[] extras = {
      Blocks.GRANITE, Blocks.DIORITE, Blocks.ANDESITE, Blocks.TUFF, Blocks.GRAVEL,
      Blocks.COAL_ORE, Blocks.IRON_ORE, Blocks.COPPER_ORE, Blocks.GOLD_ORE, Blocks.REDSTONE_ORE,
      Blocks.LAPIS_ORE, Blocks.DIAMOND_ORE, Blocks.EMERALD_ORE, Blocks.CALCITE, Blocks.DRIPSTONE_BLOCK,
      Blocks.BASALT, Blocks.BLACKSTONE
    };
    for (int i = 0; i < extras.length; i++) {
      section.setBlockState(i & 15, 0, i >> 4, extras[i].defaultBlockState(), false);
    }
    section.setBlockState(8, 15, 8, Blocks.AIR.defaultBlockState(), false);
    assertEquals(5, section.getStates().bitsPerEntry());

    // Run ChunkShell: deep blocks at y=0 are culled to STONE, shrinking palette back to 4-bit with STONE at ID 0.
    var env = new ChunkShell.Env(0, 63, Blocks.STONE.defaultBlockState(), Blocks.DEEPSLATE.defaultBlockState(), blockStrategy);
    LevelChunkSection[] secs = new LevelChunkSection[] {section};
    ChunkShell.apply(env, secs, new DataLayer[3], new DataLayer[3],
      new ChunkShell.NeighborBorders(15, new byte[] {0}, new byte[] {0}, new long[1][][]), null);

    assertEquals(4, secs[0].getStates().bitsPerEntry());
    assertEquals(Blocks.STONE.defaultBlockState(), secs[0].getStates().data.palette().valueFor(0));
    assertEquals(Blocks.AIR.defaultBlockState(), secs[0].getBlockState(8, 15, 8));
  }

  @Test
  void suppressesIsolatedSingleOpenVoxelAndCollapsesSection() {
    // Bottom section s0 is pure solid NETHERRACK with a single isolated 1x1x1 LAVA pocket at (8, 8, 8);
    // Top section s1 is pure solid NETHERRACK so s0 has no sky exposure.
    LevelChunkSection s0 = makeSection(Blocks.NETHERRACK.defaultBlockState());
    s0.setBlockState(8, 8, 8, Blocks.LAVA.defaultBlockState(), false);
    s0.setBlockState(9, 8, 8, Blocks.NETHER_QUARTZ_ORE.defaultBlockState(), false);
    LevelChunkSection s1 = makeSection(Blocks.NETHERRACK.defaultBlockState());

    var env = new ChunkShell.Env(0, 32, Blocks.NETHERRACK.defaultBlockState(), Blocks.NETHERRACK.defaultBlockState(), blockStrategy);
    LevelChunkSection[] secs = new LevelChunkSection[] {s0, s1};
    ChunkShell.apply(env, secs, new DataLayer[4], new DataLayer[4],
      new ChunkShell.NeighborBorders(15, new byte[] {0, 0}, new byte[] {0, 0}, new long[2][][]));

    // Isolated 1x1x1 LAVA pocket is suppressed -> entire s0 collapses to 0-bit single-value NETHERRACK.
    assertEquals(1, secs[0].getStates().data.palette().getSize());
    assertEquals(0, secs[0].getStates().bitsPerEntry());
    assertEquals(Blocks.NETHERRACK.defaultBlockState(), secs[0].getBlockState(8, 8, 8));
    assertEquals(Blocks.NETHERRACK.defaultBlockState(), secs[0].getBlockState(9, 8, 8));
  }

  @Test
  void preservesTwoBlockOpenPocketWhileSuppressingIsolatedSingleVoxel() {
    LevelChunkSection s0 = makeSection(Blocks.NETHERRACK.defaultBlockState());
    // 2-block connected pocket at (4, 8, 4) and (5, 8, 4) must be preserved.
    s0.setBlockState(4, 8, 4, Blocks.LAVA.defaultBlockState(), false);
    s0.setBlockState(5, 8, 4, Blocks.LAVA.defaultBlockState(), false);
    // Isolated 1x1x1 pocket at (12, 8, 12) must be suppressed.
    s0.setBlockState(12, 8, 12, Blocks.LAVA.defaultBlockState(), false);
    LevelChunkSection s1 = makeSection(Blocks.NETHERRACK.defaultBlockState());

    var env = new ChunkShell.Env(0, 32, Blocks.NETHERRACK.defaultBlockState(), Blocks.NETHERRACK.defaultBlockState(), blockStrategy);
    LevelChunkSection[] secs = new LevelChunkSection[] {s0, s1};
    ChunkShell.apply(env, secs, new DataLayer[4], new DataLayer[4],
      new ChunkShell.NeighborBorders(15, new byte[] {0, 0}, new byte[] {0, 0}, new long[2][][]));

    assertEquals(Blocks.LAVA.defaultBlockState(), secs[0].getBlockState(4, 8, 4));
    assertEquals(Blocks.LAVA.defaultBlockState(), secs[0].getBlockState(5, 8, 4));
    assertEquals(Blocks.NETHERRACK.defaultBlockState(), secs[0].getBlockState(12, 8, 12));
  }

  @Test
  void zeroCulledLightClearsInteriorWithoutMutatingSourceAndCollapsesAllZeroLayer() {
    DataLayer src = new DataLayer();
    src.set(4, 4, 4, 12); // buried interior
    long[][] keep = new long[16][4]; // all culled (0L)

    DataLayer out = SectionCompactor.zeroCulledLight(src, keep, 0);
    // Original layer must remain untouched (copy-on-write safety).
    assertEquals(12, src.get(4, 4, 4));
    // All-zero result must collapse to an empty DataLayer so writeLight omits the 2048-byte array.
    assertTrue(out.isEmpty());

    // Now keep (8, 8, 8) exposed with light=10 while (4, 4, 4) stays culled.
    src.set(8, 8, 8, 10);
    setBit(keep, 8, 8, 8);
    DataLayer partial = SectionCompactor.zeroCulledLight(src, keep, 0);
    assertFalse(partial.isEmpty());
    assertEquals(0, partial.get(4, 4, 4));
    assertEquals(10, partial.get(8, 8, 8));
  }

  @Test
  void standaloneChunkMaskCollapsesFullyMaskedSectionToSingleValue() {
    LevelChunkSection section = makeSection(Blocks.STONE.defaultBlockState());
    section.setBlockState(3, 5, 7, Blocks.DIAMOND_ORE.defaultBlockState(), false);
    section.setBlockState(8, 8, 8, Blocks.IRON_ORE.defaultBlockState(), false);

    ChunkMask mask = new ChunkMask(Set.of(), Set.of(Blocks.DIAMOND_ORE, Blocks.IRON_ORE), 4,
      Blocks.STONE.defaultBlockState(), Blocks.DEEPSLATE.defaultBlockState());
    LevelChunkSection[] secs = new LevelChunkSection[] {section};
    mask.apply(0, blockStrategy, secs);

    assertEquals(1, secs[0].getStates().data.palette().getSize());
    assertEquals(0, secs[0].getStates().bitsPerEntry());
    assertEquals(Blocks.STONE.defaultBlockState(), secs[0].getBlockState(3, 5, 7));
  }

  @Test
  void fusedShellAndMaskReplacesExposedOresAndBelowZeroStoneSection() {
    LevelChunkSection belowZero = makeSection(Blocks.STONE.defaultBlockState());
    LevelChunkSection mixed = makeSection(Blocks.STONE.defaultBlockState());
    mixed.setBlockState(8, 8, 8, Blocks.AIR.defaultBlockState(), false);
    mixed.setBlockState(9, 8, 8, Blocks.DIAMOND_ORE.defaultBlockState(), false); // exposed ore
    mixed.setBlockState(7, 8, 8, Blocks.CHEST.defaultBlockState(), false); // exposed custom hidden block

    var env = new ChunkShell.Env(-1, 63, Blocks.STONE.defaultBlockState(), Blocks.DEEPSLATE.defaultBlockState(), blockStrategy);
    ChunkMask mask = new ChunkMask(Set.of(), Set.of(Blocks.DIAMOND_ORE, Blocks.CHEST, Blocks.STONE), 4,
      Blocks.STONE.defaultBlockState(), Blocks.DEEPSLATE.defaultBlockState());
    LevelChunkSection[] secs = new LevelChunkSection[] {belowZero, mixed};
    ChunkShell.apply(env, secs, new DataLayer[4], new DataLayer[4],
      new ChunkShell.NeighborBorders(15, new byte[] {0, 0}, new byte[] {0, 0}, new long[2][][]), mask);

    // Below-zero all-STONE section must collapse to DEEPSLATE, not be skipped as uniform.
    assertEquals(Blocks.DEEPSLATE.defaultBlockState(), secs[0].getBlockState(0, 0, 0));
    assertEquals(1, secs[0].getStates().data.palette().getSize());
    // Exposed ore and chest in mixed section must be masked to STONE while AIR stays AIR.
    assertEquals(Blocks.AIR.defaultBlockState(), secs[1].getBlockState(8, 8, 8));
    assertEquals(Blocks.STONE.defaultBlockState(), secs[1].getBlockState(9, 8, 8));
    assertEquals(Blocks.STONE.defaultBlockState(), secs[1].getBlockState(7, 8, 8));
  }

  @Test
  void nonStoneSectionReusesExistingSafeOccluderWithoutInjectingStone() {
    LevelChunkSection desert = makeSection(Blocks.SANDSTONE.defaultBlockState());
    for (int z = 0; z < 16; z++) {
      for (int x = 0; x < 16; x++) {
        desert.setBlockState(x, 15, z, Blocks.AIR.defaultBlockState(), false);
        desert.setBlockState(x, 14, z, Blocks.SAND.defaultBlockState(), false);
        desert.setBlockState(x, 13, z, Blocks.SAND.defaultBlockState(), false);
      }
    }
    var env = new ChunkShell.Env(4, 63, Blocks.STONE.defaultBlockState(), Blocks.DEEPSLATE.defaultBlockState(), blockStrategy);
    LevelChunkSection[] secs = new LevelChunkSection[] {desert};
    ChunkShell.apply(env, secs, new DataLayer[3], new DataLayer[3],
      new ChunkShell.NeighborBorders(15, new byte[] {0}, new byte[] {0}, new long[1][][]));

    // Exposed SAND at y=14 and AIR at y=15 must stay intact; STONE must never be injected into palette.
    assertEquals(Blocks.AIR.defaultBlockState(), secs[0].getBlockState(8, 15, 8));
    assertEquals(Blocks.SAND.defaultBlockState(), secs[0].getBlockState(8, 14, 8));
    // Subsurface SAND at y=13 and buried voxels cull to SANDSTONE (existing safe occluder).
    assertEquals(Blocks.SANDSTONE.defaultBlockState(), secs[0].getBlockState(8, 13, 8));
    assertEquals(Blocks.SANDSTONE.defaultBlockState(), secs[0].getBlockState(8, 0, 8));
    var pal = secs[0].getStates().data.palette();
    for (int i = 0; i < pal.getSize(); i++) {
      assertFalse(pal.valueFor(i).is(Blocks.STONE), "STONE must not be injected into non-stone section palette");
    }
  }

  @Test
  void diskBorderCacheSharesExactSeamsAndSupportsInvalidation() {
    var cache = new DiskBorderCache();
    UUID worldId = UUID.randomUUID();

    // Neighbor at (1, 0) has a single air opening at x=0, y=8, z=7 (touching (0, 0)'s x=15, y=8, z=7).
    LevelChunkSection neighborSec = makeSection(Blocks.STONE.defaultBlockState());
    neighborSec.setBlockState(0, 8, 7, Blocks.AIR.defaultBlockState(), false);
    cache.putFromSections(worldId, 1, 0, new LevelChunkSection[] {neighborSec});

    ChunkShell.NeighborBorders borders = cache.lookupBorders(worldId, 0, 0, 1);
    assertTrue(borders != null);
    assertEquals(ChunkShell.FACE_XP, borders.loadedMask());
    assertEquals((byte) ChunkShell.FACE_XP, borders.openMask()[0]);
    assertEquals((byte) 0, borders.allOpenMask()[0]);

    // Apply shell to solid-mixed chunk at (0, 0): (15, 8, 7) is exposed to (1, 0)'s air and must be kept.
    LevelChunkSection targetSec = makeSection(Blocks.STONE.defaultBlockState());
    targetSec.setBlockState(15, 8, 7, Blocks.DIAMOND_ORE.defaultBlockState(), false);
    targetSec.setBlockState(4, 8, 4, Blocks.DIAMOND_ORE.defaultBlockState(), false);
    var env = new ChunkShell.Env(0, 63, Blocks.STONE.defaultBlockState(), Blocks.DEEPSLATE.defaultBlockState(), blockStrategy);
    LevelChunkSection[] secs = new LevelChunkSection[] {targetSec};
    ChunkShell.apply(env, secs, new DataLayer[3], new DataLayer[3], borders);

    assertEquals(Blocks.DIAMOND_ORE.defaultBlockState(), secs[0].getBlockState(15, 8, 7));
    assertEquals(Blocks.STONE.defaultBlockState(), secs[0].getBlockState(4, 8, 4));

    // After invalidation, lookup must return null (zero stale border retention).
    cache.invalidate(worldId, 1, 0);
    assertEquals(null, cache.lookupBorders(worldId, 0, 0, 1));
  }
}
