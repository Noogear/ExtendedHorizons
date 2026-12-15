package me.mapacheee.extendedhorizons.view;

import me.mapacheee.extendedhorizons.compat.PacketAccess;
import me.mapacheee.extendedhorizons.chunk.ChunkData;
import me.mapacheee.extendedhorizons.chunk.EmptyChunkWire;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandler;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.socket.SocketChannel;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.network.CompressionEncoder;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.PacketBundleUnpacker;
import net.minecraft.network.PacketEncoder;
import net.minecraft.network.VarInt;
import net.minecraft.network.Varint21LengthFieldPrepender;
import net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.GamePacketTypes;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.util.profiling.jfr.JvmProfiler;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

final class ChunkCompression extends ChannelOutboundHandlerAdapter {

  private static final Logger ENCODER_LOGGER = LoggerFactory.getLogger(PacketEncoder.class);
  private static final int CHUNK_PACKET_ID;
  private static final int FORGET_PACKET_ID;
  private static final byte[] FORGET_PREFIX_RAW;
  private static final byte[] FORGET_PREFIX_UNCOMPRESSED;
  private static final byte[] FORGET_FRAMED_RAW;
  private static final byte[] FORGET_FRAMED_UNCOMPRESSED;

  static {
    int[] ids = {-1, -1};
    GameProtocols.CLIENTBOUND_TEMPLATE.details().listPackets((type, id) -> {
      if (type.equals(GamePacketTypes.CLIENTBOUND_LEVEL_CHUNK_WITH_LIGHT)) {
        ids[0] = id;
      } else if (type.equals(GamePacketTypes.CLIENTBOUND_FORGET_LEVEL_CHUNK)) {
        ids[1] = id;
      }
    });
    CHUNK_PACKET_ID = ids[0];
    FORGET_PACKET_ID = ids[1];
    if (FORGET_PACKET_ID >= 0) {
      ByteBuf tmp = Unpooled.buffer(8);
      try {
        VarInt.write(tmp, FORGET_PACKET_ID);
        byte[] raw = new byte[tmp.readableBytes()];
        tmp.getBytes(0, raw);
        FORGET_PREFIX_RAW = raw;

        byte[] uncomp = new byte[raw.length + 1];
        uncomp[0] = 0; // VarInt(0) uncompressed marker for threshold > 16
        System.arraycopy(raw, 0, uncomp, 1, raw.length);
        FORGET_PREFIX_UNCOMPRESSED = uncomp;

        FORGET_FRAMED_RAW = prependVarInt(raw, raw.length + 8);
        FORGET_FRAMED_UNCOMPRESSED = prependVarInt(uncomp, uncomp.length + 8);
      } finally {
        tmp.release();
      }
    } else {
      FORGET_PREFIX_RAW = null;
      FORGET_PREFIX_UNCOMPRESSED = null;
      FORGET_FRAMED_RAW = null;
      FORGET_FRAMED_UNCOMPRESSED = null;
    }
  }

  private static byte[] prependVarInt(byte[] prefix, int bodyLength) {
    int lenBytes = VarInt.getByteSize(bodyLength);
    byte[] out = new byte[lenBytes + prefix.length];
    int i = 0;
    int value = bodyLength;
    while ((value & ~0x7F) != 0) {
      out[i++] = (byte) ((value & 0x7F) | 0x80);
      value >>>= 7;
    }
    out[i] = (byte) value;
    System.arraycopy(prefix, 0, out, lenBytes, prefix.length);
    return out;
  }

