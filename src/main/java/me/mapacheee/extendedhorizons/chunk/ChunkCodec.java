package me.mapacheee.extendedhorizons.chunk;

import me.mapacheee.extendedhorizons.compat.BiomeAccess;
import me.mapacheee.extendedhorizons.compat.BlockEntityAccess;
import me.mapacheee.extendedhorizons.compat.LightPacketAccess;
import me.mapacheee.extendedhorizons.compat.PacketAccess;
import ca.spottedleaf.moonrise.patches.starlight.light.SWMRNibbleArray;
import ca.spottedleaf.moonrise.patches.starlight.storage.StarlightSectionData;
import ca.spottedleaf.moonrise.patches.starlight.util.SaveUtil;
import com.google.common.collect.MapMaker;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.buffer.Unpooled;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.concurrent.ConcurrentHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ByteOpenHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.core.Holder;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.levelgen.Heightmap;
import org.bukkit.World;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

final class ChunkCodec {

  private static final int MAX_PACKET_BYTES = 8 * 1024 * 1024;
  private static final int STARLIGHT_STATE_NULL = 0;
  private static final int STARLIGHT_STATE_UNINIT = 1;
  private static final int STARLIGHT_STATE_INIT = 2;
  private static final int STARLIGHT_STATE_HIDDEN = 3;
  private static final long HASH_C1 = 0x87c37b91114253d5L;
  private static final long HASH_C2 = 0x4cf5ad432745937fL;
  private static final DataLayer EMPTY_LIGHT = new DataLayer();
  private static final DataLayer FULL_SKY_LIGHT = fullSkyLight();
  private static final Map<ServerLevel, EmptyTemplate[]> EMPTY_TEMPLATES = new MapMaker().weakKeys().makeMap();
  // Verified in MC 26.3 bytecode: these block entity types inherit BlockEntity.getUpdateTag() (always empty {}).
  // Skipping BlockEntity.loadStatic() avoids deserializing 27-slot container ItemStacks during offline disk reads.
  private static final java.util.Set<String> NO_TAG_NAMES = java.util.Set.of(
    "chest", "trapped_chest", "ender_chest", "shulker_box",
    "enchanting_table", "bell", "end_portal", "daylight_detector"
  );
  private static final byte BE_FLAG_NO_TAG = 1;
  private static final byte BE_FLAG_LOGIC = 2;

  private record BeRule(BlockEntityType<?> type, byte flags) {
  }

  private record BeRules(Map<String, BeRule> byName, Reference2ByteOpenHashMap<BlockEntityType<?>> byType) {
  }

  private static volatile BeRules beRules;
  private static final ConcurrentHashMap<String, BlockState> SIMPLE_BLOCK_STATES = new ConcurrentHashMap<>(128);
  private static final Map<Registry<Biome>, ConcurrentHashMap<String, Holder<Biome>>> BIOME_HOLDER_CACHES =
    new MapMaker().weakKeys().makeMap();
  private static final VarHandle LONG_LE = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
  private static final MethodHandle CHUNK_PACKET_DATA_CTOR;
  private static final MethodHandle BLOCK_ENTITY_INFO_CTOR;

