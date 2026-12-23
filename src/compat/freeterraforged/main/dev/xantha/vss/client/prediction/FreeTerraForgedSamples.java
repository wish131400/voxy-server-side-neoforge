package dev.xantha.vss.client.prediction;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

/** World-owned immutable columns, shared by LODs. A cancelled query never becomes a cached answer. */
final class FreeTerraForgedSamples implements AutoCloseable {
    private final int capacity;
    private final Long2ObjectLinkedOpenHashMap<ClientColumnSample> answers = new Long2ObjectLinkedOpenHashMap<>(256);
    private final ConcurrentHashMap<Long, CompletableFuture<ClientColumnSample>> pending = new ConcurrentHashMap<>();
    private final LongAdder hits = new LongAdder(), loads = new LongAdder(), waits = new LongAdder();
    private final LongAdder evictions = new LongAdder(), failures = new LongAdder();
    private final LongAdder loadNanos = new LongAdder(), waitNanos = new LongAdder();
    private boolean closed;

    FreeTerraForgedSamples(int capacity) { this.capacity = capacity; }

    ClientColumnSample cached(int x, int z) {
        long key = (long) x << 32 | z & 0xffffffffL;
        synchronized (answers) {
            check();
            var cached = answers.getAndMoveToLast(key);
            if (cached != null) hits.increment();
            return cached;
        }
    }

    ClientColumnSample get(int x, int z, Supplier<ClientColumnSample> query) {
        var hit = cached(x, z);
        if (hit != null) return hit;
        long key = (long) x << 32 | z & 0xffffffffL;
        var future = new CompletableFuture<ClientColumnSample>();
        var previous = pending.putIfAbsent(key, future);
        if (previous != null) {
            long started = System.nanoTime();
            boolean yielded = false;
            try { return PredictionBackendReadiness.await(previous); }
            catch (PredictionGridWait wait) {
                yielded = true;
                throw wait;
            } catch (CompletionException failure) {
                if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
                if (failure.getCause() instanceof Error error) throw error;
                throw failure;
            } finally {
                if (!yielded) {
                    waits.increment();
                    waitNanos.add(System.nanoTime() - started);
                }
            }
        }
        try {
            // An answer may have been published between the first lookup and becoming the owner.
            ClientColumnSample result;
            synchronized (answers) { check(); result = answers.getAndMoveToLast(key); }
            if (result == null) {
                long started = System.nanoTime();
                try { result = query.get(); loads.increment(); }
                finally { loadNanos.add(System.nanoTime() - started); }
            } else hits.increment();
            synchronized (answers) {
                check(); answers.putAndMoveToLast(key, result);
                while (answers.size() > capacity) { answers.removeFirst(); evictions.increment(); }
            }
            future.complete(result);
            return result;
        } catch (RuntimeException | Error failure) {
            failures.increment();
            future.completeExceptionally(failure); throw failure;
        } finally { pending.remove(key, future); }
    }

    private void check() {
        if (closed || Thread.currentThread().isInterrupted()) throw new CancellationException("FTF column query cancelled");
    }
    java.util.Map<String, Long> performanceSnapshot() {
        synchronized (answers) {
            return java.util.Map.of("entries", (long) answers.size(), "hits", hits.sum(), "loads", loads.sum(),
                    "waits", waits.sum(), "evictions", evictions.sum(),
                    "loadNanos", loadNanos.sum(), "waitNanos", waitNanos.sum());
        }
    }

    String diagnostics() {
        synchronized (answers) {
            return "entries=" + answers.size() + ",capacity=" + capacity + ",hits=" + hits.sum()
                    + ",loads=" + loads.sum() + ",waits=" + waits.sum()
                    + ",evictions=" + evictions.sum() + ",failures=" + failures.sum();
        }
    }
    @Override public void close() {
        synchronized (answers) { closed = true; answers.clear(); }
        pending.forEach((key, future) -> future.completeExceptionally(new CancellationException("FTF sampler closed")));
    }
}