  private final CompressionCache cache;
  private final ViewMetrics metrics;
  private final boolean reuseEncodedChunks;
  private final Long2ObjectOpenHashMap<Delivery> delivered = new Long2ObjectOpenHashMap<>();
  private final ChannelOutboundHandlerAdapter capture = new ChannelOutboundHandlerAdapter() {
    @Override
    public void write(ChannelHandlerContext ctx, Object message, ChannelPromise promise) {
      CompressionCache.Lookup lookup = pending;
      CompressionCache.Alias alias = pendingAlias;
      pending = null;
      pendingAlias = null;
      if (message instanceof ByteBuf encoded) {
        if (promise == measuredWrite) {
          measuredBytes = framedSize(encoded.readableBytes());
        }
        if (lookup != null) {
          cache.store(lookup, encoded, alias);
        }
      }
      ctx.write(message, promise);
    }
  };
  private CompressionCache.Lookup pending;
  private CompressionCache.Alias pendingAlias;
  private ChannelPromise measuredWrite;
  private int measuredBytes;
  private boolean chunk;
  private boolean deduplicate;
  private long position;
  private Object sharedPacket;
  private ChannelHandlerContext encoder;
  private ChannelHandlerContext compressor;
  private ChannelHandlerContext writeTarget;
  private CompressionEncoder compressionHandler;
  private byte[] forgetPrefix;
  private boolean preframed;
  private boolean rawMode;
  private boolean pipelineBound;
  private boolean canonicalOk;
  private int packetId = CHUNK_PACKET_ID;

  ChunkCompression(CompressionCache cache, ViewMetrics metrics, boolean reuseEncodedChunks) {
    this.cache = cache;
    this.metrics = metrics;
    this.reuseEncodedChunks = reuseEncodedChunks;
  }

  void writeChunk(ChannelHandlerContext ctx, ClientboundLevelChunkWithLightPacket packet, long key, ChannelPromise promise,
    boolean deduplicate) {
    this.writeChunk(ctx, packet, key, promise, deduplicate, false);
  }

  int writeTerrain(ChannelHandlerContext ctx, ChunkData data, ChannelPromise promise, boolean lightOnly,
    boolean deduplicate, int uncompressedBytes) {
    return this.writeTerrain(ctx, PacketAccess.chunkKey(data.packet()), data, promise, lightOnly, deduplicate, uncompressedBytes);
  }

  int writeTerrain(ChannelHandlerContext ctx, long key, ChunkData data, ChannelPromise promise, boolean lightOnly,
    boolean deduplicate, int uncompressedBytes) {
    ChannelPromise previousWrite = this.measuredWrite;
    int previousBytes = this.measuredBytes;
    this.measuredWrite = promise;
    this.measuredBytes = -1;
    try {
      if (lightOnly) {
        this.forget(key);
        ctx.write(data.lightPacket(), promise);
      } else {
        EmptyChunkWire.Source emptySource = data.emptyWire();
        if (emptySource != null && this.writeEmptyFast(ctx, key, data.packet(), emptySource, promise)) {
          return this.measuredBytes;
        }
        this.writeChunk(ctx, data.packet(), key, promise, deduplicate, true);
      }
      if (promise.isDone() && !promise.isSuccess()) {
        return 0;
      }
      if (this.measuredBytes >= 0) {
        this.metrics.measuredTerrainBytes.add(this.measuredBytes);
        return this.measuredBytes;
      }
      int estimate = framedSize(uncompressedBytes + 5);
      this.metrics.estimatedTerrainBytes.add(estimate);
      return estimate;
    } finally {
      this.measuredWrite = previousWrite;
      this.measuredBytes = previousBytes;
    }
  }

  private boolean writeEmptyFast(ChannelHandlerContext ctx, long key, ClientboundLevelChunkWithLightPacket packet,
    EmptyChunkWire.Source emptySource, ChannelPromise promise) {
    if (CHUNK_PACKET_ID < 0) {
      return false;
    }
    ChannelHandlerContext target = this.writeTarget;
    if (target == null || target.isRemoved()) {
      if (!this.bindPipeline(ctx) || !this.canonicalOk) {
        return false;
      }
      target = this.writeTarget;
    } else if (!this.canonicalOk) {
      return false;
    }
    int threshold = this.rawMode ? -1 : this.compressionHandler.getThreshold();
    EmptyChunkWire wire = emptySource.wireFor(threshold, CHUNK_PACKET_ID);
    int framed = wire.framedBytes();
    int allocLen = this.preframed ? framed : wire.bytes();
    ByteBuf out = target.alloc().ioBuffer(allocLen, allocLen);
    try {
      if (this.preframed) {
        wire.writeFramed(out, ChunkPos.getX(key), ChunkPos.getZ(key));
      } else {
        wire.write(out, ChunkPos.getX(key), ChunkPos.getZ(key));
      }
    } catch (Throwable t) {
      out.release();
      throw t;
    }
    this.measuredBytes = framed;
    this.metrics.measuredTerrainBytes.add(framed);
    JvmProfiler.INSTANCE.onPacketSent(ConnectionProtocol.PLAY, packet.type(), ctx.channel().remoteAddress(), wire.bytes());
    target.write(out, promise);
    return true;
  }

