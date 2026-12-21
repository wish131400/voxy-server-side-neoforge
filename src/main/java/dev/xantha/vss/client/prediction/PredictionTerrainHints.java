package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.PositionUtil;
import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.networking.payloads.TerrainBatchS2CPayload;
import dev.xantha.vss.networking.payloads.TerrainDemandC2SPayload;
import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload;
import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload.Point;
import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
        final long deadline;
        private volatile int pages;
        private volatile boolean sent;
        GridTicket(long now) { deadline = now + 350_000_000L; }
        boolean complete() { return pages == 0; }
        boolean outstanding(long now) { return sent && pages > 0 && now - deadline < 0; }
        void sent() {
            if (!sent) { Gate.GRID_SENT.hit(); sent = true; }
        }
    }
    private record Window(ResourceLocation dimension, int x, int z, int limit) {
        boolean allows(int bx, int bz) {
            long distance = Math.max(Math.abs((long)(bx >> 4) - x), Math.abs((long)(bz >> 4) - z));
            return distance > NEAR && distance <= limit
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
        RENDERER_LOOKAHEAD, GRID_SENT, LEASE_GRANTED, LEASE_YIELD, LEASE_TIMEOUT, LEASE_RELEASE, LEASE_URGENT, LEASE_IDLE;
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

    private static void disable() {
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
        enqueuePages(dimension, baseX, baseZ, step, axis, now, null);
    }

    // Match sampleGridFast including its one-cell halo. Keep adjacent pages together;
    // do not let speculative plans displace the unfinished tail of an earlier grid.
    static synchronized GridTicket anticipateGrid(ResourceLocation dimension, int baseX, int baseZ, int step, int axis, long now) {
        if (window == null || !window.dimension.equals(dimension) || axis < 8 || axis > 64
                || Integer.bitCount(axis) != 1 || step < 4 || step > 64 || Integer.bitCount(step) != 1
                || ((baseX | baseZ) & 3) != 0) return null;
        if (queued.size() > 2) { Gate.GRID_BACKPRESSURE.hit(); return null; }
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
            if (!intersects(dimension, bx, bz, step, 8)) { clipped++; continue; }
            var key = new Batch(dimension, (int)bx, (int)bz, step);
            var prior = recent.get(key);
            var deadline = queued.get(key);
            if (prior != null && now - prior.expires < 0 || deadline != null && now - deadline.expires < 0) {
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
        int budget = PER_TICK;
        for (int i = 0; i < SCAN_LIMIT && budget > 0 && recent.size() < RECENT_LIMIT; i++) {
            boolean fallback = queued.isEmpty();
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
            }
            long mask = 0;
            // Check the latest anchor and cache, not those from the planning snapshot.
            for (; wanted != 0; wanted &= wanted - 1) {
                int bit = Long.numberOfTrailingZeros(wanted);
                int x = b.x + (bit & 7)*b.step, z = b.z + (bit >> 3)*b.step;
                if (window.allows(x, z) && lookup(b.dimension, x, z, now) == null) mask |= 1L << bit;
            }
            if (mask == 0) { if (ticket != null) ticket.pages--; alreadyFilled++; continue; }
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
                if (ticket != null) ticket.pages--;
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
        recent.put(b, new Sent(request.expires, request.remaining & ~mask));
        received++;
        // Clone at most once per touched chunk. Publish immutable rows only after merging the batch.
        var updates = new HashMap<Long, Row>();
        for (var point : points) {
            if ((mask & (1L << point.slot())) == 0) continue;
            int px = x + (point.slot() & 7)*step, pz = z + (point.slot() >> 3)*step;
            if (!window.allows(px, pz)) continue;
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
        // A page may return only the known subset. Release it on its first valid reply;
        // later fragments remain acceptable through the ordinary remaining-bit mask.
        if (request.ticket != null) request.ticket.pages--;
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
        int skipped = 0, missing = 0;
        for (int i = 0; i < target.length; i++) {
            if (target[i] != null) continue;
            var sample = preview(sampler, x + (i % width) * step, z + (i / width) * step);
            if (sample != null) skipped++; else missing++;
            target[i] = staged ? PredictionSurfaceRefinement.basic(sample) : sample;
        }
        if (skipped > 0) {
            HITS.add(skipped);
            Gate.SEEDED_GRIDS.hit();
            if (missing == 0) Gate.FULLY_SEEDED.hit();
        }
        return skipped > 0 && missing == 0;
    }

    static ClientColumnSample preview(ClientTerrainSampler sampler, int x, int z) {
        var profile = sampler.profile();
        var p = lookup(profile.dimension(), x, z, System.nanoTime());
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
