package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.api.column.ColumnFilters;
import dev.xantha.vss.common.BandwidthLimiter;
import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.common.processing.EncodedColumnData;
import dev.xantha.vss.config.VSSServerConfig;
import dev.xantha.vss.networking.VSSNetworking;
import dev.xantha.vss.networking.payloads.TerrainBatchS2CPayload;
import dev.xantha.vss.networking.payloads.TerrainDemandC2SPayload;
import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload;
import dev.xantha.vss.networking.server.VSSServerNetworking;
import dev.xantha.vss.networking.server.dirty.DirtyColumnBroadcaster;
import dev.xantha.vss.networking.server.hints.TerrainBatchSampler.Target;
import dev.xantha.vss.networking.server.hints.TerrainDemandQueue.Grid;
import dev.xantha.vss.networking.server.hints.TerrainDemandQueue.Request;
import dev.xantha.vss.networking.server.hints.TerrainHintIndex.Entry;
import dev.xantha.vss.networking.server.hints.TerrainHintIndex.Key;
import dev.xantha.vss.networking.server.state.PlayerRequestRegistry;
import dev.xantha.vss.networking.server.state.PlayerRequestState;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;

/** Server-thread demand scheduling, with global bounded background work and no generation requests. */
public final class TerrainHintService {
    private static final TerrainHintIndex INDEX = new TerrainHintIndex();
    private static final TerrainBatchSampler SAMPLER = new TerrainBatchSampler();
    private record Inbox(PlayerRequestState state, TerrainDemandQueue queue) {}
    private record Flight(UUID id, Inbox inbox, Request request, long unknown,
                          CompletableFuture<TerrainBatchSampler.Result> future) {}
    private static final LinkedHashMap<UUID, Inbox> pending = new LinkedHashMap<>();
    private static final LinkedHashMap<UUID, LinkedHashMap<Key, Long>> sent = new LinkedHashMap<>();
    // Completed payloads do not own CPU slots. One blocked connection must not stop other players.
    private static final ArrayList<Flight> deliveries = new ArrayList<>();
    private static final ArrayList<Flight> flights = new ArrayList<>();
    private static final ArrayList<CompletableFuture<Void>> warming = new ArrayList<>();
    private static final int WORKERS = workerLimit(Runtime.getRuntime().availableProcessors());
    private static final java.util.concurrent.ThreadPoolExecutor pool = createPool();
    private static long pausedUntil;
    private static double cpuLoad;
    private static int lastCpuTick = -20;

    static int workerLimit(int processors) { return Math.max(1, processors / 4); }

    static int budget(int workers, long mspt, int pause, double load) {
        if (mspt >= Math.min(40, pause > 0 ? pause : 40) * 1_000_000L || load >= 0.95) return 0;
        if (mspt >= 30_000_000L || load >= 0.85) return 1;
        return mspt >= 20_000_000L || load >= 0.75 ? Math.max(1, workers / 2) : workers;
    }

    private static java.util.concurrent.ThreadPoolExecutor createPool() {
        var pool = new java.util.concurrent.ThreadPoolExecutor(WORKERS, WORKERS, 15,
                java.util.concurrent.TimeUnit.SECONDS, new java.util.concurrent.ArrayBlockingQueue<>(WORKERS),
                Thread.ofPlatform().daemon().priority(Thread.NORM_PRIORITY - 1).name("vss-terrain-share-", 0).factory());
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }
    private static final LongAdder sentHints = new LongAdder(), wire = new LongAdder(), withdrawals = new LongAdder(),
            demands = new LongAdder(), dropped = new LongAdder(), returned = new LongAdder(), misses = new LongAdder();
    public static String diagnostics() {
        return " hintWorkers=" + WORKERS + " hintActive=" + pool.getActiveCount() + " hintsBuilt=" + SAMPLER.generated.sum() + " hintEstimates=" + SAMPLER.estimates.sum()
                + " hintsSent=" + sentHints.sum() + " hintsRevoked=" + withdrawals.sum() + " hintWireBytes=" + wire.sum()
                + " hintDemands=" + demands.sum() + " hintDropped=" + dropped.sum() + " hintPoints=" + returned.sum()
                + " hintMisses=" + misses.sum() + " hintReuse=" + SAMPLER.reused.sum()
                + " hintPacketHits=" + SAMPLER.packetHits.sum() + " hintFailures=" + SAMPLER.failures.sum();
    }
    private static volatile boolean interested;
    private static long nextSend;
    private TerrainHintService() {}

