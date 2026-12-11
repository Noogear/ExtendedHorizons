package me.mapacheee.extendedhorizons.chunk;

import io.papermc.paper.configuration.type.EngineMode;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

final class ChunkMask {

  private static final ThreadLocal<SectionCompactor.Buffers> BUFFERS =
    ThreadLocal.withInitial(SectionCompactor.Buffers::new);

  private final Set<Block> hidden;
  private final Set<Block> hiddenBelowLimit;
  private final int nativeMaxSection;
  private final BlockState upper;
  private final BlockState lower;

  ChunkMask(ServerLevel level, Set<Block> hidden) {
    this.hidden = hidden;
    var config = level.paperConfig().anticheat.antiXray;
    this.nativeMaxSection = config.enabled ? config.maxBlockHeight >> 4 : level.getMinSectionY();
    var sensitive = new HashSet<>(hidden);
    if (this.nativeMaxSection > level.getMinSectionY()) {
      sensitive.addAll(config.hiddenBlocks);
    }
    Set<Block> targets = new HashSet<>(sensitive);
    if (this.nativeMaxSection > level.getMinSectionY() && config.engineMode != EngineMode.HIDE) {
      targets.addAll(config.replacementBlocks);
    }
    targets.removeIf(block -> block.defaultBlockState().isAir());
    this.hiddenBelowLimit = Set.copyOf(targets);
    if (level.dimensionType().hasCeiling() || level.dimension() == Level.NETHER) {
      this.upper = replacement(sensitive, Blocks.NETHERRACK, Blocks.BASALT, Blocks.BLACKSTONE);
      this.lower = this.upper;
    } else if (level.dimension() == Level.END) {
      this.upper = replacement(sensitive, Blocks.END_STONE, Blocks.OBSIDIAN, Blocks.STONE);
      this.lower = this.upper;
    } else {
      this.upper = replacement(sensitive, Blocks.STONE, Blocks.ANDESITE, Blocks.COBBLESTONE);
      this.lower = replacement(sensitive, Blocks.DEEPSLATE, Blocks.TUFF, Blocks.COBBLED_DEEPSLATE);
    }
  }

  ChunkMask(Set<Block> hidden, Set<Block> hiddenBelowLimit, int nativeMaxSection, BlockState upper, BlockState lower) {
    this.hidden = hidden;
    this.hiddenBelowLimit = hiddenBelowLimit;
    this.nativeMaxSection = nativeMaxSection;
    this.upper = upper;
    this.lower = lower;
  }

  private static BlockState replacement(Set<Block> hidden, Block preferred, Block second, Block third) {
    for (Block block : List.of(preferred, second, third, Blocks.BEDROCK, Blocks.GRANITE)) {
      if (!hidden.contains(block)) {
        return block.defaultBlockState();
      }
    }
    throw new IllegalArgumentException("No safe replacement for ExtendedHorizons Anti-Xray");
  }

  BlockState upper() {
    return this.upper;
  }

  BlockState lower() {
    return this.lower;
  }

  boolean empty() {
    return this.hiddenBelowLimit.isEmpty();
  }

  Set<Block> targets(int sectionY) {
    return sectionY < this.nativeMaxSection ? this.hiddenBelowLimit : this.hidden;
  }

  boolean test(BlockState state, int y) {
    return this.targets(y >> 4).contains(state.getBlock());
  }

  void apply(ServerLevel level, LevelChunkSection[] sections) {
    this.apply(level.getMinSectionY(), level.palettedContainerFactory().blockStatesStrategy(), sections);
  }

  void apply(int minSectionY, Strategy<BlockState> blockStrategy, LevelChunkSection[] sections) {
    SectionCompactor.Buffers buffers = BUFFERS.get();
    for (int index = 0; index < sections.length; index++) {
      LevelChunkSection section = sections[index];
      int sectionY = index + minSectionY;
      Set<Block> targets = this.targets(sectionY);
      if (targets.isEmpty()) {
        continue;
      }
      BlockState host = sectionY < 0 ? this.lower : this.upper;
      LevelChunkSection masked = maskSection(section, blockStrategy, host, targets, buffers);
      if (masked != null) {
        sections[index] = masked;
      }
    }
  }

  static LevelChunkSection maskSection(LevelChunkSection section, Strategy<BlockState> blockStrategy,
    BlockState host, Set<Block> targets, SectionCompactor.Buffers buffers) {
    Predicate<BlockState> replace = state -> state != host && targets.contains(state.getBlock());
    if (!section.maybeHas(replace)) {
      return null;
    }
    var origData = section.getStates().data;
    var origPal = origData.palette();
    if (!(origPal instanceof GlobalPalette<?>)) {
      int sz = origPal.getSize();
      int[] buf = buffers.unpackBuf;
      origData.storage().unpack(buf);
      int[] counts = buffers.ensureCounts(sz + 1);
      Arrays.fill(counts, 0, sz + 1, 0);

      boolean[] isMasked = new boolean[sz];
      int origHostId = -1;
      int fallbackHostId = -1;
      for (int i = 0; i < sz; i++) {
        BlockState state = origPal.valueFor(i);
        if (state == host) {
          origHostId = i;
        } else if (replace.test(state)) {
          isMasked[i] = true;
        } else if (fallbackHostId < 0 && ChunkShell.isSafeFill(state)) {
          fallbackHostId = i;
        }
      }
      BlockState resolvedHost = host;
      if (origHostId < 0 && fallbackHostId >= 0) {
        origHostId = fallbackHostId;
        resolvedHost = origPal.valueFor(fallbackHostId);
      }

      for (int idx = 0; idx < 4096; idx++) {
        int oid = buf[idx];
        if (oid == origHostId || isMasked[oid]) {
          buf[idx] = sz;
          counts[sz]++;
        } else {
          counts[oid]++;
        }
      }

      PalettedContainer<BlockState> compacted = SectionCompactor.buildCompacted(
        blockStrategy, origPal, sz, resolvedHost, buf, counts, buffers);
      SectionCompactor.replaceStatesInPlace(section, compacted);
      return section;
    }

    var masked = new LevelChunkSection(
      new PalettedContainer<>(Blocks.AIR.defaultBlockState(), blockStrategy), section.getBiomes().copy());
    for (int y = 0; y < 16; y++) {
      for (int z = 0; z < 16; z++) {
        for (int x = 0; x < 16; x++) {
          BlockState state = section.getBlockState(x, y, z);
          masked.setBlockState(x, y, z, replace.test(state) ? host : state, false);
        }
      }
    }
    return masked;
  }
}
