package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.api.column.ColumnFilters;
import dev.xantha.vss.networking.payloads.TerrainRegionC2SPayload;
import dev.xantha.vss.networking.payloads.TerrainRegionS2CPayload;
import dev.xantha.vss.common.BandwidthLimiter;
import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.common.processing.EncodedColumnData;
import dev.xantha.vss.config.VSSServerConfig;
import dev.xantha.vss.networking.VSSNetworking;
import dev.xantha.vss.networking.payloads.TerrainBatchS2CPayload;
import dev.xantha.vss.networking.payloads.TerrainDemandC2SPayload;
import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload;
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
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;

/** Server-thread demand scheduling, with global bounded background work and no generation requests. */
public final class TerrainHintService {
    /** Installed once by the server runtime, before it starts any sampling workers. */
    public interface Access {
        boolean isServerStopping();
        boolean hintReadPressure();
        PlayerRequestState terrainHintSession(ServerPlayer player);
        boolean generatingHintColumn(int x, int z);
        EncodedColumnData peekHintColumn(int x, int z);
        EncodedColumnData cachedForMap(MinecraftServer server, ResourceKey<Level> dimension, int x, int z);
    }

    private static volatile Access runtime;

    public static void bind(Access access) {
        runtime = java.util.Objects.requireNonNull(access);
    }