    public static void reset() {
        interested = false;
        pending.values().forEach(i -> i.queue.cancelled = true);
        pending.clear();
        deliveries.clear();
        sent.clear();
        INDEX.clear();
        // Old slices are fenced by queue cancellation and index identity. Keep their slots
        // charged until they exit, even across a fast restart. Idle pool threads time out.
        lastCpuTick = -20;
        cpuLoad = 0;
        pausedUntil = 0;
        nextSend = 0;
    }
    public static void forget(UUID id) {
        var old = pending.remove(id);
        if (old != null) old.queue.cancelled = true;
        sent.remove(id);
    }
    public static void prune(MinecraftServer server, PlayerRequestRegistry registry) {
        pending.entrySet().removeIf(item -> {
            var player = server.getPlayerList().getPlayer(item.getKey());
            var inbox = item.getValue();
            if (player != null && registry.isCurrent(item.getKey(), inbox.state)
                    && player.serverLevel().dimension() == Level.OVERWORLD
                    && inbox.queue.current(player.getBlockX() >> 4, player.getBlockZ() >> 4)
                    && !inbox.queue.prune(server.getTickCount())) return false;
            inbox.queue.cancelled = true;
            return true;
        });
        if (pausedUntil != 0 && System.nanoTime() - pausedUntil < 0) return;
        try {
            schedule(server, registry);
        } catch (RuntimeException | LinkageError failure) { pause(failure); }
    }

    private static void pause(Throwable failure) {
        pausedUntil = System.nanoTime() + 30_000_000_000L;
        dev.xantha.vss.common.VSSLogger.warn("Optional terrain hints paused; real LOD delivery remains active", failure);
    }