  void writeForget(ChannelHandlerContext ctx, long key) {
    ChannelHandlerContext target = this.writeTarget;
    if (target == null || target.isRemoved()) {
      this.bindPipeline(ctx);
      target = this.writeTarget;
    }
    byte[] prefix = this.forgetPrefix;
    if (prefix != null && target != null) {
      int len = prefix.length + 8;
      ByteBuf out = target.alloc().ioBuffer(len, len);
      try {
        out.writeBytes(prefix);
        out.writeLong(key);
      } catch (Throwable t) {
        out.release();
        throw t;
      }
      target.write(out);
      return;
    }
    ctx.write(new ClientboundForgetLevelChunkPacket(new ChunkPos(ChunkPos.getX(key), ChunkPos.getZ(key))));
  }

  private boolean bindPipeline(ChannelHandlerContext ctx) {
    var pipeline = ctx.pipeline();
    ChannelHandlerContext enc = pipeline.context("encoder");
    if (enc == null || !enc.executor().inEventLoop()) {
      this.resetPipeline();
      return false;
    }
    ChannelHandlerContext comp = pipeline.context("compress");
    ChannelHandlerContext prep = pipeline.context("prepender");
    if (comp != null && comp.handler() instanceof CompressionEncoder ce && comp.executor().inEventLoop()) {
      if (pipeline.context(this) == null) {
        pipeline.addBefore("compress", "extendedhorizons_compressed", this.capture);
        pipeline.addAfter("compress", "extendedhorizons_compression", this);
      }
      ChannelHandlerContext capCtx = pipeline.context(this.capture);
      boolean bypassPrep = prep != null && prep.handler().getClass() == Varint21LengthFieldPrepender.class
        && prep.executor().inEventLoop()
        && this.canBypassPrepender(ctx, prep, capCtx != null ? capCtx : comp);
      this.encoder = enc;
      this.compressor = comp;
      this.preframed = bypassPrep;
      this.writeTarget = bypassPrep ? prep : (capCtx != null ? capCtx : comp);
      this.compressionHandler = ce;
      this.rawMode = false;
      this.packetId = CHUNK_PACKET_ID;
      this.canonicalOk = this.reuseEncodedChunks && !ENCODER_LOGGER.isDebugEnabled()
        && this.canonical(ctx, comp, enc);
      this.forgetPrefix = this.canonicalOk && ce.getThreshold() > 16
        ? (bypassPrep ? FORGET_FRAMED_UNCOMPRESSED : FORGET_PREFIX_UNCOMPRESSED)
        : null;
      this.pipelineBound = true;
      return true;
    }
    if (comp == null && enc.handler().getClass() == PacketEncoder.class) {
      if (pipeline.context(this) == null) {
        pipeline.addBefore("encoder", "extendedhorizons_compression", this);
      }
      boolean bypassPrep = prep != null && prep.handler().getClass() == Varint21LengthFieldPrepender.class
        && prep.executor().inEventLoop()
        && this.canBypassPrepender(ctx, prep, enc);
      this.encoder = enc;
      this.compressor = null;
      this.preframed = bypassPrep;
      this.writeTarget = bypassPrep ? prep : enc;
      this.compressionHandler = null;
      this.rawMode = true;
      this.packetId = CHUNK_PACKET_ID;
      this.canonicalOk = this.reuseEncodedChunks && !ENCODER_LOGGER.isDebugEnabled()
        && (ctx.channel() instanceof SocketChannel) && this.canonicalNoCompress(ctx, enc);
      this.forgetPrefix = this.canonicalOk
        ? (bypassPrep ? FORGET_FRAMED_RAW : FORGET_PREFIX_RAW)
        : null;
      this.pipelineBound = true;
      return true;
    }
    this.resetPipeline();
    return false;
  }

