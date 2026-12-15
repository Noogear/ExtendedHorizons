package me.mapacheee.extendedhorizons.view;

import com.mojang.datafixers.util.Pair;
import me.mapacheee.extendedhorizons.compat.PacketAccess;
import io.netty.channel.Channel;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.papermc.paper.connection.PaperCommonConnection;
import io.papermc.paper.connection.PlayerConfigurationConnection;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import me.mapacheee.extendedhorizons.config.Config;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoRemovePacket;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundStartConfigurationPacket;
import net.minecraft.network.protocol.game.VecDeltaCodec;
import net.minecraft.network.protocol.game.ServerboundInteractPacket;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

final class FarPlayerChannel extends ChannelDuplexHandler {

  static final String NAME = "extendedhorizons_far_players";
  private static final long SWING_MAX_AGE_NANOS = 400_000_000L;
  private static final double LOD1_DIST_SQ = 200.0 * 200.0;
  private static final double LOD2_DIST_SQ = 350.0 * 350.0;

  private final Set<UUID> profiles = new HashSet<>();
  private final Set<UUID> hidden = new HashSet<>();
  private final Set<Integer> nativePlayers = ConcurrentHashMap.newKeySet();
  private final AtomicBoolean nativePlayerRemoved = new AtomicBoolean();
  private final IntOpenHashSet replicaIds = new IntOpenHashSet();
  private final Map<UUID, TrackedReplica> replicas = new HashMap<>();
  private final IntArrayList pendingRemovals = new IntArrayList();
  private ChannelHandlerContext context;
  private long syncSeq;

  static Channel connection(PlayerConfigurationConnection connection) throws IllegalAccessException {
    if (!(connection instanceof PaperCommonConnection<?> paper)) {
      return null;
    }
    try {
      var listener = (ServerCommonPacketListenerImpl) ConnectionField.LISTENER.invokeExact(paper);
      return listener.connection.channel;
    } catch (Throwable failure) {
      throw new IllegalStateException("Cannot read Paper configuration connection", failure);
    }
  }

  @Override
  public void handlerAdded(ChannelHandlerContext ctx) {
    this.context = ctx;
  }

  @Override
  public void handlerRemoved(ChannelHandlerContext ctx) {
    this.clear();
    this.context = null;
  }

  @Override
  public void write(ChannelHandlerContext ctx, Object message, ChannelPromise promise) {
    if (message instanceof ClientboundBundlePacket bundle) {
      ctx.write(this.observeBundle(bundle), promise);
    } else {
      var removal = this.observe(message);
      ctx.write(removal == null ? message : new ClientboundBundlePacket(
        List.of(removal, (ClientboundAddEntityPacket) message)), promise);
    }
  }

  @Override
  public void channelRead(ChannelHandlerContext ctx, Object message) {
    if (FarPlayerPackets.attacksReplica(message, this.replicaIds)
      || message instanceof ServerboundInteractPacket interact && this.replicaIds.contains(PacketAccess.interactionId(interact))) {
      return;
    }
    ctx.fireChannelRead(message);
  }

  private ClientboundBundlePacket observeBundle(ClientboundBundlePacket bundle) {
    List<Packet<? super ClientGamePacketListener>> packets = null;
    int observed = 0;
    for (var packet : bundle.subPackets()) {
      var removal = this.observe(packet);
      if (removal != null) {
        if (packets == null) {
          packets = new ArrayList<>();
          for (var previous : bundle.subPackets()) {
            if (packets.size() == observed) {
              break;
            }
            packets.add(previous);
          }
        }
        packets.add(removal);
      }
      if (packets != null) {
        packets.add(packet);
      }
      observed++;
    }
    return packets == null ? bundle : new ClientboundBundlePacket(packets);
  }

