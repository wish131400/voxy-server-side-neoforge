package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import dev.xantha.vss.client.prediction.PredictionDispatch.Stage;
import dev.xantha.vss.client.prediction.PredictionDispatch.Wait;

class PredictionDispatchTest {
    private PredictionDispatch.Done<Integer> done(int key, long navigation, long revision) {
        return new PredictionDispatch.Done<>(key, navigation, revision, 0, true, false, false, true, System.nanoTime());
    }

    @Test void concurrentFinishesPostOneOwnerWakeAndRetainDistinctKeys() throws Exception {
        var owner = new ConcurrentLinkedQueue<Runnable>();
        var wakes = new AtomicInteger();
        var queue = new PredictionDispatch<Integer>(128, owner::add, wakes::incrementAndGet);
        var producers = Executors.newFixedThreadPool(4);
        try {
            for (int i = 0; i < 128; i++) {
                int key = i;
                producers.execute(() -> queue.finish(done(key, 1, 2)));
            }
        } finally { producers.shutdown(); }
        assertTrue(producers.awaitTermination(5, TimeUnit.SECONDS));
        assertEquals(1, owner.size());
        owner.remove().run();
        assertEquals(1, wakes.get());
        var seen = new HashSet<Integer>();
        assertEquals(64, queue.drain(1, 2, Long.MAX_VALUE, item -> seen.add(item.key())));
        assertTrue(queue.busy());
        queue.drain(1, 2, Long.MAX_VALUE, item -> seen.add(item.key()));
        assertEquals(128, seen.size());
        assertFalse(queue.busy());
    }

    @Test void ignoresRetiredViewsAndRevisionsAndClosesBeforeQueuedWake() {
        var owner = new ArrayDeque<Runnable>();
        var queue = new PredictionDispatch<Integer>(3, owner::add, () -> fail("closed world woke"));
        queue.finish(done(0, 1, 1));
        queue.finish(done(1, 1, 2));
        queue.finish(done(2, 2, 1));
        queue.finish(done(3, 2, 2));
        var seen = new ArrayList<Integer>();
        assertEquals(0, queue.drain(2, 2, System.nanoTime(), item -> fail()));
        queue.drain(2, 2, Long.MAX_VALUE, item -> seen.add(item.key()));
        assertEquals(java.util.List.of(3), seen);
        assertEquals(1L, queue.snapshot().get("overflow"));
        assertEquals(2L, queue.snapshot().get("stale"));
        queue.close();
        queue.finish(done(4, 2, 2));
        owner.remove().run();
        assertFalse(queue.busy());
    }

    @Test void cacheRefusalDoesNotBlockGenerationOrLoseUrgentCpuTurn() {
        var waits = new PredictionDispatch.Waits<Integer>(2);
        waits.defer(1, Stage.CACHE, Wait.CACHE);
        assertTrue(waits.blocked(1, Stage.CACHE));
        assertFalse(waits.blocked(1, Stage.TERRAIN));
        waits.defer(1, Stage.SURFACE, Wait.MEMORY);
        assertFalse(waits.blocked(1, Stage.TERRAIN));
        waits.nextTurn();
        assertFalse(waits.blocked(1, Stage.SURFACE));
        waits.defer(1, Stage.TERRAIN, Wait.CPU);
        assertFalse(waits.blocked(1, Stage.TERRAIN));
    }
}
