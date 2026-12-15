package me.mapacheee.extendedhorizons.view;

import com.google.common.collect.MapMaker;
import io.netty.buffer.ByteBuf;
import net.minecraft.network.VarInt;

import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.StampedLock;
import java.util.zip.CRC32C;

/**
 * 16-way striped StampedLock + Clock-LRU compression cache with hardware-accelerated CRC32C hashing.
 * Stores pre-framed [VarInt(bodyLen)][encodedBody] arrays and links packet aliases directly to cache nodes
 * so hot packet-alias hits require zero StampedLock reads, zero secondary HashMap lookups, and zero allocations.
 */
final class CompressionCache {

  private static final int STRIPES = 16;
  private static final int STRIPE_MASK = STRIPES - 1;
  private static final ThreadLocal<CRC32C> THREAD_CRC32C = ThreadLocal.withInitial(CRC32C::new);

  private final Stripe[] stripes;
  private final Map<Object, Alias> packets = new MapMaker().weakKeys().makeMap();
  private final long maxBytes;
  private final LongAdder hits = new LongAdder();
  private final LongAdder misses = new LongAdder();
  private final LongAdder encodedHits = new LongAdder();

  CompressionCache(long maxBytes) {
    this.maxBytes = maxBytes;
    long perStripe = Math.max(64L * 1024L, maxBytes / STRIPES);
    this.stripes = new Stripe[STRIPES];
    for (int i = 0; i < STRIPES; i++) {
      this.stripes[i] = new Stripe(perStripe);
    }
  }

  private Stripe stripeFor(Key key) {
    long h = key.hashA() ^ (key.hashB() * 0x9e3779b97f4a7c15L);
    return this.stripes[(int) ((h ^ (h >>> 32)) & STRIPE_MASK)];
  }

  Lookup lookup(ByteBuf source, int threshold) {
    Key key = hashKey(source, threshold);
    Node node = this.stripeFor(key).getNode(key);
    if (node != null) {
      this.hits.increment();
      return node.lookup;
    }
    this.misses.increment();
    return new Lookup(key, null, 0, null);
  }

  Lookup lookup(Object packet, int threshold, int packetId) {
    Alias alias = this.packets.get(packet);
    if (alias == null || alias.packetId != packetId || alias.key.threshold() != threshold) {
      return null;
    }
    Node node = alias.node;
    if (node == null || node.evicted) {
      node = this.stripeFor(alias.key).getNode(alias.key);
      if (node == null) {
        return null;
      }
      alias.node = node;
    } else if (!node.referenced) {
      node.referenced = true;
    }
    this.hits.increment();
    this.encodedHits.increment();
    return node.lookup;
  }

  Alias remember(Object packet, int packetId, Lookup lookup) {
    Alias alias = new Alias(packetId, lookup.key(), lookup.node());
    this.packets.put(packet, alias);
    return alias;
  }

  void forgetPacket(Object packet) {
    Alias alias = this.packets.get(packet);
    if (alias != null) {
      this.packets.remove(packet, alias);
    }
  }

  void store(Lookup lookup, ByteBuf encoded, Alias alias) {
    int bodyLen = encoded.readableBytes();
    int prefixLen = VarInt.getByteSize(bodyLen);
    if (prefixLen > 3) {
      return;
    }
    int framedLen = prefixLen + bodyLen;
    int weight = framedLen + 192;
    if (weight > this.maxBytes) {
      return;
    }
    Key key = lookup.key();
    Stripe stripe = this.stripeFor(key);
    Node existing = stripe.getNode(key);
    if (existing != null) {
      if (alias != null) {
        alias.node = existing;
      }
      return;
    }
    byte[] framed = new byte[framedLen];
    writeVarInt(framed, bodyLen);
    encoded.getBytes(encoded.readerIndex(), framed, prefixLen, bodyLen);
    Node stored = stripe.put(key, framed, prefixLen, weight);
    if (alias != null && stored != null) {
      alias.node = stored;
    }
  }

  private static void writeVarInt(byte[] dest, int value) {
    int i = 0;
    while ((value & ~0x7F) != 0) {
      dest[i++] = (byte) ((value & 0x7F) | 0x80);
      value >>>= 7;
    }
    dest[i] = (byte) value;
  }

  Map<String, Long> stats() {
    long size = 0;
    long count = 0;
    for (Stripe stripe : this.stripes) {
      size += stripe.bytes;
      count += stripe.count;
    }
    return Map.of(
      "compressionHits", this.hits.sum(),
      "compressionMisses", this.misses.sum(),
      "compressionBytes", size,
      "compressionEntries", count,
      "encodedHits", this.encodedHits.sum()
    );
  }

