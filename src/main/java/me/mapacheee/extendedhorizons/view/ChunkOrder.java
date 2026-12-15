package me.mapacheee.extendedhorizons.view;

import me.mapacheee.extendedhorizons.compat.PacketAccess;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.world.level.ChunkPos;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicReferenceArray;

public final class ChunkOrder {

  static final int MAX_RADIUS = 128;
  private static final int MAX_MOVE_RADIUS = MAX_RADIUS + ChunkStream.RETAIN_MARGIN;
  private static final int STEP_DIRECTIONS = 8;
  private static final int[] DIRECTION_X = {0, 1, 1, 0, -1, -1, -1, 0, 1};
  private static final int[] DIRECTION_Z = {0, 0, 1, 1, 1, 0, -1, -1, -1};
  private static final long[] EMPTY = new long[0];
  private static final AtomicReferenceArray<long[]> ORDERS = new AtomicReferenceArray<>((MAX_RADIUS + 1) * 9);
  private static final AtomicReferenceArray<long[]> MOVE_ORDERS =
    new AtomicReferenceArray<>((MAX_MOVE_RADIUS + 1) * 2 * STEP_DIRECTIONS);

  private ChunkOrder() {
  }

  public static long[] offsets(int radius, int direction) {
    if (radius < 0 || radius > MAX_RADIUS || direction < 0 || direction > 8) {
      throw new IllegalArgumentException("Invalid chunk radius or direction");
    }
    int key = radius * 9 + direction;
    long[] cached = ORDERS.get(key);
    if (cached != null) {
      return cached;
    }

    List<Offset> list = new ArrayList<>((int) (Math.PI * (radius + 1.5) * (radius + 1.5)) + 16);
    for (int z = -radius; z <= radius; z++) {
      for (int x = -radius; x <= radius; x++) {
        if (ChunkTrackingView.isWithinDistance(0, 0, radius, x, z, false)) {
          list.add(new Offset(x, z));
        }
      }
    }
    Offset[] offsets = list.toArray(Offset[]::new);
    int directionX = DIRECTION_X[direction];
    int directionZ = DIRECTION_Z[direction];
    Comparator<Offset> order = Comparator.comparingInt(Offset::distanceSquared);
    if (direction != 0) {
      order = Comparator.comparingInt(Offset::ring)
        .thenComparingInt(offset -> -(offset.x * directionX + offset.z * directionZ))
        .thenComparing(order);
    }
    Arrays.sort(offsets, order
      .thenComparingInt(Offset::z)
      .thenComparingInt(Offset::x));

    long[] result = new long[offsets.length];
    for (int i = 0; i < offsets.length; i++) {
      Offset offset = offsets[i];
      result[i] = PacketAccess.chunkKey(offset.x, offset.z);
    }
    return ORDERS.compareAndSet(key, null, result) ? result : ORDERS.get(key);
  }

  // Exact smallest integer radius R >= 0 such that x^2 + z^2 <= R^2 + R.
  static int circleRing(int x, int z) {
    long distSq = (long) x * x + (long) z * z;
    int r = (int) Math.sqrt(distSq);
    if (distSq > (long) r * r + r) {
      r++;
    }
    return r;
  }

  // Binary search: offsets are monotonic in circleRing (x^2 + z^2 <= r^2 + r) for all directions.
  static int startCursor(long[] offsets, int innerRadius) {
    if (innerRadius <= 0 || offsets == null || offsets.length == 0) {
      return 0;
    }
    long maxDistSq = (long) innerRadius * innerRadius + innerRadius;
    int lo = 0;
    int hi = offsets.length;
    while (lo < hi) {
      int mid = (lo + hi) >>> 1;
      long off = offsets[mid];
      long x = ChunkPos.getX(off);
      long z = ChunkPos.getZ(off);
      if (x * x + z * z <= maxDistSq) {
        lo = mid + 1;
      } else {
        hi = mid;
      }
    }
    return lo;
  }

  private static int stepIndex(int dx, int dz) {
    int raw = (dx + 1) * 3 + (dz + 1);
    return raw > 4 ? raw - 1 : raw;
  }

  public static long[] moveOffsets(int radius, int dx, int dz, boolean nativeDisk) {
    if (radius < 0) {
      return EMPTY;
    }
    int step = stepIndex(dx, dz);
    int key = ((radius * 2 + (nativeDisk ? 1 : 0)) * STEP_DIRECTIONS) + step;
    if (radius <= MAX_MOVE_RADIUS) {
      long[] cached = MOVE_ORDERS.get(key);
      if (cached != null) {
        return cached;
      }
      long[] result = computeMoveOffsets(radius, dx, dz, nativeDisk);
      return MOVE_ORDERS.compareAndSet(key, null, result) ? result : MOVE_ORDERS.get(key);
    }
    return computeMoveOffsets(radius, dx, dz, nativeDisk);
  }

  private static long[] computeMoveOffsets(int radius, int dx, int dz, boolean nativeDisk) {
    int span = nativeDisk ? radius + 1 : radius;
    List<Offset> list = new ArrayList<>(span * 4 + 4);
    for (int z = -span; z <= span; z++) {
      int width = ChunkPlan.extent(radius, z, nativeDisk);
      if (width < 0) {
        continue;
      }
      int other = ChunkPlan.extent(radius, z + dz, nativeDisk);
      int first = -width;
      int last = width;
      if (other < 0) {
        for (int x = first; x <= last; x++) {
          list.add(new Offset(x, z));
        }
      } else {
        int leftEnd = Math.min(last, -dx - other - 1);
        for (int x = first; x <= leftEnd; x++) {
          list.add(new Offset(x, z));
        }
        int rightStart = Math.max(first, -dx + other + 1);
        for (int x = rightStart; x <= last; x++) {
          list.add(new Offset(x, z));
        }
      }
    }
    list.sort(Comparator.comparingInt(Offset::distanceSquared)
      .thenComparingInt(Offset::z)
      .thenComparingInt(Offset::x));
    long[] result = new long[list.size()];
    for (int i = 0; i < list.size(); i++) {
      Offset o = list.get(i);
      result[i] = PacketAccess.chunkKey(o.x, o.z);
    }
    return result;
  }

  public static int direction(double dx, double dz) {
    if (!Double.isFinite(dx) || !Double.isFinite(dz) || dx * dx + dz * dz < 0.000001) {
      return 0;
    }
    int sector = (int) Math.floor(Math.atan2(dz, dx) * 4.0 / Math.PI + 0.5);
    return Math.floorMod(sector, 8) + 1;
  }

  private record Offset(int x, int z) {

    int ring() {
      return circleRing(this.x, this.z);
    }

    int distanceSquared() {
      return this.x * this.x + this.z * this.z;
    }
  }
}
