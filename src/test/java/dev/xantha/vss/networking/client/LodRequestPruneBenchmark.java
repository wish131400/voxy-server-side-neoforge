package dev.xantha.vss.networking.client;

import static dev.xantha.vss.common.PositionUtil.packPosition;
import static dev.xantha.vss.common.VSSConstants.LOD_DISTANCE_BUFFER;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.management.ManagementFactory;
import org.junit.jupiter.api.Test;

/** A moving window with 500 receipts and 100 deferred misses leaving per step. */
class LodRequestPruneBenchmark {
    private static final int RADIUS = 320;
    private static final int KEEP = RADIUS + LOD_DISTANCE_BUFFER;

    @Test
    void compareMovingWindows() throws Exception {
        var clock = ManagementFactory.getThreadMXBean();
        var baseline = new LodRequestManagerPruneTest.Fixture();
        var current = new LodRequestManagerPruneTest.Fixture();
        for (var f : new LodRequestManagerPruneTest.Fixture[]{baseline, current}) {
            for (int i = 0; i < 600; i++) received(f, i - KEEP);
            for (int i = 0; i < 400; i++) waiting(f, i - RADIUS);
            f.queue.recenter(0, 0);
        }
        current.columns.invoke(current.manager, 0, 0, KEEP);
        long[] full = new long[2], queued = new long[2];
        long strips = 0, outside = 0;
        for (int x = 1; x <= 200; x++) {
            // Alternate A/B and B/A. Split A into two equal, order-balanced
            // groups within the same walk for a CPU timer noise comparison.
            int group = (x - 1) / 2 % 2;
            for (int pass = 0; pass < 2; pass++) {
                boolean old = (x + pass) % 2 == 1;
                var f = old ? baseline : current;
                assertEquals(300_000, f.manager.columnTimestamps.size());
                assertEquals(40_000, f.queue.size());
                long start = clock.getCurrentThreadCpuTime();
                if (old) f.scanColumns(x, 0, KEEP);
                else f.columns.invoke(f.manager, x, 0, KEEP);
                received(f, x + KEEP);
                long middle = clock.getCurrentThreadCpuTime();
                f.queue.recenter(x, 0);
                if (old) f.scanGeneration(x, 0, RADIUS);
                else f.generation.invoke(f.manager, x, 0, RADIUS);
                waiting(f, x + 399 - RADIUS);
                long end = clock.getCurrentThreadCpuTime();
                if (old) {
                    full[group] += middle - start;
                    queued[group] += end - middle;
                } else {
                    strips += middle - start;
                    outside += end - middle;
                }
            }
        }
        baseline.compare(current, "after 200 crossings");
        System.out.printf("pruneAround CPU ns: full=%d (%d + %d) strips=%d%n",
                full[0] + full[1], full[0], full[1], strips);
        System.out.printf("pruneStaleGenerationWorkAround CPU ns: full=%d (%d + %d) outside=%d%n",
                queued[0] + queued[1], queued[0], queued[1], outside);
    }

    private static void received(LodRequestManagerPruneTest.Fixture f, int x) {
        for (int z = -250; z < 250; z++) f.manager.restoreKnownColumn(packPosition(x, z), 1L);
    }

    private static void waiting(LodRequestManagerPruneTest.Fixture f, int x) {
        for (int i = 0; i < 100; i++) {
            long p = packPosition(x, i < 50 ? i - 300 : i + 200);
            f.queue.defer(p);
            f.manager.diskMissedColumns.add(p);
        }
    }
}
