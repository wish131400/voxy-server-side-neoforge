package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.PositionUtil;
import dev.xantha.vss.networking.client.VSSClientNetworking;
import dev.xantha.vss.networking.payloads.TerrainRegionC2SPayload;
import dev.xantha.vss.networking.payloads.TerrainRegionS2CPayload;
import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.networking.payloads.TerrainBatchS2CPayload;
import dev.xantha.vss.networking.payloads.TerrainDemandC2SPayload;
import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload;
import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload.Point;
import it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap;
import java.io.IOException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.network.PacketDistributor;

/** Direct-mapped, short lived and deliberately separate from capture, persistence and real coverage. */
public final class PredictionTerrainHints {
    private static final LongAdder HITS = new LongAdder();
    public static long hits() { return HITS.sum(); }
    private static final int SIZE = 16384;
    private static final int NEAR = VSSConstants.NEAR_PRELOAD_RADIUS_CHUNKS;
    private static final int QUEUE_LIMIT = 256, PER_TICK = 2, SCAN_LIMIT = 16, RECENT_LIMIT = 128;
    private static final long QUEUE_TTL = 2_000_000_000L, RETRY = 3_000_000_000L, HINT_TTL = 60_000_000_000L;
    private static volatile boolean active;
    private static volatile AtomicReferenceArray<Row> rows = new AtomicReferenceArray<>(SIZE);
    private record Row(ResourceLocation dimension, long key, Point[] samples, long[] expires, long updated) {}
    private record Batch(ResourceLocation dimension, int x, int z, int step) {}
    private record Sent(long expires, long remaining, GridTicket ticket) {
        Sent(long expires, long remaining) { this(expires, remaining, null); }
    }
    // Transport writes under its own lock; scheduling reads only volatile state.
    // One deadline for the whole grid, never extended by partial responses.
    static final class GridTicket {
        volatile long deadline;
        boolean region;
        volatile boolean accepted;
        private volatile Gate cancellation;
        void cancelRegion() { cancelRegion(Gate.REGION_RELEASE); }
        synchronized void cancelRegion(Gate reason) {
            if (region && !complete()) {
                cancellation = reason;
                abandon();
            }
        }
        Gate timeout() { return accepted ? Gate.REGION_TIMEOUT_RESULT : Gate.REGION_TIMEOUT_ACK; }
        private volatile int pages;
        private volatile boolean sent, abandoned;
        void abandon() {
            if (!abandoned) { Gate.GRID_FALLBACK.hit(); abandoned = true; }
        }
        void finishPage(long now) {
            if (--pages == 0 && !abandoned && sent && now - deadline < 0) Gate.GRID_DELIVERED.hit();
        }
        GridTicket(long now) { deadline = now + 350_000_000L; }
        boolean complete() { return abandoned || pages == 0; }
        boolean delivered() { return region && !abandoned && sent && pages == 0; }
        boolean outstanding(long now) { return sent && !complete() && now - deadline < 0; }
        void sent() {
            if (!sent) { Gate.GRID_SENT.hit(); sent = true; }
        }
    }
    private record Window(ResourceLocation dimension, int x, int z, int limit) {
        boolean allows(int bx, int bz) { return allows(bx, bz, limit); }
        boolean allows(int bx, int bz, int radius) {
            long distance = Math.max(Math.abs((long)(bx >> 4) - x), Math.abs((long)(bz >> 4) - z));
            return distance > NEAR && distance <= radius
                    && Math.abs(bx >> 4) < 1_875_000 && Math.abs(bz >> 4) < 1_875_000;
        }
    }
    // Worker submissions share only bounded metadata with the client tick. Sampling stays lock-free.
    private static final LinkedHashMap<Batch, Sent> queued = new LinkedHashMap<>();
    private static final LinkedHashMap<Batch, Sent> recent = new LinkedHashMap<>();
    // Full outer-read misses are a second source of preview coordinates, not proof of air.
    // Keep this lane separate so speculative work cannot evict explicit preview demand.
    private static final LinkedHashMap<Batch, Sent> missing = new LinkedHashMap<>();
    private static long nextMiss, readMisses, missBatches, clipped, alreadyFilled;
    private static volatile boolean eligible;
    enum Gate {
        CANDIDATES, BACKEND, NOT_READY, UNDESIRED, DIRTY, RESIDENT, RESOLUTION, OUTSIDE, SUBMITTED, SUPERSEDED, GRID, LOOKAHEAD, SEEDED_GRIDS, FULLY_SEEDED, GRID_BYPASSES, GRID_PAGES, GRID_BACKPRESSURE,
        OWNER_CLAIM, OWNER_LOCAL, OWNER_WITHDRAWN, OWNER_RESUMED, OWNER_FALLBACK,
        REGION_TIMEOUT_ACK, REGION_TIMEOUT_RESULT, REGION_DIRTY, REGION_WINDOW, REGION_REJECTED,
        REGION_RELEASE, REGION_URGENT, REGION_PRUNED, REGION_INELIGIBLE, REGION_CANCEL_ACKED,
        BASE_SCAN, BASE_OFFER, BASE_COVERED, BASE_BUSY, BASE_CACHE, BASE_WINDOW, BASE_AXIS,
        BASE_RANGE, BASE_INVALID, BASE_PRESENT, BASE_NO_SLOT, BASE_UNUSED_EVICTED, BASE_REJECT_ACKED,
        REAR_OFFER, REAR_BACKOFF, REAR_PARKED, REAR_USED, REAR_TAKEOVER, REGION_ACCEPT, REGION_CANCEL, REGION_LATE, REGION_RECEIVED, REGION_USED, REGION_PARTIAL, REGION_POINTS, RENDERER_LOOKAHEAD, GRID_SENT, GRID_DELIVERED, GRID_FALLBACK, LEASE_GRANTED, LEASE_YIELD, LEASE_TIMEOUT, LEASE_RELEASE, LEASE_URGENT, LEASE_IDLE;
        final LongAdder count = new LongAdder();
        void hit() { count.increment(); }
    }
    static void backend(boolean usable) { eligible = usable; }
    private static volatile Window window;
    private static long enqueued, duplicates, expired, dropped, sent, requested, received, merged, rejected, failures;
    private PredictionTerrainHints() {}
    // Four ways avoid a single hash collision losing a whole page. Writers hold the tick lock.
    private static int slot(long key) {
        int first = (int)it.unimi.dsi.fastutil.HashCommon.mix(key) & (SIZE - 4);
        int victim = first;
        long oldest = Long.MAX_VALUE;
        var table = rows;
        for (int i = first; i < first + 4; i++) {
            Row row = table.get(i);
            if (row != null && row.key == key) return i;
            if (row == null) { victim = i; oldest = Long.MIN_VALUE; }
            else if (row.updated < oldest) { victim = i; oldest = row.updated; }
        }
        return victim;
    }
    private static int local(int x, int z) { return (z & 12) | ((x & 15) >> 2); }