  private void resetPipeline() {
    this.pipelineBound = false;
    this.encoder = null;
    this.compressor = null;
    this.writeTarget = null;
    this.compressionHandler = null;
    this.forgetPrefix = null;
    this.preframed = false;
    this.canonicalOk = false;
  }

  private boolean canBypassPrepender(ChannelHandlerContext ctx, ChannelHandlerContext prep, ChannelHandlerContext after) {
    VarHandle nextHandle = PipelineWalk.NEXT;
    if (nextHandle != null && PipelineWalk.CONTEXT_CLASS.isInstance(prep)) {
      for (Object node = nextHandle.getVolatile(prep); node != null; node = nextHandle.getVolatile(node)) {
        if (node == after) {
          return true;
        }
        ChannelHandlerContext current = (ChannelHandlerContext) node;
        var handler = current.handler();
        if (handler instanceof ChannelOutboundHandler && handler != this.capture && handler != this) {
          return false;
        }
      }
      return false;
    }
    boolean pastPrep = false;
    for (var entry : ctx.pipeline()) {
      var handler = entry.getValue();
      if (!pastPrep) {
        if (handler == prep.handler()) {
          pastPrep = true;
        }
      } else {
        if (handler == after.handler()) {
          return true;
        }
        if (handler instanceof ChannelOutboundHandler && handler != this.capture && handler != this) {
          return false;
        }
      }
    }
    return false;
  }

  private void writeChunk(ChannelHandlerContext ctx, ClientboundLevelChunkWithLightPacket packet, long key, ChannelPromise promise,
    boolean deduplicate, boolean shared) {
    if (!this.pipelineBound || this.encoder.isRemoved() || this.writeTarget.isRemoved()
      || (!this.rawMode && this.compressor.isRemoved())) {
      if (!this.bindPipeline(ctx)) {
        this.forget(key);
        ctx.write(packet, promise);
        return;
      }
    }
    boolean canonical = shared && this.canonicalOk;
    if (this.reuseEncodedChunks && shared && !canonical) {
      this.cache.forgetPacket(packet);
    }
    if (canonical && this.packetId >= 0) {
      int threshold = this.rawMode ? -1 : this.compressionHandler.getThreshold();
      var lookup = this.cache.lookup(packet, threshold, this.packetId);
      if (lookup != null) {
        if (deduplicate && this.duplicate(key, lookup)) {
          this.suppress(promise);
        } else {
          JvmProfiler.INSTANCE.onPacketSent(ConnectionProtocol.PLAY, packet.type(), ctx.channel().remoteAddress(), lookup.key().size());
          this.writeCached(this.writeTarget, lookup, this.track(key, lookup, promise));
        }
        return;
      }
    }
    boolean previous = this.chunk;
    boolean previousDeduplicate = this.deduplicate;
    long previousPosition = this.position;
    Object previousPacket = this.sharedPacket;
    this.chunk = true;
    this.deduplicate = deduplicate;
    this.position = key;
    this.sharedPacket = canonical ? packet : null;
    try {
      ctx.write(packet, promise);
    } finally {
      this.chunk = previous;
      this.deduplicate = previousDeduplicate;
      this.position = previousPosition;
      this.sharedPacket = previousPacket;
    }
  }

  private boolean canonical(ChannelHandlerContext ctx, ChannelHandlerContext compressor, ChannelHandlerContext encoder) {
    if (!(ctx.channel() instanceof SocketChannel) || compressor.handler().getClass() != CompressionEncoder.class
      || encoder.handler().getClass() != PacketEncoder.class) {
      return false;
    }
    return this.canonicalOrder(ctx, compressor, encoder);
  }

