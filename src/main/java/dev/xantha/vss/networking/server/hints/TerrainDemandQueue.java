package dev.xantha.vss.networking.server.hints;

import java.util.LinkedHashMap;

/** One server-thread inbox per session. In-flight bits stay pending so duplicates merge in place. */
final class TerrainDemandQueue {
    static final int TTL = 60, MAX_GRIDS = 12, MAX_REQUESTS_PER_TICK = 4;
    record Grid(int x, int z, int step) {
        boolean valid() {
            return (step == 4 || step == 8 || step == 16 || step == 32 || step == 64)
                    && ((x | z) & 3) == 0 && x >= -30_000_000 && z >= -30_000_000
                    && x < 30_000_000 - 7 * step && z < 30_000_000 - 7 * step;
        }
        int blockX(int slot) { return x + (slot & 7) * step; }
        int blockZ(int slot) { return z + (slot >> 3) * step; }
        int local(int slot) { return (blockZ(slot) & 12) | ((blockX(slot) & 15) >> 2); }
    }
    static final class Request {
        final Grid grid;
        final int start;
        long mask;
        int retryAt, retries;
        boolean running;
        Request(Grid grid, long mask, int tick) {
            this.grid = grid;
            this.mask = mask;
            start = retryAt = tick;
        }
    }
    private final LinkedHashMap<Grid, Request> pending = new LinkedHashMap<>();
    private int tick, received;
    final int cx, cz;
    volatile boolean cancelled;

    TerrainDemandQueue(int cx, int cz) { this.cx = cx; this.cz = cz; }
    // Keep small movements across chunk boundaries; every point is revalidated against the live player.
    boolean current(int x, int z) {
        return !cancelled && Math.abs((long)cx - x) <= 4 && Math.abs((long)cz - z) <= 4;
    }
    boolean offer(Grid grid, long mask, int now) {
        if (tick != now) { received = 0; tick = now; }
        if (cancelled || received >= MAX_REQUESTS_PER_TICK || mask == 0 || !grid.valid()) return false;
        received++;
        var prior = pending.get(grid);
        if (prior != null) {
            prior.mask |= mask;
        } else {
            if (pending.size() >= MAX_GRIDS) return false;
            pending.put(grid, new Request(grid, mask, now));
        }
        return true;
    }
    boolean prune(int now) {
        pending.values().removeIf(r -> now - r.start >= TTL);
        return pending.isEmpty() && now != tick;
    }
    Request next(int now) {
        for (int n = pending.size(); n > 0; n--) {
            var r = pending.pollFirstEntry().getValue();
            pending.put(r.grid, r);
            if (!r.running && now - r.retryAt >= 0) return r;
        }
        return null;
    }
    void finish(Request r, long processed, long unknown, int now) {
        r.running = false;
        r.mask &= ~processed;
        // A real read may complete after the demand. Never promote an index miss to ABSENT.
        if (r.mask == unknown && unknown != 0) {
            if (++r.retries <= 2) r.retryAt = now + 5;
            else r.mask = 0;
        }
        if (r.mask == 0) pending.remove(r.grid, r);
    }
}
