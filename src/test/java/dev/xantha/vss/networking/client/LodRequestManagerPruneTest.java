package dev.xantha.vss.networking.client;

import static dev.xantha.vss.common.PositionUtil.isOutOfRange;
import static dev.xantha.vss.common.PositionUtil.packPosition;
import static dev.xantha.vss.common.VSSConstants.LOD_DISTANCE_BUFFER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.xantha.vss.client.prediction.ClientPredictionState;
import dev.xantha.vss.networking.payloads.SessionConfigS2CPayload;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

class LodRequestManagerPruneTest {
    @Test
    void movementMatchesFullScansIncludingPrioritiesAndLateWrites() throws Exception {
        var expected = new Fixture();
        var actual = new Fixture();
        var random = new Random(0x5eed);
        int x = -16, z = 9, radius = 24;
        List<LongOpenHashSet> retired = new ArrayList<>();
        try (var prediction = Mockito.mockStatic(ClientPredictionState.class)) {
            prediction.when(() -> ClientPredictionState.onDirtyColumnsRetired(Mockito.any(), Mockito.any(long[].class)))
                    .thenAnswer(call -> {
                        assertEquals(actual.manager.lastDimension, call.getArgument(0));
                        retired.add(new LongOpenHashSet(call.<long[]>getArgument(1)));
                        return null;
                    });
            for (int step = 0; step < 120; step++) {
                if (step == 60) {
                    var dirty = new LongOpenHashSet(expected.dirty.keySet());
                    expected.manager.lastDimension = null; // Only capture the production reset notification.
                    expected.reset();
                    actual.reset();
                    assertEquals(List.of(dirty), retired);
                    retired.clear();
                }
                int distance = radius + LOD_DISTANCE_BUFFER;
                // Mix timestamp-only, unavailable-only, dirty-only and overlapping
                // entries. Some writes are already outside the previous square.
                for (int i = 0; i < 450; i++) {
                    int dx = random.nextInt(-distance - 3, distance + 4);
                    int dz = random.nextInt(-distance - 3, distance + 4);
                    if (i < 80) dx = -distance;
                    long p = packPosition(x + dx, z + dz);
                    int flags = random.nextInt(128);
                    expected.add(p, flags, step);
                    actual.add(p, flags, step);
                }
                switch (step % 30) {
                    case 8 -> radius += 9;
                    case 15 -> radius -= 9;
                    case 22 -> { x += 300; z -= 200; }
                    case 0, 1, 2, 3, 4, 5 -> x++;
                    default -> {
                        x += random.nextBoolean() ? 1 : -1;
                        z += random.nextInt(-1, 2);
                    }
                }
                String at = "step " + step;
                expected.queue.recenter(x, z);
                actual.queue.recenter(x, z);
                var stale = expected.scanColumns(x, z, radius + LOD_DISTANCE_BUFFER);
                actual.columns.invoke(actual.manager, x, z, radius + LOD_DISTANCE_BUFFER);
                assertEquals(stale.isEmpty() ? List.of() : List.of(stale), retired, at);
                retired.clear();
                expected.compare(actual, at);
                expected.scanGeneration(x, z, radius);
                actual.generation.invoke(actual.manager, x, z, radius);
                expected.compare(actual, at);
                assertEquals(expected.pollRanks(x, z, at), actual.pollRanks(x, z, at), at);
            }
        }
    }

    static final class Fixture {
        final List<Integer> cancelled = new ArrayList<>();
        final ClientRequestTracker tracker = new ClientRequestTracker(cancelled::add);
        final LodRequestManager manager = new LodRequestManager(null, tracker);
        final DeferredColumnQueue queue = manager.deferredColumns;
        final Long2LongOpenHashMap dirty;
        final Set<Long> unavailable;
        final Method columns = method("pruneAround"), generation = method("pruneStaleGenerationWorkAround");

        @SuppressWarnings("unchecked")
        Fixture() throws Exception {
            manager.sessionConfig = new SessionConfigS2CPayload(1, true, 320, 0, 0, 0, 0, 0, 128, true, 0L, 1L);
            manager.lastDimension = Level.OVERWORLD;
            var field = LodRequestManager.class.getDeclaredField("dirtyColumnTimestamps");
            field.setAccessible(true);
            dirty = (Long2LongOpenHashMap) field.get(manager);
            field = LodRequestManager.class.getDeclaredField("strictUnavailableColumns");
            field.setAccessible(true);
            unavailable = (Set<Long>) field.get(manager);
        }