    // Compute independently of the send window. Never hold the server thread waiting for a
    // worker, and never enqueue unbounded work on behalf of players with slow connections.
    private static void schedule(MinecraftServer server, PlayerRequestRegistry registry) {
        int now = server.getTickCount();
        deliveries.removeIf(f -> pending.get(f.id) != f.inbox || f.inbox.queue.cancelled
                || now - f.request.start >= TerrainDemandQueue.TTL);
        warming.removeIf(CompletableFuture::isDone);
        flights.removeIf(f -> {
            if (!f.future.isDone()) return false;
            if (pending.get(f.id) != f.inbox || f.inbox.queue.cancelled
                    || now - f.request.start >= TerrainDemandQueue.TTL) return true;
            if (f.future.isCompletedExceptionally()) {
                SAMPLER.failures.increment();
                f.request.running = false;
                f.request.retryAt = now + 10;
                return true;
            }
            var result = f.future.getNow(null);
            if (result.payload() != null) {
                deliveries.add(f);
                return true;
            }
            f.inbox.queue.finish(f.request, result.processed(), f.unknown, now);
            return true;
        });
        var c = VSSServerConfig.CONFIG;
        if (!interested || !server.isDedicatedServer() || registry.isEmpty() || !enabled(c)
                || VSSServerNetworking.isServerStopping()) return;
        if (now - lastCpuTick >= 20) {
            lastCpuTick = now;
            if (java.lang.management.ManagementFactory.getOperatingSystemMXBean()
                    instanceof com.sun.management.OperatingSystemMXBean os) cpuLoad = os.getProcessCpuLoad();
        }
        long mspt = server.getAverageTickTimeNanos();
        int capacity = budget(WORKERS, mspt, c.generationPauseAboveMspt, cpuLoad);
        capacity = Math.min(capacity, 32 - deliveries.size());
        int attempts = Math.min(12, pending.size() + capacity * 2);
        while (!pending.isEmpty() && flights.size() + warming.size() < capacity && attempts-- > 0) {
            var item = pending.pollFirstEntry();
            var inbox = item.getValue();
            pending.put(item.getKey(), inbox);
            int outstanding = 0;
            for (var done : deliveries) if (done.inbox == inbox) outstanding++;
            for (var work : flights) if (work.inbox == inbox) outstanding++;
            if (outstanding >= 4) continue;
            var player = server.getPlayerList().getPlayer(item.getKey());
            var request = inbox.queue.next(now);
            if (request == null || player == null || !supported(player, inbox.state)) continue;
            prepare(player, inbox, request, mspt >= 30_000_000L || cpuLoad >= 0.85);
        }
        // Use only idle slots for detached real columns; no world reads or disk I/O here.
        if (mspt >= 20_000_000L || cpuLoad >= 0.75 || VSSServerNetworking.hintReadPressure()) return;
        for (int i = 0; i < 4 && flights.size() + warming.size() < capacity; i++) {
            Entry entry = INDEX.pollWarm();
            if (entry == null) break;
            var biomes = server.registryAccess().registryOrThrow(Registries.BIOME);
            warming.add(CompletableFuture.runAsync(() -> SAMPLER.warm(INDEX, entry, biomes), pool));
        }
    }
    private static boolean supported(ServerPlayer player, PlayerRequestState state) {
        return state != null && state.supportsTerrainBatches() && player.serverLevel().dimension() == Level.OVERWORLD
                && !player.serverLevel().dimensionType().hasCeiling() && player.connection.hasChannel(TerrainBatchS2CPayload.TYPE);
    }
    public static void demand(ServerPlayer player, TerrainDemandC2SPayload payload) {
        var state = VSSServerNetworking.terrainHintSession(player);
        if (state == null || !player.serverLevel().getServer().isDedicatedServer()
                || !Level.OVERWORLD.location().equals(payload.dimension()) || !enabled(VSSServerConfig.CONFIG)
                || !supported(player, state)) return;
        UUID id = player.getUUID();
        int cx = player.getBlockX() >> 4, cz = player.getBlockZ() >> 4;
        var inbox = pending.get(id);
        if (inbox == null || inbox.state != state || !inbox.queue.current(cx, cz)) {
            if (inbox != null) inbox.queue.cancelled = true;
            inbox = new Inbox(state, new TerrainDemandQueue(cx, cz));
            pending.put(id, inbox);
        }
        var grid = new Grid(payload.x(), payload.z(), payload.step());
        if (!inbox.queue.offer(grid, payload.mask(), player.serverLevel().getServer().getTickCount())) {
            dropped.increment();
            return;
        }
        interested = true;
        demands.increment();
    }
    public static void invalidate(ResourceKey<Level> dim, int x, int z) { INDEX.remove(new Key(dim, x, z)); }
    public static void observe(ResourceKey<Level> dim, int x, int z, long stamp, boolean absent, EncodedColumnData source) {
        if (source != null && !interested) return;
        if (dim == Level.OVERWORLD && enabled(VSSServerConfig.CONFIG)) INDEX.observe(new Key(dim, x, z), stamp, absent, source);
    }
    public static boolean enabled(VSSServerConfig c) {
        return c.enabled && c.enableTerrainHints && c.enablePredictionSync && c.enableChunkNbtColumnSync
                && c.disabledSyncBands() == 0 && c.dirtyVersionCacheEnabled && ColumnFilters.snapshot().isEmpty();
    }
    static boolean inRange(int x, int z, int px, int pz, int limit) {
        long distance = Math.max(Math.abs((long)x - px), Math.abs((long)z - pz));
        return distance > VSSConstants.NEAR_PRELOAD_RADIUS_CHUNKS && distance <= limit
                && Math.abs((long)x) < 1875000 && Math.abs((long)z) < 1875000;
    }
    static boolean spare(long global, long personal, int cost, long msptNanos, int pause) {
        return global >= cost + 8192L && personal >= cost + 8192L
                && msptNanos < Math.min(40, pause > 0 ? pause : 40) * 1_000_000L;
    }
    public static void tick(MinecraftServer server, PlayerRequestRegistry registry, BandwidthLimiter total) {
        if (pausedUntil != 0 && System.nanoTime() - pausedUntil < 0) return;
        try {
            flushIdle(server, registry, total);
        } catch (RuntimeException | LinkageError failure) {
            pause(failure);
        }
    }
    private static void flushIdle(MinecraftServer server, PlayerRequestRegistry registry, BandwidthLimiter total) {
        var c = VSSServerConfig.CONFIG;
        if (sent.isEmpty() && deliveries.isEmpty()) return;
        if (!server.isDedicatedServer() || registry.isEmpty() || !enabled(c) || VSSServerNetworking.isServerStopping()) return;
        long limit = c.totalBandwidthBytesPerSecond();
        if ((nextSend != 0 && System.nanoTime() - nextSend < 0) || !total.canSend(limit)
                || !spare(total.availableBytes(), Long.MAX_VALUE, 0, server.getAverageTickTimeNanos(), c.generationPauseAboveMspt)) return;
        if ((pending.isEmpty() || (server.getTickCount() & 3) == 0) && revoke(server, registry, total, limit)) return;
        for (var iterator = deliveries.iterator(); iterator.hasNext();) {
            Flight done = iterator.next();
            if (pending.get(done.id) != done.inbox || done.inbox.queue.cancelled
                    || server.getTickCount() - done.request.start >= TerrainDemandQueue.TTL) continue;
            var result = done.future.getNow(null);
            if (result.payload() == null) continue;
            var player = server.getPlayerList().getPlayer(done.id);
            if (player == null || !ready(player, done.inbox.state, total, result.payload().wireBudget())) continue;
            boolean published = publish(server, registry, total, limit, done, result);
            iterator.remove();
            done.inbox.queue.finish(done.request, result.retired(published), done.unknown, server.getTickCount());
            if (published) return;
        }
    }

