package me.mapacheee.extendedhorizons.view;

import me.mapacheee.extendedhorizons.compat.PacketAccess;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChunkPlanTest {

  @Test
  void schedulesEveryNewlyExposedChunkIncludingTheNativeBoundary() {
    for (int radius : new int[]{3, 8, 32, 64}) {
      ViewSnapshot start = new ViewSnapshot(null, -15, 4, radius / 2, radius, 0, true);
      for (int dx : new int[]{-4, -2, -1, 0, 1, 2, 4}) {
        for (int dz : new int[]{-3, -1, 0, 1, 3}) {
          ViewSnapshot next = new ViewSnapshot(null, start.x() + dx, start.z() + dz,
            start.nativeDistance(), radius, 1, true);
          ChunkPlan plan = new ChunkPlan();
          plan.move(start, next);
          Set<Long> candidates = new HashSet<>();
          while (!plan.isEmpty()) {
            candidates.add(plan.first());
            plan.advance();
          }
          for (int z = next.z() - radius; z <= next.z() + radius; z++) {
            for (int x = next.x() - radius; x <= next.x() + radius; x++) {
              if (extended(next, x, z) && !extended(start, x, z)) {
                assertTrue(candidates.contains(PacketAccess.chunkKey(x, z)),
                  "missing (" + x + "," + z + ") for r=" + radius + " step=(" + dx + "," + dz + ")");
              }
            }
          }
        }
      }
    }
  }

  @Test
  void keepsServingTheOriginalSweepWhileCrossingChunkBoundaries() {
    ChunkPlan plan = new ChunkPlan();
    ViewSnapshot start = new ViewSnapshot(null, 0, 0, 4, 32, 0, true);
    ViewSnapshot view = start;
    plan.rebuild(view);
    Set<Long> delivered = new HashSet<>();
    for (int tick = 0; tick < 2000; tick++) {
      ViewSnapshot next = new ViewSnapshot(null, 1 - view.x(), 0, 4, 32, view.x() == 0 ? 1 : 5, true);
      plan.move(view, next);
      view = next;
      for (int slot = 0; slot < 8 && !plan.isEmpty(); slot++) {
        long key = plan.first();
        assertEquals(key, plan.first()); // A denied read must leave the candidate available.
        plan.advance();
        if (extended(view, ChunkPos.getX(key), ChunkPos.getZ(key))) {
          delivered.add(key);
        }
      }
    }
    for (int z = -32; z <= 32; z++) {
      for (int x = -32; x <= 32; x++) {
        if (extended(start, x, z) && extended(new ViewSnapshot(null, 1, 0, 4, 32, 1, true), x, z)) {
          assertTrue(delivered.contains(PacketAccess.chunkKey(x, z)));
        }
      }
    }
  }

  @Test
  void symmetricExitCrescentMatchesCylindricalRetainedBoundary() {
    for (int radius : new int[]{4, 16, 32}) {
      int retain = radius + ChunkStream.RETAIN_MARGIN;
      ViewSnapshot start = new ViewSnapshot(null, 10, -7, 4, radius, 0, true);
      for (int dx = -1; dx <= 1; dx++) {
        for (int dz = -1; dz <= 1; dz++) {
          if (dx == 0 && dz == 0) {
            continue;
          }
          ViewSnapshot next = new ViewSnapshot(null, start.x() + dx, start.z() + dz, 4, radius, 1, true);
          long[] exits = ChunkOrder.moveOffsets(retain, -dx, -dz, false);
          Set<Long> exited = new HashSet<>();
          for (long off : exits) {
            exited.add(PacketAccess.chunkKey(start.x() + ChunkPos.getX(off), start.z() + ChunkPos.getZ(off)));
          }
          for (int z = start.z() - retain - 1; z <= start.z() + retain + 1; z++) {
            for (int x = start.x() - retain - 1; x <= start.x() + retain + 1; x++) {
              boolean expectedExit = ChunkStream.retained(start, x, z) && !ChunkStream.retained(next, x, z);
              assertEquals(expectedExit, exited.contains(PacketAccess.chunkKey(x, z)),
                "exit mismatch (" + x + "," + z + ") r=" + radius + " step=(" + dx + "," + dz + ")");
            }
          }
        }
      }
    }
  }

  @Test
  void startCursorBinarySearchNeverSkipsExtendedChunks() {
    for (int dir = 0; dir <= 8; dir++) {
      long[] offsets = ChunkOrder.offsets(32, dir);
      int nativeDist = 10;
      int cursor = ChunkOrder.startCursor(offsets, nativeDist - 1);
      assertTrue(cursor > 0 && cursor < offsets.length);
      ViewSnapshot view = new ViewSnapshot(null, 0, 0, nativeDist, 32, dir, true);
      for (int i = 0; i < cursor; i++) {
        long off = offsets[i];
        assertFalse(extended(view, ChunkPos.getX(off), ChunkPos.getZ(off)),
          "startCursor skipped extended chunk at index " + i + " dir=" + dir);
      }
    }
  }

  private static boolean extended(ViewSnapshot view, int x, int z) {
    return !ChunkStream.inNativeRange(view, x, z)
      && ChunkTrackingView.isWithinDistance(view.x(), view.z(), view.distance(), x, z, false);
  }
}
