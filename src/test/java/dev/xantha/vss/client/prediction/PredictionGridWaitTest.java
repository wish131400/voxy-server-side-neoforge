package dev.xantha.vss.client.prediction;

import java.util.concurrent.*;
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

    @Test void publicWaitRetriesOnlyCurrentWorkAndDoesNotRetainCallbacks() {
        var queue = new PredictionGridWait.Queue<Integer>();
        var old = new CompletableFuture<Integer>();
        var current = new CompletableFuture<Integer>();
        PredictionGridWait.enter();
        try {
            var wait = assertThrows(PredictionGridWait.class, () -> PredictionBackendReadiness.await(old));
            queue.defer(1, wait.ready, 0, 1, 2, 3);
            assertFalse(queue.blocked(1, 1, 1, 2, 4));
            var retry = assertThrows(PredictionGridWait.class, () -> PredictionBackendReadiness.await(current));
            queue.defer(1, retry.ready, 2, 1, 2, 4);
            old.complete(7);
            assertTrue(queue.blocked(1, 3, 1, 2, 4));
            assertEquals(0, current.getNumberOfDependents());
            assertFalse(queue.blocked(1, 1_000_000_002L, 1, 2, 4));
            assertFalse(current.isDone());
            queue.defer(1, current, 4, 1, 2, 4);
            queue.clear();
            assertFalse(current.isDone());
            current.complete(9);
            assertFalse(queue.blocked(1, 5, 1, 2, 4));
            assertEquals(9, PredictionBackendReadiness.await(current));
        } finally { PredictionGridWait.leave(); }
    }

    @Test void completionDuringUnwindReplacesAnOlderBlock() {
        var queue = new PredictionGridWait.Queue<Integer>();
        var old = new CompletableFuture<Void>();
        queue.defer(1, old, 0, 1, 2, 3);
        queue.defer(1, CompletableFuture.completedFuture(null), 1, 1, 2, 4);
        assertEquals(0L, queue.snapshot().get("tracked"));
        assertFalse(old.isDone());
    }

    @Test void synchronousFallbackCanBeInterruptedWithoutCancellingSharedWork() throws Exception {
        var entered = new CountDownLatch(1);
        var producer = new CompletableFuture<Integer>() {
            @Override public Integer get() throws InterruptedException, ExecutionException {
                entered.countDown();
                return super.get();
            }
        };
        var follower = new FutureTask<Boolean>(() -> {
            PredictionGridWait.enter();
            PredictionGridWait.leave();
            assertThrows(CancellationException.class, () -> PredictionBackendReadiness.await(producer));
            return Thread.currentThread().isInterrupted();
        });
        var thread = new Thread(follower);
        thread.start();
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            thread.interrupt();
            assertTrue(follower.get(5, TimeUnit.SECONDS));
            assertFalse(producer.isDone());
        } finally { producer.complete(42); }
        assertEquals(42, PredictionBackendReadiness.await(producer));
    }

    @Test void synchronousCallerReceivesResultWhileGridFollowerCanCancelIndependently() throws Exception {
        var producer = new CompletableFuture<Integer>();
        var worker = Executors.newSingleThreadExecutor();
        try {
            var sync = worker.submit(() -> PredictionBackendReadiness.await(producer));
            PredictionGridWait.enter();
            try {
                Thread.currentThread().interrupt();
                assertThrows(CancellationException.class, () -> PredictionBackendReadiness.await(producer));
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
                PredictionGridWait.leave();
            }
            assertTrue(producer.complete(17));
            assertEquals(17, sync.get(5, TimeUnit.SECONDS));
        } finally { worker.shutdownNow(); }
    }

    @Test void cancelledAndFailedProducersAreTerminalNotYields() {
        var cancelled = new CompletableFuture<Void>();
        cancelled.cancel(false);
        var cause = new IllegalStateException();
        PredictionGridWait.enter();
        try {
            assertThrows(CancellationException.class, () -> PredictionBackendReadiness.await(cancelled));
            assertSame(cause, assertThrows(CompletionException.class,
                    () -> PredictionBackendReadiness.await(CompletableFuture.failedFuture(cause))).getCause());
        } finally { PredictionGridWait.leave(); }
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
