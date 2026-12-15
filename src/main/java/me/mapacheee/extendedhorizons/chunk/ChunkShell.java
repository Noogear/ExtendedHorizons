package me.mapacheee.extendedhorizons.chunk;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.bukkit.Bukkit;
import org.bukkit.World;

import java.util.Arrays;
import java.util.Set;

/**
 * Single-pass 3D bitboard surface-shell occlusion (K=1) for extended-distance chunks.
 *
 * <p>Operates directly on cloned {@link LevelChunkSection} instances using 64-bit SWAR bitboards:
 * <ol>
 *   <li>Suppresses strictly isolated 1x1x1 open pockets (all 6 neighbors known solid occluders)
 *       using a layer-pruned SWAR pass before dilation;</li>
 *   <li>Runs a fused 6-neighbor dilation + neighbor-border merge + missing-border guard while
 *       tracking per-section saturation ({@code allOnes}) and emptiness ({@code anyOne}) in CPU
 *       registers to skip saturated sections and collapse empty sections directly to 0-bit
 *       single-value palettes;</li>
 *   <li>Fuses Anti-Xray masking into the single section rewrite pass and strips/zeros buried
 *       light nibbles strictly inside culled solid rock.</li>
 * </ol>
 */
final class ChunkShell {

  private static final long MASK_NOT_X0 = 0xFFFE_FFFE_FFFE_FFFEL;
  private static final long MASK_NOT_X15 = 0x7FFF_7FFF_7FFF_7FFFL;
  private static final long MASK_X0 = 0x0001_0001_0001_0001L;
  private static final long MASK_X15 = 0x8000_8000_8000_8000L;
  private static final long MASK_Z0 = 0x0000_0000_0000_FFFFL;
  private static final long MASK_Z15 = 0xFFFF_0000_0000_0000L;
  private static final int COMPACT_4BIT_MIN_KEPT = 256;
  private static final long[] NIBBLE_EXPAND = new long[256];

  static {
    for (int b = 0; b < 256; b++) {
      long m = 0L;
      for (int i = 0; i < 8; i++) {
        if ((b & (1 << i)) != 0) {
          m |= 0xFL << (i << 2);
        }
      }
      NIBBLE_EXPAND[b] = m;
    }
  }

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
  private static final byte FLAG_SAFE_FILL = 4;

