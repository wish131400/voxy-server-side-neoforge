package dev.xantha.vss.client.prediction;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FreeTerraForgedReadinessTest {
    @Test void closingWorldReleasesFollowerAndRejectsLatePublication() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var worker = Executors.newSingleThreadExecutor();
        try (var cache = new FreeTerraForgedSamples(2)) {
            var owner = worker.submit(() -> cache.get(1, 2, () -> {
                started.countDown();
                try { assertTrue(release.await(5, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new AssertionError(e); }
                return null; // close must reject the result before insertion
            }));
            assertTrue(started.await(5, TimeUnit.SECONDS));
            PredictionGridWait.enter();
            PredictionGridWait wait;
            try {
                wait = assertThrows(PredictionGridWait.class,
                        () -> cache.get(1, 2, () -> { throw new AssertionError(); }));
            } finally { PredictionGridWait.leave(); }
            assertFalse(wait.ready.isDone());
            assertEquals(0L, cache.performanceSnapshot().get("waits"));
            cache.close();
            assertTrue(wait.ready.isDone());
            assertThrows(CancellationException.class, () -> PredictionBackendReadiness.await(wait.ready));
            release.countDown();
            assertInstanceOf(CancellationException.class, assertThrows(ExecutionException.class,
                    () -> owner.get(5, TimeUnit.SECONDS)).getCause());
            assertEquals(0L, cache.performanceSnapshot().get("entries"));
        } finally { release.countDown(); worker.shutdownNow(); }
    }
}
