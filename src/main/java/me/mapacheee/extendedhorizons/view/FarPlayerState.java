package me.mapacheee.extendedhorizons.view;

import me.mapacheee.extendedhorizons.compat.PacketAccess;
import com.mojang.datafixers.util.Pair;
import me.mapacheee.extendedhorizons.config.Config;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.syncher.EntityDataAccessor;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Avatar;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.SwingAnimation;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

final class FarPlayerState {

  private static final EquipmentSlot[] EQUIPMENT = {EquipmentSlot.MAINHAND, EquipmentSlot.OFFHAND,
    EquipmentSlot.FEET, EquipmentSlot.LEGS, EquipmentSlot.CHEST, EquipmentSlot.HEAD, EquipmentSlot.BODY};
  private static final double POS_DEADBAND_SQ = 0.25 * 0.25;
  private static final int ANGLE_DEADBAND = 4;

  private final Player player;
  private final UUID uuid;
  private final FarPlayerIndex index;
  private final Config.FarPlayers settings;
  private final long[] slotHashes = new long[EQUIPMENT.length];
  private FarPlayerIndex.Cell cell;
  private volatile Snapshot snapshot;
  private volatile long generation;
  private boolean closed;
  private int replicaId;
  private Swing swing;

  FarPlayerState(Player player, FarPlayerIndex index, Config.FarPlayers settings) {
    this.player = player;
    this.uuid = player.getUniqueId();
    this.index = index;
    this.settings = settings;
  }

  Player player() {
    return this.player;
  }

  Snapshot snapshot() {
    return this.snapshot;
  }

  synchronized void capture(Location location, boolean worldEnabled) {
    this.capture(location, worldEnabled, true);
  }

  synchronized void capture(Location location, boolean worldEnabled, boolean sampleSlow) {
    if (this.closed) {
      return;
    }
    var entity = ((CraftPlayer) this.player).getHandle();
    if (!worldEnabled || this.player.getGameMode() == GameMode.SPECTATOR || entity.isRemoved()
      || !entity.isAlive() || !entity.visibleByDefault || entity.isInvisible()) {
      if (this.snapshot != null) {
        this.reset();
      }
      return;
    }
    World world = location.getWorld();
    int x = location.getBlockX() >> 4;
    int z = location.getBlockZ() >> 4;
    if (this.replicaId == 0) {
      this.replicaId = FarPlayerPackets.nextEntityId(world);
    }
    Snapshot previous = this.snapshot;
    var data = entity.getEntityData();
    byte flags = data.get(Metadata.FLAGS);
    byte hand = data.get(Metadata.HAND);
    Pose pose = data.get(Metadata.POSE);
    byte skinParts = previous == null || sampleSlow ? data.get(Avatar.DATA_PLAYER_MODE_CUSTOMISATION) : previous.skinParts();

    var equipment = previous == null ? List.<Pair<EquipmentSlot, ItemStack>>of() : previous.equipment();
    if (this.settings.equipment() && (previous == null || sampleSlow)) {
      ArrayList<Pair<EquipmentSlot, ItemStack>> changes = null;
      for (int i = 0; i < EQUIPMENT.length; i++) {
        EquipmentSlot slot = EQUIPMENT[i];
        ItemStack current = entity.getItemBySlot(slot);
        long hash = FarPlayerPackets.visualHash(current);
        if (equipment.isEmpty() || this.slotHashes[i] != hash) {
          this.slotHashes[i] = hash;
          if (changes == null) {
            changes = new ArrayList<>(equipment);
          }
          var item = Pair.of(slot, FarPlayerPackets.stripVisual(current));
          if (equipment.isEmpty()) {
            changes.add(item);
          } else {
            changes.set(i, item);
          }
        }
      }
      if (changes != null) {
        equipment = List.copyOf(changes);
      }
    }

    double px = location.getX();
    double py = location.getY();
    double pz = location.getZ();
    float yaw = entity.getYRot();
    float pitch = entity.getXRot();
    float headYaw = entity.getYHeadRot();
    boolean onGround = entity.onGround();
    long chunk = PacketAccess.chunkKey(x, z);

    if (previous != null && previous.world() == world && previous.chunk() == chunk
      && previous.onGround() == onGround && previous.flags() == flags && previous.hand() == hand
      && previous.skinParts() == skinParts && previous.pose() == pose
      && previous.equipment() == equipment && previous.swing() == this.swing) {
      double dx = px - previous.x();
      double dy = py - previous.y();
      double dz = pz - previous.z();
      if (dx * dx + dy * dy + dz * dz < POS_DEADBAND_SQ
        && angleDelta(yaw, previous.yaw()) < ANGLE_DEADBAND
        && angleDelta(pitch, previous.pitch()) < ANGLE_DEADBAND
        && angleDelta(headYaw, previous.headYaw()) < ANGLE_DEADBAND) {
        return;
      }
    }

    ClientboundSetEntityDataPacket metaPacket;
    if (previous != null && previous.flags() == flags && previous.hand() == hand
      && previous.skinParts() == skinParts && previous.pose() == pose) {
      metaPacket = previous.metaPacket();
    } else {
      metaPacket = new ClientboundSetEntityDataPacket(this.replicaId, List.of(
        SynchedEntityData.DataValue.create(Metadata.FLAGS, flags),
        SynchedEntityData.DataValue.create(Metadata.HAND, hand),
        SynchedEntityData.DataValue.create(Avatar.DATA_PLAYER_MODE_CUSTOMISATION, skinParts),
        SynchedEntityData.DataValue.create(Metadata.POSE, pose)));
    }
    byte packedHeadYaw = Mth.packDegrees(headYaw);
    ClientboundRotateHeadPacket headPacket = previous != null && previous.packedHeadYaw() == packedHeadYaw
      ? previous.headPacket()
      : FarPlayerPackets.rotateHead(this.replicaId, packedHeadYaw);

    this.snapshot = new Snapshot(this, this.generation, this.uuid, this.replicaId, entity.getId(), world,
      chunk, px, py, pz, yaw, pitch, headYaw, packedHeadYaw, onGround, flags, hand, skinParts, pose,
      equipment, this.swing, metaPacket, headPacket);
    var nextCell = this.index.cell(world, x, z);
    if (!nextCell.equals(this.cell)) {
      this.index.move(this, this.cell, nextCell);
      this.cell = nextCell;
    }
  }