    private static boolean ready(ServerPlayer player, PlayerRequestState state, BandwidthLimiter total, int cost) {
        return supported(player, state) && state.queuedPayloadCount() == 0 && state.sendWindow().pendingBytes() == 0
                && VSSNetworking.canSendQueuedToPlayer(player) && state.canSend(Long.MAX_VALUE)
                && spare(total.availableBytes(), state.personalSendCreditBytes(), cost, 0, 0);
    }

    private static boolean trusted(ServerPlayer player, PlayerRequestState state, int x, int z) {
        return inRange(x >> 4, z >> 4, player.getBlockX() >> 4, player.getBlockZ() >> 4,
                       VSSServerConfig.CONFIG.effectiveColumnSyncDistanceChunks() + VSSConstants.LOD_DISTANCE_BUFFER)
                && player.serverLevel().getWorldBorder().isWithinBounds(new net.minecraft.core.BlockPos(x, 0, z))
                && state.clientKnownTimestamp(Level.OVERWORLD, x >> 4, z >> 4) == 0;
    }

    private static boolean current(ServerPlayer player, Entry e) {
        var k = e.key;
        long dirty = DirtyColumnBroadcaster.latestDirtyTimestamp(k.dimension(), k.x(), k.z());
        if (dirty > e.version || e.failed || INDEX.preview(k) != e) return false;
        var c = VSSServerConfig.CONFIG;
        return !e.needsNoise() || (dirty == 0 && c.enableMissingTerrainHints && c.enableChunkGeneration
                && !VSSServerNetworking.generatingHintColumn(k.x(), k.z())
                && player.serverLevel().getChunkSource().getChunkNow(k.x(), k.z()) == null);
    }

    private static void prepare(ServerPlayer player, Inbox inbox, Request request, boolean cachedOnly) {
        var level = player.serverLevel();
        var server = level.getServer();
        var grid = request.grid;
        var generator = level.getChunkSource().getGenerator();
        var noise = generator instanceof NoiseBasedChunkGenerator n && n.getBiomeSource() instanceof MultiNoiseBiomeSource
                && n.generatorSettings().value().defaultFluid().is(Blocks.WATER) ? n : null;
        // A live read blocks additional disk work, not cached points, resident summaries
        // or confirmed-absent noise samples. The worker checks again before each read.
        boolean readPressure = VSSServerNetworking.hintReadPressure();
        var targets = new ArrayList<Target>();
        long unknown = 0;
        for (long bits = request.mask; bits != 0; bits &= bits - 1) {
            int slot = Long.numberOfTrailingZeros(bits);
            int x = grid.blockX(slot), z = grid.blockZ(slot);
            if (!trusted(player, inbox.state, x, z)) { request.mask &= ~(1L << slot); continue; }
            var k = new Key(Level.OVERWORLD, x >> 4, z >> 4);
            var e = INDEX.get(k);
            if (e == null) {
                var data = VSSServerNetworking.peekHintColumn(k.x(), k.z());
                if (data != null) {
                    INDEX.observe(k, data.columnStamp(), false, data);
                    e = INDEX.get(k);
                }
            }
            // An unknown column can supply a noise-only surface, never a negative NBT hit.
            // Recheck the same authority and load guards again at delivery.
            if (e == null && noise != null) {
                e = INDEX.preview(k);
                var config = VSSServerConfig.CONFIG;
                if (e == null && !cachedOnly && config.enableMissingTerrainHints && config.enableChunkGeneration)
                    e = INDEX.forecast(k);
            }
            if (e == null) unknown |= 1L << slot;
            else if (e.needsNoise() && noise == null || !current(player, e)) request.mask &= ~(1L << slot);
            else if (cachedOnly ? (e.sampled & (1 << grid.local(slot))) != 0
                    : !readPressure || e.canSampleWithoutRead(grid.local(slot))) targets.add(new Target(slot, e));
        }
        misses.add(Long.bitCount(unknown));
        if (targets.isEmpty()) {
            request.retryAt = server.getTickCount() + 2;
            inbox.queue.finish(request, 0, unknown, server.getTickCount());
            return;
        }
        var random = level.getChunkSource().randomState();
        var heights = LevelHeightAccessor.create(level.getMinBuildHeight(), level.getHeight());
        var biomes = level.registryAccess().registryOrThrow(Registries.BIOME);
        flights.add(new Flight(player.getUUID(), inbox, request, unknown, CompletableFuture.supplyAsync(() ->
                SAMPLER.sample(INDEX, inbox.queue, grid, targets, server, biomes, noise, random, heights), pool)));
        request.running = true;
    }