    private static volatile boolean gridBusy;
    static boolean gridBusy() { return gridBusy; }
    static boolean demandEnabled() { return window != null; }

    public static synchronized Map<String, Object> metrics() {
        var gates = new LinkedHashMap<String, Long>();
        for (Gate gate : Gate.values()) gates.put(gate.name(), gate.count.sum());
        return Map.ofEntries(Map.entry("gates", Map.copyOf(gates)), Map.entry("readMisses", readMisses),
                Map.entry("missBatches", missBatches), Map.entry("clipped", clipped), Map.entry("alreadyFilled", alreadyFilled),
                Map.entry("enabled", demandEnabled()), Map.entry("queued", queued.size()),
                Map.entry("recent", recent.size()), Map.entry("enqueued", enqueued), Map.entry("deduplicated", duplicates),
                Map.entry("expired", expired), Map.entry("dropped", dropped), Map.entry("sentBatches", sent),
                Map.entry("requestedPoints", requested), Map.entry("receivedBatches", received),
                Map.entry("mergedPoints", merged), Map.entry("rejectedBatches", rejected),
                Map.entry("sendFailures", failures), Map.entry("previewHits", hits()));
    }

    public static synchronized void clear() {
        disable();
        active = false;
        HITS.reset();
        for (Gate gate : Gate.values()) gate.count.reset();
        readMisses = missBatches = clipped = alreadyFilled = 0;
        rows = new AtomicReferenceArray<>(SIZE);
        enqueued = duplicates = expired = dropped = sent = requested = received = merged = rejected = failures = 0;
    }

