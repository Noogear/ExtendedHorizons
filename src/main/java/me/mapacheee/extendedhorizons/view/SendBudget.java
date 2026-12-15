package me.mapacheee.extendedhorizons.view;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

public final class SendBudget {

  private static final int FP_SHIFT = 10;
  private static final long FP_ONE = 1L << FP_SHIFT;
  private static final int CLAIM_BATCH = 32 * 1024;

  private final long rate;
  private final double ratePerNano;
  private final long burst;
  private final long burstFp;
  private final AtomicLong availableFp;
  private final AtomicLong updated;
  private final Set<Share> participants = ConcurrentHashMap.newKeySet();
  private final AtomicLong nextCount = new AtomicLong();
  private volatile int active = 1;
  private volatile long shareBurst;
  private volatile double shareRatePerNano;

  // Single-threaded fast-path state for per-player budgets
  private double localAvailable;
  private long localUpdated = System.nanoTime();

  public SendBudget(long rate) {
    this.rate = rate;
    this.ratePerNano = rate / 1.0e9;
    this.burst = Math.max(65536, rate / 10);
    this.burstFp = this.burst << FP_SHIFT;
    this.availableFp = new AtomicLong(this.burstFp);
    this.updated = new AtomicLong(System.nanoTime());
    this.localAvailable = this.burst;
    this.shareBurst = this.burst;
    this.shareRatePerNano = this.ratePerNano;
  }

  public boolean take(int bytes, long now) {
    return this.takeGlobalCas(bytes, now);
  }

  public void refund(int bytes) {
    if (bytes <= 0) {
      return;
    }
    long addFp = (long) bytes << FP_SHIFT;
    while (true) {
      long cur = this.availableFp.get();
      long next = Math.min(this.burstFp, cur + addFp);
      if (cur == next || this.availableFp.compareAndSet(cur, next)) {
        return;
      }
    }
  }

  /**
   * Unsynchronized fast path for single-threaded (EventLoop-confined) per-player budgets.
   */
  boolean takeLocal(int bytes, long now) {
    if (now > this.localUpdated) {
      this.localAvailable = Math.min(this.burst, this.localAvailable + (now - this.localUpdated) * this.ratePerNano);
      this.localUpdated = now;
    }
    if (this.localAvailable < Math.min(bytes, this.burst)) {
      return false;
    }
    this.localAvailable -= bytes;
    return true;
  }

  void refundLocal(int bytes) {
    this.localAvailable = Math.min(this.burst, this.localAvailable + bytes);
  }

  void adjustLocal(int delta) {
    this.localAvailable = Math.min(this.burst, this.localAvailable - delta);
  }

  public Share share() {
    return new Share(this);
  }

  public void remove(Share share) {
    if (share.budget == this && share.registered) {
      this.participants.remove(share);
      share.registered = false;
      this.nextCount.set(0L);
      if (share.claimedGlobal > 0) {
        this.refund(share.claimedGlobal);
        share.claimedGlobal = 0;
      }
    }
  }

  public boolean take(int bytes, long now, Share share) {
    if (share.budget != this) {
      throw new IllegalArgumentException("Share belongs to a different budget");
    }
    if (!share.registered) {
      this.participants.add(share);
      share.registered = true;
      this.nextCount.set(0L);
    }
    if (now > share.demanded) {
      share.demanded = now;
    }
    long nc = this.nextCount.get();
    if (now >= nc && this.nextCount.compareAndSet(nc, now + 100_000_000L)) {
      int count = 0;
      for (Share participant : this.participants) {
        if (now - participant.demanded < 1_000_000_000L) {
          count++;
        }
      }
      int nextActive = Math.max(1, count);
      if (nextActive != this.active) {
        long sr = this.rate / nextActive;
        this.shareBurst = Math.max(65536, sr / 10);
        this.shareRatePerNano = sr / 1.0e9;
        this.active = nextActive;
      }
    }
    long shareBurst = this.shareBurst;
    if (now > share.updated) {
      share.available = Math.min(shareBurst, share.available + (now - share.updated) * this.shareRatePerNano);
      share.updated = now;
    }
    if (share.available < Math.min(bytes, shareBurst)) {
      return false;
    }
    if (share.claimedGlobal < bytes) {
      int need = bytes - share.claimedGlobal;
      int batch = (int) Math.min(this.burst, Math.max(need, Math.min(CLAIM_BATCH, shareBurst)));
      if (this.takeGlobalCas(batch, now)) {
        share.claimedGlobal += batch;
      } else if (!this.takeGlobalCas(need, now)) {
        return false;
      } else {
        share.claimedGlobal += need;
      }
    }
    share.claimedGlobal -= bytes;
    share.available -= bytes;
    return true;
  }

  private boolean takeGlobalCas(int bytes, long now) {
    this.refillGlobalCas(now);
    long costFp = (long) bytes << FP_SHIFT;
    long minNeedFp = Math.min((long) bytes, this.burst) << FP_SHIFT;
    while (true) {
      long cur = this.availableFp.get();
      if (cur < minNeedFp) {
        return false;
      }
      long next = cur - costFp;
      if (this.availableFp.compareAndSet(cur, next)) {
        return true;
      }
    }
  }

  private void refillGlobalCas(long now) {
    long last = this.updated.get();
    if (now <= last) {
      return;
    }
    long elapsed = now - last;
    if (elapsed < 100_000L) {
      return;
    }
    if (!this.updated.compareAndSet(last, now)) {
      return;
    }
    double add = elapsed * this.ratePerNano * FP_ONE;
    long addFp = add >= Long.MAX_VALUE ? this.burstFp : (long) add;
    if (addFp <= 0) {
      return;
    }
    while (true) {
      long cur = this.availableFp.get();
      long next = Math.min(this.burstFp, cur + addFp);
      if (cur == next || this.availableFp.compareAndSet(cur, next)) {
        return;
      }
    }
  }

  public static final class Share {
    private final SendBudget budget;
    private long updated = System.nanoTime();
    private volatile long demanded;
    private double available;
    private int claimedGlobal;
    private volatile boolean registered;

    private Share(SendBudget budget) {
      this.budget = budget;
    }

    void adjust(int delta) {
      this.available = Math.min(this.budget.burst, this.available - delta);
      this.claimedGlobal -= delta;
    }
  }
}