    private static boolean publish(MinecraftServer server, PlayerRequestRegistry registry, BandwidthLimiter total,
                                   long limit, Flight done, TerrainBatchSampler.Result result) {
        var player = server.getPlayerList().getPlayer(done.id);
        var state = done.inbox.state;
        var grid = done.request.grid;
        if (player == null || !registry.isCurrent(done.id, state)
                || !done.inbox.queue.current(player.getBlockX() >> 4, player.getBlockZ() >> 4)) return false;
        for (var t : result.included()) {
            if (!trusted(player, state, grid.blockX(t.slot()), grid.blockZ(t.slot())) || !current(player, t.entry())) return false;
        }
        if (!send(player, state, total, limit, result.payload(), result.payload().wireBudget())) return false;
        sentHints.increment();
        returned.add(result.included().size());
        if (state.supportsTerrainHints() && player.connection.hasChannel(TerrainHintS2CPayload.TYPE)) {
            var known = sent.computeIfAbsent(done.id, ignored -> new LinkedHashMap<>());
            for (var target : result.included()) known.put(target.entry().key, target.entry().serial);
            while (known.size() > 4096) known.pollFirstEntry();
        }
        return true;
    }

    // S8 withdrawal only for columns actually returned to a batch-capable player. Never an empty batch.
    private static boolean revoke(MinecraftServer server, PlayerRequestRegistry registry, BandwidthLimiter total, long limit) {
        if (sent.isEmpty()) return false;
        var item = sent.pollFirstEntry();
        var player = server.getPlayerList().getPlayer(item.getKey());
        var state = registry.get(item.getKey());
        if (player == null || !supported(player, state) || !state.supportsTerrainHints()
                || !player.connection.hasChannel(TerrainHintS2CPayload.TYPE)) return false;
        var known = item.getValue();
        if (!known.isEmpty()) sent.put(item.getKey(), known);
        for (int i = Math.min(known.size(), 16); i > 0; i--) {
            var prior = known.pollFirstEntry();
            var k = prior.getKey();
            var e = INDEX.preview(k);
            if (e != null && e.serial == prior.getValue()) { known.put(k, prior.getValue()); continue; }
            var payload = TerrainHintS2CPayload.pack(k.dimension().location(), k.x(), k.z(), List.of());
            if (!send(player, state, total, limit, payload, payload.wireBudget())) {
                known.putFirst(k, prior.getValue());
                return false;
            }
            withdrawals.increment();
            return true;
        }
        return false;
    }

    private static boolean send(ServerPlayer player, PlayerRequestState state, BandwidthLimiter total,
                                long limit, CustomPacketPayload payload, int cost) {
        if (!ready(player, state, total, cost)) return false;
        Runnable release = state.sendWindow().acquire(cost);
        if (release == null) return false;
        VSSNetworking.sendQueuedToPlayer(player, payload, release);
        wire.add(cost);
        total.recordSend(cost);
        state.recordSend(cost);
        nextSend = System.nanoTime() + cost * 20_000_000_000L / Math.max(1, Math.min(limit, state.desiredBandwidth()));
        return true;
    }
}
