package dev.xantha.vss.client.prediction;

import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PredictionGridWaitTest {
    @Test void onlyFollowersOfCheckpointableWorkCanYield() {
        var future = new CompletableFuture<Void>();
        PredictionGridWait.yieldIfPending(future);
        PredictionGridWait.enter();
        try {
            var wait = assertThrows(PredictionGridWait.class, () -> PredictionGridWait.yieldIfPending(future));
            assertSame(future, wait.ready);
            assertFalse(future.isCancelled());
            future.complete(null);
            PredictionGridWait.yieldIfPending(future);
        } finally { PredictionGridWait.leave(); }
        PredictionGridWait.yieldIfPending(new CompletableFuture<>());
    }

    @Test void readyFailureCaptureAndTimeoutAllReleaseWithoutCancellingProducer() {
        var queue = new PredictionGridWait.Queue<Integer>();
        var future = new CompletableFuture<Void>();
        for (int i=0; i<80; i++) queue.defer(i, future, 0, 1, 2, 3);
        assertEquals(64L, queue.snapshot().get("tracked"));
        assertFalse(queue.blocked(0, 1, 1, 2, 3));
        assertTrue(queue.blocked(79, 1, 1, 2, 3));
        assertFalse(queue.blocked(79, 1, 2, 2, 3));
        assertFalse(queue.blocked(78, 1, 1, 2, 4));
        assertFalse(queue.blocked(77, 1, 1, 3, 3));
        assertFalse(queue.blocked(76, 1_000_000_000L, 1, 2, 3));
        assertFalse(future.isCancelled());
        future.completeExceptionally(new IllegalStateException());
        assertFalse(queue.blocked(75, 1, 1, 2, 3));
        queue.clear();
        assertEquals(0L, queue.snapshot().get("tracked"));
    }
}