  /**
   * Hardware-accelerated dual-half CRC32C (uses x86 crc32q SIMD intrinsic) producing 64-bit hash + length.
   */
  private static Key hashKey(ByteBuf source, int threshold) {
    int length = source.readableBytes();
    int readerIndex = source.readerIndex();
    CRC32C crc = THREAD_CRC32C.get();
    int half = length >>> 1;
    long h1;
    long h2;
    if (source.hasArray()) {
      byte[] arr = source.array();
      int base = source.arrayOffset() + readerIndex;
      crc.reset();
      crc.update(arr, base, half);
      h1 = crc.getValue();
      crc.reset();
      crc.update(arr, base + half, length - half);
      h2 = crc.getValue();
    } else if (source.nioBufferCount() == 1) {
      ByteBuffer nio = source.nioBuffer(readerIndex, half);
      crc.reset();
      crc.update(nio);
      h1 = crc.getValue();
      ByteBuffer nio2 = source.nioBuffer(readerIndex + half, length - half);
      crc.reset();
      crc.update(nio2);
      h2 = crc.getValue();
    } else {
      byte[] tmp = new byte[length];
      source.getBytes(readerIndex, tmp);
      crc.reset();
      crc.update(tmp, 0, half);
      h1 = crc.getValue();
      crc.reset();
      crc.update(tmp, half, length - half);
      h2 = crc.getValue();
    }
    // Mix first/last 8 bytes into upper 32 bits for extra collision resistance at zero cost
    long head = length >= 8 ? source.getLongLE(readerIndex) : length;
    long tail = length >= 16 ? source.getLongLE(readerIndex + length - 8) : ~length;
    return new Key(threshold, length, (h1 << 32) | (head & 0xffffffffL), (h2 << 32) | (tail & 0xffffffffL));
  }

  private static final class Stripe {
    private final StampedLock lock = new StampedLock();
    private final HashMap<Key, Node> map = new HashMap<>(64);
    private final long maxBytes;
    private Node hand;
    volatile long bytes;
    volatile int count;

    Stripe(long maxBytes) {
      this.maxBytes = maxBytes;
    }

    Node getNode(Key key) {
      long stamp = this.lock.tryOptimisticRead();
      if (stamp != 0L) {
        Node node = this.map.get(key);
        if (this.lock.validate(stamp)) {
          if (node != null && !node.referenced) {
            node.referenced = true;
          }
          return node;
        }
      }
      stamp = this.lock.readLock();
      try {
        Node node = this.map.get(key);
        if (node != null && !node.referenced) {
          node.referenced = true;
        }
        return node;
      } finally {
        this.lock.unlockRead(stamp);
      }
    }

    Node put(Key key, byte[] framed, int prefixLen, int weight) {
      if (weight > this.maxBytes) {
        return null;
      }
      long stamp = this.lock.writeLock();
      try {
        Node existing = this.map.get(key);
        if (existing != null) {
          return existing;
        }
        Node node = new Node(key, framed, prefixLen, weight);
        this.map.put(key, node);
        if (this.hand == null) {
          node.next = node;
          node.prev = node;
          this.hand = node;
        } else {
          Node tail = this.hand.prev;
          tail.next = node;
          node.prev = tail;
          node.next = this.hand;
          this.hand.prev = node;
        }
        this.bytes += weight;
        while (this.bytes > this.maxBytes && this.hand != null) {
          Node cur = this.hand;
          if (cur.referenced) {
            cur.referenced = false;
            this.hand = cur.next;
          } else {
            cur.evicted = true;
            this.map.remove(cur.key);
            this.bytes -= cur.weight;
            if (cur.next == cur) {
              this.hand = null;
            } else {
              cur.prev.next = cur.next;
              cur.next.prev = cur.prev;
              this.hand = cur.next;
            }
          }
        }
        this.count = this.map.size();
        return node;
      } finally {
        this.lock.unlockWrite(stamp);
      }
    }
  }

  static final class Node {
    final Key key;
    final byte[] framed;
    final int prefixLen;
    final int weight;
    final Lookup lookup;
    Node prev;
    Node next;
    volatile boolean referenced = true;
    volatile boolean evicted;

    Node(Key key, byte[] framed, int prefixLen, int weight) {
      this.key = key;
      this.framed = framed;
      this.prefixLen = prefixLen;
      this.weight = weight;
      this.lookup = new Lookup(key, framed, prefixLen, this);
    }
  }

  record Key(int threshold, int size, long hashA, long hashB) {}

  record Lookup(Key key, byte[] framed, int prefixLen, Node node) {
    boolean hit() {
      return this.framed != null;
    }
  }

  static final class Alias {
    final int packetId;
    final Key key;
    volatile Node node;

    Alias(int packetId, Key key, Node node) {
      this.packetId = packetId;
      this.key = key;
      this.node = node;
    }
  }
}
