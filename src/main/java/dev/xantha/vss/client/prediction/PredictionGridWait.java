package dev.xantha.vss.client.prediction;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** A follower may yield only inside a checkpointable grid. Never transfer producer ownership. */
final class PredictionGridWait extends RuntimeException {
    private static final ThreadLocal<Boolean> ALLOWED = new ThreadLocal<>();
    final CompletableFuture<?> ready;

    private PredictionGridWait(CompletableFuture<?> ready) {
        super(null, null, false, false);
        this.ready = ready;
    }

    static void enter() { ALLOWED.set(true); }
    static void leave() { ALLOWED.remove(); }
    static void yieldIfPending(CompletableFuture<?> producer) {
        if (producer.isDone()) return;
        if (Thread.currentThread().isInterrupted())
            throw new java.util.concurrent.CancellationException("Prediction backend wait interrupted");
        if (Boolean.TRUE.equals(ALLOWED.get())) throw new PredictionGridWait(producer);
    }

    // Only poll on normal scheduling turns. Never attach world-retaining callbacks to a backend future.
    static final class Queue<K> {
        private record Block(CompletableFuture<?> ready, long deadline, long epoch, long revision, long navigation) {}
        private final LinkedHashMap<K, Block> waiting = new LinkedHashMap<>();
        private long yields, ready, expired, invalidated;

        synchronized void defer(K key, CompletableFuture<?> future, long now, long epoch, long revision, long navigation) {
            yields++;
            // Completion can race the unwind. Never leave a previous generation blocking this key.
            if (future.isDone()) { waiting.remove(key); ready++; return; }
            if (waiting.size() >= 64 && !waiting.containsKey(key)) waiting.remove(waiting.keySet().iterator().next());
            waiting.put(key, new Block(future, now + 1_000_000_000L, epoch, revision, navigation));
        }

        synchronized boolean blocked(K key, long now, long epoch, long revision, long navigation) {
            Block b = waiting.get(key);
            if (b == null) return false;
            if (epoch != b.epoch || revision != b.revision || navigation != b.navigation) invalidated++;
            else if (b.ready.isDone()) ready++;
            else if (now - b.deadline >= 0) expired++;
            else return true;
            waiting.remove(key);
            return false;
        }

        synchronized void clear() { waiting.clear(); }
        synchronized Map<String, Long> snapshot() {
            return Map.of("tracked", (long)waiting.size(), "yields", yields, "ready", ready,
                    "expired", expired, "invalidated", invalidated);
        }
    }
}