  private ClientboundRemoveEntitiesPacket observe(Object packet) {
    if (packet instanceof ClientboundPlayerInfoUpdatePacket info) {
      if (info.actions().contains(ClientboundPlayerInfoUpdatePacket.Action.ADD_PLAYER)) {
        for (var entry : info.entries()) {
          this.profiles.add(entry.profileId());
        }
      }
    } else if (packet instanceof ClientboundPlayerInfoRemovePacket remove) {
      for (UUID uuid : remove.profileIds()) {
        this.profiles.remove(uuid);
        this.remove(uuid);
      }
    } else if (packet instanceof ClientboundAddEntityPacket spawn && spawn.getType() == FarPlayerPackets.PLAYER) {
      this.nativePlayers.add(spawn.getId());
      return this.removeReplica(spawn.getUUID());
    } else if (packet instanceof ClientboundRemoveEntitiesPacket remove) {
      boolean removedPlayer = false;
      var ids = PacketAccess.removedIds(remove).iterator();
      while (ids.hasNext()) {
        removedPlayer |= this.nativePlayers.remove(ids.nextInt());
      }
      if (removedPlayer) {
        this.nativePlayerRemoved.set(true);
      }
    } else if (packet instanceof ClientboundRespawnPacket || packet instanceof ClientboundStartConfigurationPacket) {
      this.clear();
      this.nativePlayers.clear();
      this.nativePlayerRemoved.set(false);
      if (packet instanceof ClientboundStartConfigurationPacket) {
        this.profiles.clear();
      }
    }
    return null;
  }

  boolean tracksNativePlayer(int id) {
    return this.nativePlayers.contains(id);
  }

  boolean consumeNativePlayerRemoval() {
    return this.nativePlayerRemoved.get() && this.nativePlayerRemoved.getAndSet(false);
  }

  void hidden(UUID target, boolean value) {
    if (value) {
      this.hidden.add(target);
      if (this.remove(target)) {
        this.context.flush();
      }
    } else {
      this.hidden.remove(target);
    }
  }

  String details(FarPlayerState.Snapshot target) {
    var replica = this.replicas.get(target.uuid());
    return ", profile=" + this.profiles.contains(target.uuid()) + ", hidden=" + this.hidden.contains(target.uuid())
      + ", vanilla-entity=" + this.nativePlayers.contains(target.nativeId())
      + ", replica=" + (replica == null ? "absent" : replica.snapshot.id());
  }