    private record Region(ResourceLocation dimension, int x, int z, int step, int axis) {
        boolean inside(Window w) {
            int span = axis * step;
            if (w == null || !dimension.equals(w.dimension) || span < 64 || x % span != 0 || z % span != 0
                    || Math.abs((long)x)+span >= 30_000_000 || Math.abs((long)z)+span >= 30_000_000) return false;
            // Use one anchor snapshot for the entire halo; legacy demand keeps its own limit.
            int radius = wideRegions ? Math.max(w.limit, VSSConstants.MAX_CLIENT_LOD_DISTANCE_CHUNKS) : w.limit;
            return w.allows(x-step, z-step, radius) && w.allows(x+span, z+span, radius)
                    && w.allows(Math.max(x-step, Math.min(w.x*16, x+span)), Math.max(z-step, Math.min(w.z*16, z+span)), radius);
        }
        boolean touches(int cx, int cz) {
            return sampledChunk(cx, x) && sampledChunk(cz, z);
        }
        private boolean sampledChunk(int chunk, int origin) {
            // Strides larger than a chunk leave holes even inside the bounding box.
            int first = (origin-step)>>4;
            return chunk >= first && chunk <= ((origin+axis*step)>>4)
                    && (chunk - first) % Math.max(1, step >> 4) == 0;
        }
        void forEachChunk(java.util.function.LongConsumer visit) {
            anyChunk(chunk -> { visit.accept(chunk); return false; });
        }
        boolean anyChunk(java.util.function.LongPredicate test) {
            int stride = Math.max(1, step >> 4);
            for (int cz = (z-step)>>4; cz <= (z+axis*step)>>4; cz += stride)
                for (int cx = (x-step)>>4; cx <= (x+axis*step)>>4; cx += stride)
                    if (test.test(PositionUtil.packPosition(cx, cz))) return true;
            return false;
        }
        TerrainRegionC2SPayload packet(long id, boolean cancel) {
            return new TerrainRegionC2SPayload(dimension, id, x, z, step, axis, cancel);
        }
    }
    private record PendingRegion(Region key, GridTicket ticket) {}
    private static final class Result {
        final Region key;
        final List<Point> points;
        final long expires;
        // Unpublished and retired results cannot be parked or consumed. Used data stays readable.
        enum State { INACTIVE, READY, PARKED, USED }
        final AtomicReference<State> state = new AtomicReference<>(State.INACTIVE);
        boolean live(long now) { return state.get() != State.INACTIVE && now - expires < 0; }
        boolean park() {
            if (state.compareAndSet(State.READY, State.PARKED)) Gate.REAR_PARKED.hit();
            return state.get() != State.INACTIVE;
        }
        void consume() {
            if (state.compareAndSet(State.READY, State.USED)) return;
            if (state.compareAndSet(State.PARKED, State.USED)) Gate.REAR_USED.hit();
        }
        Result(Region key, List<Point> points, long expires) {
            this.key = key;
            this.points = List.copyOf(points);
            this.expires = expires;
        }
    }
    private static final LinkedHashMap<Long, PendingRegion> requests = new LinkedHashMap<>();
    // Admission may check intact results without waiting on the network tick lock.
    private static final ConcurrentHashMap<Region, Result> grids = new ConcurrentHashMap<>();
    // Intact and partial results share one eviction budget. Only intact results are in grids.
    private static final LinkedHashMap<Region, Result> retainedRegions = new LinkedHashMap<>();
    // Transport is the sole writer. Immutable owner arrays let samplers read without its monitor.
    private static final ConcurrentHashMap<Long, Result[]> byChunk = new ConcurrentHashMap<>();
    private static volatile long invalidations;
    // A claim may still be in the admission mailbox when a dirty notice arrives. Keep only
    // the latest notice per chunk; on overflow fail closed for claims older than the lost history.
    private static final Long2LongLinkedOpenHashMap dirtyChunks = new Long2LongLinkedOpenHashMap();
    private static long forgottenDirty;
    private static boolean historyTruncated;

    private static void forgetRegion(Region key) {
        var old = retainedRegions.remove(key);
        if (old == null) return;
        if (old.state.getAndSet(Result.State.INACTIVE) == Result.State.PARKED) Gate.BASE_UNUSED_EVICTED.hit();
        grids.remove(key);
        key.forEachChunk(chunk -> {
            var owners = byChunk.get(chunk);
            if (owners == null) return;
            for (int i = 0; i < owners.length; i++) if (owners[i] == old) {
                if (owners.length == 1) byChunk.remove(chunk);
                else {
                    var next = Arrays.copyOf(owners, owners.length - 1);
                    System.arraycopy(owners, i + 1, next, i, next.length - i);
                    byChunk.put(chunk, next);
                }
                break;
            }
        });
    }

    private static void publishRegion(Region key, List<Point> points, long now) {
        forgetRegion(key);
        if (retainedRegions.size() >= 128) forgetRegion(retainedRegions.keySet().iterator().next());
        var result = new Result(key, points, now + HINT_TTL);
        retainedRegions.put(key, result);
        grids.put(key, result);
        var single = new Result[]{result};
        key.forEachChunk(chunk -> {
            var owners = byChunk.get(chunk);
            if (owners == null) byChunk.put(chunk, single);
            else {
                var next = Arrays.copyOf(owners, owners.length + 1);
                next[owners.length] = result;
                byChunk.put(chunk, next);
            }
        });
        result.state.set(Result.State.READY);
    }

    // Only inspect grids that actually sample this chunk. Never interpolate between lattice points.
    static Point regionPoint(ResourceLocation dim, int x, int z, long now) {
        if (byChunk.isEmpty()) return null;
        var owners = byChunk.get(PositionUtil.packPosition(x >> 4, z >> 4));
        if (owners == null) return null;
        Point estimate = null;
        for (int i = owners.length - 1; i >= 0; i--) {
            var result = owners[i];
            var k = result.key;
            if (!result.live(now) || !dim.equals(k.dimension)) continue;
            int dx = x - k.x + k.step, dz = z - k.z + k.step;
            int width = k.axis + 2;
            if (dx < 0 || dz < 0 || dx >= width*k.step || dz >= width*k.step
                    || ((dx | dz) & (k.step - 1)) != 0) continue;
            var point = result.points.get(dz / k.step * width + dx / k.step);
            if (point.block() != null) return point;
            if (estimate == null) estimate = point;
        }
        return estimate;
    }
    private static long sequence;
    private static volatile boolean regionsEnabled, wideRegions;
    static boolean supportedStep(int step, int axis) {
        return step <= 64 || (step == 128 && axis == 8 && regionsEnabled && wideRegions);
    }
    static boolean regionMode() { return regionsEnabled && window != null; }
    static boolean regionFits(ResourceLocation dimension, int x, int z, int step, int axis) {
        return supportedStep(step, axis) && new Region(dimension, x, z, step, axis).inside(window);
    }

