package dev.xantha.vss.client.prediction;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/** Optional cooperation between asynchronous terrain backends and prediction grids. */
public final class PredictionBackendReadiness {
    private PredictionBackendReadiness() {}

    /**
     * Await work already owned by an independent producer, never by this call.
     * A checkpointable grid may unwind and retry the sample on a later scheduling
     * turn (including after a timeout). Let unchecked exceptions propagate and
     * look up the current generation's work again on retry. No callback is installed;
     * abandoning a grid never cancels the producer. Complete or cancel the future
     * when its backend closes so synchronous callers can also leave.
     *
     * Outside a resumable grid this waits synchronously. Interruption cancels only
     * this caller and preserves its interrupt status. Producer failures follow
     * {@link CompletableFuture#join()} semantics.
     */
    public static <T> T await(CompletableFuture<T> producer) {
        PredictionGridWait.yieldIfPending(producer);
        try {
            return producer.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Prediction backend wait interrupted");
        } catch (ExecutionException failure) {
            throw new CompletionException(failure.getCause());
        }
    }
}
