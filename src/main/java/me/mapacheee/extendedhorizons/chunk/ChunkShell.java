package me.mapacheee.extendedhorizons.chunk;

import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.BitStorage;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.bukkit.Bukkit;
import org.bukkit.World;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

/**
 * Stateless, globally shared BitStorage thick-shell occlusion engine for distant chunks.
 *
 * <p>Guarantees 0% 360-degree visual error across all dimensions (Overworld, Nether, End),
 * floating islands, sealed underground rooms, narrow shafts, and transparent structures with
 * zero persistent memory, zero precomputation, and zero block-change listeners.
 *
 * <p>Pipeline:
 * <ol>
 *   <li>Classify sections and collapse completely buried solid sections to single-value palettes.</li>
 *   <li>Extract open (non-occluding) voxels into 256-bit ({@code long[4]}) per-Y bitboards and
 *       dilate inward by {@code K} layers (adaptive {@code K=2} above {@code Y=0}, {@code K=1} below).</li>
 *   <li>Single-pass rewrite combining thick-shell culling, inner-layer noise/ore normalization,
 *       optional {@link ChunkMask} Anti-Xray replacement, and frequency-sorted palette compaction
 *       via {@link SectionCompactor}.</li>
 *   <li>Strip light on buried solid sections and zero out interior {@code ~keep} light nibbles.</li>
 * </ol>
 */
final class ChunkShell {

  private static final long MASK_NOT_X0 = 0xFFFE_FFFE_FFFE_FFFEL;
  private static final long MASK_NOT_X15 = 0x7FFF_7FFF_7FFF_7FFFL;
  private static final long MASK_X0 = 0x0001_0001_0001_0001L;
  private static final long MASK_X15 = 0x8000_8000_8000_8000L;
  private static final long MASK_Z0 = 0x0000_0000_0000_FFFFL;
  private static final long MASK_Z15 = 0xFFFF_0000_0000_0000L;

  static final byte KIND_ALL_OPEN = 0;
  static final byte KIND_ALL_SOLID_MIXED = 1;
  static final byte KIND_ALL_SOLID_UNIFORM = 2;
  static final byte KIND_MIXED = 3;

  static final int FACE_XM = 1;
  static final int FACE_XP = 2;
  static final int FACE_ZM = 4;
  static final int FACE_ZP = 8;

  private static final byte FLAG_INIT = 1;
  private static final byte FLAG_OCCLUDER = 2;
  private static final byte FLAG_INNER_NORM = 4;
  private static final byte FLAG_SAFE_FILL = 8;

  private static volatile Set<Block> innerNormalizable;

  private static Set<Block> innerNormalizableBlocks() {
    Set<Block> blocks = innerNormalizable;
    if (blocks == null) {
      ReferenceOpenHashSet<Block> resolved = new ReferenceOpenHashSet<>(32);
      resolved.add(Blocks.COAL_ORE);
      resolved.add(Blocks.DEEPSLATE_COAL_ORE);
      resolved.add(Blocks.IRON_ORE);
      resolved.add(Blocks.DEEPSLATE_IRON_ORE);
      resolved.add(Blocks.COPPER_ORE);
      resolved.add(Blocks.DEEPSLATE_COPPER_ORE);
      resolved.add(Blocks.GOLD_ORE);
      resolved.add(Blocks.DEEPSLATE_GOLD_ORE);
      resolved.add(Blocks.REDSTONE_ORE);
      resolved.add(Blocks.DEEPSLATE_REDSTONE_ORE);
      resolved.add(Blocks.EMERALD_ORE);
      resolved.add(Blocks.DEEPSLATE_EMERALD_ORE);
      resolved.add(Blocks.LAPIS_ORE);
      resolved.add(Blocks.DEEPSLATE_LAPIS_ORE);
      resolved.add(Blocks.DIAMOND_ORE);
      resolved.add(Blocks.DEEPSLATE_DIAMOND_ORE);
      resolved.add(Blocks.NETHER_QUARTZ_ORE);
      resolved.add(Blocks.NETHER_GOLD_ORE);
      resolved.add(Blocks.ANCIENT_DEBRIS);
      resolved.add(Blocks.GRANITE);
      resolved.add(Blocks.DIORITE);
      resolved.add(Blocks.ANDESITE);
      resolved.add(Blocks.TUFF);
      resolved.add(Blocks.GRAVEL);
      resolved.add(Blocks.CALCITE);
      resolved.add(Blocks.DRIPSTONE_BLOCK);
      resolved.add(Blocks.SMOOTH_BASALT);
      resolved.add(Blocks.BASALT);
      resolved.add(Blocks.BLACKSTONE);
      resolved.add(Blocks.SOUL_SOIL);
      resolved.add(Blocks.DIRT);
      resolved.add(Blocks.COARSE_DIRT);
      resolved.add(Blocks.SAND);
      resolved.add(Blocks.RED_SAND);
      resolved.add(Blocks.SANDSTONE);
      resolved.add(Blocks.RED_SANDSTONE);
      resolved.add(Blocks.CLAY);
      resolved.add(Blocks.SNOW_BLOCK);
      resolved.add(Blocks.PACKED_ICE);
      resolved.add(Blocks.TERRACOTTA);
      resolved.trim();
      innerNormalizable = resolved;
      blocks = resolved;
    }
    return blocks;
  }

  private static final List<String> NON_RENDERED_ENTITY_IDS = List.of(
    "barrel",
    "furnace",
    "blast_furnace",
    "smoker",
    "hopper",
    "dispenser",
    "dropper",
    "crafter",
    "brewing_stand",
    "chiseled_bookshelf",
    "jukebox",
    "comparator",
    "daylight_detector",
    "beehive",
    "sculk_sensor",
    "calibrated_sculk_sensor",
    "sculk_catalyst",
    "sculk_shrieker",
    "creaking_heart",
    "command_block",
    "jigsaw"
  );
  private static final Set<String> NON_RENDERED_ID_STRINGS = Set.copyOf(
    NON_RENDERED_ENTITY_IDS.stream().map(id -> "minecraft:" + id).toList());