    static boolean hasRegion(ResourceLocation dim, int x, int z, int step, int axis, long now) {
        var result = grids.get(new Region(dim,x,z,step,axis));
        return result != null && result.live(now);
    }

    static boolean parkRegion(PredictionTileManager.PredictionTileKey key, int step, int axis, long now) {
        int span = axis * step;
        var region = new Region(key.dimension().location(),key.tileX()*span,key.tileZ()*span,step,axis);
        var result = grids.get(region);
        return result != null && result.live(now) && region.inside(window) && result.park();
    }

    private static void clearRegions() {
        regionsEnabled = wideRegions = false;
        PredictionRegionOwnership.resetTransport();
        requests.values().forEach(r -> r.ticket.abandon());
        requests.clear();
        retainedRegions.values().forEach(result -> result.state.set(Result.State.INACTIVE));
        grids.clear();
        retainedRegions.clear(); byChunk.clear();
        dirtyChunks.clear(); historyTruncated = false;
        invalidations++;
    }
    private static GridTicket requestRegion(Region key, long now) {
        if (requests.size() >= 4 || !key.inside(window)) return null;
        var prior = grids.get(key);
        if (prior != null && now - prior.expires < 0) return null;
        for (var r : requests.values()) if (r.key.equals(key)) return null;
        if (!byChunk.isEmpty() && coveredRegion(key, now)) return null;
        var ticket = new GridTicket(now);
        ticket.region = true;
        ticket.pages = 1;
        requests.put(++sequence, new PendingRegion(key, ticket));
        return ticket;
    }
    private static boolean coveredRegion(Region key, long now) {
        // The halo is part of the request. An interior-only hit cannot bypass the server.
        for (int z = -1; z <= key.axis; z++) for (int x = -1; x <= key.axis; x++) {
            if (regionPoint(key.dimension, key.x + x*key.step, key.z + z*key.step, now) == null) return false;
        }
        return true;
    }
    static synchronized void tickRegions(boolean enabled, long now, Consumer<TerrainRegionC2SPayload> sender) {
        tickRegions(enabled, false, now, sender);
    }
    static synchronized void tickRegions(boolean enabled, boolean wide, long now, Consumer<TerrainRegionC2SPayload> sender) {
        if (!enabled || window == null) { if (regionsEnabled) clearRegions(); return; }
        if (wideRegions && !wide) clearRegions();
        wideRegions = wide;
        regionsEnabled = true;
        PredictionRegionOwnership.drain(now);
        for (var it = requests.entrySet().iterator(); it.hasNext();) {
            var item = it.next();
            var r = item.getValue();
            var t = r.ticket;
            Gate reason = t.abandoned ? (t.cancellation == null ? Gate.REGION_RELEASE : t.cancellation)
                    : now - t.deadline >= 0 ? t.timeout() : !r.key.inside(window) ? Gate.REGION_WINDOW : null;
            boolean cancel = reason != null;
            if (cancel) { it.remove(); t.abandon(); if (!t.sent) continue; }
            else if (t.sent) continue;
            try {
                sender.accept(r.key.packet(item.getKey(), cancel));
                if (cancel) {
                    Gate.REGION_CANCEL.hit(); reason.hit();
                    if (t.accepted) Gate.REGION_CANCEL_ACKED.hit();
                } else t.sent();
            } catch (RuntimeException unavailable) { t.abandon(); failures++; }
        }
    }
    public static void accept(TerrainRegionS2CPayload packet) { acceptRegion(packet, System.nanoTime()); }
    static synchronized void acceptRegion(TerrainRegionS2CPayload packet, long now) {
        var r = requests.get(packet.id());
        if (r == null || !r.ticket.outstanding(now) || !r.key.inside(window)) { Gate.REGION_LATE.hit(); return; }
        var t = r.ticket;
        if (packet.status() == TerrainRegionS2CPayload.ACCEPTED) {
            if (!t.accepted) { t.deadline += 650_000_000L; t.accepted = true; Gate.REGION_ACCEPT.hit(); }
            return;
        }
        requests.remove(packet.id());
        if (packet.status() != TerrainRegionS2CPayload.COMPLETE) { if (t.accepted) Gate.BASE_REJECT_ACKED.hit(); Gate.REGION_REJECTED.hit(); t.abandon(); rejected++; return; }
        try {
            var points = packet.unpack();
            int width = r.key.axis + 2;
            if (points.size() != width * width) { t.abandon(); rejected++; return; }
            publishRegion(r.key, points, now);
            active = true;
            t.finishPage(now);
            Gate.REGION_RECEIVED.hit();
        } catch (IOException | RuntimeException invalid) { t.abandon(); failures++; }
    }
    static synchronized List<Point> regionPoints(ResourceLocation dim, int x, int z, int step, int width, long now) {
        if (grids.isEmpty()) return null;
        var result = grids.get(new Region(dim, x + step, z + step, step, width - 2));
        return result == null || now - result.expires >= 0 ? null : result.points;
    }

    private static void disable() {
        clearRegions();
        window = null;
        queued.clear();
        gridBusy = false;
        recent.clear();
        missing.clear();
        nextMiss = 0;
        eligible = false;
    }

