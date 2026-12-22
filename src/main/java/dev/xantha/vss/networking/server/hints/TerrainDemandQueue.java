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
    private record Page(Grid grid, boolean prediction) {}
    static final class Request {
        private final Page page;
        boolean prediction() { return page.prediction; }
        final Grid grid;
        final int start;
        long mask;
        int retryAt, retries;
        boolean running;
        Request(Page page, long mask, int tick) {
            this.page = page;
            this.grid = page.grid;
            this.mask = mask;
            start = retryAt = tick;
        }
    }
    private final LinkedHashMap<Page, Request> pending = new LinkedHashMap<>();
    private int tick, received;
    final int cx, cz;
    volatile boolean cancelled;

    TerrainDemandQueue(int cx, int cz) { this.cx = cx; this.cz = cz; }
    // Keep small movements across chunk boundaries; every point is revalidated against the live player.
    boolean current(int x, int z) {
        return !cancelled && Math.abs((long)cx - x) <= 4 && Math.abs((long)cz - z) <= 4;
    }
    boolean canOffer(int now) {
        return !cancelled && (tick != now || received < MAX_REQUESTS_PER_TICK);
    }
    boolean offer(Grid grid, long mask, int now) {
        return offer(grid, mask, 0, now);
    }
    // One wire demand, one rate charge. Never promote an outer bit on movement or merge.
    boolean offer(Grid grid, long trusted, long prediction, int now) {
        if (tick != now) { received = 0; tick = now; }
        if (!canOffer(now) || !grid.valid()) return false;
        received++;
        if ((trusted | prediction) == 0 || (trusted & prediction) != 0) return false;
        var inner = new Page(grid, false);
        var outer = new Page(grid, true);
        int added = trusted != 0 && !pending.containsKey(inner) ? 1 : 0;
        if (prediction != 0 && !pending.containsKey(outer)) added++;
        if (pending.size() + added > MAX_GRIDS) return false;
        merge(inner, trusted, now);
        merge(outer, prediction, now);
        return true;
    }
    private void merge(Page page, long mask, int now) {
        if (mask != 0) pending.computeIfAbsent(page, key -> new Request(key, 0, now)).mask |= mask;
    }
    boolean prune(int now) {
        pending.values().removeIf(r -> now - r.start >= TTL);
        return pending.isEmpty() && now != tick;
    }
    Request next(int now) {
        for (int n = pending.size(); n > 0; n--) {
            var r = pending.pollFirstEntry().getValue();
            pending.put(r.page, r);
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
        if (r.mask == 0) pending.remove(r.page, r);
    }
}
