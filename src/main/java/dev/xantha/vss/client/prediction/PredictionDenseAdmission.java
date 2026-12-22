package dev.xantha.vss.client.prediction;

import java.util.HashMap;
import java.util.Map;
import java.util.function.LongUnaryOperator;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTile;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;

/** S23: bounded courtesy to incoming real columns, never an ownership decision. */
final class PredictionDenseAdmission {
    static final long GRACE = 150_000_000L;
    private static final int LIMIT = 512, MAX_SLICES = 6;
    private static final class Turn {
        boolean waited, passed;
        long start;
        int slices;
    }
    private final Map<PredictionTileKey, Turn> turns = new HashMap<>();
    private final Map<PredictionTileKey, Run> running = new HashMap<>();
    private long waits, expired, slices, forced, invalidated, before, after, unavailable;

    static boolean upgrade(PredictionTile tile, int axis, int span, boolean dirty) {
        return tile != null && !dirty && !tile.scopeOnly() && tile.cellAxis() >= PredictionNearPreload.AXIS
                && tile.cellAxis() < axis && span <= 2 * axis;
    }

    private Turn turn(PredictionTileKey key) {
        // Fail open under pressure: evicting a waiting key would restart its grace period.
        if (turns.size() >= LIMIT) return turns.get(key);
        return turns.computeIfAbsent(key, ignored -> new Turn());
    }

    synchronized boolean defer(PredictionTileKey key, long now) {
        Turn t = turn(key);
        if (t == null || t.passed) return false;
        if (!t.waited) { t.waited = true; t.start = now; waits++; }
        if (now - t.start < GRACE) return true;
        t.passed = true;
        expired++;
        return false;
    }

    synchronized boolean slice(PredictionTileKey key, boolean resumed) {
        Turn t = turn(key);
        if (t == null) return false;
        // A checkpoint may be evicted, rejected for size or replaced by a different axis.
        if (t.slices >= MAX_SLICES || t.slices != 0 && !resumed) { forced++; return false; }
        t.slices++;
        slices++;
        return true;
    }

    synchronized void release(PredictionTileKey key) { turns.remove(key); }
    synchronized void clear() { turns.clear(); }

    private long noDemand, lostBefore, lostAfter, lostUnavailable;

    // Only the first invalidation splits a running worker's CPU. Never
    // substitute elapsed time or the invalidating thread's own CPU counter.
    static final class Run {
        final long thread, start;
        long split = -1;
        boolean changed, lost;
        Run(long thread, long start) { this.thread = thread; this.start = start; }
    }
    synchronized Run begin(PredictionTileKey key, long thread, long start) {
        var run = new Run(thread, start);
        running.put(key, run);
        return run;
    }
    void invalidate(PredictionTileKey key, LongUnaryOperator cpu) { split(key, cpu, false); }
    void lostDemand(PredictionTileKey key, LongUnaryOperator cpu) { split(key, cpu, true); }
    private synchronized void split(PredictionTileKey key, LongUnaryOperator cpu, boolean lost) {
        Run run = running.get(key);
        if (run == null || run.changed) return;
        run.changed = true;
        run.lost = lost;
        try { run.split = cpu.applyAsLong(run.thread); }
        catch (UnsupportedOperationException | SecurityException ignored) { run.split = -1; }
    }
    synchronized void finish(PredictionTileKey key, Run run, long end) {
        running.remove(key, run);
        if (!run.changed) return;
        if (run.lost) {
            noDemand++;
            if (run.start <= 0 || run.split < run.start || end < run.split) { lostUnavailable++; return; }
            lostBefore += run.split - run.start;
            lostAfter += end - run.split;
            return;
        }
        invalidated++;
        if (run.start <= 0 || run.split < run.start || end < run.split) { unavailable++; return; }
        before += run.split - run.start;
        after += end - run.split;
    }
    synchronized Map<String, Long> demandSnapshot() {
        return Map.of("invalidated", noDemand, "beforeInvalidationCpuNanos", lostBefore,
                "afterInvalidationCpuNanos", lostAfter, "cpuUnavailable", lostUnavailable);
    }
    synchronized Map<String, Long> snapshot() {
        return Map.of("nearWaits", waits, "graceExpired", expired, "sliceTurns", slices, "forcedTurns", forced,
                "invalidated", invalidated, "beforeInvalidationCpuNanos", before, "afterInvalidationCpuNanos", after,
                "cpuUnavailable", unavailable, "tracked", (long)turns.size());
    }
}