    public static synchronized void invalidate(long key) {
        var old = rows.get(slot(key));
        if (old != null && old.key == key) rows.set(slot(key), null);
        // Do not let a late partial reply resurrect a dirty or authoritative chunk.
        int cx = PositionUtil.unpackX(key), cz = PositionUtil.unpackZ(key);
        var owners = byChunk.remove(key);
        if (owners != null) for (var owner : owners) grids.remove(owner.key);
        if (regionsEnabled) {
            dirtyChunks.putAndMoveToLast(key, System.nanoTime());
            if (dirtyChunks.size() > 4096) {
                forgottenDirty = dirtyChunks.removeFirstLong();
                historyTruncated = true;
            }
        }
        invalidations++;
        for (var r : requests.values()) if (r.key.touches(cx, cz)) r.ticket.cancelRegion(Gate.REGION_DIRTY);
        if (window != null && !missing.isEmpty()) {
            Batch b = missGrid(window.dimension, cx, cz);
            var prior = missing.get(b);
            if (prior != null) {
                long remaining = prior.remaining & ~missBit(cx, cz);
                if (remaining == 0) missing.remove(b);
                else missing.put(b, new Sent(prior.expires, remaining));
            }
        }
        for (var entry : recent.entrySet()) {
            var b = entry.getKey();
            var request = entry.getValue();
            if (request.remaining == 0 || cx < (b.x >> 4) || cx > ((b.x + 7*b.step) >> 4)
                    || cz < (b.z >> 4) || cz > ((b.z + 7*b.step) >> 4)) continue;
            long mask = request.remaining;
            for (long bits = mask; bits != 0; bits &= bits - 1) {
                int i = Long.numberOfTrailingZeros(bits);
                if (((b.x + (i & 7)*b.step) >> 4) == cx && ((b.z + (i >> 3)*b.step) >> 4) == cz)
                    mask &= ~(1L << i);
            }
            if (mask != request.remaining && request.ticket != null) request.ticket.abandon();
            entry.setValue(new Sent(request.expires, mask, request.ticket));
        }
    }

    static boolean intersects(ResourceLocation dimension, long x, long z, int step, int axis) {
        var w = window;
        if (w == null || !w.dimension.equals(dimension)) return false;
        long span = (long) (axis - 1) * step;
        long left = (x >> 4) - w.x, right = ((x + span) >> 4) - w.x;
        long top = (z >> 4) - w.z, bottom = ((z + span) >> 4) - w.z;
        return left <= w.limit && right >= -w.limit && top <= w.limit && bottom >= -w.limit
                && (left < -NEAR || right > NEAR || top < -NEAR || bottom > NEAR);
    }

    private static Batch missGrid(ResourceLocation dim, int cx, int cz) {
        return new Batch(dim, (cx & ~7) << 4, (cz & ~7) << 4, 16);
    }
    private static long missBit(int cx, int cz) { return 1L << ((cz & 7) * 8 + (cx & 7)); }

    public static void noteReadMiss(long key) {
        if (eligible) noteReadMiss(key, System.nanoTime());
    }
    static synchronized void noteReadMiss(long key, long now) {
        var w = window;
        int cx = PositionUtil.unpackX(key), cz = PositionUtil.unpackZ(key);
        if (!eligible || w == null || Math.abs((long) cx) >= 1875000 || Math.abs((long) cz) >= 1875000
                || !w.allows(cx << 4, cz << 4)) return;
        var b = missGrid(w.dimension, cx, cz);
        readMisses++;
        var old = missing.get(b);
        if (old == null && missing.size() >= 32) missing.pollFirstEntry();
        missing.put(b, old == null || now - old.expires >= 0 ? new Sent(now + QUEUE_TTL, missBit(cx, cz))
                : new Sent(old.expires, old.remaining | missBit(cx, cz)));
    }

    static void anticipate(ResourceKey<Level> dimension, int baseX, int baseZ, int step, int axis) {
        if (!demandEnabled() || dimension == null) return;
        anticipate(dimension.location(), baseX, baseZ, step, axis, System.nanoTime());
    }

    static synchronized void anticipate(ResourceLocation dimension, int baseX, int baseZ, int step, int axis, long now) {
        var w = window;
        if (w == null || !w.dimension.equals(dimension) || ((baseX | baseZ) & 3) != 0
                || step < 4 || step > 64 || Integer.bitCount(step) != 1
                || axis < 8 || axis > 64 || Integer.bitCount(axis) != 1) return;
        if (!regionsEnabled || axis > 16) enqueuePages(dimension, baseX, baseZ, step, axis, now, null);
    }

    static synchronized GridTicket anticipateLegacyGrid(ResourceLocation dimension, int x, int z, int step, int axis, long now) {
        return regionsEnabled ? null : anticipateGrid(dimension, x, z, step, axis, now);
    }