    static Access access() {
        return java.util.Objects.requireNonNull(runtime, "Terrain hint service has no server runtime");
    }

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
        var regionNoise = regions.noise();
        return PlayerFlight.diagnostics() + FlightCruise.diagnostics() + " hintWorkers=" + WORKERS + " hintActive=" + pool.getActiveCount() + " hintsBuilt=" + SAMPLER.generated.sum() + " hintEstimates=" + SAMPLER.estimates.sum()
                + " hintsSent=" + sentHints.sum() + " hintsRevoked=" + withdrawals.sum() + " hintWireBytes=" + wire.sum()
                + " hintDemands=" + demands.sum() + " hintDropped=" + dropped.sum() + " hintPoints=" + returned.sum()
                + " hintRemoteRequested=" + remoteRequested.sum() + " hintRemoteReturned=" + remoteReturned.sum()
                + " hintMisses=" + misses.sum() + " hintReuse=" + SAMPLER.reused.sum()
                + " hintPacketHits=" + SAMPLER.packetHits.sum() + " hintSummaryHits=" + SAMPLER.summaryHits.sum() + " regionJoined=" + regions.joins + " regionCached=" + regions.hits
                + " regionBuilt=" + regions.completed + " regionSent=" + regions.delivered
                + " regionStarted=" + regions.started + " regionSkipped=" + regions.skipped + " regionRejected=" + regions.rejected
                + " regionSampled=" + (regionNoise == null ? 0 : regionNoise.sampled.sum())
                + " regionReused=" + (regionNoise == null ? 0 : regionNoise.reused.sum())
                + " regionCancelled=" + regions.cancelled + " regionFailed=" + regions.failed + regions.diagnostics() + " hintFailures=" + SAMPLER.failures.sum();
    }
    private static final LongAdder remoteRequested = new LongAdder(), remoteReturned = new LongAdder();
    private static volatile boolean interested;
    private static long nextSend;
    private TerrainHintService() {}

    public static void reset() {
        PlayerFlight.reset();
        FlightCruise.reset();
        interested = false;
        regions.reset();
        batchTurn = false;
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
        PlayerFlight.forget(id);
        FlightCruise.forget(id);
        regions.removeIf(sub -> sub.handle.player().equals(id));
        var old = pending.remove(id);
        if (old != null) old.queue.cancelled = true;
        sent.remove(id);
    }
    public static void prune(MinecraftServer server, PlayerRequestRegistry registry) {
        PlayerFlight.tick(server, registry);
        FlightCruise.tick(server, registry);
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
        regions.harvest();
        regions.removeIf(sub -> {
            var player = server.getPlayerList().getPlayer(sub.handle.player());
            if (!enabled(c) || !currentSession(player, registry, sub)) return true;
            // Movement may invalidate one subscriber without invalidating a shared job.
            if (!currentGeometry(player, sub)) { regions.deniedGeometry++; regions.reject(sub); }
            // A tiny ACK fitting did not prove the connection could drain a result.
            else if (sub.acknowledged && sub.job != null && sub.job.future == null
                    && (!sub.state.sendWindow().hasRoom(resultCost(sub)) || !VSSNetworking.canSendQueuedToPlayer(player))) {
                regions.deniedConnection++;
                regions.reject(sub);
            }
            return false;
        });
        if ((!interested && pending.isEmpty() && regions.empty()) || !server.isDedicatedServer() || registry.isEmpty() || !enabled(c)
                || access().isServerStopping()) return;
        if (now - lastCpuTick >= 20) {
            lastCpuTick = now;
            if (java.lang.management.ManagementFactory.getOperatingSystemMXBean()
                    instanceof com.sun.management.OperatingSystemMXBean os) cpuLoad = os.getProcessCpuLoad();
        }
        long mspt = server.getAverageTickTimeNanos();
        int capacity = budget(WORKERS, mspt, c.generationPauseAboveMspt, cpuLoad);
        capacity = Math.min(capacity, 32 - deliveries.size());
        boolean overloaded = mspt >= 30_000_000L || cpuLoad >= 0.85 || capacity <= 0;
        regions.expireWaiting(System.nanoTime(), overloaded);
        int before = regions.active();
        int available = capacity - flights.size() - warming.size();
        if (!overloaded && !regions.empty()) {
            int share = regionShare(capacity, !pending.isEmpty(), batchTurn);
            regions.start(Math.min(available, share), sub -> computeRegion(server, sub));
        }
        if (capacity == 1 && available > 0 && before == 0) batchTurn = regions.active() > 0;
        capacity -= regions.active();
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
        // Use only idle slots for detached real columns; summary I/O stays on the worker.
        if (!interested || mspt >= 20_000_000L || cpuLoad >= 0.75 || access().hintReadPressure()) return;
        for (int i = 0; i < 4 && flights.size() + warming.size() < capacity; i++) {
            Entry entry = INDEX.pollWarm();
            if (entry == null) break;
            var biomes = server.registryAccess().registryOrThrow(Registries.BIOME);
            warming.add(CompletableFuture.runAsync(() -> SAMPLER.warm(INDEX, entry, biomes, server), pool));
        }
    }
    private static boolean supported(ServerPlayer player, PlayerRequestState state) {
        return state != null && state.supportsTerrainBatches() && player.serverLevel().dimension() == Level.OVERWORLD
                && !player.serverLevel().dimensionType().hasCeiling() && player.connection.hasChannel(TerrainBatchS2CPayload.TYPE);
    }
    private static final TerrainRegionJobs regions = new TerrainRegionJobs();
    private static boolean batchTurn;

    static int regionShare(int capacity, boolean batches, boolean batchTurn) {
        if (!batches) return capacity;
        if (capacity == 1) return batchTurn ? 0 : 1;
        return (capacity + 1) / 2;
    }

    public static void region(ServerPlayer player, TerrainRegionC2SPayload packet) {
        var state = access().terrainHintSession(player);
        if (state == null || !state.supportsTerrainRegions() || (packet.step() > 64 && !state.supportsWideTerrainRegions())) return;
        var handle = new TerrainRegionJobs.Handle(player.getUUID(), packet.id());
        if (packet.cancel()) { regions.cancel(handle, state); return; }
        var level = player.serverLevel();
        if (!level.getServer().isDedicatedServer() || !Level.OVERWORLD.location().equals(packet.dimension())
                || !enabled(VSSServerConfig.CONFIG) || !supported(player, state) || !player.connection.hasChannel(TerrainRegionS2CPayload.TYPE)) return;
        var key = new TerrainRegionJobs.Key(level, packet.x(), packet.z(), packet.step(), packet.axis());
        if (allowedRegion(player, key)) {
            regions.bind(level, level.getSeed(), level.getChunkSource().randomState(), noiseGenerator(player));
        } else key = null;
        regions.offer(handle, state, key, level.getServer().getTickCount(), System.nanoTime());
    }

    // The extended window authorizes noise estimates only, never column access or chunk tickets.
    private static boolean allowedRegion(ServerPlayer player, TerrainRegionJobs.Key k) {
        if (!predictionEnabled() || !k.valid() || player.serverLevel() != k.world() || noiseGenerator(player) == null) return false;
        int x = k.x() - k.step(), z = k.z() - k.step();
        int right = k.x() + k.axis() * k.step(), bottom = k.z() + k.axis() * k.step();
        int px = player.getBlockX() >> 4, pz = player.getBlockZ() >> 4;
        long limit = radius() + (long)VSSConstants.MAX_CLIENT_LOD_DISTANCE_CHUNKS;
        var border = player.serverLevel().getWorldBorder();
        return inRange(Math.max(x >> 4, Math.min(px, right >> 4)), Math.max(z >> 4, Math.min(pz, bottom >> 4)), px, pz, limit)
                && inRange(x >> 4, z >> 4, px, pz, limit) && inRange(right >> 4, bottom >> 4, px, pz, limit)
                && border.isWithinBounds(new net.minecraft.core.BlockPos(x, 0, z))
                && border.isWithinBounds(new net.minecraft.core.BlockPos(right, 0, bottom));
    }

    private static boolean currentSession(ServerPlayer player, PlayerRequestRegistry registry, TerrainRegionJobs.Subscription sub) {
        return System.nanoTime() - sub.deadline < 0 && player != null && registry.isCurrent(sub.handle.player(), sub.state)
                && sub.state.supportsTerrainRegions() && supported(player, sub.state) && player.connection.hasChannel(TerrainRegionS2CPayload.TYPE);
    }

    private static boolean currentGeometry(ServerPlayer player, TerrainRegionJobs.Subscription sub) {
        if (sub.job == null) return true;
        var level = player.serverLevel();
        return allowedRegion(player, sub.job.key)
                && regions.matches(level, level.getSeed(), level.getChunkSource().randomState(), noiseGenerator(player));
    }

    private static CompletableFuture<TerrainRegionS2CPayload> computeRegion(MinecraftServer server, TerrainRegionJobs.Subscription sub) {
        var player = server.getPlayerList().getPlayer(sub.handle.player());
        var job = sub.job;
        var samples = regions.noise();
        var level = player.serverLevel();
        var noise = noiseGenerator(player);
        var random = level.getChunkSource().randomState();
        var heights = LevelHeightAccessor.create(level.getMinBuildHeight(), level.getHeight());
        long deadline = sub.deadline - 100_000_000L;
        return CompletableFuture.supplyAsync(() -> samples.compute(job, deadline,
                (x, z) -> TerrainHintSampler.estimatePoint(x, z, noise, random, heights)), pool);
    }

    public static void demand(ServerPlayer player, TerrainDemandC2SPayload payload) {
        var state = access().terrainHintSession(player);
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
        int now = player.serverLevel().getServer().getTickCount();
        if (!inbox.queue.canOffer(now)) {
            dropped.increment();
            return;
        }
        var grid = new Grid(payload.x(), payload.z(), payload.step());
        var window = split(grid, payload.mask(), cx, cz, radius());
        long prediction = predictionEnabled() ? window.prediction() : 0;
        if (!inbox.queue.offer(grid, window.inner(), prediction, now)) {
            dropped.increment();
            return;
        }
        if (prediction != 0) remoteRequested.add(Long.bitCount(prediction));
        if (window.inner() != 0) interested = true;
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
    static boolean inRange(int x, int z, int px, int pz, long limit) {
        long distance = Math.max(Math.abs((long)x - px), Math.abs((long)z - pz));
        return distance > VSSConstants.NEAR_PRELOAD_RADIUS_CHUNKS && distance <= limit
                && Math.abs((long)x) < 1875000 && Math.abs((long)z) < 1875000;
    }
    static boolean spare(long global, long personal, int cost, long msptNanos, int pause) {
        return global >= cost + 8192L && personal >= cost + 8192L
                && msptNanos < Math.min(40, pause > 0 ? pause : 40) * 1_000_000L;
    }
    static int controlSlots(int slots, boolean busy, int tick) {
        // Leave real traffic a slot, alternating when the configured cap is just one.
        if (slots <= 0) return 0;
        if (busy && slots == 1) return tick & 1;
        return Math.min(TerrainDemandQueue.MAX_REQUESTS_PER_TICK, busy ? slots - 1 : slots);
    }

    static boolean controlCredit(long global, long personal, int cost) {
        return cost > 0 && global >= cost && personal >= cost;
    }

    // Estimate one uncompressed grid before sampling; use the exact packet once harvested.
    // This is admission only, not a reservation against real columns.
    static int resultCost(TerrainRegionJobs.Subscription sub) {
        if (sub.job.result != null) return sub.job.result.wireBudget();
        int side = sub.job.key.axis() + 2;
        return 80 + 4 + 9 * side * side + 256;
    }

    private static boolean fitsResult(TerrainRegionJobs.Subscription sub, BandwidthLimiter total, int extra) {
        // Leave time for transport if a previous preview incurred long pacing debt.
        return (nextSend == 0 || nextSend - sub.deadline < -100_000_000L)
                && spare(total.availableBytes(), sub.state.personalSendCreditBytes(), resultCost(sub) + extra, 0, 0);
    }

    // S23: bounded ticket replies precede columns. Only bulk previews need idle queues,
    // the 8 KiB reserve and preview pacing; controls still pay both token buckets in full.
    public static int flushControls(MinecraftServer server, PlayerRequestRegistry registry, BandwidthLimiter total,
                                    int slots, boolean busy) {
        if (regions.empty() || (pausedUntil != 0 && System.nanoTime() - pausedUntil < 0)) return 0;
        long before = regions.accepted + regions.rejected;
        try {
            var c = VSSServerConfig.CONFIG;
            if (!server.isDedicatedServer() || registry.isEmpty() || !enabled(c) || access().isServerStopping()) return 0;
            regions.checkDelivery(sub -> {
                int ack = sub.acknowledged || sub.job.result != null ? 0
                        : TerrainRegionS2CPayload.ack(sub.handle.id(), true).wireBudget();
                return fitsResult(sub, total, ack);
            }, sub -> {
                var player = server.getPlayerList().getPlayer(sub.handle.player());
                return currentSession(player, registry, sub) && VSSNetworking.canSendQueuedToPlayer(player)
                        && sub.state.sendWindow().hasRoom(resultCost(sub));
            });
            regions.flushControls(controlSlots(slots, busy, server.getTickCount()), (sub, packet) -> {
                var player = server.getPlayerList().getPlayer(sub.handle.player());
                if (!currentSession(player, registry, sub) || !currentGeometry(player, sub)) return false;
                if (!VSSNetworking.canSendQueuedToPlayer(player)) { regions.blockedChannel++; return false; }
                int cost = packet.wireBudget();
                if (!controlCredit(total.availableBytes(), sub.state.personalSendCreditBytes(), cost)) {
                    regions.blockedBudget++;
                    return false;
                }
                if (!enqueue(player, sub.state, total, packet, cost)) { regions.blockedWindow++; return false; }
                return true;
            });
        } catch (RuntimeException | LinkageError failure) { pause(failure); }
        // Preserve charges even if a later connection failed.
        return (int)(regions.accepted + regions.rejected - before);
    }

    public static void afterReal(boolean opportunity, BandwidthLimiter total) {
        regions.afterReal(opportunity, sub -> fitsResult(sub, total, 0));
    }

    public static void tick(MinecraftServer server, PlayerRequestRegistry registry, BandwidthLimiter total, int slots) {
        if (slots <= 0) return;
        if (pausedUntil != 0 && System.nanoTime() - pausedUntil < 0) return;
        try {
            flushIdle(server, registry, total, Math.min(slots, TerrainDemandQueue.MAX_REQUESTS_PER_TICK));
        } catch (RuntimeException | LinkageError failure) {
            pause(failure);
        }
    }
    private static void flushIdle(MinecraftServer server, PlayerRequestRegistry registry, BandwidthLimiter total, int slots) {
        var c = VSSServerConfig.CONFIG;
        if (sent.isEmpty() && deliveries.isEmpty() && regions.empty()) return;
        if (!server.isDedicatedServer() || registry.isEmpty() || !enabled(c) || access().isServerStopping()) return;
        long limit = c.totalBandwidthBytesPerSecond();
        if ((nextSend != 0 && System.nanoTime() - nextSend < 0) || !total.canSend(limit)
                || !spare(total.availableBytes(), Long.MAX_VALUE, 0, server.getAverageTickTimeNanos(), c.generationPauseAboveMspt)) return;
        if ((pending.isEmpty() || (server.getTickCount() & 3) == 0) && revoke(server, registry, total, limit)) return;
        // Only a connection idle at its first packet may pipeline this tick's own packets.
        var burst = new java.util.IdentityHashMap<PlayerRequestState, Integer>();
        if (!regions.empty() && (deliveries.isEmpty() || (server.getTickCount() & 3) != 0)) {
            java.util.function.BiPredicate<TerrainRegionJobs.Subscription, TerrainRegionS2CPayload> sendRegion = (sub, packet) -> {
                int prior = burst.getOrDefault(sub.state, 0);
                int cost = packet.wireBudget();
                var player = server.getPlayerList().getPlayer(sub.handle.player());
                if (!currentSession(player, registry, sub) || !currentGeometry(player, sub)
                        || !send(player, sub.state, total, limit, packet, cost, prior)) return false;
                burst.put(sub.state, prior + cost);
                return true;
            };
            while (regions.flushResult(sendRegion)) {
                if (--slots == 0 || nextSend - System.nanoTime() >= 50_000_000L) return;
            }
        }
        if (deliveries.isEmpty()) return;
        for (var iterator = deliveries.iterator(); iterator.hasNext();) {
            Flight done = iterator.next();
            if (pending.get(done.id) != done.inbox || done.inbox.queue.cancelled
                    || server.getTickCount() - done.request.start >= TerrainDemandQueue.TTL) continue;
            var result = done.future.getNow(null);
            if (result.payload() == null) continue;
            var player = server.getPlayerList().getPlayer(done.id);
            int prior = burst.getOrDefault(done.inbox.state, 0);
            int cost = result.payload().wireBudget();
            if (player == null || !ready(player, done.inbox.state, total, cost, prior)) continue;
            boolean published = publish(server, registry, total, limit, done, result, prior);
            iterator.remove();
            done.inbox.queue.finish(done.request, result.retired(published), done.unknown, server.getTickCount());
            if (published) {
                if (--slots == 0 || nextSend - System.nanoTime() >= 50_000_000L) return;
                burst.put(done.inbox.state, prior + cost);
            }
        }
    }

    private static boolean ready(ServerPlayer player, PlayerRequestState state, BandwidthLimiter total, int cost, int prior) {
        return supported(player, state) && state.queuedPayloadCount() == 0 && state.sendWindow().pendingBytes() <= prior
                && VSSNetworking.canSendQueuedToPlayer(player) && state.canSend(Long.MAX_VALUE)
                && spare(total.availableBytes(), state.personalSendCreditBytes(), cost, 0, 0);
    }

    private static int radius() {
        return VSSServerConfig.CONFIG.effectiveColumnSyncDistanceChunks() + VSSConstants.LOD_DISTANCE_BUFFER;
    }

    record Window(long inner, long prediction) {}
    static Window split(Grid grid, long mask, int cx, int cz, int radius) {
        long inner = 0, prediction = 0;
        if (!grid.valid() || radius <= 0) return new Window(0, 0);
        for (long bits = mask; bits != 0; bits &= bits - 1) {
            int slot = Long.numberOfTrailingZeros(bits);
            int x = grid.blockX(slot) >> 4, z = grid.blockZ(slot) >> 4;
            if (inRange(x, z, cx, cz, radius)) inner |= 1L << slot;
            else if (inRange(x, z, cx, cz, radius + (long)VSSConstants.MAX_CLIENT_LOD_DISTANCE_CHUNKS)) prediction |= 1L << slot;
        }
        return new Window(inner, prediction);
    }

    private static boolean predictionEnabled() {
        var c = VSSServerConfig.CONFIG;
        return c.enableMissingTerrainHints && c.enableChunkGeneration;
    }

    private static long allowedPrediction(ServerPlayer player, Grid grid, long mask) {
        if (!predictionEnabled()) return 0;
        long allowed = split(grid, mask, player.getBlockX() >> 4, player.getBlockZ() >> 4, radius()).prediction();
        var border = player.serverLevel().getWorldBorder();
        for (long bits = allowed; bits != 0; bits &= bits - 1) {
            int slot = Long.numberOfTrailingZeros(bits);
            if (!border.isWithinBounds(new net.minecraft.core.BlockPos(grid.blockX(slot), 0, grid.blockZ(slot))))
                allowed &= ~(1L << slot);
        }
        return allowed;
    }

    private static NoiseBasedChunkGenerator noiseGenerator(ServerPlayer player) {
        return noiseGenerator(player.serverLevel().getChunkSource().getGenerator());
    }

    /** The generator if its terrain and biomes can be estimated without a chunk; null otherwise. */
    static NoiseBasedChunkGenerator noiseGenerator(ChunkGenerator generator) {
        return generator instanceof NoiseBasedChunkGenerator n && NoiseBiomeSources.recognizes(n.getBiomeSource())
                && n.generatorSettings().value().defaultFluid().is(Blocks.WATER) ? n : null;
    }

    private static boolean trusted(ServerPlayer player, PlayerRequestState state, int x, int z) {
        return inRange(x >> 4, z >> 4, player.getBlockX() >> 4, player.getBlockZ() >> 4,
                       radius())
                && player.serverLevel().getWorldBorder().isWithinBounds(new net.minecraft.core.BlockPos(x, 0, z))
                && state.clientKnownTimestamp(Level.OVERWORLD, x >> 4, z >> 4) == 0;
    }

    private static boolean current(ServerPlayer player, Entry e) {
        var k = e.key;
        long dirty = DirtyColumnBroadcaster.latestDirtyTimestamp(k.dimension(), k.x(), k.z());
        if (dirty > e.version || e.failed || INDEX.preview(k) != e) return false;
        var c = VSSServerConfig.CONFIG;
        return !e.needsNoise() || (dirty == 0 && c.enableMissingTerrainHints && c.enableChunkGeneration
                && !access().generatingHintColumn(k.x(), k.z())
                && player.serverLevel().getChunkSource().getChunkNow(k.x(), k.z()) == null);
    }

    private static void prepare(ServerPlayer player, Inbox inbox, Request request, boolean cachedOnly) {
        var level = player.serverLevel();
        var server = level.getServer();
        var grid = request.grid;
        var noise = noiseGenerator(player);
        if (request.prediction()) {
            long mask = noise == null ? 0 : allowedPrediction(player, grid, request.mask);
            request.mask = mask;
            if (mask == 0) {
                inbox.queue.finish(request, 0, 0, server.getTickCount());
            } else if (cachedOnly) {
                request.retryAt = server.getTickCount() + 2;
            } else {
                var random = level.getChunkSource().randomState();
                var epoch = regions.batchNoise(level, level.getSeed(), random, noise);
                var heights = LevelHeightAccessor.create(level.getMinBuildHeight(), level.getHeight());
                flights.add(new Flight(player.getUUID(), inbox, request, 0, CompletableFuture.supplyAsync(() ->
                        SAMPLER.predict(inbox.queue, grid, mask, noise, random, heights, epoch), pool)));
                request.running = true;
            }
            return;
        }
        // A live read blocks additional disk work, not cached points, resident summaries
        // or confirmed-absent noise samples. The worker checks again before each read.
        boolean readPressure = access().hintReadPressure();
        var targets = new ArrayList<Target>();
        long unknown = 0;
        for (long bits = request.mask; bits != 0; bits &= bits - 1) {
            int slot = Long.numberOfTrailingZeros(bits);
            int x = grid.blockX(slot), z = grid.blockZ(slot);
            if (!trusted(player, inbox.state, x, z)) { request.mask &= ~(1L << slot); continue; }
            var k = new Key(Level.OVERWORLD, x >> 4, z >> 4);
            var e = INDEX.get(k);
            if (e == null) {
                var data = access().peekHintColumn(k.x(), k.z());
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
        var epoch = regions.batchNoise(level, level.getSeed(), random, noise);
        var heights = LevelHeightAccessor.create(level.getMinBuildHeight(), level.getHeight());
        var biomes = level.registryAccess().registryOrThrow(Registries.BIOME);
        flights.add(new Flight(player.getUUID(), inbox, request, unknown, CompletableFuture.supplyAsync(() ->
                SAMPLER.sample(INDEX, inbox.queue, grid, targets, server, biomes, noise, random, heights, epoch), pool)));
        request.running = true;
    }

    private static boolean publish(MinecraftServer server, PlayerRequestRegistry registry, BandwidthLimiter total,
                                   long limit, Flight done, TerrainBatchSampler.Result result, int prior) {
        var player = server.getPlayerList().getPlayer(done.id);
        var state = done.inbox.state;
        var grid = done.request.grid;
        if (player == null || !registry.isCurrent(done.id, state)
                || !done.inbox.queue.current(player.getBlockX() >> 4, player.getBlockZ() >> 4)) return false;
        if (done.request.prediction()) {
            long mask = result.predicted();
            if (mask == 0 || !result.included().isEmpty() || !supported(player, state) || !enabled(VSSServerConfig.CONFIG)
                    || noiseGenerator(player) == null || allowedPrediction(player, grid, mask) != mask) return false;
        } else if (result.predicted() != 0) return false;
        for (var t : result.included()) {
            if (!trusted(player, state, grid.blockX(t.slot()), grid.blockZ(t.slot())) || !current(player, t.entry())) return false;
        }
        if (!send(player, state, total, limit, result.payload(), result.payload().wireBudget(), prior)) return false;
        sentHints.increment();
        if (done.request.prediction()) {
            remoteReturned.add(Long.bitCount(result.predicted()));
            returned.add(Long.bitCount(result.predicted()));
            return true; // Predictions have no real column identity or withdrawal record.
        }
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
            if (!send(player, state, total, limit, payload, payload.wireBudget(), 0)) {
                known.putFirst(k, prior.getValue());
                return false;
            }
            withdrawals.increment();
            return true;
        }
        return false;
    }

    private static boolean send(ServerPlayer player, PlayerRequestState state, BandwidthLimiter total,
                                long limit, CustomPacketPayload payload, int cost, int prior) {
        if (!ready(player, state, total, cost, prior)) return false;
        if (!enqueue(player, state, total, payload, cost)) return false;
        nextSend = chargePreview(nextSend, System.nanoTime(), cost, Math.min(limit, state.desiredBandwidth()));
        return true;
    }

    private static boolean enqueue(ServerPlayer player, PlayerRequestState state, BandwidthLimiter total,
                                   CustomPacketPayload payload, int cost) {
        Runnable release = state.sendWindow().acquire(cost);
        if (release == null) return false;
        VSSNetworking.sendQueuedToPlayer(player, payload, release);
        wire.add(cost);
        total.recordSend(cost);
        state.recordSend(cost);
        return true;
    }

    // Accumulate every page's pacing debt at 5% of the smaller budget; no credit for idle time.
    static long chargePreview(long previous, long now, int cost, long rate) {
        long start = previous != 0 && previous - now > 0 ? previous : now;
        return start + cost * 20_000_000_000L / Math.max(1, rate);
    }
}
