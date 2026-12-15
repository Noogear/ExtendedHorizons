package me.mapacheee.extendedhorizons.chunk;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import java.util.concurrent.TimeUnit;

/**
 * Per-chunk COLD/HOT circuit breaker preventing rebuild storms under redstone/piston/water activity.
 */
final class DirtyPolicy {

  private static final int HOT_STREAK_THRESHOLD = 4;
  private static final long HOT_REFRESH_NANOS = TimeUnit.SECONDS.toNanos(12);
  private static final long QUIET_RESET_NANOS = TimeUnit.SECONDS.toNanos(30);
  private static final long COLD_COOLDOWN_NANOS = TimeUnit.MILLISECONDS.toNanos(400);

  private final Long2ObjectOpenHashMap<ChunkActivity> states = new Long2ObjectOpenHashMap<>();

  synchronized long recordDirtyAndGetDelayNanos(long key, long now, boolean hasInFlight) {
    ChunkActivity activity = this.states.get(key);
    if (activity == null) {
      if (this.states.size() > 8192) {
        this.states.clear();
      }
      activity = new ChunkActivity(now);
      this.states.put(key, activity);
      return hasInFlight ? COLD_COOLDOWN_NANOS : 0L;
    }
    if (now - activity.lastDirtyAt >= QUIET_RESET_NANOS) {
      activity.streak = 1;
      activity.hot = false;
    } else {
      activity.streak++;
      if (activity.streak >= HOT_STREAK_THRESHOLD) {
        activity.hot = true;
      }
    }
    activity.lastDirtyAt = now;
    if (activity.hot) {
      long remaining = activity.nextAllowedAt - now;
      if (remaining > 0) {
        return remaining;
      }
      activity.nextAllowedAt = now + HOT_REFRESH_NANOS;
      return hasInFlight ? HOT_REFRESH_NANOS : 0L;
    }
    return hasInFlight ? COLD_COOLDOWN_NANOS : 0L;
  }

  synchronized void clear() {
    this.states.clear();
  }

  private static final class ChunkActivity {
    long lastDirtyAt;
    long nextAllowedAt;
    int streak = 1;
    boolean hot;

    ChunkActivity(long now) {
      this.lastDirtyAt = now;
    }
  }
}