  boolean sync(ChunkStream chunks, ViewSnapshot view, List<FarPlayerState.Snapshot> candidates, Config.FarPlayers settings) {
    if (this.context == null || !this.context.channel().isActive()) {
      return false;
    }
    if (candidates.isEmpty() && this.replicas.isEmpty()) {
      return false;
    }
    this.syncSeq++;
    Map<UUID, FarPlayerState.Snapshot> visible = null;
    if (!candidates.isEmpty()) {
      int maxPerViewer = settings.maxPerViewer();
      for (var target : candidates) {
        if (target.current() && chunks.hasPlayerTerrain(target.world(), target.chunk())
          && this.profiles.contains(target.uuid()) && !this.hidden.contains(target.uuid())
          && !this.nativePlayers.contains(target.nativeId())) {
          if (visible == null) {
            visible = new HashMap<>(Math.min(candidates.size(), maxPerViewer) * 2);
          }
          visible.put(target.uuid(), target);
          if (visible.size() == maxPerViewer) {
            break;
          }
        }
      }
    }
    if (visible == null && this.replicas.isEmpty()) {
      return false;
    }
    List<Packet<? super ClientGamePacketListener>> packets = null;
    this.pendingRemovals.clear();
    var iterator = this.replicas.values().iterator();
    while (iterator.hasNext()) {
      var tracked = iterator.next();
      var previous = tracked.snapshot;
      var next = visible == null ? null : visible.get(previous.uuid());
      if (next == null || next.id() != previous.id() || next.generation() != previous.generation()) {
        iterator.remove();
        this.replicaIds.remove(previous.id());
        this.pendingRemovals.add(previous.id());
      }
    }
    if (!this.pendingRemovals.isEmpty()) {
      packets = new ArrayList<>();
      packets.add(new ClientboundRemoveEntitiesPacket(this.pendingRemovals.toIntArray()));
    }
    if (visible != null && this.context.channel().isWritable()) {
      long now = System.nanoTime();
      double viewerX = (view.x() << 4) + 8.0;
      double viewerZ = (view.z() << 4) + 8.0;
      for (var target : visible.values()) {
        var tracked = this.replicas.get(target.uuid());
        if (tracked == null) {
          tracked = new TrackedReplica(target);
          this.replicas.put(target.uuid(), tracked);
          this.replicaIds.add(target.id());
          if (packets == null) {
            packets = new ArrayList<>();
          }
          packets.add(new ClientboundAddEntityPacket(target.id(), target.uuid(), target.x(), target.y(), target.z(),
            target.pitch(), target.yaw(), FarPlayerPackets.PLAYER, 0, Vec3.ZERO, target.headYaw()));
          packets.add(target.metaPacket());
          if (!target.equipment().isEmpty()) {
            packets.add(new ClientboundSetEquipmentPacket(target.id(), target.equipment(), true));
          }
        } else if (tracked.snapshot != target) {
          double dx = target.x() - viewerX;
          double dz = target.z() - viewerZ;
          double distSq = dx * dx + dz * dz;
          int interval = distSq <= LOD1_DIST_SQ ? 1 : (distSq <= LOD2_DIST_SQ ? 2 : 4);
          if (this.syncSeq < tracked.nextSyncSeq) {
            continue;
          }
          tracked.nextSyncSeq = this.syncSeq + interval;
          if (packets == null) {
            packets = new ArrayList<>();
          }
          this.update(tracked, target, distSq <= LOD1_DIST_SQ, now, packets);
          tracked.snapshot = target;
        }
      }
    }
    if (packets != null && !packets.isEmpty()) {
      this.context.write(new ClientboundBundlePacket(packets));
      return true;
    }
    return false;
  }

  private void update(TrackedReplica tracked, FarPlayerState.Snapshot target, boolean sendSwing, long now,
    List<Packet<? super ClientGamePacketListener>> packets) {
    FarPlayerState.Snapshot previous = tracked.snapshot;
    Vec3 nextPos = new Vec3(target.x(), target.y(), target.z());
    byte yawByte = (byte) Mth.floor(target.yaw() * 256.0F / 360.0F);
    byte pitchByte = (byte) Mth.floor(target.pitch() * 256.0F / 360.0F);
    boolean rotChanged = yawByte != tracked.sentYaw || pitchByte != tracked.sentPitch;

    long dx = tracked.codec.encodeX(nextPos);
    long dy = tracked.codec.encodeY(nextPos);
    long dz = tracked.codec.encodeZ(nextPos);
    boolean posChanged = dx != 0 || dy != 0 || dz != 0;

    if (posChanged || rotChanged || previous.onGround() != target.onGround()) {
      var delta = posChanged ? tracked.codec.tryEncode(nextPos) : null;
      if (posChanged && delta == null) {
        tracked.codec.setBase(nextPos);
        packets.add(FarPlayerPackets.position(target));
      } else if (posChanged && rotChanged) {
        tracked.codec.setBase(tracked.codec.decode(dx, dy, dz));
        packets.add(new ClientboundMoveEntityPacket.PosRot(target.id(), delta, yawByte, pitchByte, target.onGround()));
      } else if (posChanged) {
        tracked.codec.setBase(tracked.codec.decode(dx, dy, dz));
        packets.add(new ClientboundMoveEntityPacket.Pos(target.id(), delta, target.onGround()));
      } else {
        packets.add(new ClientboundMoveEntityPacket.Rot(target.id(), yawByte, pitchByte, target.onGround()));
      }
      tracked.sentYaw = yawByte;
      tracked.sentPitch = pitchByte;
    }
    if (previous.packedHeadYaw() != target.packedHeadYaw()) {
      packets.add(target.headPacket());
    }
    if (previous.metaPacket() != target.metaPacket()) {
      packets.add(target.metaPacket());
    }
    if (previous.equipment() != target.equipment()) {
      var changes = new ArrayList<Pair<EquipmentSlot, ItemStack>>();
      for (int i = 0; i < target.equipment().size(); i++) {
        var item = target.equipment().get(i);
        if (!ItemStack.matches(previous.equipment().get(i).getSecond(), item.getSecond())) {
          changes.add(item);
        }
      }
      if (!changes.isEmpty()) {
        packets.add(new ClientboundSetEquipmentPacket(target.id(), changes, true));
      }
    }
    var swing = target.swing();
    if (sendSwing && swing != null && swing != previous.swing() && now - swing.at() < SWING_MAX_AGE_NANOS) {
      packets.add(FarPlayerPackets.swing(target.id(), swing));
    }
  }

