package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import java.util.LinkedHashMap;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Predicate;
import static dev.xantha.vss.client.prediction.PredictionTerrainHints.Gate;

/** A claim is installed by admission, not by speculative planning. Client ticks alone touch transport. */
final class PredictionRegionOwnership {
    private static final int LIMIT = 4;
    private static final long SEND_GRACE = 200_000_000L;
    // A transport reset replaces the mailbox. Even an offer racing disconnect cannot reach a new world.
    private static volatile AtomicReferenceArray<Claim> mailbox = new AtomicReferenceArray<>(LIMIT);
    private final LinkedHashMap<PredictionTileKey, Claim> owned = new LinkedHashMap<>();

    private static final class Claim {
        final PredictionTileKey key;
        final int step, axis;
        final long started;
        final AtomicReferenceArray<Claim> session;
        volatile PredictionTerrainHints.GridTicket ticket;
        volatile boolean released;
        Claim(PredictionTileKey key, int step, int axis, long now, AtomicReferenceArray<Claim> session) {
            this.key = key; this.step = step; this.axis = axis; this.started = now; this.session = session;
        }
        boolean waiting(long now) {
            if (released || session != mailbox) return false;
            var t = ticket;
            return t == null ? now - started < SEND_GRACE : !t.complete() && now - t.deadline < 0;
        }
        void release() { release(Gate.REGION_RELEASE); }
        void release(Gate reason) {
            released = true;
            var t = ticket;
            if (t != null) t.cancelRegion(reason);
        }
    }

    static void resetTransport() { mailbox = new AtomicReferenceArray<>(LIMIT); }
    static void drain(long now) {
        var queue = mailbox;
        // Match the two new offers per player per server tick. No world or manager callbacks here.
        int sent = 0;
        for (int i = 0; i < LIMIT && sent < 2; i++) {
            var c = queue.getAndSet(i, null);
            if (c == null || !c.waiting(now)) continue;
            int span = c.axis * c.step;
            var t = PredictionTerrainHints.anticipateGrid(c.key.dimension().location(), c.key.tileX() * span,
                    c.key.tileZ() * span, c.step, c.axis, now, c.started);
            if (t == null) { c.released = true; Gate.OWNER_LOCAL.hit(); continue; }
            c.ticket = t;
            if (c.released) t.cancelRegion();
            sent++;
        }
    }

    // The remaining methods are owned by the tile manager's admission lock.
    // A successful rear job is data, not a request to launch a client worker.
    boolean park(PredictionTileKey key, int step, int axis, long now) {
        if (!PredictionTerrainHints.parkRegion(key,step,axis,now)) return false;
        release(key);
        return true;
    }
    private Claim release(PredictionTileKey key) {
        var c = owned.remove(key);
        if (c != null) c.release();
        return c;
    }
    // Reserve at most one of the four transport slots for speculative work.
    private PredictionTileKey speculative;
    boolean speculative(PredictionTileKey key) { return key.equals(speculative) && owned.containsKey(key); }
    // A speculative ticket has no local continuation, even when the plan changes or its halo expires.
    boolean finishOffer(PredictionTileKey key, long now) {
        var c = owned.get(key);
        if (c == null || c.waiting(now)) return false;
        if (park(key,c.step,c.axis,now)) return false;
        release(key);
        Gate.REAR_BACKOFF.hit();
        return true;
    }
    boolean canOffer() { return !full() && (speculative == null || !owned.containsKey(speculative)); }
    void offered(PredictionTileKey key) { speculative = key; }
    boolean full() { return owned.size() >= LIMIT; }
    boolean contains(PredictionTileKey key) { return owned.containsKey(key); }
    boolean claim(PredictionTileKey key, int step, int axis, long now) {
        var queue = mailbox;
        if (full() || owned.containsKey(key) || !PredictionTerrainHints.regionMode()) return false;
        var c = new Claim(key, step, axis, now, queue);
        for (int i = 0; i < LIMIT; i++) if (queue.compareAndSet(i, null, c)) {
            if (key.equals(speculative)) speculative = null;
            owned.put(key, c);
            Gate.OWNER_CLAIM.hit();
            return true;
        }
        return false;
    }
    boolean holds(PredictionTileKey key, int axis, boolean eligible, long now) {
        var c = owned.get(key);
        if (c == null || c.released) return false;
        if (eligible && c.axis == axis && c.waiting(now)) return true;
        var t = c.ticket;
        c.release(t != null && now - t.deadline >= 0 ? t.timeout() : Gate.REGION_INELIGIBLE);
        return false;
    }
    void prune(Predicate<PredictionTileKey> needed) {
        owned.values().removeIf(c -> {
            if (needed.test(c.key)) return false;
            c.release(Gate.REGION_PRUNED); Gate.OWNER_WITHDRAWN.hit(); return true;
        });
    }
    // Keep the local retry even if the original queue was rebuilt while the camera moved.
    void expedite(Predicate<PredictionTileKey> urgent) {
        for (var c : owned.values()) if (!c.released && urgent.test(c.key)) c.release(Gate.REGION_URGENT);
    }
    PredictionTileKey next(long now) {
        for (var c : owned.values()) if (!c.waiting(now)) return c.key;
        return null;
    }
    // Keep a terminal claim through CPU/queue refusals: retry locally, never submit it twice.
    void admitted(PredictionTileKey key) {
        var c = release(key);
        if (c == null) return;
        if (c.ticket != null && c.ticket.delivered()) Gate.OWNER_RESUMED.hit();
        else Gate.OWNER_FALLBACK.hit();
    }
    void rotate(PredictionTileKey key) {
        var c = owned.remove(key);
        if (c != null) owned.put(key, c);
    }
    void clear() { owned.values().forEach(Claim::release); owned.clear(); speculative = null; }
}