        private static Method method(String name) throws Exception {
            Method m = LodRequestManager.class.getDeclaredMethod(name, int.class, int.class, int.class);
            m.setAccessible(true);
            return m;
        }

        void reset() {
            manager.forceResync();
            manager.lastDimension = Level.NETHER;
        }

        void add(long p, int flags, int step) {
            if ((flags & 1) != 0) manager.restoreKnownColumn(p, step + 1L);
            if ((flags & 2) != 0) manager.onDirtyColumns(new long[]{p}, new long[]{step + 2L});
            if ((flags & 4) != 0 && !tracker.contains(p) && !manager.dirtyColumns.contains(p))
                manager.onColumnNotGenerated(tracker.track(p, true, false, 1000, 0));
            if ((flags & 8) != 0) queue.defer(p, manager.dirtyColumns.contains(p));
            if ((flags & 16) != 0) manager.diskMissedColumns.add(p);
            if ((flags & 32) != 0 && !tracker.contains(p))
                tracker.track(p, (flags & 64) != 0, manager.dirtyColumns.contains(p), 1000, 0);
        }

        void compare(Fixture other, String at) {
            assertEquals(manager.columnTimestamps, other.manager.columnTimestamps, at);
            assertEquals(dirty, other.dirty, at);
            assertEquals(unavailable, other.unavailable, at);
            assertEquals(manager.dirtyColumns, other.manager.dirtyColumns, at);
            assertEquals(manager.diskMissedColumns, other.manager.diskMissedColumns, at);
            assertEquals(cancelled, other.cancelled, at);
            assertEquals(tracker.size(), other.tracker.size(), at);
            tracker.forEachInFlight(p -> assertEquals(tracker.requestIdFor(p), other.tracker.requestIdFor(p), at));
            assertEquals(queue.queuedEntries(), other.queue.queuedEntries(), at);
            assertEquals(queue.size(), other.queue.size(), at);
            for (long p : queue) assertTrue(other.queue.contains(p), at);
        }

        LongArrayList pollRanks(int x, int z, String at) {
            var order = new LongArrayList();
            queue.pollInto(3, order);
            queue.pollInto(queue.size(), order);
            assertEquals(queue.size(), order.size(), at);
            var seen = new LongOpenHashSet();
            var ranks = new LongArrayList();
            long previous = -1;
            for (long p : order) {
                assertTrue(queue.contains(p) && seen.add(p), at);
                // Urgent rings precede normal rings. Members of a ring may trade places.
                long rank = (manager.dirtyColumns.contains(p) ? 0L : 1L << 32)
                        + LodRequestManager.chebyshevDistance(p, x, z);
                assertTrue(rank >= previous, at);
                ranks.add(rank);
                previous = rank;
            }
            queue.restoreDeferred(order, manager.dirtyColumns::contains);
            return ranks;
        }

        LongOpenHashSet scanColumns(int x, int z, int radius) {
            var stale = new LongOpenHashSet();
            for (long p : manager.columnTimestamps.keySet()) if (isOutOfRange(p, x, z, radius)) stale.add(p);
            for (long p : dirty.keySet()) if (isOutOfRange(p, x, z, radius)) stale.add(p);
            for (long p : unavailable) if (isOutOfRange(p, x, z, radius)) stale.add(p);
            for (long p : stale) {
                unavailable.remove(p);
                manager.columnTimestamps.remove(p);
                manager.dirtyColumns.remove(p);
                dirty.remove(p);
                queue.remove(p);
                manager.diskMissedColumns.remove(p);
            }
            var requests = new LongOpenHashSet();
            tracker.forEachInFlight(p -> {
                if (isOutOfRange(p, x, z, radius)) requests.add(p);
            });
            cancel(requests);
            return stale;
        }

        void scanGeneration(int x, int z, int radius) {
            var requests = new LongOpenHashSet();
            tracker.forEachGenerationInFlight(p -> {
                if (!tracker.isDirtyRefreshPosition(p) && isOutOfRange(p, x, z, radius)) requests.add(p);
            });
            cancel(requests);
            var stale = new LongOpenHashSet();
            for (long p : queue) {
                if (!manager.dirtyColumns.contains(p) && manager.diskMissedColumns.contains(p)
                        && isOutOfRange(p, x, z, radius)) stale.add(p);
            }
            for (long p : stale) {
                queue.remove(p);
                manager.clearMissState(p);
            }
            if (!stale.isEmpty()) queue.compact();
        }

        private void cancel(LongOpenHashSet requests) {
            for (long p : requests) {
                tracker.cancel(p);
                queue.remove(p);
                manager.clearMissState(p);
            }
        }
    }
}