  boolean canonicalOrder(ChannelHandlerContext ctx, ChannelHandlerContext compressor, ChannelHandlerContext encoder) {
    VarHandle nextHandle = PipelineWalk.NEXT;
    if (nextHandle != null && PipelineWalk.CONTEXT_CLASS.isInstance(compressor)) {
      Object node = nextHandle.getVolatile(compressor);
      if (node == null || ((ChannelHandlerContext) node).handler() != this) {
        return false;
      }
      node = nextHandle.getVolatile(node);
      if (node != encoder) {
        return false;
      }
      for (node = nextHandle.getVolatile(node); node != null; node = nextHandle.getVolatile(node)) {
        if (node == ctx) {
          return true;
        }
        ChannelHandlerContext current = (ChannelHandlerContext) node;
        var handler = current.handler();
        if (handler == null || !isAllowedBetweenEncoderAndStream(current.name(), handler)) {
          return false;
        }
      }
      return false;
    }
    int stage = 0;
    for (var entry : ctx.pipeline()) {
      var handler = entry.getValue();
      if (stage == 0) {
        if (handler == compressor.handler()) {
          stage = 1;
        }
      } else if (stage == 1) {
        if (handler != this) {
          return false;
        }
        stage = 2;
      } else if (stage == 2) {
        if (handler != encoder.handler()) {
          return false;
        }
        stage = 3;
      } else {
        if (handler == ctx.handler()) {
          return true;
        }
        if (handler == null || !isAllowedBetweenEncoderAndStream(entry.getKey(), handler)) {
          return false;
        }
      }
    }
    return false;
  }

  private boolean canonicalNoCompress(ChannelHandlerContext ctx, ChannelHandlerContext encoder) {
    VarHandle nextHandle = PipelineWalk.NEXT;
    if (nextHandle != null && PipelineWalk.CONTEXT_CLASS.isInstance(encoder)) {
      for (Object node = nextHandle.getVolatile(encoder); node != null; node = nextHandle.getVolatile(node)) {
        if (node == ctx) {
          return true;
        }
        ChannelHandlerContext current = (ChannelHandlerContext) node;
        var handler = current.handler();
        if (handler == null || !isAllowedBetweenEncoderAndStream(current.name(), handler)) {
          return false;
        }
      }
      return false;
    }
    boolean pastEncoder = false;
    for (var entry : ctx.pipeline()) {
      var handler = entry.getValue();
      if (!pastEncoder) {
        if (handler == encoder.handler()) {
          pastEncoder = true;
        }
      } else {
        if (handler == ctx.handler()) {
          return true;
        }
        if (handler == null || !isAllowedBetweenEncoderAndStream(entry.getKey(), handler)) {
          return false;
        }
      }
    }
    return false;
  }

  private static boolean isAllowedBetweenEncoderAndStream(String name, Object handler) {
    Class<?> type = handler.getClass();
    return type == PacketBundleUnpacker.class || type == FarPlayerChannel.class
      || ("hackfix".equals(name) && type.getEnclosingClass() == Connection.class
        && type.getSuperclass() == ChannelOutboundHandlerAdapter.class);
  }

  @Override
  public void write(ChannelHandlerContext ctx, Object message, ChannelPromise promise) {
    if (!this.chunk || !(message instanceof ByteBuf source)) {
      ctx.write(message, promise);
      return;
    }
    if (this.rawMode) {
      CompressionCache.Lookup lookup = this.cache.lookup(source, -1);
      this.packetId = packetId(source);
      CompressionCache.Alias alias = this.sharedPacket != null
        ? this.cache.remember(this.sharedPacket, this.packetId, lookup)
        : null;
      if (this.deduplicate && this.duplicate(this.position, lookup)) {
        source.release();
        this.suppress(promise);
        return;
      }
      promise = this.track(this.position, lookup, promise);
      if (promise == this.measuredWrite) {
        this.measuredBytes = framedSize(source.readableBytes());
      }
      if (lookup.hit()) {
        source.release();
        this.writeCached(this.writeTarget, lookup, promise);
        return;
      }
      this.cache.store(lookup, source, alias);
      ctx.write(message, promise);
      return;
    }
    ChannelHandlerContext comp = this.compressor;
    CompressionEncoder ce = this.compressionHandler;
    if (comp == null || comp.isRemoved() || ce == null) {
      ctx.write(message, promise);
      return;
    }
    CompressionCache.Lookup lookup = this.cache.lookup(source, ce.getThreshold());
    this.packetId = packetId(source);
    CompressionCache.Alias alias = this.sharedPacket != null
      ? this.cache.remember(this.sharedPacket, this.packetId, lookup)
      : null;
    if (this.deduplicate && this.duplicate(this.position, lookup)) {
      source.release();
      this.suppress(promise);
      return;
    }
    promise = this.track(this.position, lookup, promise);
    if (lookup.hit()) {
      source.release();
      this.writeCached(this.writeTarget, lookup, promise);
      return;
    }
    CompressionCache.Lookup previous = this.pending;
    CompressionCache.Alias previousAlias = this.pendingAlias;
    this.pending = lookup;
    this.pendingAlias = alias;
    try {
      ctx.write(message, promise);
    } finally {
      this.pending = previous;
      this.pendingAlias = previousAlias;
    }
  }

