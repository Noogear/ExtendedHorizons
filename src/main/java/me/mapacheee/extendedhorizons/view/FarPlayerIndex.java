package me.mapacheee.extendedhorizons.view;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import me.mapacheee.extendedhorizons.compat.PacketAccess;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.world.level.ChunkPos;
import org.bukkit.World;
import org.bukkit.entity.Player;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Copy-on-write spatial index for far-player targets.
 * Reads are 100% wait-free with primitive long cell keys (zero Long boxing, zero iterators)
 * and write top-K nearest snapshots directly into caller-owned scratch arrays (zero PriorityQueue/Candidate allocation).
 */
final class FarPlayerIndex {

  private static final int CELL_SHIFT = 3;
  private static final FarPlayerState[] EMPTY_PLAYERS = new FarPlayerState[0];

  private final ConcurrentHashMap<World, WorldGrid> worlds = new ConcurrentHashMap<>();

  Cell cell(World world, int x, int z) {
    return new Cell(world, x >> CELL_SHIFT, z >> CELL_SHIFT);
  }

  void move(FarPlayerState player, Cell previous, Cell next) {
    if (previous != null) {
      long prevKey = PacketAccess.chunkKey(previous.x(), previous.z());
      boolean leavingWorld = next == null || next.world() != previous.world();
      WorldGrid grid = this.worlds.get(previous.world());
      if (grid != null && grid.remove(prevKey, player, leavingWorld)) {
        this.worlds.computeIfPresent(previous.world(), (w, g) -> g.isEmpty() ? null : g);
      }
    }
    if (next != null) {
      long nextKey = PacketAccess.chunkKey(next.x(), next.z());
      WorldGrid grid = this.worlds.computeIfAbsent(next.world(), ignored -> new WorldGrid());
      grid.add(nextKey, player);
    }
  }

  List<FarPlayerState.Snapshot> candidates(Player viewer, ViewSnapshot view, ChunkStream stream, int limit) {
    return this.candidates(viewer, view, stream, limit, null);
  }

  List<FarPlayerState.Snapshot> candidates(Player viewer, ViewSnapshot view, ChunkStream stream, int limit,
    QueryScratch scratch) {
    if (!view.enabled() || limit <= 0) {
      return List.of();
    }
    WorldGrid grid = this.worlds.get(view.world());
    if (grid == null) {
      return List.of();
    }
    FarPlayerState[] all = grid.all;
    if (all.length == 0) {
      return List.of();
    }
    int radius = view.distance();
    int minX = (view.x() - radius) >> CELL_SHIFT;
    int maxX = (view.x() + radius) >> CELL_SHIFT;
    int minZ = (view.z() - radius) >> CELL_SHIFT;
    int maxZ = (view.z() + radius) >> CELL_SHIFT;
    int cellCount = (maxX - minX + 1) * (maxZ - minZ + 1);

    QueryScratch buf = scratch != null ? scratch : new QueryScratch(limit);
    buf.ensure(limit);
    FarPlayerState.Snapshot[] outSnaps = buf.snaps;
    long[] outDists = buf.dists;
    int count = 0;

    if (all.length <= cellCount) {
      for (int i = 0, n = all.length; i < n; i++) {
        count = consider(viewer, view, stream, radius, limit, all[i], outSnaps, outDists, count);
      }
    } else {
      Long2ObjectOpenHashMap<FarPlayerState[]> cells = grid.cells;
      for (int x = minX; x <= maxX; x++) {
        for (int z = minZ; z <= maxZ; z++) {
          FarPlayerState[] players = cells.get(PacketAccess.chunkKey(x, z));
          if (players == null) {
            continue;
          }
          for (int i = 0, n = players.length; i < n; i++) {
            FarPlayerState state = players[i];
            FarPlayerState.Snapshot target = state.snapshot();
            if (target == null || (ChunkPos.getX(target.chunk()) >> CELL_SHIFT) != x
              || (ChunkPos.getZ(target.chunk()) >> CELL_SHIFT) != z) {
              continue;
            }
            count = consider(viewer, view, stream, radius, limit, state, outSnaps, outDists, count);
          }
        }
      }
    }
    if (count == 0) {
      return List.of();
    }
    FarPlayerState.Snapshot[] result = new FarPlayerState.Snapshot[count];
    System.arraycopy(outSnaps, 0, result, 0, count);
    Arrays.fill(outSnaps, 0, count, null);
    return List.of(result);
  }