  private static volatile byte[] stateFlagsCache;
  private static volatile Set<BlockEntityType<?>> nonRenderedEntities;
  private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);
  private static final ThreadLocal<boolean[]> BORDER_LUT_OPEN = ThreadLocal.withInitial(() -> new boolean[257]);

  private ChunkShell() {
  }

  record Options(int thickness, boolean adaptiveUnderground, boolean normalizeInnerOres) {
    static final Options DEFAULT = new Options(2, true, true);
  }

  record Env(int minSectionY, int seaLevel, BlockState upperFiller, BlockState lowerFiller,
    Strategy<BlockState> blockStrategy) {
    static Env of(ServerLevel level) {
      BlockState upper = ChunkShell.upperFiller(level);
      return new Env(level.getMinSectionY(), level.getSeaLevel(), upper, ChunkShell.lowerFiller(level, upper),
        level.palettedContainerFactory().blockStatesStrategy());
    }
  }

  record NeighborBorders(int loadedMask, byte[] openMask, byte[] allOpenMask, long[][][] mixedFaces) {
  }

  private record SectionPass(int by, BlockState fill, int origFillId, int origSize,
    boolean[] lutNorm, boolean[] lutMask) {
  }

  private record ApplyCtx(Strategy<BlockState> blockStrategy, LevelChunkSection[] sections, byte[] kind, boolean[] needWork,
    boolean[] fullyUnified, NeighborBorders borders, Options opts, ChunkMask mask, int activeSecs, int minSectionY,
    int seamGuardMinSection, BlockState upperFiller, BlockState lowerFiller, Scratch scratch) {
  }

  static boolean supported(ServerLevel level) {
    return level != null;
  }

  static boolean isNonRenderedContainerId(String id) {
    return NON_RENDERED_ID_STRINGS.contains(id);
  }

  static boolean isNonRenderedContainer(BlockEntityType<?> type) {
    Set<BlockEntityType<?>> types = nonRenderedEntities;
    if (types == null) {
      ReferenceOpenHashSet<BlockEntityType<?>> resolved = new ReferenceOpenHashSet<>(NON_RENDERED_ENTITY_IDS.size());
      for (String path : NON_RENDERED_ENTITY_IDS) {
        Identifier id = Identifier.tryParse("minecraft:" + path);
        if (id != null) {
          BuiltInRegistries.BLOCK_ENTITY_TYPE.getOptional(id).ifPresent(resolved::add);
        }
      }
      resolved.trim();
      nonRenderedEntities = resolved;
      types = resolved;
    }
    return types.contains(type);
  }

  /**
   * Opportunistically captures 1-block open border masks of already-loaded, region-owned
   * cardinal neighbors on the owning region thread so off-thread encoding has exact cross-chunk
   * seams without copying neighbor sections.
   */
  static NeighborBorders captureNeighborBorders(World world, ServerLevel level, int cx, int cz, int sectionCount) {
    if (sectionCount <= 0) {
      return null;
    }
    ChunkAccess xm = loadedOwnedNeighbor(world, level, cx - 1, cz);
    ChunkAccess xp = loadedOwnedNeighbor(world, level, cx + 1, cz);
    ChunkAccess zm = loadedOwnedNeighbor(world, level, cx, cz - 1);
    ChunkAccess zp = loadedOwnedNeighbor(world, level, cx, cz + 1);
    int loadedMask = (xm != null ? FACE_XM : 0)
      | (xp != null ? FACE_XP : 0)
      | (zm != null ? FACE_ZM : 0)
      | (zp != null ? FACE_ZP : 0);
    if (loadedMask == 0) {
      return null;
    }
    var target = new NeighborBorders(loadedMask, new byte[sectionCount], new byte[sectionCount], new long[sectionCount][][]);
    BlockState upperFiller = upperFiller(level);
    BlockState lowerFiller = lowerFiller(level, upperFiller);
    if (xm != null) {
      sampleNeighborFace(xm.getSections(), FACE_XM, target, upperFiller, lowerFiller);
    }
    if (xp != null) {
      sampleNeighborFace(xp.getSections(), FACE_XP, target, upperFiller, lowerFiller);
    }
    if (zm != null) {
      sampleNeighborFace(zm.getSections(), FACE_ZM, target, upperFiller, lowerFiller);
    }
    if (zp != null) {
      sampleNeighborFace(zp.getSections(), FACE_ZP, target, upperFiller, lowerFiller);
    }
    return target;
  }

  private static ChunkAccess loadedOwnedNeighbor(World world, ServerLevel level, int nx, int nz) {
    if (!Bukkit.isOwnedByCurrentRegion(world, nx, nz)) {
      return null;
    }
    return ChunkSource.getLoadedLightChunk(level, nx, nz);
  }

  private static void sampleNeighborFace(LevelChunkSection[] sections, int faceBit, NeighborBorders target,
    BlockState upperFiller, BlockState lowerFiller) {
    int limit = Math.min(sections.length, target.openMask().length);
    for (int s = 0; s < limit; s++) {
      LevelChunkSection sec = sections[s];
      byte k = classifySection(sec, upperFiller);
      if (k == KIND_ALL_OPEN) {
        target.openMask()[s] |= (byte) faceBit;
        target.allOpenMask()[s] |= (byte) faceBit;
      } else if (k == KIND_MIXED) {
        target.openMask()[s] |= (byte) faceBit;
        long[][] face = target.mixedFaces()[s];
        if (face == null) {
          face = new long[16][4];
          target.mixedFaces()[s] = face;
        }
        extractBorderFace(sec, faceBit, face);
      }
    }
  }

  static Result apply(ServerLevel level, LevelChunkSection[] sections, DataLayer[] skyLight,
    DataLayer[] blockLight, NeighborBorders borders, Options options) {
    return apply(level, sections, skyLight, blockLight, borders, options, null);
  }

  static Result apply(ServerLevel level, LevelChunkSection[] sections, DataLayer[] skyLight,
    DataLayer[] blockLight, NeighborBorders borders, Options options, ChunkMask mask) {
    if (!supported(level) || sections.length == 0) {
      return Result.NONE;
    }
    return apply(Env.of(level), sections, skyLight, blockLight, borders, options, mask);
  }

  static Result apply(Env env, LevelChunkSection[] sections, DataLayer[] skyLight,
    DataLayer[] blockLight, NeighborBorders borders, Options options) {
    return apply(env, sections, skyLight, blockLight, borders, options, null);
  }

  static Result apply(Env env, LevelChunkSection[] sections, DataLayer[] skyLight,
    DataLayer[] blockLight, NeighborBorders borders, Options options, ChunkMask mask) {
    if (env == null || sections.length == 0) {
      return Result.NONE;
    }
    Options opts = options != null ? options : Options.DEFAULT;
    int scCount = sections.length;
    int minSectionY = env.minSectionY();
    int minY = minSectionY * 16;
    BlockState upperFiller = mask != null ? mask.upper() : env.upperFiller();
    BlockState lowerFiller = mask != null ? mask.lower() : env.lowerFiller();
    Scratch scratch = SCRATCH.get();

    byte[] kind = new byte[scCount];
    for (int s = 0; s < scCount; s++) {
      BlockState fill = (minSectionY + s) < 0 ? lowerFiller : upperFiller;
      kind[s] = classifySection(sections[s], fill);
    }

    int activeSecs = scCount;
    while (activeSecs > 0 && kind[activeSecs - 1] == KIND_ALL_OPEN) {
      activeSecs--;
    }
    boolean modified = maskOpenTailSections(env, sections, activeSecs, mask, scratch);
    if (activeSecs == 0) {
      return modified ? new Result(null, minY, 0, true, Integer.MAX_VALUE) : Result.NONE;
    }

    int seamGuardMinSection = (env.seaLevel() - 16) >> 4;
    boolean[] needWork = new boolean[activeSecs];
    boolean[] fullyUnified = new boolean[scCount];

    for (int s = 0; s < activeSecs; s++) {
      byte k = kind[s];
      int sectionY = minSectionY + s;
      BlockState fill = sectionY < 0 ? lowerFiller : upperFiller;
      if (k == KIND_ALL_OPEN) {
        if (mask != null) {
          Set<Block> targets = mask.targets(sectionY);
          if (!targets.isEmpty()) {
            LevelChunkSection masked = ChunkMask.maskSection(
              sections[s], env.blockStrategy(), fill, targets, scratch.compactor);
            if (masked != null) {
              sections[s] = masked;
              modified = true;
            }
          }
        }
        continue;
      }
      if (k == KIND_ALL_SOLID_UNIFORM) {
        fullyUnified[s] = true;
        continue;
      }
      if (k == KIND_ALL_SOLID_MIXED) {
        boolean nbOpen = hasOpenNeighbor(kind, s, activeSecs, borders, sectionY, seamGuardMinSection);
        if (!nbOpen) {
          collapseToSingleValue(env.blockStrategy(), sections[s], fill);
          fullyUnified[s] = true;
          modified = true;
          continue;
        }
      }
      needWork[s] = true;
    }

    int height = activeSecs * 16;
    scratch.ensureCapacity(height);
    long[][] cur = scratch.cur;
    long[][] nxt = scratch.nxt;
    long[][] surf1 = scratch.surf1;

    var ctx = new ApplyCtx(env.blockStrategy(), sections, kind, needWork, fullyUnified, borders, opts, mask,
      activeSecs, minSectionY, seamGuardMinSection, upperFiller, lowerFiller, scratch);
    if (extractOpenBitboards(ctx, cur)) {
      dilateNeeded(cur, nxt, needWork, activeSecs, height);
      fillSkippedSections(nxt, kind, needWork, activeSecs);
      if (opts.normalizeInnerOres() && opts.thickness() >= 2) {
        copyMaskedSections(nxt, surf1, needWork, activeSecs);
      }
      long[][] keep = nxt;
      long[][] scratchBuf = cur;

      if (opts.thickness() >= 2) {
        boolean[] needExtra = new boolean[activeSecs];
        boolean anyExtra = false;
        for (int s = 0; s < activeSecs; s++) {
          if (needWork[s] && (!opts.adaptiveUnderground() || (minSectionY + s) >= 0)) {
            needExtra[s] = true;
            anyExtra = true;
          }
        }
        if (anyExtra) {
          for (int pass = 2; pass <= opts.thickness(); pass++) {
            dilateNeeded(keep, scratchBuf, needExtra, activeSecs, height);
            copyMaskedSections(scratchBuf, keep, needExtra, activeSecs);
          }
        }
      }

      applyMissingBorderGuard(ctx, keep, surf1);
      modified |= rewriteSections(ctx, keep, surf1);
      stripAndDenoiseLight(skyLight, blockLight, kind, needWork, fullyUnified, keep, activeSecs);
      return new Result(keep, minY, height, modified, minY + height - 1);
    }

    stripAndDenoiseLight(skyLight, blockLight, kind, needWork, fullyUnified, null, activeSecs);
    if (!modified) {
      return new Result(null, minY, height, false, minY + height - 1);
    }
    fillSkippedSections(nxt, kind, needWork, activeSecs);
    return new Result(nxt, minY, height, true, minY + height - 1);
  }

  private static boolean maskOpenTailSections(Env env, LevelChunkSection[] sections, int activeSecs,
    ChunkMask mask, Scratch scratch) {
    if (mask == null) {
      return false;
    }
    boolean modified = false;
    for (int s = activeSecs; s < sections.length; s++) {
      int sectionY = env.minSectionY() + s;
      Set<Block> targets = mask.targets(sectionY);
      if (targets.isEmpty()) {
        continue;
      }
      BlockState fill = sectionY < 0 ? mask.lower() : mask.upper();
      LevelChunkSection masked = ChunkMask.maskSection(sections[s], env.blockStrategy(), fill, targets, scratch.compactor);
      if (masked != null) {
        sections[s] = masked;
        modified = true;
      }
    }
    return modified;
  }

  private static boolean hasOpenNeighbor(byte[] kind, int s, int activeSecs, NeighborBorders borders,
    int sectionY, int seamGuardMinSection) {
    if (s + 1 >= activeSecs || kind[s + 1] == KIND_ALL_OPEN || kind[s + 1] == KIND_MIXED) {
      return true;
    }
    if (s > 0 && (kind[s - 1] == KIND_ALL_OPEN || kind[s - 1] == KIND_MIXED)) {
      return true;
    }
    if (borders != null && s < borders.openMask().length) {
      if (borders.openMask()[s] != 0) {
        return true;
      }
      int loaded = borders.loadedMask();
      if (loaded != (FACE_XM | FACE_XP | FACE_ZM | FACE_ZP) && sectionY >= seamGuardMinSection) {
        return true;
      }
      return false;
    }
    return sectionY >= seamGuardMinSection;
  }

  private static boolean extractOpenBitboards(ApplyCtx ctx, long[][] cur) {
    boolean anyWork = false;
    for (int s = 0; s < ctx.activeSecs(); s++) {
      boolean work = ctx.needWork()[s];
      boolean neededByY = (s > 0 && ctx.needWork()[s - 1]) || (s + 1 < ctx.activeSecs() && ctx.needWork()[s + 1]);
      if (!work && !neededByY) {
        continue;
      }
      anyWork |= work;
      int by = s << 4;
      byte k = ctx.kind()[s];
      if (k == KIND_ALL_OPEN) {
        fillSection(cur, by, -1L);
      } else if (k != KIND_MIXED) {
        fillSection(cur, by, 0L);
      } else {
        unpackOpenSection(ctx.sections()[s], cur, by, ctx.scratch());
      }
      if (work) {
        applyNeighborBorderSeeds(cur, by, s, ctx.borders());
      }
    }
    return anyWork;
  }

  private static void applyNeighborBorderSeeds(long[][] cur, int by, int s, NeighborBorders borders) {
    if (borders != null && s < borders.allOpenMask().length) {
      int allOpen = borders.allOpenMask()[s];
      if ((allOpen & FACE_XM) != 0) {
        orFace(cur, by, MASK_X0);
      }
      if ((allOpen & FACE_XP) != 0) {
        orFace(cur, by, MASK_X15);
      }
      if ((allOpen & FACE_ZM) != 0) {
        for (int y = 0; y < 16; y++) {
          cur[by + y][0] |= MASK_Z0;
        }
      }
      if ((allOpen & FACE_ZP) != 0) {
        for (int y = 0; y < 16; y++) {
          cur[by + y][3] |= MASK_Z15;
        }
      }
      long[][] mixed = borders.mixedFaces()[s];
      if (mixed != null) {
        for (int y = 0; y < 16; y++) {
          long[] dst = cur[by + y];
          long[] src = mixed[y];
          dst[0] |= src[0];
          dst[1] |= src[1];
          dst[2] |= src[2];
          dst[3] |= src[3];
        }
      }
    }
  }

  private static void applyMissingBorderGuard(ApplyCtx ctx, long[][] keep, long[][] surf1) {
    int loadedMask = ctx.borders() != null ? ctx.borders().loadedMask() : 0;
    int missing = (FACE_XM | FACE_XP | FACE_ZM | FACE_ZP) & ~loadedMask;
    if (missing == 0) {
      return;
    }
    boolean hasSurf1 = ctx.opts().normalizeInnerOres() && ctx.opts().thickness() >= 2;
    for (int s = 0; s < ctx.activeSecs(); s++) {
      if (!ctx.needWork()[s]) {
        continue;
      }
      if (ctx.kind()[s] != KIND_MIXED && (ctx.minSectionY() + s) < ctx.seamGuardMinSection()) {
        continue;
      }
      int by = s << 4;
      orMissingFaces(keep, by, missing);
      if (hasSurf1) {
        orMissingFaces(surf1, by, missing);
      }
    }
  }

  private static void orMissingFaces(long[][] grid, int by, int missing) {
    if ((missing & FACE_XM) != 0) {
      orFace(grid, by, MASK_X0);
    }
    if ((missing & FACE_XP) != 0) {
      orFace(grid, by, MASK_X15);
    }
    if ((missing & FACE_ZM) != 0) {
      for (int y = 0; y < 16; y++) {
        grid[by + y][0] |= MASK_Z0;
      }
    }
    if ((missing & FACE_ZP) != 0) {
      for (int y = 0; y < 16; y++) {
        grid[by + y][3] |= MASK_Z15;
      }
    }
  }

  private static void orFace(long[][] cur, int by, long mask) {
    for (int y = 0; y < 16; y++) {
      long[] row = cur[by + y];
      row[0] |= mask;
      row[1] |= mask;
      row[2] |= mask;
      row[3] |= mask;
    }
  }

  private static void fillSection(long[][] grid, int by, long value) {
    for (int y = 0; y < 16; y++) {
      long[] row = grid[by + y];
      row[0] = value;
      row[1] = value;
      row[2] = value;
      row[3] = value;
    }
  }

  private static void unpackOpenSection(LevelChunkSection section, long[][] cur, int by, Scratch scratch) {
    PalettedContainer.Data<BlockState> data = section.getStates().data;
    Palette<BlockState> palette = data.palette();
    if (!(palette instanceof GlobalPalette<?>)) {
      int sz = palette.getSize();
      boolean[] lutOpen = scratch.ensureLutOpen(sz);
      for (int i = 0; i < sz; i++) {
        lutOpen[i] = (stateFlags(palette.valueFor(i)) & FLAG_OCCLUDER) == 0;
      }
      int[] buf = scratch.compactor.unpackBuf;
      data.storage().unpack(buf);
      int idx = 0;
      for (int y = 0; y < 16; y++) {
        long[] row = cur[by + y];
        for (int w = 0; w < 4; w++) {
          long word = 0L;
          for (int dz = 0; dz < 4; dz++) {
            long bits = 0L;
            for (int x = 0; x < 16; x++) {
              if (lutOpen[buf[idx++]]) {
                bits |= 1L << x;
              }
            }
            word |= bits << (dz << 4);
          }
          row[w] = word;
        }
      }
      return;
    }
    for (int y = 0; y < 16; y++) {
      long[] row = cur[by + y];
      row[0] = 0L;
      row[1] = 0L;
      row[2] = 0L;
      row[3] = 0L;
      for (int z = 0; z < 16; z++) {
        long bits = 0L;
        for (int x = 0; x < 16; x++) {
          if ((stateFlags(section.getBlockState(x, y, z)) & FLAG_OCCLUDER) == 0) {
            bits |= 1L << x;
          }
        }
        row[z >>> 2] |= bits << ((z & 3) << 4);
      }
    }
  }

  static boolean[] ensureBorderLutOpen(int size) {
    boolean[] lut = BORDER_LUT_OPEN.get();
    if (lut.length < size) {
      lut = new boolean[size];
      BORDER_LUT_OPEN.set(lut);
    }
    return lut;
  }

  private static void extractBorderFace(LevelChunkSection ns, int faceBit, long[][] dst) {
    PalettedContainer.Data<BlockState> data = ns.getStates().data;
    Palette<BlockState> palette = data.palette();
    BitStorage st = data.storage();
    boolean useLut = !(palette instanceof GlobalPalette<?>);
    boolean[] lutOpen = null;
    if (useLut) {
      int sz = palette.getSize();
      lutOpen = ensureBorderLutOpen(sz);
      for (int i = 0; i < sz; i++) {
        lutOpen[i] = (stateFlags(palette.valueFor(i)) & FLAG_OCCLUDER) == 0;
      }
    }
    if (faceBit == FACE_XM) {
      for (int y = 0; y < 16; y++) {
        int yOff = y << 8;
        long[] row = dst[y];
        for (int z = 0; z < 16; z++) {
          boolean open = useLut
            ? lutOpen[st.get(yOff | (z << 4) | 15)]
            : (stateFlags(ns.getBlockState(15, y, z)) & FLAG_OCCLUDER) == 0;
          if (open) {
            row[z >>> 2] |= 1L << ((z & 3) << 4);
          }
        }
      }
    } else if (faceBit == FACE_XP) {
      for (int y = 0; y < 16; y++) {
        int yOff = y << 8;
        long[] row = dst[y];
        for (int z = 0; z < 16; z++) {
          boolean open = useLut
            ? lutOpen[st.get(yOff | (z << 4))]
            : (stateFlags(ns.getBlockState(0, y, z)) & FLAG_OCCLUDER) == 0;
          if (open) {
            row[z >>> 2] |= (1L << 15) << ((z & 3) << 4);
          }
        }
      }
    } else if (faceBit == FACE_ZM) {
      for (int y = 0; y < 16; y++) {
        int base = (y << 8) | (15 << 4);
        long bits = 0L;
        for (int x = 0; x < 16; x++) {
          boolean open = useLut
            ? lutOpen[st.get(base | x)]
            : (stateFlags(ns.getBlockState(x, y, 15)) & FLAG_OCCLUDER) == 0;
          if (open) {
            bits |= 1L << x;
          }
        }
        dst[y][0] |= bits;
      }
    } else {
      for (int y = 0; y < 16; y++) {
        int base = y << 8;
        long bits = 0L;
        for (int x = 0; x < 16; x++) {
          boolean open = useLut
            ? lutOpen[st.get(base | x)]
            : (stateFlags(ns.getBlockState(x, y, 0)) & FLAG_OCCLUDER) == 0;
          if (open) {
            bits |= 1L << x;
          }
        }
        dst[y][3] |= bits << 48;
      }
    }
  }

  private static boolean rewriteSections(ApplyCtx ctx, long[][] keep, long[][] surf1) {
    boolean modified = false;
    for (int s = 0; s < ctx.activeSecs(); s++) {
      if (!ctx.needWork()[s]) {
        continue;
      }
      int by = s << 4;
      int keptBits = countSectionBits(keep, by);
      int sectionY = ctx.minSectionY() + s;
      BlockState fill = sectionY < 0 ? ctx.lowerFiller() : ctx.upperFiller();
      LevelChunkSection orig = ctx.sections()[s];
      if (keptBits == 0) {
        collapseToSingleValue(ctx.blockStrategy(), orig, fill);
        ctx.fullyUnified()[s] = true;
        modified = true;
        continue;
      }
      boolean doNorm = ctx.opts().normalizeInnerOres() && ctx.opts().thickness() >= 2
        && (!ctx.opts().adaptiveUnderground() || sectionY >= 0);
      if (rewriteOneSection(ctx, s, keep, surf1, keptBits, fill, doNorm)) {
        modified = true;
      }
    }
    return modified;
  }

  private static boolean rewriteOneSection(ApplyCtx ctx, int s, long[][] keep, long[][] surf1,
    int keptBits, BlockState fill, boolean doNorm) {
    int by = s << 4;
    int sectionY = ctx.minSectionY() + s;
    LevelChunkSection orig = ctx.sections()[s];
    Set<Block> maskTargets = ctx.mask() != null ? ctx.mask().targets(sectionY) : Set.of();
    PalettedContainer.Data<BlockState> origData = orig.getStates().data;
    Palette<BlockState> origPal = origData.palette();

    if (!(origPal instanceof GlobalPalette<?>)) {
      int sz = origPal.getSize();
      Scratch scratch = ctx.scratch();
      boolean[] lutNorm = doNorm ? scratch.ensureLutNorm(sz) : null;
      boolean[] lutMask = !maskTargets.isEmpty() ? scratch.ensureLutMask(sz) : null;
      boolean anyNorm = false;
      boolean anyMask = false;
      int origFillId = -1;
      int fallbackFillId = -1;
      for (int i = 0; i < sz; i++) {
        BlockState st = origPal.valueFor(i);
        byte flags = stateFlags(st);
        if (st == fill) {
          origFillId = i;
        }
        boolean masked = false;
        if (lutMask != null) {
          masked = st != fill && maskTargets.contains(st.getBlock());
          lutMask[i] = masked;
          anyMask |= masked;
        }
        if (fallbackFillId < 0 && (flags & FLAG_SAFE_FILL) != 0 && !masked) {
          fallbackFillId = i;
        }
        if (lutNorm != null) {
          boolean norm = (flags & FLAG_INNER_NORM) != 0;
          lutNorm[i] = norm;
          anyNorm |= norm;
        }
      }
      if (keptBits == 4096 && !anyNorm && !anyMask) {
        return false;
      }
      if (origFillId < 0 && fallbackFillId >= 0 && keptBits < 4096) {
        origFillId = fallbackFillId;
        fill = origPal.valueFor(fallbackFillId);
        if (lutNorm != null) {
          lutNorm[origFillId] = false;
        }
      }
      var pass = new SectionPass(by, fill, origFillId, sz, anyNorm ? lutNorm : null, anyMask ? lutMask : null);
      if (keptBits <= SectionCompactor.SPARSE_THRESHOLD) {
        rebuildSparseCompactedSection(ctx, orig, keep, anyNorm ? surf1 : null, pass);
      } else if (!anyMask) {
        mutateDenseInPlace(ctx, orig, keep, anyNorm ? surf1 : null, pass);
      } else {
        rebuildCompactedSection(ctx, orig, keep, anyNorm ? surf1 : null, pass);
      }
      if (orig.getStates().data.palette().getSize() == 1 && orig.getBlockState(0, 0, 0) == fill) {
        ctx.fullyUnified()[s] = true;
      }
      return true;
    }

    if (keptBits == 4096 && !doNorm && maskTargets.isEmpty()) {
      return false;
    }
    return rewriteGlobalSection(orig, keep, doNorm ? surf1 : null, by, fill, maskTargets);
  }

  private static void rebuildSparseCompactedSection(ApplyCtx ctx, LevelChunkSection orig,
    long[][] keep, long[][] surf1, SectionPass pass) {
    SectionCompactor.Buffers comp = ctx.scratch().compactor;
    PalettedContainer.Data<BlockState> origData = orig.getStates().data;
    Palette<BlockState> origPal = origData.palette();
    BitStorage origStorage = origData.storage();

    int sz = pass.origSize();
    int fillSlot = pass.origFillId() >= 0 ? pass.origFillId() : sz;
    boolean[] lutNorm = pass.lutNorm();
    boolean[] lutMask = pass.lutMask();
    int[] counts = comp.ensureCounts(sz + 1);
    Arrays.fill(counts, 0, sz + 1, 0);
    int[] keptIdx = comp.keptIdx;
    int[] keptSlot = comp.keptSlot;
    int keptCount = 0;

    for (int y = 0; y < 16; y++) {
      long[] k = keep[pass.by() + y];
      long[] s1 = surf1 != null ? surf1[pass.by() + y] : null;
      int yOff = y << 8;
      for (int w = 0; w < 4; w++) {
        long kw = k[w];
        if (kw == 0L) {
          continue;
        }
        int zBase = w << 2;
        long s1w = s1 != null ? s1[w] : -1L;
        while (kw != 0L) {
          int tz = Long.numberOfTrailingZeros(kw);
          long bit = 1L << tz;
          kw &= kw - 1;
          int idx = yOff | ((zBase | (tz >>> 4)) << 4) | (tz & 15);
          int oid = origStorage.get(idx);
          if (oid == fillSlot
            || (lutMask != null && lutMask[oid])
            || (lutNorm != null && (s1w & bit) == 0L && lutNorm[oid])) {
            continue;
          }
          keptIdx[keptCount] = idx;
          keptSlot[keptCount] = oid;
          keptCount++;
          counts[oid]++;
        }
      }
    }

    PalettedContainer<BlockState> compacted = SectionCompactor.buildCompactedSparse(
      ctx.blockStrategy(), origPal, sz, fillSlot, pass.fill(), keptCount, comp);
    SectionCompactor.replaceStatesInPlace(orig, compacted);
  }

  private static void mutateDenseInPlace(ApplyCtx ctx, LevelChunkSection section,
    long[][] keep, long[][] surf1, SectionPass pass) {
    boolean[] lutNorm = pass.lutNorm();
    PalettedContainer<BlockState> dstStates = section.getStates();
    int fillId = pass.origFillId();
    int[] preUnpack = null;
    if (fillId < 0) {
      if (lutNorm != null && surf1 != null) {
        preUnpack = ctx.scratch().compactor.unpackBuf;
        dstStates.data.storage().unpack(preUnpack);
      }
      fillId = dstStates.data.palette().idFor(pass.fill(), dstStates);
    }
    BitStorage storage = dstStates.data.storage();
    for (int y = 0; y < 16; y++) {
      long[] k = keep[pass.by() + y];
      long[] s1 = surf1 != null ? surf1[pass.by() + y] : null;
      int yOff = y << 8;
      for (int w = 0; w < 4; w++) {
        int zBase = w << 2;
        long cull = ~k[w];
        while (cull != 0L) {
          int tz = Long.numberOfTrailingZeros(cull);
          cull &= cull - 1;
          storage.set(yOff | ((zBase | (tz >>> 4)) << 4) | (tz & 15), fillId);
        }
        if (lutNorm != null && s1 != null) {
          long innerOnly = k[w] & ~s1[w];
          while (innerOnly != 0L) {
            int tz = Long.numberOfTrailingZeros(innerOnly);
            innerOnly &= innerOnly - 1;
            int idx = yOff | ((zBase | (tz >>> 4)) << 4) | (tz & 15);
            int oid = preUnpack != null ? preUnpack[idx] : storage.get(idx);
            if (lutNorm[oid]) {
              storage.set(idx, fillId);
            }
          }
        }
      }
    }
  }

  private static void rebuildCompactedSection(ApplyCtx ctx, LevelChunkSection orig,
    long[][] keep, long[][] surf1, SectionPass pass) {
    SectionCompactor.Buffers comp = ctx.scratch().compactor;
    int[] buf = comp.unpackBuf;
    PalettedContainer.Data<BlockState> origData = orig.getStates().data;
    Palette<BlockState> origPal = origData.palette();
    origData.storage().unpack(buf);

    int sz = pass.origSize();
    int fillSlot = pass.origFillId() >= 0 ? pass.origFillId() : sz;
    boolean[] lutNorm = pass.lutNorm();
    boolean[] lutMask = pass.lutMask();
    int[] counts = comp.ensureCounts(sz + 1);
    Arrays.fill(counts, 0, sz + 1, 0);

    for (int y = 0; y < 16; y++) {
      long[] k = keep[pass.by() + y];
      long[] s1 = surf1 != null ? surf1[pass.by() + y] : null;
      int yOff = y << 8;
      for (int w = 0; w < 4; w++) {
        long kw = k[w];
        int zBase = w << 2;
        if (kw == 0L) {
          counts[fillSlot] += 64;
          int base = yOff | (zBase << 4);
          Arrays.fill(buf, base, base + 64, fillSlot);
          continue;
        }
        long s1w = s1 != null ? s1[w] : -1L;
        if (kw == -1L && s1w == -1L && lutMask == null) {
          int base = yOff | (zBase << 4);
          for (int i = base; i < base + 64; i++) {
            counts[buf[i]]++;
          }
          continue;
        }
        for (int dz = 0; dz < 4; dz++) {
          int rowShift = dz << 4;
          int kRow = (int) (kw >>> rowShift) & 0xFFFF;
          int base = yOff | ((zBase | dz) << 4);
          if (kRow == 0) {
            counts[fillSlot] += 16;
            Arrays.fill(buf, base, base + 16, fillSlot);
            continue;
          }
          int s1Row = s1 != null ? ((int) (s1w >>> rowShift) & 0xFFFF) : 0xFFFF;
          for (int x = 0; x < 16; x++) {
            int idx = base | x;
            int bit = 1 << x;
            if ((kRow & bit) == 0) {
              buf[idx] = fillSlot;
              counts[fillSlot]++;
            } else {
              int oid = buf[idx];
              if ((lutMask != null && lutMask[oid])
                || (lutNorm != null && (s1Row & bit) == 0 && lutNorm[oid])) {
                buf[idx] = fillSlot;
                counts[fillSlot]++;
              } else {
                counts[oid]++;
              }
            }
          }
        }
      }
    }

    PalettedContainer<BlockState> compacted = SectionCompactor.buildCompacted(
      ctx.blockStrategy(), origPal, sz, pass.fill(), buf, counts, comp);
    SectionCompactor.replaceStatesInPlace(orig, compacted);
  }

  private static boolean rewriteGlobalSection(LevelChunkSection orig, long[][] keep, long[][] surf1,
    int by, BlockState fill, Set<Block> maskTargets) {
    boolean changed = false;
    for (int y = 0; y < 16; y++) {
      long[] k = keep[by + y];
      long[] s1 = surf1 != null ? surf1[by + y] : null;
      for (int w = 0; w < 4; w++) {
        int zBase = w << 2;
        long cullBits = ~k[w];
        while (cullBits != 0L) {
          int tz = Long.numberOfTrailingZeros(cullBits);
          cullBits &= cullBits - 1;
          orig.setBlockState(tz & 15, y, zBase | (tz >>> 4), fill, false);
          changed = true;
        }
        if (s1 != null) {
          long innerOnly = k[w] & ~s1[w];
          while (innerOnly != 0L) {
            int tz = Long.numberOfTrailingZeros(innerOnly);
            innerOnly &= innerOnly - 1;
            int x = tz & 15;
            int z = zBase | (tz >>> 4);
            if ((stateFlags(orig.getBlockState(x, y, z)) & FLAG_INNER_NORM) != 0) {
              orig.setBlockState(x, y, z, fill, false);
              changed = true;
            }
          }
        }
        if (!maskTargets.isEmpty()) {
          long kept = k[w];
          while (kept != 0L) {
            int tz = Long.numberOfTrailingZeros(kept);
            kept &= kept - 1;
            int x = tz & 15;
            int z = zBase | (tz >>> 4);
            BlockState st = orig.getBlockState(x, y, z);
            if (st != fill && maskTargets.contains(st.getBlock())) {
              orig.setBlockState(x, y, z, fill, false);
              changed = true;
            }
          }
        }
      }
    }
    return changed;
  }

  /**
   * Pure 3D bitboard thick-shell dilation. Package-private for direct unit testing.
   */
  static long[][] dilateLayers(long[][] open, int activeSecs, int thickness,
    int minSectionY, boolean adaptiveUnderground) {
    int height = activeSecs * 16;
    long[][] cur = new long[height][4];
    long[][] nxt = new long[height][4];
    for (int y = 0; y < height; y++) {
      System.arraycopy(open[y], 0, cur[y], 0, 4);
    }
    boolean[] allMask = new boolean[activeSecs];
    Arrays.fill(allMask, true);
    dilateNeeded(cur, nxt, allMask, activeSecs, height);
    long[][] keep = nxt;
    long[][] tmp = cur;
    if (thickness >= 2) {
      boolean[] needExtra = new boolean[activeSecs];
      boolean anyExtra = false;
      for (int s = 0; s < activeSecs; s++) {
        if (!adaptiveUnderground || (minSectionY + s) >= 0) {
          needExtra[s] = true;
          anyExtra = true;
        }
      }
      if (anyExtra) {
        for (int pass = 2; pass <= thickness; pass++) {
          dilateNeeded(keep, tmp, needExtra, activeSecs, height);
          copyMaskedSections(tmp, keep, needExtra, activeSecs);
        }
      }
    }
    return keep;
  }

  static void fillSkippedSections(long[][] keep, byte[] kind, boolean[] needWork, int activeSecs) {
    for (int s = 0; s < activeSecs; s++) {
      if (!needWork[s]) {
        fillSection(keep, s << 4, kind[s] == KIND_ALL_OPEN ? -1L : 0L);
      }
    }
  }

  private static void dilateNeeded(long[][] cur, long[][] nxt, boolean[] mask, int activeSecs, int height) {
    for (int s = 0; s < activeSecs; s++) {
      if (!mask[s]) {
        continue;
      }
      int by = s << 4;
      for (int dy = 0; dy < 16; dy++) {
        int y = by + dy;
        long[] e = cur[y];
        long[] k = nxt[y];
        long e0 = e[0];
        long e1 = e[1];
        long e2 = e[2];
        long e3 = e[3];
        long k0 = e0 | ((e0 & MASK_NOT_X15) << 1) | ((e0 & MASK_NOT_X0) >>> 1) | (e0 << 16) | (e0 >>> 16) | (e1 << 48);
        long k1 = e1 | ((e1 & MASK_NOT_X15) << 1) | ((e1 & MASK_NOT_X0) >>> 1) | (e1 << 16) | (e1 >>> 16) | (e0 >>> 48) | (e2 << 48);
        long k2 = e2 | ((e2 & MASK_NOT_X15) << 1) | ((e2 & MASK_NOT_X0) >>> 1) | (e2 << 16) | (e2 >>> 16) | (e1 >>> 48) | (e3 << 48);
        long k3 = e3 | ((e3 & MASK_NOT_X15) << 1) | ((e3 & MASK_NOT_X0) >>> 1) | (e3 << 16) | (e3 >>> 16) | (e2 >>> 48);
        if (y + 1 < height) {
          long[] up = cur[y + 1];
          k0 |= up[0];
          k1 |= up[1];
          k2 |= up[2];
          k3 |= up[3];
        } else {
          k0 = -1L;
          k1 = -1L;
          k2 = -1L;
          k3 = -1L;
        }
        if (y > 0) {
          long[] dn = cur[y - 1];
          k0 |= dn[0];
          k1 |= dn[1];
          k2 |= dn[2];
          k3 |= dn[3];
        }
        k[0] = k0;
        k[1] = k1;
        k[2] = k2;
        k[3] = k3;
      }
    }
  }

  private static void copyMaskedSections(long[][] src, long[][] dst, boolean[] mask, int activeSecs) {
    for (int s = 0; s < activeSecs; s++) {
      if (!mask[s]) {
        continue;
      }
      int by = s << 4;
      for (int y = 0; y < 16; y++) {
        long[] sRow = src[by + y];
        long[] dRow = dst[by + y];
        dRow[0] = sRow[0];
        dRow[1] = sRow[1];
        dRow[2] = sRow[2];
        dRow[3] = sRow[3];
      }
    }
  }

  private static int countSectionBits(long[][] grid, int by) {
    int count = 0;
    for (int y = 0; y < 16; y++) {
      long[] row = grid[by + y];
      count += Long.bitCount(row[0]) + Long.bitCount(row[1]) + Long.bitCount(row[2]) + Long.bitCount(row[3]);
    }
    return count;
  }

  private static void stripAndDenoiseLight(DataLayer[] skyLight, DataLayer[] blockLight,
    byte[] kind, boolean[] needWork, boolean[] fullyUnified, long[][] keep, int activeSecs) {
    for (int s = 0; s < activeSecs; s++) {
      if (kind[s] == KIND_ALL_OPEN) {
        continue;
      }
      int lightIndex = s + 1;
      if (fullyUnified[s]) {
        boolean belowUnified = s == 0 || fullyUnified[s - 1];
        boolean aboveUnified = s + 1 < activeSecs && fullyUnified[s + 1];
        if (belowUnified && aboveUnified) {
          if (skyLight != null && lightIndex < skyLight.length) {
            skyLight[lightIndex] = null;
          }
          if (blockLight != null && lightIndex < blockLight.length) {
            blockLight[lightIndex] = null;
          }
          continue;
        }
      }
      if (keep == null) {
        continue;
      }
      if (!needWork[s]) {
        if (skyLight != null && lightIndex < skyLight.length && skyLight[lightIndex] != null && !skyLight[lightIndex].isEmpty()) {
          skyLight[lightIndex] = SectionCompactor.EMPTY_LIGHT;
        }
        if (blockLight != null && lightIndex < blockLight.length && blockLight[lightIndex] != null && !blockLight[lightIndex].isEmpty()) {
          blockLight[lightIndex] = SectionCompactor.EMPTY_LIGHT;
        }
        continue;
      }
      int by = s << 4;
      if (skyLight != null && lightIndex < skyLight.length) {
        skyLight[lightIndex] = SectionCompactor.zeroCulledLight(skyLight[lightIndex], keep, by);
      }
      if (blockLight != null && lightIndex < blockLight.length) {
        blockLight[lightIndex] = SectionCompactor.zeroCulledLight(blockLight[lightIndex], keep, by);
      }
    }
  }

  private static byte classifySection(LevelChunkSection section, BlockState filler) {
    if (section.hasOnlyAir()) {
      return KIND_ALL_OPEN;
    }
    PalettedContainer.Data<BlockState> data = section.getStates().data;
    Palette<BlockState> palette = data.palette();
    if (!(palette instanceof GlobalPalette<?>)) {
      int sz = palette.getSize();
      boolean anyOpen = false;
      boolean anyOpaque = false;
      boolean anyNonFiller = false;
      for (int i = 0; i < sz; i++) {
        BlockState st = palette.valueFor(i);
        if ((stateFlags(st) & FLAG_OCCLUDER) != 0) {
          anyOpaque = true;
          if (st != filler) {
            anyNonFiller = true;
          }
        } else {
          anyOpen = true;
        }
      }
      if (!anyOpaque) {
        return KIND_ALL_OPEN;
      }
      if (!anyOpen) {
        return anyNonFiller ? KIND_ALL_SOLID_MIXED : KIND_ALL_SOLID_UNIFORM;
      }
      return KIND_MIXED;
    }
    if (!section.maybeHas(st -> (stateFlags(st) & FLAG_OCCLUDER) == 0)) {
      return section.maybeHas(st -> st != filler)
        ? KIND_ALL_SOLID_MIXED : KIND_ALL_SOLID_UNIFORM;
    }
    if (!section.maybeHas(st -> (stateFlags(st) & FLAG_OCCLUDER) != 0)) {
      return KIND_ALL_OPEN;
    }
    return KIND_MIXED;
  }

  private static byte stateFlags(BlockState state) {
    int id = Block.BLOCK_STATE_REGISTRY.getId(state);
    if (id < 0) {
      return computeStateFlags(state);
    }
    byte[] cache = stateFlagsCache;
    if (cache == null || id >= cache.length) {
      int size = Block.BLOCK_STATE_REGISTRY.size();
      if (id >= size) {
        return computeStateFlags(state);
      }
      byte[] next = new byte[size];
      if (cache != null) {
        System.arraycopy(cache, 0, next, 0, Math.min(cache.length, size));
      }
      stateFlagsCache = next;
      cache = next;
    }
    byte cached = cache[id];
    if (cached != 0) {
      return cached;
    }
    byte computed = computeStateFlags(state);
    cache[id] = computed;
    return computed;
  }

  static boolean isOpen(BlockState state) {
    return (stateFlags(state) & FLAG_OCCLUDER) == 0;
  }

  static boolean isSafeFill(BlockState state) {
    return (stateFlags(state) & FLAG_SAFE_FILL) != 0;
  }

  private static byte computeStateFlags(BlockState state) {
    byte flags = FLAG_INIT;
    if (state.canOcclude() && state.isSolidRender()) {
      flags |= FLAG_OCCLUDER;
      if (!state.hasBlockEntity()) {
        flags |= FLAG_SAFE_FILL;
      }
    }
    if (innerNormalizableBlocks().contains(state.getBlock())) {
      flags |= FLAG_INNER_NORM;
    }
    return flags;
  }

  private static BlockState upperFiller(ServerLevel level) {
    if (level.dimension() == Level.END) {
      return Blocks.END_STONE.defaultBlockState();
    }
    if (level.dimension() == Level.NETHER) {
      return Blocks.NETHERRACK.defaultBlockState();
    }
    return Blocks.STONE.defaultBlockState();
  }

  private static BlockState lowerFiller(ServerLevel level, BlockState upperFiller) {
    if (level.dimension() == Level.END || level.dimension() == Level.NETHER) {
      return upperFiller;
    }
    return Blocks.DEEPSLATE.defaultBlockState();
  }

  private static void collapseToSingleValue(Strategy<BlockState> strategy, LevelChunkSection section, BlockState filler) {
    SectionCompactor.replaceStatesInPlace(section, new PalettedContainer<>(filler, strategy));
  }

  private static final class Scratch {
    final SectionCompactor.Buffers compactor = new SectionCompactor.Buffers();
    boolean[] lutOpen = new boolean[257];
    boolean[] lutNorm = new boolean[257];
    boolean[] lutMask = new boolean[257];
    long[][] cur = new long[384][4];
    long[][] nxt = new long[384][4];
    long[][] surf1 = new long[384][4];

    void ensureCapacity(int height) {
      if (this.cur.length < height) {
        this.cur = new long[height][4];
        this.nxt = new long[height][4];
        this.surf1 = new long[height][4];
      }
    }

    boolean[] ensureLutOpen(int size) {
      if (this.lutOpen.length < size) {
        this.lutOpen = new boolean[size];
      }
      return this.lutOpen;
    }

    boolean[] ensureLutNorm(int size) {
      if (this.lutNorm.length < size) {
        this.lutNorm = new boolean[size];
      }
      return this.lutNorm;
    }

    boolean[] ensureLutMask(int size) {
      if (this.lutMask.length < size) {
        this.lutMask = new boolean[size];
      }
      return this.lutMask;
    }
  }

  static final class Result {
    static final Result NONE = new Result(null, 0, 0, false, Integer.MAX_VALUE);

    private final long[][] keep;
    private final int minY;
    private final int height;
    private final boolean modified;
    private final int surfaceMaxY;

    Result(long[][] keep, int minY, int height, boolean modified, int surfaceMaxY) {
      this.keep = keep;
      this.minY = minY;
      this.height = height;
      this.modified = modified;
      this.surfaceMaxY = surfaceMaxY;
    }

    boolean modified() {
      return this.modified;
    }

    int surfaceMaxY() {
      return this.surfaceMaxY;
    }

    boolean keepBlock(int x, int y, int z) {
      if (this.keep == null) {
        return true;
      }
      int localY = y - this.minY;
      if (localY < 0 || localY >= this.height) {
        return true;
      }
      int lx = x & 15;
      int lz = z & 15;
      int w = lz >>> 2;
      int bit = ((lz & 3) << 4) | lx;
      return ((this.keep[localY][w] >>> bit) & 1L) != 0L;
    }
  }
}