  private boolean duplicate(long key, CompressionCache.Lookup lookup) {
    Delivery known = this.delivered.get(key);
    return known != null && known.confirmed && lookup.key().equals(known.key);
  }

  private void suppress(ChannelPromise promise) {
    if (promise == this.measuredWrite) {
      this.measuredBytes = 0;
    }
    this.metrics.suppressed.increment();
    promise.trySuccess();
  }

  private static int framedSize(int bytes) {
    return bytes + VarInt.getByteSize(bytes);
  }

  boolean confirmed(long key) {
    Delivery known = this.delivered.get(key);
    return known != null && known.confirmed;
  }

  private ChannelPromise track(long key, CompressionCache.Lookup lookup, ChannelPromise promise) {
    Delivery delivery = new Delivery(key, lookup.key());
    Delivery previous = this.delivered.put(key, delivery);
    if (previous != null) {
      previous.superseded = true;
    }
    promise = promise.unvoid();
    promise.addListener(delivery);
    return promise;
  }

  private void writeCached(ChannelHandlerContext target, CompressionCache.Lookup lookup, ChannelPromise promise) {
    byte[] framed = lookup.framed();
    ByteBuf copy;
    if (this.preframed) {
      copy = target.alloc().ioBuffer(framed.length, framed.length).writeBytes(framed);
    } else {
      int prefix = lookup.prefixLen();
      int body = framed.length - prefix;
      copy = target.alloc().ioBuffer(body, body).writeBytes(framed, prefix, body);
    }
    if (promise == this.measuredWrite) {
      this.measuredBytes = framed.length;
    }
    target.write(copy, promise);
  }

  private static int packetId(ByteBuf buffer) {
    int value = 0;
    for (int i = 0; i < 5; i++) {
      int next = buffer.getUnsignedByte(buffer.readerIndex() + i);
      value |= (next & 127) << (i * 7);
      if ((next & 128) == 0) {
        return value;
      }
    }
    throw new IllegalStateException("Invalid chunk packet ID");
  }

  void forget(long key) {
    Delivery removed = this.delivered.remove(key);
    if (removed != null) {
      removed.superseded = true;
    }
  }

  void clear() {
    for (Delivery delivery : this.delivered.values()) {
      delivery.superseded = true;
    }
    this.delivered.clear();
  }

  void remove(ChannelHandlerContext ctx) {
    var pipeline = ctx.pipeline();
    if (pipeline.context(this) != null) {
      pipeline.remove(this);
    }
    if (pipeline.context(this.capture) != null) {
      pipeline.remove(this.capture);
    }
    this.resetPipeline();
  }

  private final class Delivery implements ChannelFutureListener {
    private final long pos;
    private final CompressionCache.Key key;
    private boolean confirmed;
    private boolean superseded;

    private Delivery(long pos, CompressionCache.Key key) {
      this.pos = pos;
      this.key = key;
    }

    @Override
    public void operationComplete(ChannelFuture result) {
      if (this.superseded) {
        return;
      }
      if (result.isSuccess()) {
        this.confirmed = true;
      } else if (ChunkCompression.this.delivered.get(this.pos) == this) {
        ChunkCompression.this.delivered.remove(this.pos);
      }
    }
  }

  private static final class PipelineWalk {
    private static final Class<?> CONTEXT_CLASS;
    private static final VarHandle NEXT;

    static {
      Class<?> cls = null;
      VarHandle handle = null;
      try {
        cls = Class.forName("io.netty.channel.AbstractChannelHandlerContext");
        var lookup = MethodHandles.privateLookupIn(cls, MethodHandles.lookup());
        handle = lookup.findVarHandle(cls, "next", cls);
      } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
      }
      CONTEXT_CLASS = cls;
      NEXT = handle;
    }
  }
}