    // Mailbox admission and the dirty fence share the same lock as invalidate and acceptRegion.
    // claimedAt is the original monotonic admission time, not the later drain tick.
    static synchronized GridTicket anticipateGrid(ResourceLocation dimension, int baseX, int baseZ, int step,
                                                    int axis, long now, long claimedAt) {
        if (!regionsEnabled || (axis != 8 && axis != 16) || step < 4 || !supportedStep(step, axis) || Integer.bitCount(step) != 1)
            return null;
        if (historyTruncated && forgottenDirty - claimedAt >= 0) return null;
        var key = new Region(dimension, baseX, baseZ, step, axis);
        if (!dirtyChunks.isEmpty() && key.anyChunk(chunk ->
                dirtyChunks.getOrDefault(chunk, claimedAt - 1) - claimedAt >= 0)) return null;
        return requestRegion(key, now);
    }

    // Match sampleGridFast including its one-cell halo. Keep adjacent pages together;
    // do not let speculative plans displace the unfinished tail of an earlier grid.
    static synchronized GridTicket anticipateGrid(ResourceLocation dimension, int baseX, int baseZ, int step, int axis, long now) {
        if (window == null || !window.dimension.equals(dimension) || axis < 8 || axis > 64
                || Integer.bitCount(axis) != 1 || step < 4 || !supportedStep(step, axis) || Integer.bitCount(step) != 1
                || ((baseX | baseZ) & 3) != 0) return null;
        if (regionsEnabled && axis <= 16) return requestRegion(new Region(dimension, baseX, baseZ, step, axis), now);
        // Reserve the whole halo before competing for a server inbox (12 pages).
        // A slow connection must not keep starting grids whose tails cannot fit.
        int side = (axis + 2 * VssLodLayout.SAMPLE_MARGIN + 7) / 8;
        int pages = queued.size() + side * side;
        for (var page : recent.values()) {
            if (page.ticket != null && page.ticket.outstanding(now)) pages++;
        }
        if (queued.size() > 2 || pages > 12 || recent.size() + queued.size() + side * side > RECENT_LIMIT) {
            Gate.GRID_BACKPRESSURE.hit();
            return null;
        }
        var ticket = new GridTicket(now);
        int margin = VssLodLayout.SAMPLE_MARGIN;
        enqueuePages(dimension, baseX - margin * step, baseZ - margin * step, step, axis + 2 * margin, now, ticket);
        gridBusy = queued.size() > 2;
        return ticket.pages == 0 ? null : ticket;
    }

    private static void enqueuePages(ResourceLocation dimension, int baseX, int baseZ, int step, int axis, long now, GridTicket ticket) {
        for (int z = 0; z < axis; z += 8) for (int x = 0; x < axis; x += 8) {
            // Anchor a short edge at the end, not at the next tile's first page.
            // Otherwise recent-request deduplication suppresses the neighbour's interior.
            int dx = Math.max(0, x + 8 - axis), dz = Math.max(0, z + 8 - axis);
            long bx = (long)baseX + (x - dx)*step, bz = (long)baseZ + (z - dz)*step, span = 7L*step;
            if (bx <= -30_000_000L || bz <= -30_000_000L || bx + span >= 30_000_000L || bz + span >= 30_000_000L) continue;
            if (!intersects(dimension, bx, bz, step, 8)) {
                if (ticket != null) ticket.abandon();
                clipped++;
                continue;
            }
            var key = new Batch(dimension, (int)bx, (int)bz, step);
            var prior = recent.get(key);
            var deadline = queued.get(key);
            if (prior != null && now - prior.expires < 0 || deadline != null && now - deadline.expires < 0) {
                if (ticket != null && (deadline != null || prior.remaining != 0)) ticket.abandon();
                duplicates++;
                continue;
            }
            if (queued.remove(key) != null) expired++;
            recent.remove(key);
            if (queued.size() == QUEUE_LIMIT) {
                queued.pollFirstEntry();
                dropped++;
            }
            long mask = 0;
            long row = (1L << Math.min(8, axis - x)) - 1;
            for (int r = 0; r < Math.min(8, axis - z); r++) mask |= row << (8 * (r + dz) + dx);
            if (ticket != null) ticket.pages++;
            queued.put(key, new Sent(now + QUEUE_TTL, mask, ticket));
            Gate.GRID_PAGES.hit();
            enqueued++;
        }
    }

    public static void tick(boolean supported, int anchorX, int anchorZ, int limit) {
        var level = supported ? Minecraft.getInstance().level : null;
        // This optional server sampler currently handles the Overworld only.
        tick(level == null || level.dimension() != Level.OVERWORLD ? null : level.dimension().location(), anchorX, anchorZ, limit,
                System.nanoTime(), packet -> PacketDistributor.sendToServer(packet));
        tickRegions(level != null && VSSClientNetworking.terrainRegionsEnabled(), VSSClientNetworking.wideTerrainRegionsEnabled(), System.nanoTime(), VSSClientNetworking::sendTerrainRegion);
    }

