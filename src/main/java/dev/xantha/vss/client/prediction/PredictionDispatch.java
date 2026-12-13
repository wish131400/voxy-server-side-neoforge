package dev.xantha.vss.client.prediction;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/** Coalesced handoff. Never call the owner while holding the mailbox lock. */
final class PredictionDispatch<K> {
    enum Stage { CACHE, TERRAIN, SURFACE, SURFACE_CACHE }
    enum Wait {
        CPU, MEMORY, CACHE, PROBE, CAPTURE, TERRAIN, SURFACE, DETAIL, SCOPE, REFINEMENT,
        MOTION, BACKGROUND, IDLE, RETRY, STARTUP, RECLAIM, QUEUE, VIEW, IN_FLIGHT
    }
    record Done<K>(K key, long navigation, long revision, long capture, boolean terrain,
                   boolean surfaceNext, boolean cache, boolean generated, long finished) { }
    private final Executor owner;
    private final Runnable wake;
    private final ArrayDeque<Done<K>> mailbox = new ArrayDeque<>();
    private final int limit;
    private boolean posted, running, closed;
    private long wakes, coalesced, overflow, stale, maxDelay, batches, spent;

    PredictionDispatch(int limit, Executor owner, Runnable wake) {
        this.limit = limit;
        this.owner = owner;
        this.wake = wake;
    }

    void finish(Done<K> done) {
        synchronized (this) {
            if (closed) return;
            // Hints can be rebuilt from live demand; never retain a world-sized history.
            if (mailbox.size() == limit) { mailbox.removeFirst(); overflow++; }
            mailbox.addLast(done);
        }
        signal();
    }

    void signal() {
        synchronized (this) {
            if (closed) return;
            if (posted) { coalesced++; return; }
            posted = true;
        }
        try { owner.execute(this::run); }
        catch (RuntimeException failure) {
            synchronized (this) { posted = false; }
            throw failure;
        }
    }

    private void run() {
        synchronized (this) {
            posted = false;
            if (closed) return;
            wakes++;
            running = true;
        }
        try { wake.run(); }
        finally { synchronized (this) { running = false; } }
    }

    int drain(long navigation, long revision, long until, Consumer<Done<K>> accept) {
        int count = 0;
        while (count < 64 && System.nanoTime() < until) {
            Done<K> next;
            synchronized (this) {
                next = mailbox.pollFirst();
                if (next == null) break;
                count++;
                maxDelay = Math.max(maxDelay, System.nanoTime() - next.finished());
                if (next.navigation() != navigation || next.revision() != revision) { stale++; continue; }
            }
            accept.accept(next);
        }
        return count;
    }

    synchronized boolean pending() { return !mailbox.isEmpty(); }
    synchronized boolean busy() { return posted || running || !mailbox.isEmpty(); }
    synchronized void close() { closed = true; mailbox.clear(); }
    synchronized void record(long elapsed) { batches++; spent += elapsed; }
    synchronized Map<String, Object> snapshot() {
        return Map.of("queued",mailbox.size(),"wakes",wakes,"coalesced",coalesced,"stale",stale,
                "overflow",overflow,"maxHandoffNanos",maxDelay,"batches",batches,"dispatchNanos",spent);
    }

    /** Owner only. Keep blocked hints in their original lane, suppress repeat probes in one turn. */
    static final class Waits<K> {
        private record Block(Stage stage, Wait reason, long turn, long since) { }
        private final LinkedHashMap<K, Block> blocked = new LinkedHashMap<>();
        private final long[] counts = new long[Wait.values().length];
        private final int limit;
        private long turn;
        Waits(int limit) { this.limit = limit; }
        void nextTurn() { turn++; }
        void clear() { blocked.clear(); }
        void admitted(K key) { blocked.remove(key); }
        boolean blocked(K key, Stage stage) { return blocked(key, stage, false); }
        boolean blocked(K key, Stage stage, boolean reservedTurn) {
            var block = blocked.get(key);
            // Only these two limits change when a nearby reservation is released.
            if (reservedTurn && block != null && (block.reason == Wait.DETAIL || block.reason == Wait.REFINEMENT)) return false;
            // CPU refusal carries an urgent/fair return code; re-evaluate it in the requesting lane.
            return block != null && block.turn == turn && block.stage == stage && block.reason != Wait.CPU;
        }
        void defer(K key, Stage stage, Wait reason) {
            var previous = blocked.get(key);
            if (previous == null && blocked.size() >= limit) blocked.remove(blocked.keySet().iterator().next());
            long since = previous != null && previous.stage == stage && previous.reason == reason
                    ? previous.since : System.nanoTime();
            blocked.put(key, new Block(stage, reason, turn, since));
            counts[reason.ordinal()]++;
        }
        Map<String, Long> counts() {
            var result = new LinkedHashMap<String, Long>();
            for (var reason : Wait.values()) result.put(reason.name(), counts[reason.ordinal()]);
            return result;
        }
        void describe(K key, long now, Map<String, Object> result) {
            var block = blocked.get(key);
            if (block == null) return;
            result.put("lastWait", block.reason.name());
            result.put("lastWaitStage", block.stage.name());
            result.put("lastWaitAgeSeconds", Math.max(0, now - block.since) / 1e9);
        }
    }
}
