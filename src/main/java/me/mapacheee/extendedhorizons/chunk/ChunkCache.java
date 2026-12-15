package me.mapacheee.extendedhorizons.chunk;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.StampedLock;
import java.util.function.Consumer;

/**
 * 16-way striped StampedLock cache with primitive long keys and Clock-LRU eviction.
 */
final class ChunkCache {

  static final Object MISS = new Object();
  private static final int STRIPES = 16;
  private static final int STRIPE_MASK = STRIPES - 1;

  private final Stripe[] stripes = new Stripe[STRIPES];
  private final ReentrantLock evictionLock = new ReentrantLock();
  private final long maxBytes;
  private long totalBytes;
  private Node clockHead;
  private Node clockHand;
  private int clockCount;

  ChunkCache(long maxBytes) {
    this.maxBytes = Math.max(1024L * 1024L, maxBytes);
    for (int i = 0; i < STRIPES; i++) {
      this.stripes[i] = new Stripe();
    }
  }

  private static int stripeIndex(long key) {
    long h = key ^ (key >>> 33);
    h *= 0xff51afd7ed558ccdL;
    h ^= h >>> 33;
    return (int) h & STRIPE_MASK;
  }

  Object get(long key, long now) {
    Stripe stripe = this.stripes[stripeIndex(key)];
    long stamp = stripe.lock.tryOptimisticRead();
    Node node = stripe.map.get(key);
    if (!stripe.lock.validate(stamp)) {
      stamp = stripe.lock.readLock();
      try {
        node = stripe.map.get(key);
      } finally {
        stripe.lock.unlockRead(stamp);
      }
    }
    if (node == null || node.removed) {
      return MISS;
    }
    if (now >= node.expires) {
      this.remove(key, node);
      return MISS;
    }
    if (!node.accessed) {
      node.accessed = true;
    }
    return node.data;
  }

  void put(long key, ChunkData data, int weight, long expires, Consumer<Integer> onBytesDelta) {
    if (weight <= 0 || weight > this.maxBytes) {
      return;
    }
    Node fresh = new Node(key, data, weight, expires);
    Stripe stripe = this.stripes[stripeIndex(key)];
    Node old;
    long stamp = stripe.lock.writeLock();
    try {
      old = stripe.map.put(key, fresh);
      if (old != null) {
        old.removed = true;
      }
    } finally {
      stripe.lock.unlockWrite(stamp);
    }

    int delta = weight - (old != null ? old.weight : 0);
    if (delta != 0 && onBytesDelta != null) {
      onBytesDelta.accept(delta);
    }

    this.evictionLock.lock();
    try {
      if (old != null) {
        this.unlinkClock(old);
        this.totalBytes -= old.weight;
      }
      this.linkClock(fresh);
      this.totalBytes += weight;
      this.evictIfNeeded(onBytesDelta);
    } finally {
      this.evictionLock.unlock();
    }
  }

  void remove(long key) {
    Stripe stripe = this.stripes[stripeIndex(key)];
    Node old;
    long stamp = stripe.lock.writeLock();
    try {
      old = stripe.map.remove(key);
      if (old != null) {
        old.removed = true;
      }
    } finally {
      stripe.lock.unlockWrite(stamp);
    }
    if (old != null) {
      this.evictionLock.lock();
      try {
        this.unlinkClock(old);
        this.totalBytes -= old.weight;
      } finally {
        this.evictionLock.unlock();
      }
    }
  }

  private void remove(long key, Node expected) {
    Stripe stripe = this.stripes[stripeIndex(key)];
    boolean removed = false;
    long stamp = stripe.lock.writeLock();
    try {
      Node current = stripe.map.get(key);
      if (current == expected) {
        stripe.map.remove(key);
        expected.removed = true;
        removed = true;
      }
    } finally {
      stripe.lock.unlockWrite(stamp);
    }
    if (removed) {
      this.evictionLock.lock();
      try {
        this.unlinkClock(expected);
        this.totalBytes -= expected.weight;
      } finally {
        this.evictionLock.unlock();
      }
    }
  }

  void clear() {
    for (Stripe stripe : this.stripes) {
      long stamp = stripe.lock.writeLock();
      try {
        for (Node n : stripe.map.values()) {
          n.removed = true;
        }
        stripe.map.clear();
      } finally {
        stripe.lock.unlockWrite(stamp);
      }
    }
    this.evictionLock.lock();
    try {
      this.clockHead = null;
      this.clockHand = null;
      this.clockCount = 0;
      this.totalBytes = 0;
    } finally {
      this.evictionLock.unlock();
    }
  }

  private void linkClock(Node node) {
    if (this.clockHead == null) {
      node.next = node;
      node.prev = node;
      this.clockHead = node;
      this.clockHand = node;
    } else {
      Node tail = this.clockHead.prev;
      node.next = this.clockHead;
      node.prev = tail;
      tail.next = node;
      this.clockHead.prev = node;
    }
    this.clockCount++;
  }

  private void unlinkClock(Node node) {
    if (node.next == null || node.prev == null) {
      return;
    }
    if (node.next == node) {
      this.clockHead = null;
      this.clockHand = null;
    } else {
      node.prev.next = node.next;
      node.next.prev = node.prev;
      if (this.clockHead == node) {
        this.clockHead = node.next;
      }
      if (this.clockHand == node) {
        this.clockHand = node.next;
      }
    }
    node.next = null;
    node.prev = null;
    this.clockCount--;
  }

  private void evictIfNeeded(Consumer<Integer> onBytesDelta) {
    int guard = this.clockCount * 2 + 4;
    while (this.totalBytes > this.maxBytes && this.clockHand != null && guard-- > 0) {
      Node candidate = this.clockHand;
      this.clockHand = candidate.next;
      if (candidate.removed) {
        this.unlinkClock(candidate);
        continue;
      }
      if (candidate.accessed) {
        candidate.accessed = false;
        continue;
      }
      Stripe stripe = this.stripes[stripeIndex(candidate.key)];
      boolean removedFromMap = false;
      long stamp = stripe.lock.writeLock();
      try {
        if (stripe.map.get(candidate.key) == candidate) {
          stripe.map.remove(candidate.key);
          candidate.removed = true;
          removedFromMap = true;
        }
      } finally {
        stripe.lock.unlockWrite(stamp);
      }
      this.unlinkClock(candidate);
      this.totalBytes -= candidate.weight;
      if (removedFromMap && onBytesDelta != null) {
        onBytesDelta.accept(-candidate.weight);
      }
    }
  }

  private static final class Stripe {
    final StampedLock lock = new StampedLock();
    final Long2ObjectOpenHashMap<Node> map = new Long2ObjectOpenHashMap<>(64);
  }

  private static final class Node {
    final long key;
    final ChunkData data;
    final int weight;
    final long expires;
    volatile boolean accessed = true;
    volatile boolean removed;
    Node prev;
    Node next;

    Node(long key, ChunkData data, int weight, long expires) {
      this.key = key;
      this.data = data;
      this.weight = weight;
      this.expires = expires;
    }
  }
}