  static final Set<String> NON_RENDERED_ENTITY_IDS = Set.of(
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
    "bee_nest",
    "calibrated_sculk_sensor",
    "sculk_sensor",
    "sculk_catalyst",
    "sculk_shrieker",
    "creaking_heart",
    "command_block",
    "jigsaw",
    "structure_block",
    "test_block",
    "test_instance_block"
  );
  private static volatile byte[] stateFlagsCache;
  private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);
  private static final ThreadLocal<boolean[]> BORDER_LUT_OPEN = ThreadLocal.withInitial(() -> new boolean[257]);

  private ChunkShell() {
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

  private record SectionPass(int by, BlockState fill, int origFillId, int origSize, boolean[] lutMask) {
  }

  private record ApplyCtx(Strategy<BlockState> blockStrategy, LevelChunkSection[] sections, byte[] kind,
    boolean[] needWork, boolean[] fullyUnified, int[] keptBits, NeighborBorders borders,
    ChunkMask mask, int activeSecs, int minSectionY, int seamGuardMinSection, BlockState upperFiller,
    BlockState lowerFiller, Scratch scratch) {
  }

  static boolean supported(ServerLevel level) {
    return level != null;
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
    if (xm != null) {
      sampleNeighborFace(xm.getSections(), FACE_XM, target, upperFiller);
    }
    if (xp != null) {
      sampleNeighborFace(xp.getSections(), FACE_XP, target, upperFiller);
    }
    if (zm != null) {
      sampleNeighborFace(zm.getSections(), FACE_ZM, target, upperFiller);
    }
    if (zp != null) {
      sampleNeighborFace(zp.getSections(), FACE_ZP, target, upperFiller);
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
    BlockState upperFiller) {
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
    DataLayer[] blockLight, NeighborBorders borders) {
    return apply(level, sections, skyLight, blockLight, borders, null);
  }

  static Result apply(ServerLevel level, LevelChunkSection[] sections, DataLayer[] skyLight,
    DataLayer[] blockLight, NeighborBorders borders, ChunkMask mask) {
    return apply(level, sections, skyLight, blockLight, borders, mask, null, null, 0, 0);
  }

  static Result apply(ServerLevel level, LevelChunkSection[] sections, DataLayer[] skyLight,
    DataLayer[] blockLight, NeighborBorders borders, ChunkMask mask,
    DiskBorderCache diskBorders, java.util.UUID worldId, int cx, int cz) {
    if (!supported(level) || sections.length == 0) {
      return Result.NONE;
    }
    return apply(Env.of(level), sections, skyLight, blockLight, borders, mask, diskBorders, worldId, cx, cz);
  }

  static Result apply(Env env, LevelChunkSection[] sections, DataLayer[] skyLight,
    DataLayer[] blockLight, NeighborBorders borders) {
    return apply(env, sections, skyLight, blockLight, borders, null, null, null, 0, 0);
  }

  static Result apply(Env env, LevelChunkSection[] sections, DataLayer[] skyLight,
    DataLayer[] blockLight, NeighborBorders borders, ChunkMask mask) {
    return apply(env, sections, skyLight, blockLight, borders, mask, null, null, 0, 0);
  }

  static Result apply(Env env, LevelChunkSection[] sections, DataLayer[] skyLight,
    DataLayer[] blockLight, NeighborBorders borders, ChunkMask mask,
    DiskBorderCache diskBorders, java.util.UUID worldId, int cx, int cz) {
    if (env == null || sections.length == 0) {
      return Result.NONE;
    }
    int scCount = sections.length;
    int minSectionY = env.minSectionY();
    int minY = minSectionY * 16;
    BlockState upperFiller = mask != null ? mask.upper() : env.upperFiller();
    BlockState lowerFiller = mask != null ? mask.lower() : env.lowerFiller();
    Scratch scratch = SCRATCH.get();

    scratch.ensureSections(scCount);
    byte[] kind = scratch.kind;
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
      if (diskBorders != null) {
        diskBorders.putAllOpen(worldId, cx, cz);
      }
      return modified ? new Result(null, minY, 0, true, Integer.MAX_VALUE) : Result.NONE;
    }

    int seamGuardMinSection = (env.seaLevel() - 16) >> 4;
    boolean[] needWork = scratch.needWork;
    boolean[] fullyUnified = scratch.fullyUnified;
    int[] keptBits = scratch.keptBits;
    Arrays.fill(needWork, 0, activeSecs, false);
    Arrays.fill(fullyUnified, 0, scCount, false);
    Arrays.fill(keptBits, 0, activeSecs, 0);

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

    var ctx = new ApplyCtx(env.blockStrategy(), sections, kind, needWork, fullyUnified, keptBits,
      borders, mask, activeSecs, minSectionY, seamGuardMinSection, upperFiller, lowerFiller, scratch);
    boolean hasBitboards = extractOpenBitboards(ctx, cur);
    if (diskBorders != null) {
      diskBorders.put(worldId, cx, cz, extractFacesFromBitboards(kind, cur, activeSecs, hasBitboards));
    }
    if (hasBitboards) {
      suppressIsolatedOpen(ctx, cur, height);
      dilateAndMergeBorders(ctx, cur, nxt, height);
      fillSkippedSections(nxt, kind, needWork, activeSecs);
      modified |= rewriteSections(ctx, nxt);
      stripAndDenoiseLight(ctx, skyLight, blockLight, nxt);
      return new Result(nxt, minY, height, modified, minY + height - 1);
    }

    stripAndDenoiseLight(ctx, skyLight, blockLight, null);
    if (!modified) {
      return new Result(null, minY, height, false, minY + height - 1);
    }
    fillSkippedSections(nxt, kind, needWork, activeSecs);
    return new Result(nxt, minY, height, true, minY + height - 1);
  }

  private static int packX0(long w) {
    return (int) ((((w & MASK_X0) * 0x0001_0002_0004_0008L) >>> 48) & 0xFL);
  }

  private static int packX15(long w) {
    return (int) (((((w >>> 15) & MASK_X0) * 0x0001_0002_0004_0008L) >>> 48) & 0xFL);
  }

  private static DiskBorderCache.ChunkFaces extractFacesFromBitboards(byte[] kind, long[][] cur, int active, boolean hasBitboards) {
    byte[] allOpen = new byte[active];
    byte[] faceOpenMask = new byte[active];
    short[][] faceX0 = new short[active][];
    short[][] faceX15 = new short[active][];
    short[][] faceZ0 = new short[active][];
    short[][] faceZ15 = new short[active][];
    for (int s = 0; s < active; s++) {
      byte k = kind[s];
      if (k == KIND_ALL_OPEN) {
        allOpen[s] = 1;
        continue;
      }
      if (k != KIND_MIXED || !hasBitboards) {
        continue;
      }
      short[] x0 = new short[16];
      short[] x15 = new short[16];
      short[] z0 = new short[16];
      short[] z15 = new short[16];
      int anyX0 = 0, anyX15 = 0, anyZ0 = 0, anyZ15 = 0;
      int by = s << 4;
      for (int dy = 0; dy < 16; dy++) {
        long[] row = cur[by + dy];
        long w0 = row[0], w1 = row[1], w2 = row[2], w3 = row[3];
        int mZ0 = (int) (w0 & 0xFFFFL);
        int mZ15 = (int) (w3 >>> 48);
        int mX0 = packX0(w0) | (packX0(w1) << 4) | (packX0(w2) << 8) | (packX0(w3) << 12);
        int mX15 = packX15(w0) | (packX15(w1) << 4) | (packX15(w2) << 8) | (packX15(w3) << 12);
        x0[dy] = (short) mX0;
        x15[dy] = (short) mX15;
        z0[dy] = (short) mZ0;
        z15[dy] = (short) mZ15;
        anyX0 |= mX0;
        anyX15 |= mX15;
        anyZ0 |= mZ0;
        anyZ15 |= mZ15;
      }
      int fMask = 0;
      if (anyX0 != 0) { faceX0[s] = x0; fMask |= DiskBorderCache.OWN_X0; }
      if (anyX15 != 0) { faceX15[s] = x15; fMask |= DiskBorderCache.OWN_X15; }
      if (anyZ0 != 0) { faceZ0[s] = z0; fMask |= DiskBorderCache.OWN_Z0; }
      if (anyZ15 != 0) { faceZ15[s] = z15; fMask |= DiskBorderCache.OWN_Z15; }
      faceOpenMask[s] = (byte) fMask;
    }
    return new DiskBorderCache.ChunkFaces(active, allOpen, faceOpenMask, faceX0, faceX15, faceZ0, faceZ15);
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
    }
    return anyWork;
  }

  /**
   * Clears strictly isolated 1x1x1 open voxels (all 6 neighbors—including verified cross-chunk
   * neighbors—are solid occluders) in place before dilation. Because any cleared voxel has
   * {@code cur[y + 1]} equal to 0 at its column, in-place clearing during bottom-to-top traversal
   * never cascades.
   */
  private static void suppressIsolatedOpen(ApplyCtx ctx, long[][] cur, int height) {
    NeighborBorders borders = ctx.borders();
    int loadedMask = borders != null ? borders.loadedMask() : 0;
    int unloadedMask = (FACE_XM | FACE_XP | FACE_ZM | FACE_ZP) & ~loadedMask;
    for (int s = 0; s < ctx.activeSecs(); s++) {
      if (!ctx.needWork()[s] || ctx.kind()[s] != KIND_MIXED) {
        continue;
      }
      int allOpen = (borders != null && s < borders.allOpenMask().length) ? borders.allOpenMask()[s] : 0;
      int edgeOpenOrUnknown = unloadedMask | allOpen;
      long guardX = ((edgeOpenOrUnknown & FACE_XM) != 0 ? MASK_X0 : 0L)
        | ((edgeOpenOrUnknown & FACE_XP) != 0 ? MASK_X15 : 0L);
      long guardZ0 = (edgeOpenOrUnknown & FACE_ZM) != 0 ? MASK_Z0 : 0L;
      long guardZ3 = (edgeOpenOrUnknown & FACE_ZP) != 0 ? MASK_Z15 : 0L;
      long[][] mixed = (borders != null && s < borders.mixedFaces().length) ? borders.mixedFaces()[s] : null;

      int by = s << 4;
      for (int dy = 0; dy < 16; dy++) {
        int y = by + dy;
        if (y == 0 || y >= height - 1) {
          continue;
        }
        long[] mid = cur[y];
        long m0 = mid[0];
        long m1 = mid[1];
        long m2 = mid[2];
        long m3 = mid[3];
        if ((m0 | m1 | m2 | m3) == 0L || (m0 & m1 & m2 & m3) == -1L) {
          continue;
        }
        long[] up = cur[y + 1];
        long[] dn = cur[y - 1];
        long[] mf = mixed != null ? mixed[dy] : null;
        long mf0 = mf != null ? mf[0] : 0L;
        long mf1 = mf != null ? mf[1] : 0L;
        long mf2 = mf != null ? mf[2] : 0L;
        long mf3 = mf != null ? mf[3] : 0L;

        long n0 = ((m0 & MASK_NOT_X15) << 1) | ((m0 & MASK_NOT_X0) >>> 1) | (m0 << 16) | (m0 >>> 16)
          | (m1 << 48) | up[0] | dn[0] | guardX | guardZ0 | mf0;
        long n1 = ((m1 & MASK_NOT_X15) << 1) | ((m1 & MASK_NOT_X0) >>> 1) | (m1 << 16) | (m1 >>> 16)
          | (m0 >>> 48) | (m2 << 48) | up[1] | dn[1] | guardX | mf1;
        long n2 = ((m2 & MASK_NOT_X15) << 1) | ((m2 & MASK_NOT_X0) >>> 1) | (m2 << 16) | (m2 >>> 16)
          | (m1 >>> 48) | (m3 << 48) | up[2] | dn[2] | guardX | mf2;
        long n3 = ((m3 & MASK_NOT_X15) << 1) | ((m3 & MASK_NOT_X0) >>> 1) | (m3 << 16) | (m3 >>> 16)
          | (m2 >>> 48) | up[3] | dn[3] | guardX | guardZ3 | mf3;

        mid[0] = m0 & n0;
        mid[1] = m1 & n1;
        mid[2] = m2 & n2;
        mid[3] = m3 & n3;
      }
    }
  }

  /**
   * Single-pass K=1 6-neighbor dilation fused with neighbor open-border seeding, missing-border
   * seam guards, and register-level saturation ({@code allOnes}) / emptiness ({@code anyOne})
   * classification.
   */
  private static void dilateAndMergeBorders(ApplyCtx ctx, long[][] cur, long[][] nxt, int height) {
    NeighborBorders borders = ctx.borders();
    int loadedMask = borders != null ? borders.loadedMask() : 0;
    int missing = (FACE_XM | FACE_XP | FACE_ZM | FACE_ZP) & ~loadedMask;

    for (int s = 0; s < ctx.activeSecs(); s++) {
      if (!ctx.needWork()[s]) {
        continue;
      }
      int sectionY = ctx.minSectionY() + s;
      int allOpen = (borders != null && s < borders.allOpenMask().length) ? borders.allOpenMask()[s] : 0;
      int missingGuard = (missing != 0 && (ctx.kind()[s] == KIND_MIXED || sectionY >= ctx.seamGuardMinSection()))
        ? missing : 0;
      int faceMask = allOpen | missingGuard;
      long borderX = ((faceMask & FACE_XM) != 0 ? MASK_X0 : 0L)
        | ((faceMask & FACE_XP) != 0 ? MASK_X15 : 0L);
      long borderZ0 = (faceMask & FACE_ZM) != 0 ? MASK_Z0 : 0L;
      long borderZ3 = (faceMask & FACE_ZP) != 0 ? MASK_Z15 : 0L;
      long[][] mixed = (borders != null && s < borders.mixedFaces().length) ? borders.mixedFaces()[s] : null;

      int by = s << 4;
      int bits = 0;
      for (int dy = 0; dy < 16; dy++) {
        int y = by + dy;
        long[] e = cur[y];
        long[] k = nxt[y];
        long e0 = e[0];
        long e1 = e[1];
        long e2 = e[2];
        long e3 = e[3];
        long k0;
        long k1;
        long k2;
        long k3;
        if (y + 1 < height) {
          long[] up = cur[y + 1];
          k0 = e0 | ((e0 & MASK_NOT_X15) << 1) | ((e0 & MASK_NOT_X0) >>> 1) | (e0 << 16) | (e0 >>> 16) | (e1 << 48) | up[0];
          k1 = e1 | ((e1 & MASK_NOT_X15) << 1) | ((e1 & MASK_NOT_X0) >>> 1) | (e1 << 16) | (e1 >>> 16) | (e0 >>> 48) | (e2 << 48) | up[1];
          k2 = e2 | ((e2 & MASK_NOT_X15) << 1) | ((e2 & MASK_NOT_X0) >>> 1) | (e2 << 16) | (e2 >>> 16) | (e1 >>> 48) | (e3 << 48) | up[2];
          k3 = e3 | ((e3 & MASK_NOT_X15) << 1) | ((e3 & MASK_NOT_X0) >>> 1) | (e3 << 16) | (e3 >>> 16) | (e2 >>> 48) | up[3];
          if (y > 0) {
            long[] dn = cur[y - 1];
            k0 |= dn[0];
            k1 |= dn[1];
            k2 |= dn[2];
            k3 |= dn[3];
          }
          k0 |= borderX | borderZ0;
          k1 |= borderX;
          k2 |= borderX;
          k3 |= borderX | borderZ3;
          if (mixed != null) {
            long[] mf = mixed[dy];
            k0 |= mf[0];
            k1 |= mf[1];
            k2 |= mf[2];
            k3 |= mf[3];
          }
        } else {
          k0 = -1L;
          k1 = -1L;
          k2 = -1L;
          k3 = -1L;
        }
        k[0] = k0;
        k[1] = k1;
        k[2] = k2;
        k[3] = k3;
        bits += Long.bitCount(k0) + Long.bitCount(k1) + Long.bitCount(k2) + Long.bitCount(k3);
      }
      ctx.keptBits()[s] = bits;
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
      BitStorage storage = data.storage();
      if (storage instanceof SimpleBitStorage && storage.getBits() == 4) {
        long[] raw = storage.getRaw();
        if (raw.length == 256) {
          int rIdx = 0;
          for (int y = 0; y < 16; y++) {
            long[] row = cur[by + y];
            for (int w = 0; w < 4; w++) {
              long word = 0L;
              for (int dz = 0; dz < 4; dz++) {
                long v = raw[rIdx++];
                long bits = 0L;
                for (int x = 0; x < 16; x++) {
                  if (lutOpen[(int) (v & 15L)]) {
                    bits |= 1L << x;
                  }
                  v >>>= 4;
                }
                word |= bits << (dz << 4);
              }
              row[w] = word;
            }
          }
          return;
        }
      }
      int[] buf = scratch.compactor.unpackBuf;
      storage.unpack(buf);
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

  private static boolean rewriteSections(ApplyCtx ctx, long[][] keep) {
    boolean modified = false;
    for (int s = 0; s < ctx.activeSecs(); s++) {
      if (!ctx.needWork()[s]) {
        continue;
      }
      int sectionY = ctx.minSectionY() + s;
      BlockState fill = sectionY < 0 ? ctx.lowerFiller() : ctx.upperFiller();
      LevelChunkSection orig = ctx.sections()[s];
      int keptBits = ctx.keptBits()[s];
      if (keptBits == 0) {
        collapseToSingleValue(ctx.blockStrategy(), orig, fill);
        ctx.fullyUnified()[s] = true;
        modified = true;
        continue;
      }
      if (keptBits == 4096) {
        if (ctx.mask() != null) {
          Set<Block> targets = ctx.mask().targets(sectionY);
          if (!targets.isEmpty()) {
            LevelChunkSection masked = ChunkMask.maskSection(
              orig, ctx.blockStrategy(), fill, targets, ctx.scratch().compactor);
            if (masked != null) {
              ctx.sections()[s] = masked;
              modified = true;
            }
          }
        }
        continue;
      }
      if (rewriteOneSection(ctx, s, keep, keptBits, fill)) {
        modified = true;
      }
    }
    return modified;
  }

  private static boolean rewriteOneSection(ApplyCtx ctx, int s, long[][] keep, int keptBits, BlockState fill) {
    int by = s << 4;
    int sectionY = ctx.minSectionY() + s;
    LevelChunkSection orig = ctx.sections()[s];
    Set<Block> maskTargets = ctx.mask() != null ? ctx.mask().targets(sectionY) : Set.of();
    PalettedContainer.Data<BlockState> origData = orig.getStates().data;
    Palette<BlockState> origPal = origData.palette();

    if (!(origPal instanceof GlobalPalette<?>)) {
      int sz = origPal.getSize();
      Scratch scratch = ctx.scratch();
      boolean[] lutMask = !maskTargets.isEmpty() ? scratch.ensureLutMask(sz) : null;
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
      }
      if (origFillId < 0 && fallbackFillId >= 0) {
        origFillId = fallbackFillId;
        fill = origPal.valueFor(fallbackFillId);
      }
      var pass = new SectionPass(by, fill, origFillId, sz, anyMask ? lutMask : null);
      boolean skipCompact = !anyMask && origFillId == 0 && sz <= 16 && keptBits > COMPACT_4BIT_MIN_KEPT;
      if (!skipCompact && keptBits <= SectionCompactor.SPARSE_THRESHOLD) {
        rebuildSparseCompactedSection(ctx, orig, keep, pass);
      } else if (!anyMask) {
        mutateDenseInPlace(orig, keep, pass);
      } else {
        rebuildCompactedSection(ctx, orig, keep, pass);
      }
      if (orig.getStates().data.palette().getSize() == 1 && orig.getBlockState(0, 0, 0) == fill) {
        ctx.fullyUnified()[s] = true;
      }
      return true;
    }

    return rewriteGlobalSection(orig, keep, by, fill, maskTargets);
  }

  private static void rebuildSparseCompactedSection(ApplyCtx ctx, LevelChunkSection orig,
    long[][] keep, SectionPass pass) {
    SectionCompactor.Buffers comp = ctx.scratch().compactor;
    PalettedContainer.Data<BlockState> origData = orig.getStates().data;
    Palette<BlockState> origPal = origData.palette();
    BitStorage origStorage = origData.storage();

    int sz = pass.origSize();
    int fillSlot = pass.origFillId() >= 0 ? pass.origFillId() : sz;
    boolean[] lutMask = pass.lutMask();
    int[] counts = comp.ensureCounts(sz + 1);
    Arrays.fill(counts, 0, sz + 1, 0);
    int[] keptIdx = comp.keptIdx;
    int[] keptSlot = comp.keptSlot;
    int keptCount = 0;

    for (int y = 0; y < 16; y++) {
      long[] k = keep[pass.by() + y];
      int yOff = y << 8;
      for (int w = 0; w < 4; w++) {
        long kw = k[w];
        if (kw == 0L) {
          continue;
        }
        int zBase = w << 2;
        while (kw != 0L) {
          int tz = Long.numberOfTrailingZeros(kw);
          kw &= kw - 1;
          int idx = yOff | ((zBase | (tz >>> 4)) << 4) | (tz & 15);
          int oid = origStorage.get(idx);
          if (oid == fillSlot || (lutMask != null && lutMask[oid])) {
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

  private static void mutateDenseInPlace(LevelChunkSection section, long[][] keep, SectionPass pass) {
    PalettedContainer<BlockState> dstStates = section.getStates();
    int fillId = pass.origFillId();
    if (fillId < 0) {
      fillId = dstStates.data.palette().idFor(pass.fill(), dstStates);
    }
    BitStorage storage = dstStates.data.storage();
    if (storage instanceof SimpleBitStorage && storage.getBits() == 4 && fillId >= 0 && fillId < 16) {
      long[] raw = storage.getRaw();
      if (raw.length == 256) {
        long fillWord = fillId == 0 ? 0L : fillId * 0x1111_1111_1111_1111L;
        for (int y = 0; y < 16; y++) {
          long[] k = keep[pass.by() + y];
          int yRawBase = y << 4;
          for (int w = 0; w < 4; w++) {
            long kw = k[w];
            if (kw == -1L) {
              continue;
            }
            int rawBase = yRawBase | (w << 2);
            if (kw == 0L) {
              raw[rawBase] = fillWord;
              raw[rawBase + 1] = fillWord;
              raw[rawBase + 2] = fillWord;
              raw[rawBase + 3] = fillWord;
              continue;
            }
            for (int dz = 0; dz < 4; dz++) {
              int row = (int) (kw >>> (dz << 4)) & 0xFFFF;
              if (row == 0xFFFF) {
                continue;
              }
              int rIdx = rawBase | dz;
              if (row == 0) {
                raw[rIdx] = fillWord;
                continue;
              }
              long mask = NIBBLE_EXPAND[row & 0xFF] | (NIBBLE_EXPAND[row >>> 8] << 32);
              raw[rIdx] = fillWord == 0L ? (raw[rIdx] & mask) : ((raw[rIdx] & mask) | (fillWord & ~mask));
            }
          }
        }
        return;
      }
    }
    for (int y = 0; y < 16; y++) {
      long[] k = keep[pass.by() + y];
      int yOff = y << 8;
      for (int w = 0; w < 4; w++) {
        long cull = ~k[w];
        if (cull == 0L) {
          continue;
        }
        int zBase = w << 2;
        while (cull != 0L) {
          int tz = Long.numberOfTrailingZeros(cull);
          cull &= cull - 1;
          storage.set(yOff | ((zBase | (tz >>> 4)) << 4) | (tz & 15), fillId);
        }
      }
    }
  }

  private static void rebuildCompactedSection(ApplyCtx ctx, LevelChunkSection orig,
    long[][] keep, SectionPass pass) {
    SectionCompactor.Buffers comp = ctx.scratch().compactor;
    int[] buf = comp.unpackBuf;
    PalettedContainer.Data<BlockState> origData = orig.getStates().data;
    Palette<BlockState> origPal = origData.palette();
    origData.storage().unpack(buf);

    int sz = pass.origSize();
    int fillSlot = pass.origFillId() >= 0 ? pass.origFillId() : sz;
    boolean[] lutMask = pass.lutMask();
    int[] counts = comp.ensureCounts(sz + 1);
    Arrays.fill(counts, 0, sz + 1, 0);

    for (int y = 0; y < 16; y++) {
      long[] k = keep[pass.by() + y];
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
        for (int dz = 0; dz < 4; dz++) {
          int kRow = (int) (kw >>> (dz << 4)) & 0xFFFF;
          int base = yOff | ((zBase | dz) << 4);
          if (kRow == 0) {
            counts[fillSlot] += 16;
            Arrays.fill(buf, base, base + 16, fillSlot);
            continue;
          }
          for (int x = 0; x < 16; x++) {
            int idx = base | x;
            if ((kRow & (1 << x)) == 0) {
              buf[idx] = fillSlot;
              counts[fillSlot]++;
            } else {
              int oid = buf[idx];
              if (lutMask != null && lutMask[oid]) {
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

  private static boolean rewriteGlobalSection(LevelChunkSection orig, long[][] keep,
    int by, BlockState fill, Set<Block> maskTargets) {
    boolean changed = false;
    for (int y = 0; y < 16; y++) {
      long[] k = keep[by + y];
      for (int w = 0; w < 4; w++) {
        int zBase = w << 2;
        long cullBits = ~k[w];
        while (cullBits != 0L) {
          int tz = Long.numberOfTrailingZeros(cullBits);
          cullBits &= cullBits - 1;
          orig.setBlockState(tz & 15, y, zBase | (tz >>> 4), fill, false);
          changed = true;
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
   * Pure 3D bitboard K=1 dilation (with optional isolated 1x1x1 suppression). Package-private
   * for direct unit testing.
   */
  static long[][] dilateLayers(long[][] open, int activeSecs) {
    int height = activeSecs * 16;
    long[][] cur = new long[height][4];
    long[][] nxt = new long[height][4];
    for (int y = 0; y < height; y++) {
      System.arraycopy(open[y], 0, cur[y], 0, 4);
    }
    for (int y = 0; y < height; y++) {
      long[] e = cur[y];
      long[] k = nxt[y];
      long e0 = e[0];
      long e1 = e[1];
      long e2 = e[2];
      long e3 = e[3];
      long k0;
      long k1;
      long k2;
      long k3;
      if (y + 1 < height) {
        long[] up = cur[y + 1];
        k0 = e0 | ((e0 & MASK_NOT_X15) << 1) | ((e0 & MASK_NOT_X0) >>> 1) | (e0 << 16) | (e0 >>> 16) | (e1 << 48) | up[0];
        k1 = e1 | ((e1 & MASK_NOT_X15) << 1) | ((e1 & MASK_NOT_X0) >>> 1) | (e1 << 16) | (e1 >>> 16) | (e0 >>> 48) | (e2 << 48) | up[1];
        k2 = e2 | ((e2 & MASK_NOT_X15) << 1) | ((e2 & MASK_NOT_X0) >>> 1) | (e2 << 16) | (e2 >>> 16) | (e1 >>> 48) | (e3 << 48) | up[2];
        k3 = e3 | ((e3 & MASK_NOT_X15) << 1) | ((e3 & MASK_NOT_X0) >>> 1) | (e3 << 16) | (e3 >>> 16) | (e2 >>> 48) | up[3];
        if (y > 0) {
          long[] dn = cur[y - 1];
          k0 |= dn[0];
          k1 |= dn[1];
          k2 |= dn[2];
          k3 |= dn[3];
        }
      } else {
        k0 = -1L;
        k1 = -1L;
        k2 = -1L;
        k3 = -1L;
      }
      k[0] = k0;
      k[1] = k1;
      k[2] = k2;
      k[3] = k3;
    }
    return nxt;
  }

  static void fillSkippedSections(long[][] keep, byte[] kind, boolean[] needWork, int activeSecs) {
    for (int s = 0; s < activeSecs; s++) {
      if (!needWork[s]) {
        fillSection(keep, s << 4, kind[s] == KIND_ALL_OPEN ? -1L : 0L);
      }
    }
  }

  private static void stripAndDenoiseLight(ApplyCtx ctx, DataLayer[] skyLight, DataLayer[] blockLight, long[][] keep) {
    byte[] kind = ctx.kind();
    boolean[] needWork = ctx.needWork();
    boolean[] fullyUnified = ctx.fullyUnified();
    int[] keptBits = ctx.keptBits();
    int activeSecs = ctx.activeSecs();
    for (int s = 0; s < activeSecs; s++) {
      if (kind[s] == KIND_ALL_OPEN || keptBits[s] == 4096) {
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
    boolean[] lutMask = new boolean[257];
    byte[] kind = new byte[24];
    boolean[] needWork = new boolean[24];
    boolean[] fullyUnified = new boolean[24];
    int[] keptBits = new int[24];
    long[][] cur = new long[384][4];
    long[][] nxt = new long[384][4];

    void ensureSections(int count) {
      if (this.kind.length < count) {
        this.kind = new byte[count];
        this.needWork = new boolean[count];
        this.fullyUnified = new boolean[count];
        this.keptBits = new int[count];
      }
    }

    void ensureCapacity(int height) {
      if (this.cur.length < height) {
        this.cur = new long[height][4];
        this.nxt = new long[height][4];
      }
    }

    boolean[] ensureLutOpen(int size) {
      if (this.lutOpen.length < size) {
        this.lutOpen = new boolean[size];
      }
      return this.lutOpen;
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