  private static int angleDelta(float a, float b) {
    int d = Math.abs(Mth.packDegrees(a) - Mth.packDegrees(b)) & 0xFF;
    return d > 128 ? 256 - d : d;
  }

  synchronized void swing(InteractionHand hand) {
    if (!this.closed && this.settings.actions()) {
      var animation = FarPlayerPackets.animation(((CraftPlayer) this.player).getHandle().getItemInHand(hand));
      this.swing = new Swing(hand, animation, System.nanoTime());
    }
  }

  synchronized void reset() {
    this.generation++;
    this.snapshot = null;
    this.swing = null;
    this.index.move(this, this.cell, null);
    this.cell = null;
  }

  synchronized void close() {
    this.closed = true;
    this.reset();
  }

  record Snapshot(FarPlayerState owner, long generation, UUID uuid, int id, int nativeId, World world,
    long chunk, double x, double y, double z, float yaw, float pitch, float headYaw, byte packedHeadYaw,
    boolean onGround, byte flags, byte hand, byte skinParts, Pose pose,
    List<Pair<EquipmentSlot, ItemStack>> equipment, Swing swing,
    ClientboundSetEntityDataPacket metaPacket, ClientboundRotateHeadPacket headPacket) {

    boolean current() {
      return this.generation == this.owner.generation;
    }
  }

  record Swing(InteractionHand hand, SwingAnimation animation, long at) {}

  private static final class Metadata {

    private static final EntityDataAccessor<Byte> FLAGS = accessor(Entity.class, "DATA_SHARED_FLAGS_ID");
    private static final EntityDataAccessor<Byte> HAND = accessor(LivingEntity.class, "DATA_LIVING_ENTITY_FLAGS");
    private static final EntityDataAccessor<Pose> POSE = accessor(Entity.class, "DATA_POSE");

    @SuppressWarnings("unchecked")
    private static <T> EntityDataAccessor<T> accessor(Class<?> owner, String name) {
      try {
        var field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return (EntityDataAccessor<T>) field.get(null);
      } catch (ReflectiveOperationException exception) {
        throw new IllegalStateException("Cannot resolve player metadata " + name, exception);
      }
    }
  }
}