    static synchronized void tick(ResourceLocation dimension, int anchorX, int anchorZ, int limit,
                                  long now, Consumer<TerrainDemandC2SPayload> sender) {
        if (dimension == null || limit <= NEAR) {
            if (window != null) disable();
            return;
        }
        if (window != null && !window.dimension.equals(dimension)) disable();
        window = new Window(dimension, anchorX, anchorZ, limit);
        while (!recent.isEmpty() && now - recent.firstEntry().getValue().expires >= 0) recent.pollFirstEntry();
        while (!queued.isEmpty() && now - queued.firstEntry().getValue().expires >= 0) {
            queued.pollFirstEntry();
            expired++;
        }
        // Match the server inbox cap only for consecutive pages of a single coarse grid.
        var front = queued.isEmpty() ? null : queued.values().iterator().next().ticket;
        int budget = front == null ? PER_TICK : 4;
        for (int i = 0; i < SCAN_LIMIT && budget > 0 && recent.size() < RECENT_LIMIT; i++) {
            boolean fallback = queued.isEmpty();
            if (front != null && (fallback || queued.values().iterator().next().ticket != front)) break;
            Batch b;
            GridTicket ticket = null;
            long wanted = -1L;
            if (fallback) {
                if (!eligible || missing.isEmpty() || nextMiss != 0 && now - nextMiss < 0) break;
                var item = missing.pollFirstEntry();
                b = item.getKey();
                if (now - item.getValue().expires >= 0) { expired++; continue; }
                if (recent.containsKey(b)) { duplicates++; continue; }
                wanted = item.getValue().remaining;
            } else {
                var item = queued.pollFirstEntry();
                ticket = item.getValue().ticket;
                b = item.getKey();
                wanted = item.getValue().remaining;
                if (ticket != null && now - ticket.deadline >= 0) { expired++; continue; }
            }
            long mask = 0;
            // Check the latest anchor and cache, not those from the planning snapshot.
            for (; wanted != 0; wanted &= wanted - 1) {
                int bit = Long.numberOfTrailingZeros(wanted);
                int x = b.x + (bit & 7)*b.step, z = b.z + (bit >> 3)*b.step;
                if (!window.allows(x, z)) {
                    if (ticket != null) ticket.abandon();
                } else if (lookup(b.dimension, x, z, now) == null) mask |= 1L << bit;
            }
            if (mask == 0) { if (ticket != null) ticket.finishPage(now); alreadyFilled++; continue; }
            recent.put(b, new Sent(now + RETRY, mask, ticket));
            try {
                sender.accept(new TerrainDemandC2SPayload(b.dimension, b.x, b.z, b.step, mask));
                if (ticket != null) ticket.sent();
                if (fallback) { missBatches++; nextMiss = now + 250_000_000L; }
                sent++;
                requested += Long.bitCount(mask);
                budget--;
            } catch (RuntimeException unavailable) {
                recent.remove(b);
                if (ticket != null) ticket.abandon();
                failures++;
                break;
            }
        }
        gridBusy = queued.size() > 2;
    }

    public static synchronized void accept(TerrainBatchS2CPayload payload) {
        try {
            accept(payload.dimension(), payload.x(), payload.z(), payload.step(), payload.unpack(), System.nanoTime());
        } catch (IOException | RuntimeException invalid) { rejected++; }
    }

    static synchronized void accept(ResourceLocation dimension, int x, int z, int step, List<Point> points, long now) {
        var b = new Batch(dimension, x, z, step);
        var request = recent.get(b);
        if (window == null || request == null || now - request.expires >= 0 || points.size() > 64) {
            rejected++;
            return;
        }
        long mask = 0;
        for (var p : points) {
            int i = p.slot();
            if (i < 0 || i >= 64 || (mask & (1L << i)) != 0) {
                rejected++;
                return;
            }
            mask |= 1L << i;
        }
        mask &= request.remaining;
        if (mask == 0 && !points.isEmpty()) { rejected++; return; }
        long remaining = request.remaining & ~mask;
        recent.put(b, new Sent(request.expires, remaining, remaining == 0 ? null : request.ticket));
        received++;
        // Clone at most once per touched chunk. Publish immutable rows only after merging the batch.
        var updates = new HashMap<Long, Row>();
        for (var point : points) {
            if ((mask & (1L << point.slot())) == 0) continue;
            int px = x + (point.slot() & 7)*step, pz = z + (point.slot() >> 3)*step;
            if (!window.allows(px, pz)) {
                if (request.ticket != null) request.ticket.abandon();
                continue;
            }
            long key = PositionUtil.packPosition(px >> 4, pz >> 4);
            var row = updates.computeIfAbsent(key, k -> {
                var old = rows.get(slot(k));
                boolean merge = old != null && old.key == k && old.dimension.equals(dimension);
                return new Row(dimension, k, merge ? old.samples.clone() : new Point[16],
                        merge ? old.expires.clone() : new long[16], now);
            });
            int index = local(px, pz);
            row.samples[index] = point;
            row.expires[index] = now + HINT_TTL;
            merged++;
        }
        for (var row : updates.values()) rows.set(slot(row.key), row);
        if (!updates.isEmpty()) active = true;
        // Only release after publication of every requested bit. A negative reply
        // ends the lease immediately; already received points remain reusable.
        if (request.ticket != null) {
            if (points.isEmpty()) request.ticket.abandon();
            else if (remaining == 0) request.ticket.finishPage(now);
        }
    }