  static {
    MethodHandle dataCtor = null;
    MethodHandle beCtor = null;
    try {
      Class<?> beInfoCls = Class.forName("net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData$BlockEntityInfo");
      var dataLookup = MethodHandles.privateLookupIn(ClientboundLevelChunkPacketData.class, MethodHandles.lookup());
      dataCtor = dataLookup.findConstructor(ClientboundLevelChunkPacketData.class,
        MethodType.methodType(void.class, Map.class, byte[].class, List.class));
      var beLookup = MethodHandles.privateLookupIn(beInfoCls, MethodHandles.lookup());
      beCtor = beLookup.findConstructor(beInfoCls,
        MethodType.methodType(void.class, byte.class, short.class, BlockEntityType.class, Optional.class));
    } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
    }
    CHUNK_PACKET_DATA_CTOR = dataCtor;
    BLOCK_ENTITY_INFO_CTOR = beCtor;
  }

  private static BeRules beRules() {
    BeRules rules = beRules;
    if (rules != null) {
      return rules;
    }
    Map<String, BeRule> byName = new java.util.HashMap<>(128);
    Reference2ByteOpenHashMap<BlockEntityType<?>> byType = new Reference2ByteOpenHashMap<>(64);
    byType.defaultReturnValue((byte) 0);
    for (BlockEntityType<?> type : BuiltInRegistries.BLOCK_ENTITY_TYPE) {
      var key = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(type);
      if (key == null) {
        continue;
      }
      byte flags = 0;
      if ("minecraft".equals(key.getNamespace())) {
        String path = key.getPath();
        if (NO_TAG_NAMES.contains(path)) {
          flags |= BE_FLAG_NO_TAG;
        }
        if (ChunkShell.NON_RENDERED_ENTITY_IDS.contains(path)) {
          flags |= BE_FLAG_LOGIC;
        }
        BeRule rule = new BeRule(type, flags);
        byName.put(key.toString(), rule);
        byName.put(path, rule);
      } else {
        byName.put(key.toString(), new BeRule(type, (byte) 0));
      }
      if (flags != 0) {
        byType.put(type, flags);
      }
    }
    rules = new BeRules(byName, byType);
    beRules = rules;
    return rules;
  }

  private ChunkCodec() {
  }

  record EntityRecord(BlockPos pos, BlockEntityType<?> type, CompoundTag updateTag) {
  }

  record LoadedSnapshot(int x, int z, LevelChunkSection[] sections, Map<Heightmap.Types, long[]> heights,
    List<EntityRecord> entities, DataLayer[] skyLight, DataLayer[] blockLight,
    ChunkShell.NeighborBorders neighborBorders, boolean strippedContainers) {
  }

  record EncodeOptions(ChunkMask mask, boolean surfaceShell, boolean stripContainers, boolean updates) {
  }

  static boolean needsAsyncEncode(ServerLevel level, ChunkMask mask, boolean surfaceShell) {
    return mask != null || (surfaceShell && ChunkShell.supported(level));
  }

  /**
   * Captures a thread-safe immutable snapshot of a live LevelChunk on its owning region/main thread
   * so that ChunkShell, ChunkMask, and packet encoding can run off-thread on worker threads.
   */
  static boolean isAllAir(ChunkAccess chunk) {
    for (LevelChunkSection section : chunk.getSections()) {
      if (section != null && !section.hasOnlyAir()) {
        return false;
      }
    }
    return chunk.getBlockEntitiesPos().isEmpty();
  }

  static ChunkData tryEmptyLoaded(ServerLevel level, ChunkAccess chunk, boolean updates) {
    if (!chunk.isLightCorrect() || !isAllAir(chunk)) {
      return null;
    }
    var pos = chunk.getPos();
    int chunkX = PacketAccess.x(pos);
    int chunkZ = PacketAccess.z(pos);
    var lightEngine = level.getChunkSource().getLightEngine();
    int minSection = level.getMinSectionY();
    int count = level.getSectionsCount();
    var skyListener = level.dimensionType().hasSkyLight() ? lightEngine.getLayerListener(LightLayer.SKY) : null;
    var blockListener = lightEngine.getLayerListener(LightLayer.BLOCK);
    boolean hasFullSky = false;
    for (int i = -1; i <= count; i++) {
      SectionPos sectionPos = SectionPos.of(chunkX, minSection + i, chunkZ);
      DataLayer block = blockListener.getDataLayerData(sectionPos);
      if (block != null && !block.isEmpty()) {
        return null;
      }
      if (skyListener != null) {
        DataLayer sky = skyListener.getDataLayerData(sectionPos);
        if (sky != null && !sky.isEmpty()) {
          if (!isFullLight(sky)) {
            return null;
          }
          hasFullSky = true;
        }
      }
    }
    return emptyChunk(level, chunkX, chunkZ, hasFullSky, updates);
  }

  static LoadedSnapshot captureLoaded(World world, ServerLevel level, ChunkAccess chunk, EncodeOptions options) {
    if (!chunk.isLightCorrect()) {
      return null;
    }
    LevelChunkSection[] liveSections = chunk.getSections();
    LevelChunkSection[] sections = new LevelChunkSection[liveSections.length];
    int activeBorderSections = 0;
    for (int i = 0; i < liveSections.length; i++) {
      LevelChunkSection live = liveSections[i];
      if (!live.hasOnlyAir()) {
        activeBorderSections = i + 1;
      }
      sections[i] = live.copy();
    }
    ChunkMask mask = options.mask();
    boolean stripContainers = options.stripContainers();
    var pos = chunk.getPos();
    int chunkX = PacketAccess.x(pos);
    int chunkZ = PacketAccess.z(pos);
    ChunkShell.NeighborBorders neighborBorders = options.surfaceShell()
      && ChunkShell.supported(level) && activeBorderSections > 0
      ? ChunkShell.captureNeighborBorders(world, level, chunkX, chunkZ, activeBorderSections)
      : null;
    DataLayer[] skyLight = new DataLayer[sections.length + 2];
    DataLayer[] blockLight = new DataLayer[sections.length + 2];
    boolean hasSky = level.dimensionType().hasSkyLight();
    SWMRNibbleArray[] skyNibbles = hasSky ? chunk.starlight$getSkyNibbles() : null;
    SWMRNibbleArray[] blockNibbles = chunk.starlight$getBlockNibbles();
    if (blockNibbles != null) {
      for (int i = 0; i < sections.length + 2; i++) {
        if (skyNibbles != null && i < skyNibbles.length && skyNibbles[i] != null) {
          DataLayer sky = skyNibbles[i].toVanillaNibble();
          skyLight[i] = sky == null ? null : (sky.isEmpty() ? EMPTY_LIGHT : sky);
        }
        if (i < blockNibbles.length && blockNibbles[i] != null) {
          DataLayer block = blockNibbles[i].toVanillaNibble();
          blockLight[i] = block == null ? null : (block.isEmpty() ? EMPTY_LIGHT : block);
        }
      }
    } else {
      var lightEngine = level.getChunkSource().getLightEngine();
      int minSection = level.getMinSectionY();
      var skyListener = hasSky ? lightEngine.getLayerListener(LightLayer.SKY) : null;
      var blockListener = lightEngine.getLayerListener(LightLayer.BLOCK);
      for (int i = -1; i <= sections.length; i++) {
        SectionPos sectionPos = SectionPos.of(chunkX, minSection + i, chunkZ);
        if (skyListener != null) {
          DataLayer sky = skyListener.getDataLayerData(sectionPos);
          skyLight[i + 1] = sky == null ? null : (sky.isEmpty() ? EMPTY_LIGHT : sky.copy());
        }
        DataLayer block = blockListener.getDataLayerData(sectionPos);
        blockLight[i + 1] = block == null ? null : (block.isEmpty() ? EMPTY_LIGHT : block.copy());
      }
    }
    boolean strippedContainers = false;
    List<EntityRecord> entities = new ArrayList<>();
    BeRules rules = beRules();
    Reference2ByteOpenHashMap<BlockEntityType<?>> flagsByType = rules.byType();
    for (BlockEntity entity : chunk.blockEntities.values()) {
      BlockEntityType<?> type = entity.getType();
      byte flags = flagsByType.getByte(type);
      if (stripContainers && (flags & BE_FLAG_LOGIC) != 0) {
        strippedContainers = true;
        continue;
      }
      BlockPos blockPos = entity.getBlockPos();
      var state = chunk.getBlockState(blockPos);
      if ((mask != null && mask.test(state, blockPos.getY())) || !entity.isValidBlockState(state)) {
        continue;
      }
      if ((flags & BE_FLAG_NO_TAG) != 0) {
        entities.add(new EntityRecord(blockPos.immutable(), type, null));
        continue;
      }
      CompoundTag update = entity.sanitizeSentNbt(BlockEntityAccess.updateTag(entity, level.registryAccess()));
      entities.add(new EntityRecord(blockPos.immutable(), type, update.isEmpty() ? null : update.copy()));
    }
    if (!(chunk instanceof LevelChunk)) {
      Map<String, BeRule> rulesByName = rules.byName();
      for (BlockPos blockPos : chunk.getBlockEntitiesPos()) {
        if (chunk.blockEntities.containsKey(blockPos)) {
          continue;
        }
        CompoundTag tag = chunk.getBlockEntityNbt(blockPos);
        if (tag == null) {
          continue;
        }
        BeRule rule = rulesByName.get(tag.getStringOr("id", ""));
        if (rule != null && stripContainers && (rule.flags() & BE_FLAG_LOGIC) != 0) {
          strippedContainers = true;
          continue;
        }
        var state = chunk.getBlockState(blockPos);
        if (!state.hasBlockEntity() || (mask != null && mask.test(state, blockPos.getY()))) {
          continue;
        }
        if (rule != null && (rule.flags() & BE_FLAG_NO_TAG) != 0) {
          if (rule.type().isValid(state)) {
            entities.add(new EntityRecord(blockPos.immutable(), rule.type(), null));
          }
          continue;
        }
        BlockEntity entity = BlockEntityAccess.load(blockPos, state, tag, level.registryAccess());
        if (entity != null && entity.isValidBlockState(state)) {
          BlockEntityType<?> loadedType = entity.getType();
          byte loadedFlags = flagsByType.getByte(loadedType);
          if (stripContainers && (loadedFlags & BE_FLAG_LOGIC) != 0) {
            strippedContainers = true;
            continue;
          }
          if ((loadedFlags & BE_FLAG_NO_TAG) != 0) {
            entities.add(new EntityRecord(blockPos.immutable(), loadedType, null));
            continue;
          }
          CompoundTag update = entity.sanitizeSentNbt(BlockEntityAccess.updateTag(entity, level.registryAccess()));
          entities.add(new EntityRecord(blockPos.immutable(), loadedType, update.isEmpty() ? null : update));
        }
      }
    }
    Map<Heightmap.Types, long[]> heights = new EnumMap<>(Heightmap.Types.class);
    for (var entry : chunk.getHeightmaps()) {
      if (entry.getKey().sendToClient()) {
        heights.put(entry.getKey(), entry.getValue().getRawData().clone());
      }
    }
    return new LoadedSnapshot(chunkX, chunkZ, sections, heights, entities, skyLight, blockLight, neighborBorders, strippedContainers);
  }

  static ChunkData encodeLoaded(ServerLevel level, LoadedSnapshot snapshot, EncodeOptions options) {
    ChunkShell.Result shellResult;
    if (options.surfaceShell()) {
      shellResult = ChunkShell.apply(level, snapshot.sections(), snapshot.skyLight(), snapshot.blockLight(),
        snapshot.neighborBorders(), options.mask());
    } else {
      shellResult = ChunkShell.Result.NONE;
      if (options.mask() != null) {
        options.mask().apply(level, snapshot.sections());
      }
    }
    List<EntityRecord> entities = snapshot.entities();
    if (shellResult != ChunkShell.Result.NONE && !entities.isEmpty()) {
      entities = entities.stream()
        .filter(entity -> shellResult.keepBlock(entity.pos().getX(), entity.pos().getY(), entity.pos().getZ()))
        .toList();
    }
    boolean modified = shellResult.modified() || options.mask() != null || snapshot.strippedContainers();
    return encode(level, snapshot.x(), snapshot.z(), snapshot.sections(), snapshot.heights(), entities,
      snapshot.skyLight(), snapshot.blockLight(), options.updates(), modified, shellResult.surfaceMaxY());
  }

  static ChunkData loadedDirect(ServerLevel level, LevelChunk chunk, boolean updates) {
    if (!chunk.isLightCorrect()) {
      return null;
    }
    var lightEngine = level.getChunkSource().getLightEngine();
    var packet = new ClientboundLevelChunkWithLightPacket(chunk, lightEngine, null, null, false);
    if (!updates) {
      var readBuf = PacketAccess.chunkData(packet).getReadBuffer();
      int sectionBytes;
      try {
        sectionBytes = readBuf.readableBytes();
      } finally {
        readBuf.release();
      }
      var light = PacketAccess.lightData(packet);
      int estimatedLight = PacketAccess.lightSectionCount(light) * 2050 + 64;
      int estimatedBytes = sectionBytes + estimatedLight + 512;
      if (estimatedBytes <= MAX_PACKET_BYTES / 2 && chunk.blockEntities.size() <= 512) {
        return new ChunkData(packet, estimatedBytes);
      }
      ByteBuf measureBuffer = PooledByteBufAllocator.DEFAULT.directBuffer(Math.min(MAX_PACKET_BYTES, estimatedBytes + 4096), MAX_PACKET_BYTES * 2);
      try {
        var output = new RegistryFriendlyByteBuf(measureBuffer, level.registryAccess());
        ClientboundLevelChunkWithLightPacket.STREAM_CODEC.encode(output, packet);
        int exactBytes = output.writerIndex();
        if (exactBytes > MAX_PACKET_BYTES) {
          throw new IllegalStateException("Chunk packet exceeds " + MAX_PACKET_BYTES + " bytes");
        }
        return new ChunkData(packet, exactBytes);
      } finally {
        measureBuffer.release();
      }
    }
    ByteBuf buffer = PooledByteBufAllocator.DEFAULT.directBuffer(4096, MAX_PACKET_BYTES * 2);
    try {
      var output = new RegistryFriendlyByteBuf(buffer, level.registryAccess());
      ClientboundLevelChunkWithLightPacket.STREAM_CODEC.encode(output, packet);
      int bytes = output.writerIndex();
      if (bytes > MAX_PACKET_BYTES) {
        throw new IllegalStateException("Chunk packet exceeds " + MAX_PACKET_BYTES + " bytes");
      }
      if (!packet.getExtraPackets().isEmpty()) {
        return new ChunkData(packet, bytes);
      }
      LightPacketAccess.write(output, PacketAccess.lightData(packet));
      int lightBytes = output.writerIndex() - bytes;
      return snapshot(packet, buffer, bytes - lightBytes, bytes, false, Integer.MAX_VALUE);
    } finally {
      buffer.release();
    }
  }

  enum DiskIssue { VERSION, POSITION, INCOMPLETE, LIGHT, SIZE }

  record DiskResult(ChunkData data, DiskIssue issue) {
    DiskResult(DiskIssue issue) {
      this(null, issue);
    }
  }

  static DiskResult disk(ServerLevel level, int x, int z, CompoundTag tag, EncodeOptions options) {
    return disk(level, x, z, tag, options, null);
  }

  static DiskResult disk(ServerLevel level, int x, int z, CompoundTag tag, EncodeOptions options,
    DiskBorderCache diskBorders) {
    int version = tag.getIntOr("DataVersion", -1);
    int currentVersion = SharedConstants.getCurrentVersion().dataVersion().version();
    if (version < 0 || version > currentVersion) {
      return new DiskResult(DiskIssue.VERSION);
    }
    if (version != currentVersion) {
      tag = level.getChunkSource().chunkMap.upgradeChunkTag(tag.copy());
    }
    // Older saves store their coordinates under Level until the data fixer upgrades them.
    if (tag.getIntOr("xPos", Integer.MIN_VALUE) != x || tag.getIntOr("zPos", Integer.MIN_VALUE) != z) {
      return new DiskResult(DiskIssue.POSITION);
    }
    boolean biomeRetrogen = isBiomeOnlyRetrogen(tag);
    int count = level.getSectionsCount();
    int minSection = level.getMinSectionY();
    LevelChunkSection[] sections = new LevelChunkSection[count];
    DataLayer[] blockLight = new DataLayer[count + 2];
    DataLayer[] skyLight = new DataLayer[count + 2];
    ListTag directBlockEntities = null;
    SerializableChunkData retrogenData = null;

    if (!biomeRetrogen) {
      ChunkStatus status = SerializableChunkData.getChunkStatusFromTag(tag);
      if (status == null || !status.isOrAfter(ChunkStatus.LIGHT)) {
        return new DiskResult(DiskIssue.INCOMPLETE);
      }
      boolean lightCorrect = tag.getBooleanOr("isLightOn", false);
      if (!hasValidDiskLight(tag, lightCorrect, status == ChunkStatus.FULL)) {
        return new DiskResult(DiskIssue.LIGHT);
      }
      boolean starlight = tag.contains(SaveUtil.STARLIGHT_VERSION_TAG);
      boolean nonEmpty = extractSectionsDirect(level, tag, sections, skyLight, blockLight, starlight, minSection, count);
      directBlockEntities = tag.getListOrEmpty("block_entities");
      if (!nonEmpty && directBlockEntities.isEmpty()) {
        if (diskBorders != null && options.surfaceShell() && ChunkShell.supported(level)) {
          diskBorders.putAllOpen(level.getWorld().getUID(), x, z);
        }
        ChunkData emptyChunk = tryEmptyFromLayers(level, x, z, skyLight, blockLight, options.updates());
        if (emptyChunk != null) {
          return new DiskResult(emptyChunk, null);
        }
      }
    } else {
      retrogenData = SerializableChunkData.parse(level, level.palettedContainerFactory(), tag);
      if (retrogenData == null) {
        return new DiskResult(DiskIssue.INCOMPLETE);
      }
      boolean vanillaLight = !tag.contains(SaveUtil.STARLIGHT_VERSION_TAG) && tag.getBooleanOr("isLightOn", false);
      if (!hasValidDiskLight(tag, retrogenData.lightCorrect(), true)) {
        return new DiskResult(DiskIssue.LIGHT);
      }
      for (var section : retrogenData.sectionData()) {
        int index = section.y() - minSection;
        if (index >= 0 && index < count) {
          sections[index] = BiomeAccess.withSavedNoiseBiomes(level.palettedContainerFactory(), retrogenData, section.chunkSection(), section.y());
        }
        int lightIndex = index + 1;
        if (lightIndex >= 0 && lightIndex < blockLight.length) {
          StarlightSectionData state = (StarlightSectionData) (Object) section;
          blockLight[lightIndex] = vanillaLight ? section.blockLight() : light(section.blockLight(), state.starlight$getBlockLightState());
          if (level.dimensionType().hasSkyLight()) {
            skyLight[lightIndex] = vanillaLight ? section.skyLight() : light(section.skyLight(), state.starlight$getSkyLightState());
          }
        }
      }
    }

    LevelChunkSection empty = null;
    for (int i = 0; i < count; i++) {
      if (sections[i] == null) {
        if (empty == null) {
          empty = new LevelChunkSection(level.palettedContainerFactory());
        }
        sections[i] = empty;
      }
    }
    ChunkShell.Result shellResult;
    if (options.surfaceShell()) {
      ChunkShell.NeighborBorders diskNeighborBorders = null;
      java.util.UUID worldId = null;
      if (diskBorders != null && ChunkShell.supported(level)) {
        worldId = level.getWorld().getUID();
        diskNeighborBorders = diskBorders.lookupBorders(worldId, x, z, sections.length);
      }
      shellResult = ChunkShell.apply(level, sections, skyLight, blockLight,
        diskNeighborBorders, options.mask(), diskBorders, worldId, x, z);
    } else {
      shellResult = ChunkShell.Result.NONE;
      if (options.mask() != null) {
        options.mask().apply(level, sections);
      }
    }
    boolean[] stripped = new boolean[1];
    List<EntityRecord> entities = biomeRetrogen
      ? diskBlockEntities(level, retrogenData, sections, shellResult, options.stripContainers(), stripped)
      : diskBlockEntitiesDirect(level, x, z, directBlockEntities, sections, shellResult, options.stripContainers(), stripped);
    Map<Heightmap.Types, long[]> heightmaps = biomeRetrogen ? retrogenData.heightmaps() : extractHeightmapsDirect(tag);
    boolean modified = biomeRetrogen || shellResult.modified() || options.mask() != null || stripped[0];
    ChunkData chunk = encode(level, x, z, sections, heightmaps, entities,
      skyLight, blockLight, options.updates(), modified, shellResult.surfaceMaxY());
    return new DiskResult(chunk, chunk == null ? DiskIssue.SIZE : null);
  }

  static boolean isBiomeOnlyRetrogen(CompoundTag tag) {
    // 26.4 moves saved biomes to noise_biomes and queues a biome pass even on finished chunks.
    // Use those palettes for the client snapshot while leaving the server's retrogen untouched.
    if (!tag.getStringOr("status", "").equals("minecraft:noise_biomes")) {
      return false;
    }
    var retrogen = tag.getCompound("retrogen").orElse(null);
    if (retrogen == null || retrogen.getBooleanOr("has_below_zero_retrogen", false)
      || !retrogen.getStringOr("target_status", "").equals("minecraft:full")) {
      return false;
    }
    var statuses = retrogen.getListOrEmpty("statuses_to_rerun");
    return statuses.size() == 1 && statuses.getString(0).orElse("").equals("minecraft:biomes");
  }

  static boolean hasValidDiskLight(CompoundTag tag, boolean lightCorrect, boolean fullChunk) {
    if (tag.contains(SaveUtil.STARLIGHT_VERSION_TAG)) {
      return hasCompatibleStarlight(tag, SaveUtil.getLightVersion(), fullChunk);
    }
    return lightCorrect || tag.getBooleanOr("isLightOn", false);
  }

  static boolean hasCompatibleStarlight(CompoundTag tag, int runtimeVersion, boolean fullChunk) {
    int version = tag.getIntOr(SaveUtil.STARLIGHT_VERSION_TAG, -1);
    // Version 11 can still decode version 10's saved section light for full client snapshots.
    boolean migratedFullChunk = version == 10 && runtimeVersion == 11 && fullChunk;
    return (version == runtimeVersion || migratedFullChunk) && tag.get("isLightOn") instanceof ByteTag;
  }

  private static final class EmptyTemplate implements EmptyChunkWire.Source {
    private final ServerLevel level;
    private final ClientboundLevelChunkWithLightPacket zeroPacket;
    private final ClientboundLevelChunkPacketData chunkData;
    private final ClientboundLightUpdatePacketData lightData;
    private final int bytes;
    private final ChunkData.Signature signature;
    private volatile EmptyChunkWire cachedWire;

    EmptyTemplate(ServerLevel level, ClientboundLevelChunkWithLightPacket zeroPacket,
      ClientboundLevelChunkPacketData chunkData, ClientboundLightUpdatePacketData lightData,
      int bytes, ChunkData.Signature signature) {
      this.level = level;
      this.zeroPacket = zeroPacket;
      this.chunkData = chunkData;
      this.lightData = lightData;
      this.bytes = bytes;
      this.signature = signature;
    }

    ClientboundLevelChunkPacketData chunkData() { return this.chunkData; }
    ClientboundLightUpdatePacketData lightData() { return this.lightData; }
    int bytes() { return this.bytes; }
    ChunkData.Signature signature() { return this.signature; }

    @Override
    public EmptyChunkWire wireFor(int threshold, int packetId) {
      EmptyChunkWire wire = this.cachedWire;
      if (wire != null && wire.matches(threshold, packetId)) {
        return wire;
      }
      synchronized (this) {
        wire = this.cachedWire;
        if (wire != null && wire.matches(threshold, packetId)) {
          return wire;
        }
        wire = EmptyChunkWire.compile(this.level, this.zeroPacket, threshold, packetId);
        this.cachedWire = wire;
        return wire;
      }
    }
  }

  private static DataLayer fullSkyLight() {
    byte[] data = new byte[2048];
    Arrays.fill(data, (byte) 0xFF);
    return new DataLayer(data);
  }

  private static boolean isFullLight(DataLayer layer) {
    byte[] data = layer.getData();
    if (data.length != 2048) {
      return false;
    }
    for (byte value : data) {
      if (value != (byte) 0xFF) {
        return false;
      }
    }
    return true;
  }

  private static ChunkData tryEmptyFromLayers(ServerLevel level, int x, int z,
    DataLayer[] skyLight, DataLayer[] blockLight, boolean updates) {
    for (DataLayer block : blockLight) {
      if (block != null && !block.isEmpty()) {
        return null;
      }
    }
    boolean hasFullSky = false;
    if (level.dimensionType().hasSkyLight()) {
      for (DataLayer sky : skyLight) {
        if (sky != null && !sky.isEmpty()) {
          if (!isFullLight(sky)) {
            return null;
          }
          hasFullSky = true;
        }
      }
    }
    return emptyChunk(level, x, z, hasFullSky, updates);
  }

  private static ChunkData emptyChunk(ServerLevel level, int x, int z, boolean fullSky, boolean updates) {
    EmptyTemplate[] pair = EMPTY_TEMPLATES.computeIfAbsent(level, ignored -> new EmptyTemplate[2]);
    int slot = fullSky && level.dimensionType().hasSkyLight() ? 1 : 0;
    EmptyTemplate template = pair[slot];
    if (template == null) {
      synchronized (pair) {
        template = pair[slot];
        if (template == null) {
          template = buildEmptyTemplate(level, slot == 1);
          pair[slot] = template;
        }
      }
    }
    var packet = new ClientboundLevelChunkWithLightPacket(x, z, template.chunkData(), template.lightData());
    packet.setReady(true);
    if (!updates) {
      return new ChunkData(packet, template.bytes(), null, null, null, false, Integer.MIN_VALUE, template);
    }
    return new ChunkData(packet, template.bytes(), null, template.signature(),
      LightPacketAccess.packet(x, z, template.lightData()), false, Integer.MIN_VALUE, template);
  }

  private static EmptyTemplate buildEmptyTemplate(ServerLevel level, boolean fullSky) {
    int count = level.getSectionsCount();
    LevelChunkSection emptySection = new LevelChunkSection(level.palettedContainerFactory());
    LevelChunkSection[] sections = new LevelChunkSection[count];
    Arrays.fill(sections, emptySection);
    DataLayer[] blockLight = new DataLayer[count + 2];
    DataLayer[] skyLight = new DataLayer[count + 2];
    if (fullSky && level.dimensionType().hasSkyLight()) {
      Arrays.fill(skyLight, FULL_SKY_LIGHT);
    }
    ChunkData built = encode(level, 0, 0, sections, Map.of(), List.of(),
      skyLight, blockLight, true, false, Integer.MIN_VALUE);
    return new EmptyTemplate(level, built.packet(), PacketAccess.chunkData(built.packet()),
      PacketAccess.lightData(built.packet()), built.bytes(), built.signature());
  }

  private static ChunkData encode(ServerLevel level, int x, int z, LevelChunkSection[] sections,
    Map<Heightmap.Types, long[]> heights, List<EntityRecord> entities, DataLayer[] skyLight, DataLayer[] blockLight,
    boolean updates, boolean modified, int surfaceMaxY) {
    int sectionBytes = 0;
    for (LevelChunkSection section : sections) {
      sectionBytes += section.getSerializedSize();
    }
    if (sectionBytes > 2 * 1024 * 1024) {
      return null;
    }
    if (CHUNK_PACKET_DATA_CTOR != null && BLOCK_ENTITY_INFO_CTOR != null) {
      return encodeDirect(level, x, z, sections, sectionBytes, heights, entities, skyLight, blockLight, updates, modified, surfaceMaxY);
    }
    ByteBuf buffer = PooledByteBufAllocator.DEFAULT.directBuffer(Math.min(MAX_PACKET_BYTES, sectionBytes + 16384), MAX_PACKET_BYTES);
    try {
      RegistryFriendlyByteBuf output = new RegistryFriendlyByteBuf(buffer, level.registryAccess());
      output.writeInt(x);
      output.writeInt(z);
      writeHeightmaps(output, level, sections, heights);
      output.writeVarInt(sectionBytes);
      for (int i = 0; i < sections.length; i++) {
        sections[i].write(output, null, i);
      }
      writeBlockEntities(output, entities);
      int lightStart = output.writerIndex();
      writeLight(output, skyLight, blockLight);
      int bytes = buffer.readableBytes();
      var packet = ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(output);
      if (output.isReadable()) {
        throw new IllegalStateException("Chunk packet has " + output.readableBytes() + " trailing bytes of " + bytes);
      }
      packet.setReady(true);
      return updates ? snapshot(packet, buffer, lightStart, bytes, modified, surfaceMaxY)
        : new ChunkData(packet, bytes, null, null, null, modified, surfaceMaxY);
    } finally {
      buffer.release();
    }
  }

  private static ChunkData encodeDirect(ServerLevel level, int x, int z, LevelChunkSection[] sections, int sectionBytes,
    Map<Heightmap.Types, long[]> heights, List<EntityRecord> entities, DataLayer[] skyLight, DataLayer[] blockLight,
    boolean updates, boolean modified, int surfaceMaxY) {
    byte[] sectionBuf = new byte[sectionBytes];
    FriendlyByteBuf secOut = new FriendlyByteBuf(Unpooled.wrappedBuffer(sectionBuf).writerIndex(0));
    for (int i = 0; i < sections.length; i++) {
      sections[i].write(secOut, null, i);
    }
    Map<Heightmap.Types, long[]> hmMap = prepareHeightmaps(level, sections, heights);
    List<Object> beList;
    if (entities.isEmpty()) {
      beList = List.of();
    } else {
      beList = new ArrayList<>(entities.size());
      try {
        for (EntityRecord entity : entities) {
          BlockPos pos = entity.pos();
          byte packedXZ = (byte) (((pos.getX() & 15) << 4) | (pos.getZ() & 15));
          beList.add(BLOCK_ENTITY_INFO_CTOR.invoke(packedXZ, (short) pos.getY(), entity.type(),
            Optional.ofNullable(entity.updateTag())));
        }
      } catch (Throwable t) {
        throw new IllegalStateException("Failed to construct BlockEntityInfo", t);
      }
    }
    ClientboundLevelChunkPacketData chunkData;
    try {
      chunkData = (ClientboundLevelChunkPacketData) CHUNK_PACKET_DATA_CTOR.invoke(hmMap, sectionBuf, beList);
    } catch (Throwable t) {
      throw new IllegalStateException("Failed to construct ClientboundLevelChunkPacketData", t);
    }
    BitSet skyMask = new BitSet();
    BitSet blockMask = new BitSet();
    BitSet emptySky = new BitSet();
    BitSet emptyBlock = new BitSet();
    List<byte[]> skyUpdates = lightUpdates(skyLight, skyMask, emptySky);
    List<byte[]> blockUpdates = lightUpdates(blockLight, blockMask, emptyBlock);
    ClientboundLightUpdatePacketData lightData = new ClientboundLightUpdatePacketData(
      skyMask, blockMask, emptySky, emptyBlock, skyUpdates, blockUpdates);
    ClientboundLevelChunkWithLightPacket packet = new ClientboundLevelChunkWithLightPacket(x, z, chunkData, lightData);
    packet.setReady(true);

    int lightBytes = lightByteSize(skyMask, blockMask, emptySky, emptyBlock, skyUpdates, blockUpdates);
    int bytes = 8 + heightmapByteSize(hmMap) + VarInt.getByteSize(sectionBytes) + sectionBytes
      + blockEntityByteSize(entities) + lightBytes;
    if (bytes > MAX_PACKET_BYTES) {
      return null;
    }
    if (!updates) {
      return new ChunkData(packet, bytes, null, null, null, modified, surfaceMaxY);
    }
    ChunkData.Signature sig = signatureDirect(x, z, sectionBuf, hmMap, entities, skyMask, blockMask,
      emptySky, emptyBlock, skyUpdates, blockUpdates, lightBytes);
    return new ChunkData(packet, bytes, null, sig, LightPacketAccess.packet(x, z, lightData), modified, surfaceMaxY);
  }

  private static Map<Heightmap.Types, long[]> prepareHeightmaps(ServerLevel level, LevelChunkSection[] sections,
    Map<Heightmap.Types, long[]> stored) {
    Map<Heightmap.Types, long[]> maps = new EnumMap<>(Heightmap.Types.class);
    int bits = Mth.ceillog2(level.getHeight() + 1);
    int expectedLength = (256 + (64 / bits) - 1) / (64 / bits);
    for (Heightmap.Types type : Heightmap.Types.values()) {
      if (!type.sendToClient()) {
        continue;
      }
      long[] heights = stored.get(type);
      if (heights == null || heights.length != expectedLength) {
        SimpleBitStorage rebuilt = new SimpleBitStorage(bits, 256);
        for (int z = 0; z < 16; z++) {
          for (int x = 0; x < 16; x++) {
            for (int y = level.getHeight() - 1; y >= 0; y--) {
              if (type.isOpaque().test(sections[y >> 4].getBlockState(x, y & 15, z))) {
                rebuilt.set((z << 4) | x, y + 1);
                break;
              }
            }
          }
        }
        heights = rebuilt.getRaw();
      }
      maps.put(type, heights);
    }
    return maps;
  }

  private static int heightmapByteSize(Map<Heightmap.Types, long[]> maps) {
    int size = VarInt.getByteSize(maps.size());
    for (long[] arr : maps.values()) {
      size += 1 + VarInt.getByteSize(arr.length) + (arr.length << 3);
    }
    return size;
  }

  private static int blockEntityByteSize(List<EntityRecord> entities) {
    int size = VarInt.getByteSize(entities.size());
    for (EntityRecord e : entities) {
      size += 4 + (e.updateTag() == null ? 1 : 64);
    }
    return size;
  }

  private static int bitSetByteSize(BitSet bs) {
    int longs = (bs.length() + 63) >>> 6;
    return VarInt.getByteSize(longs) + (longs << 3);
  }

  private static int lightByteSize(BitSet skyMask, BitSet blockMask, BitSet emptySky, BitSet emptyBlock,
    List<byte[]> skyUpdates, List<byte[]> blockUpdates) {
    int size = bitSetByteSize(skyMask) + bitSetByteSize(blockMask) + bitSetByteSize(emptySky) + bitSetByteSize(emptyBlock)
      + VarInt.getByteSize(skyUpdates.size()) + VarInt.getByteSize(blockUpdates.size());
    for (byte[] arr : skyUpdates) {
      size += VarInt.getByteSize(arr.length) + arr.length;
    }
    for (byte[] arr : blockUpdates) {
      size += VarInt.getByteSize(arr.length) + arr.length;
    }
    return size;
  }

  private static ChunkData.Signature signatureDirect(int x, int z, byte[] sectionBuf, Map<Heightmap.Types, long[]> hmMap,
    List<EntityRecord> entities, BitSet skyMask, BitSet blockMask, BitSet emptySky, BitSet emptyBlock,
    List<byte[]> skyUpdates, List<byte[]> blockUpdates, int lightBytes) {
    long[] t = murmur128Array(sectionBuf, ((long) x << 32) ^ (z & 0xffffffffL));
    long t1 = t[0], t2 = t[1];
    for (var entry : hmMap.entrySet()) {
      t1 ^= fmix64(entry.getKey().ordinal() + 1L);
      long[] arr = entry.getValue();
      for (long v : arr) {
        t1 = Long.rotateLeft(t1 ^ (v * HASH_C1), 27) * 5 + 0x52dce729L;
      }
    }
    for (EntityRecord e : entities) {
      t2 ^= fmix64(e.pos().asLong() ^ System.identityHashCode(e.type()));
      if (e.updateTag() != null) {
        t2 ^= fmix64(e.updateTag().hashCode());
      }
    }
    long l1 = fmix64(skyMask.hashCode() ^ ((long) blockMask.hashCode() << 32));
    long l2 = fmix64(emptySky.hashCode() ^ ((long) emptyBlock.hashCode() << 32));
    for (byte[] arr : skyUpdates) {
      long[] h = murmur128Array(arr, l1);
      l1 = h[0];
      l2 ^= h[1];
    }
    for (byte[] arr : blockUpdates) {
      long[] h = murmur128Array(arr, l2);
      l1 ^= h[0];
      l2 = h[1];
    }
    return new ChunkData.Signature(t1, t2, l1, l2, lightBytes);
  }

  private static long[] murmur128Array(byte[] data, long seed) {
    int length = data.length;
    long t1 = seed;
    long t2 = seed;
    int blocks = length >>> 4;
    for (int i = 0; i < blocks; i++) {
      int idx = i << 4;
      long k1 = (long) LONG_LE.get(data, idx);
      long k2 = (long) LONG_LE.get(data, idx + 8);
      k1 *= HASH_C1;
      k1 = Long.rotateLeft(k1, 31);
      k1 *= HASH_C2;
      t1 ^= k1;
      t1 = Long.rotateLeft(t1, 27);
      t1 += t2;
      t1 = t1 * 5 + 0x52dce729L;

      k2 *= HASH_C2;
      k2 = Long.rotateLeft(k2, 33);
      k2 *= HASH_C1;
      t2 ^= k2;
      t2 = Long.rotateLeft(t2, 31);
      t2 += t1;
      t2 = t2 * 5 + 0x38495ab5L;
    }
    int tail = blocks << 4;
    long tk1 = 0L;
    long tk2 = 0L;
    switch (length & 15) {
      case 15: tk2 ^= ((long) data[tail + 14] & 0xffL) << 48;
      case 14: tk2 ^= ((long) data[tail + 13] & 0xffL) << 40;
      case 13: tk2 ^= ((long) data[tail + 12] & 0xffL) << 32;
      case 12: tk2 ^= ((long) data[tail + 11] & 0xffL) << 24;
      case 11: tk2 ^= ((long) data[tail + 10] & 0xffL) << 16;
      case 10: tk2 ^= ((long) data[tail + 9] & 0xffL) << 8;
      case 9:  tk2 ^= ((long) data[tail + 8] & 0xffL);
               tk2 *= HASH_C2;
               tk2 = Long.rotateLeft(tk2, 33);
               tk2 *= HASH_C1;
               t2 ^= tk2;
      case 8:  tk1 ^= ((long) data[tail + 7] & 0xffL) << 56;
      case 7:  tk1 ^= ((long) data[tail + 6] & 0xffL) << 48;
      case 6:  tk1 ^= ((long) data[tail + 5] & 0xffL) << 40;
      case 5:  tk1 ^= ((long) data[tail + 4] & 0xffL) << 32;
      case 4:  tk1 ^= ((long) data[tail + 3] & 0xffL) << 24;
      case 3:  tk1 ^= ((long) data[tail + 2] & 0xffL) << 16;
      case 2:  tk1 ^= ((long) data[tail + 1] & 0xffL) << 8;
      case 1:  tk1 ^= ((long) data[tail] & 0xffL);
               tk1 *= HASH_C1;
               tk1 = Long.rotateLeft(tk1, 31);
               tk1 *= HASH_C2;
               t1 ^= tk1;
    }
    t1 ^= length;
    t2 ^= length;
    t1 += t2;
    t2 += t1;
    t1 = fmix64(t1);
    t2 = fmix64(t2);
    t1 += t2;
    t2 += t1;
    return new long[]{t1, t2};
  }

  private static ChunkData snapshot(ClientboundLevelChunkWithLightPacket packet, ByteBuf buffer, int lightStart, int bytes,
    boolean modified, int surfaceMaxY) {
    int lightBytes = bytes - lightStart;
    var signature = signature(buffer, 0, lightStart, lightBytes);
    long key = PacketAccess.chunkKey(packet);
    return new ChunkData(packet, bytes, null, signature,
      LightPacketAccess.packet(ChunkPos.getX(key), ChunkPos.getZ(key), PacketAccess.lightData(packet)),
      modified, surfaceMaxY);
  }

  private static ChunkData.Signature signature(ByteBuf buffer, int payloadStart, int lightStart, int lightBytes) {
    int terrainBytes = lightStart - payloadStart;
    long[] terrain = murmur128(buffer, payloadStart, terrainBytes);
    long[] light = murmur128(buffer, lightStart, lightBytes);
    return new ChunkData.Signature(terrain[0], terrain[1], light[0], light[1], lightBytes);
  }

  private static long[] murmur128(ByteBuf buffer, int offset, int length) {
    // Compute 128-bit MurmurHash3 directly over the ByteBuf without allocations or SHA-256 overhead.
    long t1 = 0L;
    long t2 = 0L;
    int tBlocks = length >>> 4;
    for (int i = 0; i < tBlocks; i++) {
      int idx = offset + (i << 4);
      long k1 = buffer.getLongLE(idx);
      long k2 = buffer.getLongLE(idx + 8);
      k1 *= HASH_C1;
      k1 = Long.rotateLeft(k1, 31);
      k1 *= HASH_C2;
      t1 ^= k1;
      t1 = Long.rotateLeft(t1, 27);
      t1 += t2;
      t1 = t1 * 5 + 0x52dce729L;

      k2 *= HASH_C2;
      k2 = Long.rotateLeft(k2, 33);
      k2 *= HASH_C1;
      t2 ^= k2;
      t2 = Long.rotateLeft(t2, 31);
      t2 += t1;
      t2 = t2 * 5 + 0x38495ab5L;
    }
    int tTail = offset + (tBlocks << 4);
    long tk1 = 0L;
    long tk2 = 0L;
    switch (length & 15) {
      case 15: tk2 ^= ((long) buffer.getByte(tTail + 14) & 0xffL) << 48;
      case 14: tk2 ^= ((long) buffer.getByte(tTail + 13) & 0xffL) << 40;
      case 13: tk2 ^= ((long) buffer.getByte(tTail + 12) & 0xffL) << 32;
      case 12: tk2 ^= ((long) buffer.getByte(tTail + 11) & 0xffL) << 24;
      case 11: tk2 ^= ((long) buffer.getByte(tTail + 10) & 0xffL) << 16;
      case 10: tk2 ^= ((long) buffer.getByte(tTail + 9) & 0xffL) << 8;
      case 9:  tk2 ^= ((long) buffer.getByte(tTail + 8) & 0xffL);
               tk2 *= HASH_C2;
               tk2 = Long.rotateLeft(tk2, 33);
               tk2 *= HASH_C1;
               t2 ^= tk2;
      case 8:  tk1 ^= ((long) buffer.getByte(tTail + 7) & 0xffL) << 56;
      case 7:  tk1 ^= ((long) buffer.getByte(tTail + 6) & 0xffL) << 48;
      case 6:  tk1 ^= ((long) buffer.getByte(tTail + 5) & 0xffL) << 40;
      case 5:  tk1 ^= ((long) buffer.getByte(tTail + 4) & 0xffL) << 32;
      case 4:  tk1 ^= ((long) buffer.getByte(tTail + 3) & 0xffL) << 24;
      case 3:  tk1 ^= ((long) buffer.getByte(tTail + 2) & 0xffL) << 16;
      case 2:  tk1 ^= ((long) buffer.getByte(tTail + 1) & 0xffL) << 8;
      case 1:  tk1 ^= ((long) buffer.getByte(tTail) & 0xffL);
               tk1 *= HASH_C1;
               tk1 = Long.rotateLeft(tk1, 31);
               tk1 *= HASH_C2;
               t1 ^= tk1;
    }
    t1 ^= length;
    t2 ^= length;
    t1 += t2;
    t2 += t1;
    t1 = fmix64(t1);
    t2 = fmix64(t2);
    t1 += t2;
    t2 += t1;
    return new long[]{t1, t2};
  }

  private static long fmix64(long k) {
    k ^= k >>> 33;
    k *= 0xff51afd7ed558ccdL;
    k ^= k >>> 33;
    k *= 0xc4ceb9fe1a85ec53L;
    k ^= k >>> 33;
    return k;
  }

  private static DataLayer light(DataLayer data, int state) {
    return switch (state) {
      case STARLIGHT_STATE_NULL, STARLIGHT_STATE_HIDDEN -> null;
      case STARLIGHT_STATE_UNINIT -> EMPTY_LIGHT;
      case STARLIGHT_STATE_INIT -> data != null ? data
        : new SWMRNibbleArray(null, state).toVanillaNibble();
      default -> state < 0 ? null : new SWMRNibbleArray(data == null ? null : data.getData(), state).toVanillaNibble();
    };
  }

  private static void writeHeightmaps(RegistryFriendlyByteBuf output, ServerLevel level,
    LevelChunkSection[] sections, Map<Heightmap.Types, long[]> stored) {
    Map<Heightmap.Types, long[]> maps = new EnumMap<>(Heightmap.Types.class);
    int bits = Mth.ceillog2(level.getHeight() + 1);
    int expectedLength = (256 + (64 / bits) - 1) / (64 / bits);
    for (Heightmap.Types type : Heightmap.Types.values()) {
      if (!type.sendToClient()) {
        continue;
      }
      long[] heights = stored.get(type);
      if (heights == null || heights.length != expectedLength) {
        SimpleBitStorage rebuilt = new SimpleBitStorage(bits, 256);
        for (int z = 0; z < 16; z++) {
          for (int x = 0; x < 16; x++) {
            for (int y = level.getHeight() - 1; y >= 0; y--) {
              if (type.isOpaque().test(sections[y >> 4].getBlockState(x, y & 15, z))) {
                rebuilt.set((z << 4) | x, y + 1);
                break;
              }
            }
          }
        }
        heights = rebuilt.getRaw();
      }
      maps.put(type, heights);
    }
    output.writeVarInt(maps.size());
    maps.forEach((type, heights) -> {
      Heightmap.Types.STREAM_CODEC.encode(output, type);
      ByteBufCodecs.LONG_ARRAY.encode(output, heights);
    });
  }


  private static boolean extractSectionsDirect(ServerLevel level, CompoundTag tag, LevelChunkSection[] sections,
    DataLayer[] skyLight, DataLayer[] blockLight, boolean starlight, int minSection, int count) {
    PalettedContainerFactory factory = level.palettedContainerFactory();
    Registry<Biome> biomeRegistry = level.registryAccess().lookupOrThrow(Registries.BIOME);
    ConcurrentHashMap<String, Holder<Biome>> biomeCache = BIOME_HOLDER_CACHES.computeIfAbsent(
      biomeRegistry, ignored -> new ConcurrentHashMap<>(64));
    boolean hasSky = level.dimensionType().hasSkyLight();
    ListTag sectionTags = tag.getListOrEmpty("sections");
    boolean nonEmpty = false;
    for (int idx = 0, len = sectionTags.size(); idx < len; idx++) {
      var opt = sectionTags.getCompound(idx);
      if (opt.isEmpty()) {
        continue;
      }
      CompoundTag sectionTag = opt.get();
      byte sectionY = sectionTag.getByteOr("Y", Byte.MIN_VALUE);
      if (sectionY == Byte.MIN_VALUE && !sectionTag.contains("Y")) {
        continue;
      }
      int i = sectionY - minSection;
      if (i >= 0 && i < count) {
        PalettedContainer<BlockState> blocks = sectionTag.get("block_states") instanceof CompoundTag blocksTag
          ? parseBlockStatesFast(blocksTag, factory)
          : factory.createForBlockStates();
        PalettedContainer<Holder<Biome>> biomes = sectionTag.get("biomes") instanceof CompoundTag biomesTag
          ? parseBiomesFast(biomesTag, factory, biomeRegistry, biomeCache)
          : factory.createForBiomes();
        LevelChunkSection section = new LevelChunkSection(blocks, biomes);
        sections[i] = section;
        if (!section.hasOnlyAir()) {
          nonEmpty = true;
        }
      }
      if (i < -1 || i > count) {
        continue;
      }
      DataLayer blockData = sectionTag.get("BlockLight") instanceof ByteArrayTag bt ? new DataLayer(bt.getAsByteArray()) : null;
      DataLayer skyData = hasSky && sectionTag.get("SkyLight") instanceof ByteArrayTag st ? new DataLayer(st.getAsByteArray()) : null;
      if (starlight) {
        if (hasSky) {
          skyLight[i + 1] = light(skyData, sectionTag.getIntOr(SaveUtil.SKYLIGHT_STATE_TAG, -1));
        }
        blockLight[i + 1] = light(blockData, sectionTag.getIntOr(SaveUtil.BLOCKLIGHT_STATE_TAG, -1));
      } else {
        if (hasSky) {
          skyLight[i + 1] = skyData;
        }
        blockLight[i + 1] = blockData;
      }
    }
    return nonEmpty;
  }

  private static PalettedContainer<BlockState> parseBlockStatesFast(CompoundTag blocksTag,
    PalettedContainerFactory factory) {
    if (blocksTag.get("palette") instanceof ListTag paletteTag) {
      int size = paletteTag.size();
      if (size == 1 && !blocksTag.contains("data")) {
        BlockState state = parseBlockStateTag(paletteTag.getCompound(0).orElse(null));
        if (state != null) {
          return new PalettedContainer<>(state, factory.blockStatesStrategy());
        }
      } else if (size > 1 && blocksTag.get("data") instanceof LongArrayTag dataTag) {
        List<BlockState> entries = new ArrayList<>(size);
        boolean ok = true;
        for (int i = 0; i < size; i++) {
          BlockState state = parseBlockStateTag(paletteTag.getCompound(i).orElse(null));
          if (state == null) {
            ok = false;
            break;
          }
          entries.add(state);
        }
        if (ok) {
          var packed = new PalettedContainerRO.PackedData<>(entries, Optional.of(Arrays.stream(dataTag.getAsLongArray())));
          var result = PalettedContainer.unpack(factory.blockStatesStrategy(), packed, factory.defaultBlockState(), null);
          if (result.isSuccess()) {
            return result.getOrThrow();
          }
        }
      }
    }
    return factory.blockStatesContainerCodec().parse(NbtOps.INSTANCE, blocksTag).getOrThrow();
  }

  private static BlockState parseBlockStateTag(CompoundTag entry) {
    if (entry == null) {
      return null;
    }
    String name = entry.getStringOr("Name", "");
    if (name.isEmpty()) {
      return null;
    }
    var propsTag = entry.get("Properties");
    if (propsTag == null) {
      return resolveSimpleBlockState(name);
    }
    if (!(propsTag instanceof CompoundTag props)) {
      return null;
    }
    BlockState state = resolveSimpleBlockState(name);
    if (state == null) {
      return null;
    }
    if (props.isEmpty()) {
      return state;
    }
    StateDefinition<Block, BlockState> def = state.getBlock().getStateDefinition();
    for (String key : props.keySet()) {
      Property<?> prop = def.getProperty(key);
      if (prop == null) {
        return null;
      }
      String val = props.getStringOr(key, null);
      if (val == null) {
        return null;
      }
      state = applyProperty(state, prop, val);
      if (state == null) {
        return null;
      }
    }
    return state;
  }

  private static BlockState resolveSimpleBlockState(String name) {
    BlockState cached = SIMPLE_BLOCK_STATES.get(name);
    if (cached != null) {
      return cached;
    }
    Identifier id = Identifier.tryParse(name);
    if (id == null) {
      return null;
    }
    var opt = BuiltInRegistries.BLOCK.getOptional(id);
    if (opt.isEmpty()) {
      return null;
    }
    BlockState state = opt.get().defaultBlockState();
    SIMPLE_BLOCK_STATES.put(name, state);
    return state;
  }

  @SuppressWarnings({"unchecked", "rawtypes"})
  private static BlockState applyProperty(BlockState state, Property prop, String rawValue) {
    var parsed = prop.getValue(rawValue);
    return parsed.isPresent() ? state.setValue(prop, (Comparable) parsed.get()) : null;
  }

  private static PalettedContainer<Holder<Biome>> parseBiomesFast(CompoundTag biomesTag,
    PalettedContainerFactory factory, Registry<Biome> biomeRegistry, ConcurrentHashMap<String, Holder<Biome>> cache) {
    if (biomesTag.get("palette") instanceof ListTag paletteTag) {
      int size = paletteTag.size();
      if (size == 1 && !biomesTag.contains("data")) {
        Holder<Biome> holder = resolveBiomeHolder(paletteTag.getString(0).orElse(""), biomeRegistry, cache);
        if (holder != null) {
          return new PalettedContainer<>(holder, factory.biomeStrategy());
        }
      } else if (size > 1 && biomesTag.get("data") instanceof LongArrayTag dataTag) {
        List<Holder<Biome>> entries = new ArrayList<>(size);
        boolean ok = true;
        for (int i = 0; i < size; i++) {
          Holder<Biome> holder = resolveBiomeHolder(paletteTag.getString(i).orElse(""), biomeRegistry, cache);
          if (holder == null) {
            ok = false;
            break;
          }
          entries.add(holder);
        }
        if (ok) {
          var packed = new PalettedContainerRO.PackedData<>(entries, Optional.of(Arrays.stream(dataTag.getAsLongArray())));
          var result = PalettedContainer.unpack(factory.biomeStrategy(), packed, factory.defaultBiome(), null);
          if (result.isSuccess()) {
            return result.getOrThrow();
          }
        }
      }
    }
    return factory.biomeContainerRWCodec().parse(NbtOps.INSTANCE, biomesTag).getOrThrow();
  }

  private static Holder<Biome> resolveBiomeHolder(String name, Registry<Biome> biomeRegistry,
    ConcurrentHashMap<String, Holder<Biome>> cache) {
    if (name.isEmpty()) {
      return null;
    }
    Holder<Biome> cached = cache.get(name);
    if (cached != null) {
      return cached;
    }
    Identifier id = Identifier.tryParse(name);
    if (id == null) {
      return null;
    }
    var opt = biomeRegistry.get(id);
    if (opt.isEmpty()) {
      return null;
    }
    Holder<Biome> holder = opt.get();
    cache.put(name, holder);
    return holder;
  }

  private static Map<Heightmap.Types, long[]> extractHeightmapsDirect(CompoundTag tag) {
    CompoundTag heightmaps = tag.getCompoundOrEmpty("Heightmaps");
    if (heightmaps.isEmpty()) {
      return Map.of();
    }
    Map<Heightmap.Types, long[]> out = new EnumMap<>(Heightmap.Types.class);
    for (Heightmap.Types type : Heightmap.Types.values()) {
      if (type.sendToClient() && heightmaps.get(type.getSerializationKey()) instanceof LongArrayTag arr) {
        out.put(type, arr.getAsLongArray());
      }
    }
    return out;
  }

  private static List<EntityRecord> diskBlockEntitiesDirect(ServerLevel level, int chunkX, int chunkZ, ListTag blockEntities,
    LevelChunkSection[] sections, ChunkShell.Result shellResult, boolean stripContainers, boolean[] stripped) {
    if (blockEntities == null || blockEntities.isEmpty()) {
      return List.of();
    }
    BeRules rules = beRules();
    Map<String, BeRule> rulesByName = rules.byName();
    Reference2ByteOpenHashMap<BlockEntityType<?>> flagsByType = rules.byType();
    int minSection = level.getMinSectionY();
    List<EntityRecord> entities = new ArrayList<>();
    for (int idx = 0, len = blockEntities.size(); idx < len; idx++) {
      var opt = blockEntities.getCompound(idx);
      if (opt.isEmpty()) {
        continue;
      }
      CompoundTag beTag = opt.get();
      BeRule rule = rulesByName.get(beTag.getStringOr("id", ""));
      if (rule != null && stripContainers && (rule.flags() & BE_FLAG_LOGIC) != 0) {
        stripped[0] = true;
        continue;
      }
      int bx = beTag.getIntOr("x", Integer.MIN_VALUE);
      int by = beTag.getIntOr("y", Integer.MIN_VALUE);
      int bz = beTag.getIntOr("z", Integer.MIN_VALUE);
      int sectionIndex = (by >> 4) - minSection;
      if (sectionIndex < 0 || sectionIndex >= sections.length
        || (bx >> 4) != chunkX || (bz >> 4) != chunkZ) {
        continue;
      }
      if (!shellResult.keepBlock(bx, by, bz)) {
        stripped[0] = true;
        continue;
      }
      var state = sections[sectionIndex].getBlockState(bx & 15, by & 15, bz & 15);
      if (!state.hasBlockEntity()) {
        continue;
      }
      if (rule != null && (rule.flags() & BE_FLAG_NO_TAG) != 0) {
        if (rule.type().isValid(state)) {
          entities.add(new EntityRecord(new BlockPos(bx, by, bz), rule.type(), null));
        }
        continue;
      }
      BlockPos pos = new BlockPos(bx, by, bz);
      BlockEntity entity = BlockEntityAccess.load(pos, state, beTag, level.registryAccess());
      if (entity != null && entity.isValidBlockState(state)) {
        BlockEntityType<?> loadedType = entity.getType();
        byte loadedFlags = flagsByType.getByte(loadedType);
        if (stripContainers && (loadedFlags & BE_FLAG_LOGIC) != 0) {
          stripped[0] = true;
          continue;
        }
        if ((loadedFlags & BE_FLAG_NO_TAG) != 0) {
          entities.add(new EntityRecord(pos, loadedType, null));
          continue;
        }
        CompoundTag update = entity.sanitizeSentNbt(BlockEntityAccess.updateTag(entity, level.registryAccess()));
        entities.add(new EntityRecord(pos, loadedType, update.isEmpty() ? null : update));
      }
    }
    return entities;
  }

  private static List<EntityRecord> diskBlockEntities(ServerLevel level, SerializableChunkData data,
    LevelChunkSection[] sections, ChunkShell.Result shellResult, boolean stripContainers, boolean[] stripped) {
    List<CompoundTag> list = data.blockEntities();
    if (list.isEmpty()) {
      return List.of();
    }
    BeRules rules = beRules();
    Map<String, BeRule> rulesByName = rules.byName();
    Reference2ByteOpenHashMap<BlockEntityType<?>> flagsByType = rules.byType();
    int chunkX = PacketAccess.x(data.chunkPos());
    int chunkZ = PacketAccess.z(data.chunkPos());
    int minSection = level.getMinSectionY();
    List<EntityRecord> entities = new ArrayList<>();
    for (CompoundTag tag : list) {
      BeRule rule = rulesByName.get(tag.getStringOr("id", ""));
      if (rule != null && stripContainers && (rule.flags() & BE_FLAG_LOGIC) != 0) {
        stripped[0] = true;
        continue;
      }
      int bx = tag.getIntOr("x", Integer.MIN_VALUE);
      int by = tag.getIntOr("y", Integer.MIN_VALUE);
      int bz = tag.getIntOr("z", Integer.MIN_VALUE);
      int sectionIndex = (by >> 4) - minSection;
      if (sectionIndex < 0 || sectionIndex >= sections.length
        || (bx >> 4) != chunkX || (bz >> 4) != chunkZ) {
        continue;
      }
      if (!shellResult.keepBlock(bx, by, bz)) {
        stripped[0] = true;
        continue;
      }
      var state = sections[sectionIndex].getBlockState(bx & 15, by & 15, bz & 15);
      if (!state.hasBlockEntity()) {
        continue;
      }
      if (rule != null && (rule.flags() & BE_FLAG_NO_TAG) != 0) {
        if (rule.type().isValid(state)) {
          entities.add(new EntityRecord(new BlockPos(bx, by, bz), rule.type(), null));
        }
        continue;
      }
      BlockPos pos = new BlockPos(bx, by, bz);
      BlockEntity entity = BlockEntityAccess.load(pos, state, tag, level.registryAccess());
      if (entity != null && entity.isValidBlockState(state)) {
        BlockEntityType<?> loadedType = entity.getType();
        byte loadedFlags = flagsByType.getByte(loadedType);
        if (stripContainers && (loadedFlags & BE_FLAG_LOGIC) != 0) {
          stripped[0] = true;
          continue;
        }
        if ((loadedFlags & BE_FLAG_NO_TAG) != 0) {
          entities.add(new EntityRecord(pos, loadedType, null));
          continue;
        }
        CompoundTag update = entity.sanitizeSentNbt(BlockEntityAccess.updateTag(entity, level.registryAccess()));
        entities.add(new EntityRecord(pos, loadedType, update.isEmpty() ? null : update));
      }
    }
    return entities;
  }

  private static void writeBlockEntities(RegistryFriendlyByteBuf output, List<EntityRecord> entities) {
    output.writeVarInt(entities.size());
    for (EntityRecord entity : entities) {
      BlockPos pos = entity.pos();
      output.writeByte(((pos.getX() & 15) << 4) | (pos.getZ() & 15));
      output.writeShort(pos.getY());
      ByteBufCodecs.registry(Registries.BLOCK_ENTITY_TYPE).encode(output, entity.type());
      ByteBufCodecs.OPTIONAL_COMPOUND_TAG.encode(output, Optional.ofNullable(entity.updateTag()));
    }
  }

  private static void writeLight(RegistryFriendlyByteBuf output, DataLayer[] sky, DataLayer[] block) {
    BitSet skyMask = new BitSet();
    BitSet blockMask = new BitSet();
    BitSet emptySky = new BitSet();
    BitSet emptyBlock = new BitSet();
    List<byte[]> skyUpdates = lightUpdates(sky, skyMask, emptySky);
    List<byte[]> blockUpdates = lightUpdates(block, blockMask, emptyBlock);
    LightPacketAccess.write(output, skyMask, blockMask, emptySky, emptyBlock, skyUpdates, blockUpdates);
  }

  private static List<byte[]> lightUpdates(DataLayer[] layers, BitSet mask, BitSet empty) {
    List<byte[]> updates = new ArrayList<>();
    for (int i = 0; i < layers.length; i++) {
      DataLayer layer = layers[i];
      if (layer != null) {
        if (layer.isEmpty()) {
          empty.set(i);
        } else {
          mask.set(i);
          updates.add(layer.getData());
        }
      }
    }
    return updates;
  }
}