  void forget(long chunk) {
    if (this.replicas.isEmpty()) {
      return;
    }
    this.pendingRemovals.clear();
    var iterator = this.replicas.values().iterator();
    while (iterator.hasNext()) {
      var target = iterator.next().snapshot;
      if (target.chunk() == chunk) {
        iterator.remove();
        this.replicaIds.remove(target.id());
        this.pendingRemovals.add(target.id());
      }
    }
    if (!this.pendingRemovals.isEmpty()) {
      this.context.write(new ClientboundRemoveEntitiesPacket(this.pendingRemovals.toIntArray()));
    }
  }

  void clear() {
    if (!this.replicaIds.isEmpty()) {
      if (this.context.channel().isActive()) {
        this.context.writeAndFlush(new ClientboundRemoveEntitiesPacket(this.replicaIds.toIntArray()));
      }
      this.replicas.clear();
      this.replicaIds.clear();
    }
  }

  private boolean remove(UUID uuid) {
    var removal = this.removeReplica(uuid);
    if (removal == null) {
      return false;
    }
    this.context.write(removal);
    return true;
  }

  private ClientboundRemoveEntitiesPacket removeReplica(UUID uuid) {
    var tracked = this.replicas.remove(uuid);
    if (tracked == null) {
      return null;
    }
    this.replicaIds.remove(tracked.snapshot.id());
    return new ClientboundRemoveEntitiesPacket(tracked.snapshot.id());
  }

  private static final class TrackedReplica {
    private FarPlayerState.Snapshot snapshot;
    private final VecDeltaCodec codec = new VecDeltaCodec();
    private byte sentYaw;
    private byte sentPitch;
    private long nextSyncSeq;

    private TrackedReplica(FarPlayerState.Snapshot snapshot) {
      this.snapshot = snapshot;
      this.codec.setBase(new Vec3(snapshot.x(), snapshot.y(), snapshot.z()));
      this.sentYaw = (byte) Mth.floor(snapshot.yaw() * 256.0F / 360.0F);
      this.sentPitch = (byte) Mth.floor(snapshot.pitch() * 256.0F / 360.0F);
    }
  }

  private static final class ConnectionField {

    private static final MethodHandle LISTENER = listener();

    private static MethodHandle listener() {
      for (Field field : PaperCommonConnection.class.getDeclaredFields()) {
        if (field.getType() == ServerCommonPacketListenerImpl.class) {
          field.setAccessible(true);
          try {
            return MethodHandles.lookup().unreflectGetter(field);
          } catch (IllegalAccessException exception) {
            throw new IllegalStateException("Cannot unreflect the Paper configuration connection", exception);
          }
        }
      }
      throw new IllegalStateException("Cannot resolve the Paper configuration connection");
    }
  }
}