  private static int consider(Player viewer, ViewSnapshot view, ChunkStream stream, int radius, int limit,
    FarPlayerState state, FarPlayerState.Snapshot[] outSnaps, long[] outDists, int count) {
    FarPlayerState.Snapshot target = state.snapshot();
    if (target == null || target.world() != view.world() || state.player() == viewer) {
      return count;
    }
    int targetX = ChunkPos.getX(target.chunk());
    int targetZ = ChunkPos.getZ(target.chunk());
    if (!ChunkTrackingView.isWithinDistance(view.x(), view.z(), radius, targetX, targetZ, false)
      || stream.tracksNativePlayer(target.nativeId()) || !viewer.canSee(state.player())) {
      return count;
    }
    long dx = targetX - (long) view.x();
    long dz = targetZ - (long) view.z();
    long distSq = dx * dx + dz * dz;
    int id = target.id();

    if (count == limit) {
      int last = limit - 1;
      long worstDist = outDists[last];
      if (distSq > worstDist || (distSq == worstDist && id >= outSnaps[last].id())) {
        return count;
      }
    } else {
      count++;
    }
    int pos = count - 1;
    while (pos > 0) {
      long prevDist = outDists[pos - 1];
      if (prevDist < distSq || (prevDist == distSq && outSnaps[pos - 1].id() <= id)) {
        break;
      }
      outDists[pos] = prevDist;
      outSnaps[pos] = outSnaps[pos - 1];
      pos--;
    }
    outDists[pos] = distSq;
    outSnaps[pos] = target;
    return count;
  }

  static final class QueryScratch {
    FarPlayerState.Snapshot[] snaps;
    long[] dists;

    QueryScratch(int initialCapacity) {
      int cap = Math.max(8, initialCapacity);
      this.snaps = new FarPlayerState.Snapshot[cap];
      this.dists = new long[cap];
    }

    void ensure(int limit) {
      if (this.snaps.length < limit) {
        this.snaps = new FarPlayerState.Snapshot[limit];
        this.dists = new long[limit];
      }
    }
  }

  private static final class WorldGrid {
    private static final Long2ObjectOpenHashMap<FarPlayerState[]> EMPTY_MAP = new Long2ObjectOpenHashMap<>(0);
    volatile Long2ObjectOpenHashMap<FarPlayerState[]> cells = EMPTY_MAP;
    volatile FarPlayerState[] all = EMPTY_PLAYERS;

    synchronized void add(long cellKey, FarPlayerState state) {
      Long2ObjectOpenHashMap<FarPlayerState[]> cur = this.cells;
      FarPlayerState[] arr = cur.get(cellKey);
      FarPlayerState[] nextArr;
      if (arr == null) {
        nextArr = new FarPlayerState[]{state};
      } else {
        for (FarPlayerState existing : arr) {
          if (existing == state) {
            return;
          }
        }
        nextArr = Arrays.copyOf(arr, arr.length + 1);
        nextArr[arr.length] = state;
      }
      Long2ObjectOpenHashMap<FarPlayerState[]> nextMap = cur.isEmpty()
        ? new Long2ObjectOpenHashMap<>(16) : cur.clone();
      nextMap.put(cellKey, nextArr);
      this.cells = nextMap;

      FarPlayerState[] curAll = this.all;
      for (FarPlayerState existing : curAll) {
        if (existing == state) {
          return;
        }
      }
      FarPlayerState[] nextAll = Arrays.copyOf(curAll, curAll.length + 1);
      nextAll[curAll.length] = state;
      this.all = nextAll;
    }

    synchronized boolean remove(long cellKey, FarPlayerState state, boolean removeAll) {
      Long2ObjectOpenHashMap<FarPlayerState[]> cur = this.cells;
      FarPlayerState[] arr = cur.get(cellKey);
      if (arr != null) {
        int len = arr.length;
        for (int i = 0; i < len; i++) {
          if (arr[i] == state) {
            Long2ObjectOpenHashMap<FarPlayerState[]> nextMap = cur.clone();
            if (len == 1) {
              nextMap.remove(cellKey);
            } else {
              FarPlayerState[] nextArr = new FarPlayerState[len - 1];
              if (i > 0) {
                System.arraycopy(arr, 0, nextArr, 0, i);
              }
              if (i < len - 1) {
                System.arraycopy(arr, i + 1, nextArr, i, len - 1 - i);
              }
              nextMap.put(cellKey, nextArr);
            }
            this.cells = nextMap.isEmpty() ? EMPTY_MAP : nextMap;
            break;
          }
        }
      }
      if (removeAll) {
        FarPlayerState[] curAll = this.all;
        int len = curAll.length;
        for (int i = 0; i < len; i++) {
          if (curAll[i] == state) {
            if (len == 1) {
              this.all = EMPTY_PLAYERS;
            } else {
              FarPlayerState[] nextAll = new FarPlayerState[len - 1];
              if (i > 0) {
                System.arraycopy(curAll, 0, nextAll, 0, i);
              }
              if (i < len - 1) {
                System.arraycopy(curAll, i + 1, nextAll, i, len - 1 - i);
              }
              this.all = nextAll;
            }
            break;
          }
        }
      }
      return this.all.length == 0 && this.cells.isEmpty();
    }

    boolean isEmpty() {
      return this.all.length == 0 && this.cells.isEmpty();
    }
  }

  record Cell(World world, int x, int z) {}
}
