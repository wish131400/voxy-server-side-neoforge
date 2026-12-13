package dev.xantha.vss.compat;

import it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/** Failure history belongs to one renderer, never to the shared update worker. */
final class VoxyPublicationFeedback {
    private static final int RETRIES = 2;
    private static final int HISTORY = 1024;
    private record Failure(long version, boolean withdrawal, int attempts) { }
    private final Map<Long, Failure> failed = new HashMap<>();
    private volatile boolean pendingRetries;
    private final Long2LongLinkedOpenHashMap remeshes = new Long2LongLinkedOpenHashMap();
    // Only deferred edits block the strict handoff. The native pipeline already
    // tracks the original request. Never extend the deadline on another edit.
    private final VoxyPendingSections deferred = new VoxyPendingSections();
    static final long REMESH_TIMEOUT = 250_000_000L;
    private final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap sentVersions = new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap();
    private long merged, timedOut, republished, staleCoalesced;
    private final long[] commitWaits = new long[512];
    private long commits, droppedSamples;
    private long failures, retries, exhausted, fallbackFaces, lastLog;
    private volatile long pressureYields;

    synchronized boolean retry(long position, long version, boolean withdrawal) {
        failures++;
        Failure previous = failed.get(position);
        int attempts = previous != null && previous.version == version && previous.withdrawal == withdrawal
                ? previous.attempts + 1 : 1;
        // Never evict an outstanding retry for another position: a corrupt region
        // larger than the history could otherwise cycle forever through the queue.
        if (attempts > RETRIES || previous == null && failed.size() >= HISTORY) {
            failed.remove(position);
            exhausted++;
            return false;
        }
        failed.put(position, new Failure(version, withdrawal, attempts));
        pendingRetries = true;
        retries++;
        return true;
    }

    void succeeded(long position, long version, boolean withdrawal) {
        if (!pendingRetries) return;
        synchronized (this) {
            Failure item = failed.get(position);
            if (item != null && item.version == version && item.withdrawal == withdrawal) failed.remove(position);
            pendingRetries = !failed.isEmpty();
        }
    }
    synchronized void resetPending() {
        failed.clear(); pendingRetries = false; remeshes.clear(); sentVersions.clear(); deferred.clear();
    }
    synchronized void retire(long position) { failed.remove(position); cancelRemesh(position); }
    synchronized void cancelRemesh(long position) {
        if (remeshes.remove(position) != 0) {
            sentVersions.remove(position);
            deferred.remove(position);
        }
    }
    synchronized void remesh(long position, long now) { remesh(position, now, -1); }
    synchronized void remesh(long position, long now, long version) {
        if (remeshes.size() >= 8192 && !remeshes.containsKey(position)) { droppedSamples++; return; }
        remeshes.putAndMoveToLast(position, now);
        sentVersions.put(position, version);
    }
    // A stale callback does not own a newer native request. Never cancel or
    // reissue that request just because another old result arrived.
    synchronized boolean replacementPending(long position, long version, long now) {
        if (version < 0 || !remeshes.containsKey(position) || sentVersions.get(position) != version
                || now - remeshes.get(position) >= REMESH_TIMEOUT) return false;
        staleCoalesced++;
        return true;
    }
    synchronized boolean merge(long position, long now) {
        long started = remeshes.get(position);
        if (started == 0) return false;
        if (now - started >= REMESH_TIMEOUT) {
            cancelRemesh(position);
            timedOut++;
            return false;
        }
        deferred.add(position);
        merged++;
        return true;
    }
    boolean pending(int minX, int minZ, int maxX, int maxZ) {
        return deferred.intersects(minX, minZ, maxX, maxZ);
    }
    synchronized boolean due(long now) {
        return !remeshes.isEmpty() && now - remeshes.get(remeshes.firstLongKey()) >= REMESH_TIMEOUT;
    }
    synchronized void expire(long now, java.util.Set<Long> dirty) {
        for (int i = 0; i < 256 && due(now); i++) {
            long pos = remeshes.firstLongKey();
            remeshes.removeFirstLong();
            sentVersions.remove(pos);
            timedOut++;
            if (deferred.contains(pos)) {
                dirty.add(pos);
                deferred.remove(pos);
                republished++;
            }
        }
    }
    synchronized void committed(long position) {
        long started = remeshes.remove(position);
        if (started != 0) {
            sentVersions.remove(position);
            deferred.remove(position);
            commitWaits[(int) (commits++ % commitWaits.length)] = System.nanoTime() - started;
        }
    }
    synchronized void fallbackFace() { fallbackFaces++; }
    synchronized boolean shouldLog() {
        long now = System.nanoTime();
        if (lastLog != 0 && now - lastLog < 5_000_000_000L) return false;
        lastLog = now;
        return true;
    }

    static int batchLimit(int backlog, int normal) {
        return backlog >= 512 ? 8 : backlog >= 128 ? 64 : normal;
    }
    // Only the update worker writes this counter.
    void pressureYield() { pressureYields++; }
    synchronized Map<String, Object> snapshot() {
        long[] sorted = Arrays.copyOf(commitWaits, (int) Math.min(commits, commitWaits.length));
        Arrays.sort(sorted);
        long p95 = sorted.length == 0 ? 0 : sorted[(sorted.length * 95 - 1) / 100];
        return Map.of("failures", failures, "retries", retries, "exhausted", exhausted,
                "neighborFallbacks", fallbackFaces, "pressureYields", pressureYields,
                "remeshCommitSamples", commits, "remeshCommitP95Nanos", p95,
                "pendingCommitSamples", remeshes.size(), "droppedCommitSamples", droppedSamples,
                "inFlight", Map.of("merged", merged, "deferred", deferred.size(),
                        "expired", timedOut, "republished", republished, "staleCoalesced", staleCoalesced));
    }
}