    public static synchronized void accept(TerrainHintS2CPayload payload) {
        long key = PositionUtil.packPosition(payload.cx(), payload.cz());
        try {
            var points = payload.unpack();
            if (points.isEmpty()) { invalidate(key); return; }
            Point[] samples = new Point[16];
            long[] expires = new long[16];
            long deadline = System.nanoTime() + HINT_TTL;
            for (var point : points) {
                samples[point.slot()] = point;
                expires[point.slot()] = deadline;
            }
            rows.set(slot(key), new Row(payload.dimension(), key, samples, expires, System.nanoTime()));
            active = true;
        } catch (IOException | RuntimeException invalid) { invalidate(key); }
    }
    static Point lookup(ResourceLocation dimension, int x, int z, long now) {
        if (((x | z) & 3) != 0) return null;
        long key = PositionUtil.packPosition(x >> 4, z >> 4);
        var row = rows.get(slot(key));
        if (row == null || row.key != key || !row.dimension.equals(dimension)) return null;
        int index = local(x, z);
        return now - row.expires[index] < 0 ? row.samples[index] : null;
    }
    static boolean containsHint(ClientColumnSample[] samples) {
        if (samples != null) for (var sample : samples) if (sample != null && sample.terrainHint()) return true;
        return false;
    }

    /** Only fill holes after surface-cache reuse. Both Java and native batches skip non-null preview points. */
    static boolean seedGrid(ClientTerrainSampler sampler, int x, int z, int step, int width,
                         ClientColumnSample[] target, boolean staged) {
        if (!active) return false;
        var dim = sampler.profile().dimension();
        long generation = invalidations, now = System.nanoTime();
        Point[] seeded = null;
        int skipped = 0, missing = 0;
        int shared = 0;
        for (int i = 0; i < target.length; i++) {
            if (target[i] != null) continue;
            int px = x + (i % width)*step, pz = z + (i / width)*step;
            var legacy = lookup(dim, px, pz, now);
            var point = regionPoint(dim, px, pz, now);
            // Prefer measured material over noise, retaining legacy precedence on ties.
            boolean realRegion = point != null && point.block() != null && (legacy == null || legacy.block() == null);
            var chosen = realRegion ? point : legacy;
            var sample = convert(sampler, chosen);
            if (sample == null) {
                chosen = realRegion ? legacy : point;
                sample = convert(sampler, chosen);
            }
            if (sample == null) { missing++; continue; }
            if (seeded == null) seeded = new Point[target.length];
            seeded[i] = chosen;
            if (chosen == point) shared++;
            skipped++;
            target[i] = staged ? PredictionSurfaceRefinement.basic(sample) : sample;
        }
        // A dirty notification may have arrived while converting the snapshot. Revalidate only
        // this worker's writes, not pre-existing surface samples or unrelated grids.
        if (seeded != null && generation != invalidations) {
            shared = 0;
            for (int i = 0; i < seeded.length; i++) {
                if (seeded[i] == null) continue;
                int px = x + (i % width)*step, pz = z + (i / width)*step;
                if (seeded[i] == regionPoint(dim, px, pz, now)) { shared++; continue; }
                if (seeded[i] == lookup(dim, px, pz, now)) continue;
                target[i] = null;
                skipped--; missing++;
            }
        }
        if (skipped > 0) {
            HITS.add(skipped);
            Gate.SEEDED_GRIDS.hit();
            if (missing == 0) Gate.FULLY_SEEDED.hit();
            if (shared > 0) {
                Gate.REGION_POINTS.count.add(shared);
                if (missing == 0) {
                    Gate.REGION_USED.hit();
                    var exact = grids.get(new Region(dim,x+step,z+step,step,width-2));
                    if (exact != null && exact.live(now)) exact.consume();
                } else Gate.REGION_PARTIAL.hit();
            }
        }
        return skipped > 0 && missing == 0;
    }

    static ClientColumnSample preview(ClientTerrainSampler sampler, int x, int z) {
        var profile = sampler.profile();
        var p = lookup(profile.dimension(), x, z, System.nanoTime());
        return convert(sampler, p);
    }
    private static ClientColumnSample convert(ClientTerrainSampler sampler, Point p) {
        var profile = sampler.profile();
        if (p == null || p.floor() <= profile.minY() || p.liquidY() > profile.minY() + profile.height()) return null;
        Integer biome = sampler.cacheBiomeIndices().get(p.biome().toString());
        if (biome == null) return null;
        int material;
        if (p.block() == null) material = PredictionMaterialPalette.representativeBlock(p.biome().getPath(), false, false, false);
        else {
            var block = BuiltInRegistries.BLOCK.getOptional(p.block()).orElse(null);
            if (block == null || block.defaultBlockState().isAir()) return null;
            material = BuiltInRegistries.BLOCK.getId(block);
        }
        return new ClientColumnSample(p.floor(), p.liquidY(), biome, material, 0, 0, 0, 0, p.fluid(),
                ClientColumnSample.FLAG_TERRAIN_HINT | ClientColumnSample.FLAG_APPROXIMATE | ClientColumnSample.FLAG_SURFACE_ONLY, 0,
                PredictionMaterialPalette.dirtIndex(), PredictionMaterialPalette.stoneIndex(),
                ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN);
    }
}
