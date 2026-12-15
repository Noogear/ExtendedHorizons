package me.mapacheee.extendedhorizons.chunk;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ServerLevel;

import java.util.zip.Adler32;
import java.util.zip.Deflater;

/**
 * Pre-compressed wire template for empty void chunks (e.g. The End outer ring).
 * Stores a length-prefixed two-block zlib stream: [VarInt(bodyLen)][stored block: packetId + x + z] + [deflated shared empty payload],
 * patched per coordinate in O(1) via RFC 1950 Adler-32 concatenation (~30 ns, zero PacketEncoder/libdeflate/prepender copy).
 */
public final class EmptyChunkWire {

  private final int threshold;
  private final int packetId;
  private final byte[] wire;
  private final int prefixLen;
  private final int bodyBytes;
  private final int coordinates;
  private final int suffixLength;
  private final int start;
  private final long checksum;
  private final boolean raw;

  private EmptyChunkWire(int threshold, int packetId, byte[] wire, int prefixLen, int bodyBytes,
    int coordinates, int suffixLength, int start, long checksum, boolean raw) {
    this.threshold = threshold;
    this.packetId = packetId;
    this.wire = wire;
    this.prefixLen = prefixLen;
    this.bodyBytes = bodyBytes;
    this.coordinates = coordinates;
    this.suffixLength = suffixLength;
    this.start = start;
    this.checksum = checksum;
    this.raw = raw;
  }

  public boolean matches(int threshold, int packetId) {
    return this.threshold == threshold && this.packetId == packetId;
  }

  public int bytes() {
    return this.bodyBytes;
  }

  public int framedBytes() {
    return this.prefixLen + this.bodyBytes;
  }

  public void writeFramed(ByteBuf out, int x, int z) {
    int base = out.writerIndex();
    out.writeBytes(this.wire);
    this.patchAndFinish(out, base, x, z);
  }

  public void write(ByteBuf out, int x, int z) {
    int base = out.writerIndex() - this.prefixLen;
    out.writeBytes(this.wire, this.prefixLen, this.wire.length - this.prefixLen);
    this.patchAndFinish(out, base, x, z);
  }

  private void patchAndFinish(ByteBuf out, int base, int x, int z) {
    out.setInt(base + this.coordinates, x);
    out.setInt(base + this.coordinates + 4, z);
    if (this.raw) {
      return;
    }
    // RFC 1950 Adler-32 concatenation for the stored prefix (packetId + x + z) and pre-compressed suffix.
    int a = 1;
    int b = 0;
    for (int i = base + this.start, end = base + this.coordinates + 8; i < end; i++) {
      a += out.getUnsignedByte(i);
      b += a;
    }
    long sum = (this.checksum & 0xFFFFL) + a - 1;
    long weighted = (this.checksum >>> 16) + b + (long) this.suffixLength * (a - 1);
    out.writeInt((int) (((weighted % 65521L) << 16) | (sum % 65521L)));
  }

  private static byte[] prependLength(byte[] body, int bodyBytes) {
    int prefixLen = VarInt.getByteSize(bodyBytes);
    byte[] framed = new byte[prefixLen + body.length];
    writeVarInt(framed, bodyBytes);
    System.arraycopy(body, 0, framed, prefixLen, body.length);
    return framed;
  }

  private static void writeVarInt(byte[] dest, int value) {
    int i = 0;
    while ((value & ~0x7F) != 0) {
      dest[i++] = (byte) ((value & 0x7F) | 0x80);
      value >>>= 7;
    }
    dest[i] = (byte) value;
  }

  public static EmptyChunkWire compile(ServerLevel level, ClientboundLevelChunkWithLightPacket zeroPacket,
    int threshold, int packetId) {
    ByteBuf rawBuf = Unpooled.buffer(2048);
    try {
      VarInt.write(rawBuf, packetId);
      int idLength = rawBuf.readableBytes();
      RegistryFriendlyByteBuf friendly = new RegistryFriendlyByteBuf(rawBuf, level.registryAccess());
      ClientboundLevelChunkWithLightPacket.STREAM_CODEC.encode(friendly, zeroPacket);

      int total = rawBuf.readableBytes();
      if (threshold < 0) {
        byte[] body = new byte[total];
        rawBuf.getBytes(0, body);
        int prefixLen = VarInt.getByteSize(total);
        byte[] framed = prependLength(body, total);
        return new EmptyChunkWire(threshold, packetId, framed, prefixLen, total,
          prefixLen + idLength, 0, 0, 0L, true);
      }
      if (total < threshold) {
        int bodyBytes = total + 1;
        byte[] body = new byte[bodyBytes];
        body[0] = 0;
        rawBuf.getBytes(0, body, 1, total);
        int prefixLen = VarInt.getByteSize(bodyBytes);
        byte[] framed = prependLength(body, bodyBytes);
        return new EmptyChunkWire(threshold, packetId, framed, prefixLen, bodyBytes,
          prefixLen + idLength + 1, 0, 0, 0L, true);
      }
      int prefix = idLength + 8;
      int suffixLen = total - prefix;
      Adler32 adler = new Adler32();
      adler.update(rawBuf.nioBuffer(prefix, suffixLen));
      long suffixChecksum = adler.getValue();

      ByteBuf out = Unpooled.buffer(512);
      try (Deflater zlib = new Deflater(Deflater.BEST_COMPRESSION, true)) {
        VarInt.write(out, total);
        // zlib header (0x7801) + non-final stored deflate block header (0x00, len, ~len)
        out.writeShort(0x7801).writeByte(0).writeShortLE(prefix).writeShortLE(~prefix);
        int startIdx = out.writerIndex();
        out.writeBytes(rawBuf, 0, prefix);
        int coordsIdx = out.writerIndex() - 8;
        zlib.setInput(rawBuf.nioBuffer(prefix, suffixLen));
        zlib.finish();
        byte[] scratch = new byte[4096];
        while (!zlib.finished()) {
          int n = zlib.deflate(scratch);
          if (n > 0) {
            out.writeBytes(scratch, 0, n);
          }
        }
        byte[] body = new byte[out.readableBytes()];
        out.readBytes(body);
        int bodyBytes = body.length + 4;
        int prefixLen = VarInt.getByteSize(bodyBytes);
        byte[] framed = prependLength(body, bodyBytes);
        return new EmptyChunkWire(threshold, packetId, framed, prefixLen, bodyBytes,
          prefixLen + coordsIdx, suffixLen, prefixLen + startIdx, suffixChecksum, false);
      } finally {
        out.release();
      }
    } finally {
      rawBuf.release();
    }
  }

  public interface Source {
    EmptyChunkWire wireFor(int threshold, int packetId);
  }
}
