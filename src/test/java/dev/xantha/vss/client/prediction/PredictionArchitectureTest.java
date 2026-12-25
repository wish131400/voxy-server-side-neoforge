package dev.xantha.vss.client.prediction;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PredictionArchitectureTest {
    @Test void columnsKeepRawKeysThroughMutationAndSnapshots() {
        var snapshots = new PredictionInputSnapshots();
        var keys = Set.of(0L, -1L, Long.MIN_VALUE, Long.MAX_VALUE, -42L << 32 | 27L, 0xffffffffL);
        for (var set : List.of(PredictionColumnSet.tracked(), PredictionColumnSet.concurrent())) {
            set.addAll(keys);
            assertEquals(keys, new HashSet<>(set));
            var saved = snapshots.set(set);
            assertEquals(keys, saved);
            assertThrows(UnsupportedOperationException.class, () -> saved.add(9L));
            var it = set.iterator();
            var removed = it.next();
            it.remove();
            assertFalse(snapshots.set(set).contains(removed));
            set.clear();
            assertEquals(keys, saved);
            assertTrue(snapshots.set(set).isEmpty());
        }
    }

    @Test void closingTicketsTwiceAndClearingPendingKeepsOtherState() {
        var states = new PredictionTileStates<Integer>(11, 1);
        var all = new AtomicInteger();
        var surface = new AtomicInteger();
        var completion = new AtomicInteger();
        var preview = new AtomicInteger();
        var builds = new PredictionBuildLifecycle<>(states, all, surface, completion, preview);
        var first = builds.reserve(true, true, false);
        var second = builds.reserve(false, false, true);
        for (int i = 0; i <= 10; i++) states.flag(i).add(5);
        states.values(0).put(5, 43L);
        first.close();
        first.close();
        assertEquals(1, all.get());
        assertEquals(0, surface.get());
        assertEquals(0, completion.get());
        assertEquals(1, preview.get());
        builds.finish(5);
        builds.finish(5);
        for (int i = 0; i <= 10; i++) assertEquals(i == 0 || i >= 8, states.flag(i).contains(5));
        assertEquals(43L, states.values(0).get(5).longValue());
        second.close();
        assertEquals(0, all.get());
        assertEquals(0, preview.get());
        states.flag(4).add(6);
        builds.finish(6);
        assertEquals(1, states.identities());
    }

    @Test void displacedClimateValuesRequireExactCoordinate() {
        var rows = new PredictionCompiledClimate.Rows();
        long k = Long.MIN_VALUE;
        long collision = k + 1;
        while (((it.unimi.dsi.fastutil.HashCommon.mix(k) ^ it.unimi.dsi.fastutil.HashCommon.mix(collision)) & 255) != 0) collision++;
        assertFalse(rows.restore(0, 0L));
        rows.put(0, k, -3.5);
        rows.put(0, 0L, 7.0);
        assertFalse(rows.restore(0, collision));
        assertTrue(rows.restore(0, k));
        assertEquals(-3.5, rows.values[0]);
        assertTrue(rows.restore(0, 0L));
        assertEquals(7.0, rows.values[0]);
    }
}
