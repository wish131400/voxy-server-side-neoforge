package dev.xantha.vss.networking.client;

import dev.xantha.vss.networking.payloads.TerrainDemandC2SPayload;
import dev.xantha.vss.networking.payloads.TerrainBatchS2CPayload;
import dev.xantha.vss.networking.payloads.TerrainRegionC2SPayload;
import dev.xantha.vss.networking.payloads.TerrainRegionS2CPayload;
import dev.xantha.vss.client.prediction.PredictionTerrainHints;

import dev.xantha.vss.api.VSSApi;
import dev.xantha.vss.api.VoxelColumnData;
import dev.xantha.vss.client.prediction.ClientPredictionState;
import dev.xantha.vss.client.prediction.PredictionRenderer;
import dev.xantha.vss.networking.client.ClientColumnTransferAssembler.AssembledColumn;
import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.common.PositionUtil;
import dev.xantha.vss.common.processing.LodByteCompression;
import dev.xantha.vss.compat.ModCompat;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.VSSNetworking;
import dev.xantha.vss.networking.payloads.LodAnchorS2CPayload;
import dev.xantha.vss.networking.payloads.BandwidthUpdateC2SPayload;
import dev.xantha.vss.networking.payloads.BatchResponseS2CPayload;
import dev.xantha.vss.networking.payloads.BatchChunkRequestC2SPayload;
import dev.xantha.vss.networking.payloads.CancelRequestC2SPayload;
import dev.xantha.vss.networking.payloads.DirtyColumnsS2CPayload;
import dev.xantha.vss.networking.payloads.HandshakeC2SPayload;
import dev.xantha.vss.networking.payloads.HandshakeRequestS2CPayload;
import dev.xantha.vss.networking.payloads.RegionPresenceC2SPayload;
import dev.xantha.vss.networking.payloads.SessionConfigS2CPayload;
import dev.xantha.vss.networking.payloads.VoxelColumnS2CPayload;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderFrameEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;

/**
 * 客户端连接状态与网络事件入口，是握手、协商距离和当前请求管理器的唯一状态来源。
 * <p>启动时安装 ClientLodSessionAdapter，让 API/预测/兼容层查询同一会话。
 * 网络消息按平台约定交回客户端线程；异步列处理必须复核连接和维度身份。
 * 断线清理请求、分片与导入状态，不能依靠渲染器另存一份在线标记。
 */
public final class VSSClientNetworking {
    private static volatile boolean serverEnabled;
    private static volatile int serverLodDistance;
    private static volatile int serverCapabilities;
    private static volatile long sessionConfigRevision;
    private static volatile boolean waitingForHandshake;
    private static volatile boolean handshakeSent;
    private static int handshakeRetryTicks;
    private static boolean predictionOptionKnown;
    private static boolean lastPredictionActive;
    private static final PredictionCapabilitySync PREDICTION_CAPABILITY_SYNC = new PredictionCapabilitySync();
    private static volatile LodRequestManager requestManager;
    private static final ClientColumnProcessor COLUMN_PROCESSOR = new ClientColumnProcessor();
    private static final AtomicLong columnsReceived = new AtomicLong();
    private static final AtomicLong bytesReceived = new AtomicLong();
    private static final AtomicLong encodedBodyBytes = new AtomicLong();
    private static final AtomicLong rawBodyBytes = new AtomicLong();
    private static final int HANDSHAKE_RETRY_INTERVAL_TICKS = 5;
    private static final int HANDSHAKE_FAILED_RETRY_INTERVAL_TICKS = 5;
    private static final long COLUMN_RECEIVE_DIAGNOSTIC_INTERVAL_NANOS = 5_000_000_000L;
    private static volatile long lastColumnReceiveDiagnosticNanos;

    private VSSClientNetworking() {
    }

    public static boolean isServerEnabled() {
        return serverEnabled;
    }

    public static boolean shouldApplyStrictLodOrder() {
        // A section-scoped policy cannot complete an authoritative full-column
        // frontier. Keep ordinary near-first scheduling without that barrier.
        if (!ClientConnectionIdentity.columnFilterKey().isEmpty()) return false;
        if (serverEnabled) return true;
        if (!waitingForHandshake || !VSSClientConfig.CONFIG.receiveServerLods) return false;
        var connection = Minecraft.getInstance().getConnection();
        return connection != null && connection.hasChannel(SessionConfigS2CPayload.TYPE);
    }

    public static boolean strictColumnReady(int cx, int cz) {
        LodRequestManager manager = requestManager;
        return manager != null && manager.strictColumnReady(cx, cz);
    }

    public static boolean strictColumnRenderReady(int cx, int cz, java.util.function.IntPredicate ready) {
        LodRequestManager manager = requestManager;
        return manager != null && manager.strictColumnRenderReady(cx, cz, ready);
    }

    public static boolean isClientLodSessionActive() {
        return serverEnabled && COLUMN_PROCESSOR.isActive() && isClientWorldReady();
    }

    static int nearPreloadRadiusChunks() {
        LodRequestManager manager = requestManager;
        return manager != null && VSSClientConfig.CONFIG.receiveServerLods && isClientLodSessionActive()
                ? manager.nearPreloadRadiusChunks() : 0;
    }

    public static int getServerLodDistance() {
        return serverLodDistance;
    }

    /** Returns the VSS request radius; Voxy's own render distance is independent. */
    public static int getEffectiveLodDistanceChunks() {
        LodRequestManager manager = requestManager;
        if (manager != null) {
            return manager.effectiveLodDistanceChunks();
        }
        if (!serverEnabled || serverLodDistance <= 0) {
            return 0;
        }
        int clientDistance = VSSClientConfig.CONFIG.lodDistanceChunks;
        int hardClientLimit = VSSClientConfig.MAX_LOD_DISTANCE_CHUNKS;
        if (clientDistance > 0) {
            return Math.min(Math.min(clientDistance, serverLodDistance), hardClientLimit);
        }
        return Math.min(serverLodDistance, hardClientLimit);
    }

    public static int getServerCapabilities() {
        return serverCapabilities;
    }

    public static boolean isPredictionActive() {
        return (getServerCapabilities() & VSSConstants.CAPABILITY_PREDICTIVE_WORLDGEN) != 0
                && VSSClientConfig.CONFIG.enablePrediction;
    }

    static int getQueuedColumnCount() {
        return COLUMN_PROCESSOR.getQueuedCount();
    }

    static boolean hasPendingColumnWork() {
        return COLUMN_PROCESSOR.hasPendingWork();
    }

    public static long getColumnsReceived() {
        return columnsReceived.get();
    }

    public static long getBytesReceived() {
        return bytesReceived.get();
    }

    public static long getColumnsDropped() {
        return COLUMN_PROCESSOR.getColumnsDropped();
    }

    public static java.util.Map<String, Object> nearColumnMetrics() {
        LodRequestManager manager = requestManager;
        if (manager == null) return java.util.Map.of();
        var metrics = new java.util.LinkedHashMap<>(manager.nearColumnMetrics());
        metrics.put("terrainHints", PredictionTerrainHints.metrics());
        return java.util.Collections.unmodifiableMap(metrics);
    }

    public static String diagnostics() {
        LodRequestManager manager = requestManager;
        return "session=" + isClientLodSessionActive()
                + ",serverDistance=" + serverLodDistance
                + ",effectiveDistance=" + getEffectiveLodDistanceChunks()
                + ",predictionCapability=" + ((serverCapabilities & VSSConstants.CAPABILITY_PREDICTIVE_WORLDGEN) != 0)
                + "," + (manager == null ? "near=inactive" : manager.nearDiagnostics())
                + ",encodedBodyBytes=" + encodedBodyBytes.get() + ",rawBodyBytes=" + rawBodyBytes.get()
                + ",prediction=" + ClientPredictionState.diagnostics()
                + ",hintPreviewPoints=" + dev.xantha.vss.client.prediction.PredictionTerrainHints.hits()
                + ",columns=" + columnsReceived.get()
                + ",columnBytes=" + bytesReceived.get()
                + ",queuedColumns=" + COLUMN_PROCESSOR.getQueuedCount();
    }

    private static boolean terrainBatchesEnabled() {
        var connection = Minecraft.getInstance().getConnection();
        return (serverCapabilities & VSSConstants.CAPABILITY_TERRAIN_BATCHES) != 0
                && isClientLodSessionActive() && isPredictionActive() && VSSClientConfig.CONFIG.receiveServerLods
                && connection != null && connection.hasChannel(TerrainBatchS2CPayload.TYPE)
                && connection.hasChannel(TerrainDemandC2SPayload.TYPE) && ClientConnectionIdentity.columnFilterKey().isEmpty();
    }

    public static boolean wideTerrainRegionsEnabled() {
        return (serverCapabilities & VSSConstants.CAPABILITY_TERRAIN_WIDE) != 0;
    }

    public static boolean terrainRegionsEnabled() {
        var connection = Minecraft.getInstance().getConnection();
        return (serverCapabilities & VSSConstants.CAPABILITY_TERRAIN_REGIONS) != 0
                && terrainBatchesEnabled() && connection != null
                && connection.hasChannel(TerrainRegionC2SPayload.TYPE)
                && connection.hasChannel(TerrainRegionS2CPayload.TYPE);
    }

    public static void sendTerrainRegion(TerrainRegionC2SPayload packet) {
        var level = Minecraft.getInstance().level;
        if (level != null && terrainRegionsEnabled() && level.dimension().location().equals(packet.dimension()))
            VSSNetworking.sendToServer(packet);
    }

    public static void handleTerrainRegion(TerrainRegionS2CPayload payload) {
        if (terrainRegionsEnabled()) PredictionTerrainHints.accept(payload);
    }

    public static void handleTerrainBatch(TerrainBatchS2CPayload payload) {
        var level = Minecraft.getInstance().level;
        if (level != null && terrainBatchesEnabled() && level.dimension().location().equals(payload.dimension()))
            PredictionTerrainHints.accept(payload);
    }

    public static void handleTerrainHint(dev.xantha.vss.networking.payloads.TerrainHintS2CPayload payload) {
        var level = Minecraft.getInstance().level;
        if (level != null && isClientLodSessionActive() && isPredictionActive() && VSSClientConfig.CONFIG.receiveServerLods
                && ClientConnectionIdentity.columnFilterKey().isEmpty() && level.dimension().location().equals(payload.dimension()))
            dev.xantha.vss.client.prediction.PredictionTerrainHints.accept(payload);
    }

    public static void handleSessionConfig(SessionConfigS2CPayload payload) {
        dev.xantha.vss.client.prediction.PredictionTerrainHints.clear();
        if (!isClientWorldReady()) {
            discardSession();
            return;
        }
        if (payload.protocolVersion() != VSSConstants.PROTOCOL_VERSION) {
            VSSLogger.warn("Server has incompatible VSS protocol " + payload.protocolVersion());
            discardSession();
            return;
        }
        if (payload.enabled() && (payload.serverCapabilities() & VSSConstants.CAPABILITY_VOXEL_COLUMNS) == 0) {
            VSSLogger.warn("VSS LOD session rejected: server does not advertise voxel column support");
            discardSession();
            return;
        }

        WORLDGEN_ASSEMBLY.clear();
        boolean wasEnabled = serverEnabled;
        waitingForHandshake = false;
        handshakeSent = true;
        handshakeRetryTicks = 0;
        serverEnabled = payload.enabled();
        serverLodDistance = payload.lodDistanceChunks();
        serverCapabilities = payload.serverCapabilities();
        sessionConfigRevision = payload.configRevision();
        if (!payload.enabled()
                || (payload.serverCapabilities() & VSSConstants.CAPABILITY_PREDICTIVE_WORLDGEN) == 0) {
            dev.xantha.vss.client.prediction.PredictionTemplateRepository.reset();
            ClientPredictionState.clear();
        }
        if (payload.enabled()) {
            LodRequestManager manager = requestManager;
            boolean newSession = manager == null || !wasEnabled;
            if (newSession) {
                COLUMN_PROCESSOR.beginSession();
                manager = new LodRequestManager(
                        ClientLodPresenceCache.currentScope(),
                        new ClientRequestTracker(),
                        COLUMN_PROCESSOR::clearPendingTransfers,
                        !ClientConnectionIdentity.columnFilterKey().isEmpty());
            }
            boolean requestStateReset = manager.onSessionConfig(payload);
            var connection = Minecraft.getInstance().getConnection();
            manager.requireServerAnchor(connection != null && connection.hasChannel(LodAnchorS2CPayload.TYPE)
                    && (serverCapabilities & VSSConstants.CAPABILITY_NEAR_GENERATION_ONLY) != 0);
            if (requestStateReset && !newSession) {
                COLUMN_PROCESSOR.beginSession();
            }
            requestManager = manager;
            if (newSession) {
                predictionOptionKnown = true;
                lastPredictionActive = isPredictionActive();
            } else {
                syncPredictionOption(manager);
            }
            sendBandwidthPreference();

            boolean hasConsumers = VSSApi.hasVoxelConsumers();
            if (!hasConsumers) {
                VSSLogger.warn("VSS LOD session started but no voxel consumers registered! LOD data will not be processed.");
                VSSLogger.warn("Make sure Voxy mod is loaded or register a custom consumer via VSSApi.registerColumnConsumer()");
            }

            var localClient = Minecraft.getInstance();
            if (localClient != null && localClient.player != null && localClient.getSingleplayerServer() != null
                    && dev.xantha.vss.config.VSSServerConfig.CONFIG.takeGenerationNotice()) {
                localClient.gui.getChat().addMessage(net.minecraft.network.chat.Component.translatable(
                        "vss.config.generation_migration"));
            }
            VSSLogger.info("VSS LOD session ready: distance=" + payload.lodDistanceChunks()
                    + " chunks, generation=" + (payload.generationEnabled() ? "enabled" : "disabled")
                    + ", revision=" + payload.configRevision()
                    + ", reset=" + requestStateReset
                    + ", consumers=" + hasConsumers);
        } else {
            predictionOptionKnown = false;
            lastPredictionActive = false;
            LodRequestManager manager = requestManager;
            requestManager = null;
            if (manager != null) {
                manager.disconnect();
            }
            ModCompat.onDisconnect();
            FarPlayerClientRenderer.clear();
            COLUMN_PROCESSOR.shutdown();
        }
    }

    public static void handleHandshakeRequest(HandshakeRequestS2CPayload payload) {
        if (!VSSClientConfig.CONFIG.receiveServerLods || requestManager != null || serverEnabled) {
            return;
        }
        waitingForHandshake = true;
        handshakeSent = false;
        handshakeRetryTicks = 0;
    }

    static void handleLodAnchor(LodAnchorS2CPayload payload) {
        LodRequestManager manager = requestManager;
        if (!serverEnabled || manager == null || !isClientWorldReady()) return;
        var dimension = Minecraft.getInstance().level.dimension();
        if (dimension.location().equals(payload.dimension())) manager.onServerAnchor(payload);
    }

    public static void handleBatchResponse(BatchResponseS2CPayload payload) {
        if (!serverEnabled || !isClientWorldReady()) {
            return;
        }
        LodRequestManager manager = requestManager;
        if (manager == null) {
            return;
        }
        for (int i = 0; i < payload.count(); i++) {
            int requestId = payload.requestIds()[i];
            switch (payload.responseTypes()[i]) {
                case VSSConstants.RESPONSE_RATE_LIMITED -> manager.onRateLimited(requestId);
                case VSSConstants.RESPONSE_BACKPRESSURE -> manager.onBackpressured(requestId);
                case VSSConstants.RESPONSE_UP_TO_DATE -> manager.onColumnUpToDate(requestId);
                case VSSConstants.RESPONSE_NOT_GENERATED -> manager.onColumnNotGenerated(requestId);
                case VSSConstants.RESPONSE_GENERATION_QUEUED -> manager.onGenerationQueued(requestId);
                case VSSConstants.RESPONSE_COLUMN_QUEUED -> {
                    manager.onColumnQueued(requestId);
                    COLUMN_PROCESSOR.onColumnQueued(requestId);
                }
                default -> VSSLogger.warn("Unknown batch response type: " + payload.responseTypes()[i]);
            }
        }
    }

    static LodRequestManager currentPregenManager() { return requestManager; }

    public static boolean isLocalPregenServer(net.minecraft.server.MinecraftServer server) {
        return IntegratedPregenImporter.supports(server);
    }

    public static boolean tryImportLocalPregen(net.minecraft.server.MinecraftServer server,
            net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dimension,
            dev.xantha.vss.common.processing.EncodedColumnData data,
            java.util.function.BooleanSupplier valid, java.util.function.Consumer<Boolean> completed) {
        return IntegratedPregenImporter.offer(server, dimension, data, requestManager, valid, completed);
    }

    public static boolean tryImportLocalPregen(net.minecraft.server.MinecraftServer server,
            net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dimension,
            dev.xantha.vss.common.processing.EncodedColumnData data,
            java.util.function.BooleanSupplier valid, java.util.function.Consumer<Boolean> completed, Runnable retry) {
        return IntegratedPregenImporter.offer(server, dimension, data, requestManager, valid, completed, retry);
    }

    public static void handleDirtyColumns(DirtyColumnsS2CPayload payload) {
        for (long packed : payload.dirtyPositions()) dev.xantha.vss.client.prediction.PredictionTerrainHints.invalidate(packed);
        if (!serverEnabled || !isClientWorldReady()) {
            return;
        }
        LodRequestManager manager = requestManager;
        if (manager != null) {
            synchronized (manager) {
                long[] changed = manager.onDirtyColumns(payload.dirtyPositions(), payload.dirtyTimestamps());
                ClientLevel level = Minecraft.getInstance().level;
                if (level != null && changed.length > 0) {
                    COLUMN_PROCESSOR.invalidatePositions(level.dimension(), changed);
                    long[] timestamps = new long[changed.length];
                    for (int i = 0; i < changed.length; i++) timestamps[i] = manager.dirtyColumnTimestamp(changed[i]);
                    // Filtered columns cannot enter complete-terrain capture; retain their existing refresh path.
                    ClientPredictionState.onDirtyColumns(level.dimension(), changed,
                            manager.expectsAuthoritativeColumns() ? timestamps : null);
                }
            }
        }
    }

    public static void handleVoxelColumn(VoxelColumnS2CPayload payload) {
        if (!payload.coverage().filterKey().equals(ClientConnectionIdentity.columnFilterKey())) {
            onColumnTransferFailed(payload.requestId(), payload.transferId(), payload.dimension(), payload.chunkX(), payload.chunkZ());
            return;
        }
        if (!isClientLodSessionActive()) {
            return;
        }
        dev.xantha.vss.client.prediction.PredictionTerrainHints.invalidate(
                dev.xantha.vss.common.PositionUtil.packPosition(payload.chunkX(), payload.chunkZ()));
        columnsReceived.incrementAndGet();
        bytesReceived.addAndGet(payload.estimatedBytes());
        encodedBodyBytes.addAndGet(payload.encodedSectionBytesLength());
        rawBodyBytes.addAndGet(payload.rawSectionBytesLength());
        logColumnReceive(payload);
        LodRequestManager manager = requestManager;
        if (manager == null) {
            return;
        }
        LodRequestManager.ColumnReceiveResult receiveResult = manager.onColumnTransferPart(
                payload.requestId(),
                payload.dimension(),
                payload.chunkX(),
                payload.chunkZ(),
                payload.columnTimestamp());
        if (!receiveResult.knownRequest()) {
            if (receiveResult.packedPosition() != Long.MIN_VALUE) {
                manager.onColumnTransferFailed(
                        payload.requestId(),
                        payload.transferId(),
                        payload.dimension(),
                        payload.chunkX(),
                        payload.chunkZ());
            }
            return;
        }
        boolean replaceMissingSections = shouldReplaceMissingSections(receiveResult, payload);
        COLUMN_PROCESSOR.offer(
                payload,
                receiveResult.priority(),
                replaceMissingSections);
    }

    static boolean shouldReplaceMissingSections(
            LodRequestManager.ColumnReceiveResult receiveResult,
            VoxelColumnS2CPayload payload) {
        return receiveResult.knownRequest()
                && receiveResult.replaceExistingColumn()
                && payload.completeColumn();
    }

    static void processAssembledColumn(
            ClientLevel level,
            AssembledColumn column,
            VoxelColumnData columnData) {
        LodRequestManager manager = requestManager;
        if (manager == null) {
            return;
        }
        manager.processColumnIfCurrent(
                column.requestId(),
                column.dimension(),
                column.chunkX(),
                column.chunkZ(),
                column.columnTimestamp(),
                columnData.replacementSectionYs(),
                () -> {
                    boolean accepted = VSSApi.dispatchColumnAndReport(
                            level,
                            column.dimension(),
                            column.chunkX(),
                            column.chunkZ(),
                            columnData);
                    if (accepted) {
                        manager.recordStrictSections(column.chunkX(), column.chunkZ(), columnData);
                        if (columnData.authoritative()) {
                            accepted = ClientPredictionState.onExactColumn(column.dimension(), column.chunkX(), column.chunkZ(), columnData);
                        }
                    }
                    return accepted;
                });
    }

    private static final WorldgenProfileAssembly WORLDGEN_ASSEMBLY = new WorldgenProfileAssembly();

    public static void handleWorldgenFragment(dev.xantha.vss.networking.payloads.WorldgenProfileFragmentS2CPayload part) {
        if (!isClientWorldReady() || !serverEnabled
                || (serverCapabilities & VSSConstants.CAPABILITY_PREDICTIVE_WORLDGEN) == 0) {
            WORLDGEN_ASSEMBLY.clear();
            return;
        }
        WorldgenProfileS2CPayload profile;
        try {
            profile = WORLDGEN_ASSEMBLY.accept(part);
        } catch (RuntimeException exception) {
            WORLDGEN_ASSEMBLY.clear();
            VSSLogger.warn("VSS discarded an invalid worldgen profile transfer; keeping the connection alive", exception);
            return;
        }
        if (profile != null) handleWorldgenProfile(profile);
    }

    public static void handleWorldgenProfile(WorldgenProfileS2CPayload payload) {
        WORLDGEN_ASSEMBLY.clear();
        if (!isClientWorldReady() || !serverEnabled
                || (serverCapabilities & VSSConstants.CAPABILITY_PREDICTIVE_WORLDGEN) == 0) {
            return;
        }
        if (payload.revision() < sessionConfigRevision) {
            VSSLogger.debug("Ignoring stale VSS prediction profile revision " + payload.revision()
                    + " (current " + sessionConfigRevision + ")");
            return;
        }
        ClientPredictionState.accept(payload);
    }

    public static void onColumnTransferFailed(
            int requestId,
            long transferId,
            ResourceKey<Level> dimension,
            int cx,
            int cz) {
        Minecraft minecraft = Minecraft.getInstance();
        if (!minecraft.isSameThread()) {
            minecraft.execute(() -> onColumnTransferFailed(requestId, transferId, dimension, cx, cz));
            return;
        }
        LodRequestManager manager = requestManager;
        if (manager != null) {
            manager.onColumnTransferFailed(requestId, transferId, dimension, cx, cz);
        }
    }

    public static void forceLodResync(String reason) {
        Minecraft minecraft = Minecraft.getInstance();
        if (!minecraft.isSameThread()) {
            minecraft.execute(() -> forceLodResync(reason));
            return;
        }
        LodRequestManager manager = requestManager;
        if (!serverEnabled || manager == null || !isClientWorldReady()) {
            return;
        }
        manager.forceResync();
        COLUMN_PROCESSOR.beginSession();
        VSSLogger.info("VSS LOD resync requested: " + reason);
    }

    public static int reloadXaeroMapData() {
        Minecraft minecraft = Minecraft.getInstance();
        if (!minecraft.isSameThread()) {
            minecraft.execute(VSSClientNetworking::reloadXaeroMapData);
            return -1;
        }
        ClientLevel level = minecraft.level;
        LodRequestManager manager = requestManager;
        if (!serverEnabled || manager == null || level == null
                || !ModCompat.isXaeroMapBridgeActive()) {
            return -1;
        }
        ClientLodPresenceCache.ScopeClearResult cleared = ClientLodPresenceCache.clearScopeWithDimensions(
                ClientLodPresenceCache.currentScope());
        // Xaero replay is a side-channel and must not disable VSS generation.
        manager.forceResync();
        COLUMN_PROCESSOR.beginSession();
        ClientLodPresenceCache.flush();
        VSSLogger.info("Xaero map reload requested for current server: cleared " + cleared.columns()
                + " cached column(s) across " + cleared.dimensions().size()
                + " known dimension(s); cache-only replay started");
        return cleared.columns();
    }

    public static int setXaeroMapBridge(boolean enabled) {
        Minecraft minecraft = Minecraft.getInstance();
        if (!minecraft.isSameThread()) {
            minecraft.execute(() -> setXaeroMapBridge(enabled));
            return -1;
        }
        VSSClientConfig.CONFIG.enableXaeroMapBridge = enabled;
        VSSClientConfig.CONFIG.normalizeAndSave();
        return enabled ? 1 : 0;
    }

    @SubscribeEvent
    public static void onClientLogin(ClientPlayerNetworkEvent.LoggingIn event) {
        dev.xantha.vss.client.prediction.PredictionTemplateRepository.reset();
        WORLDGEN_ASSEMBLY.clear();
        ClientPredictionState.clear();
        if (requestManager != null) requestManager.disconnect();
        dev.xantha.vss.compat.StrictLodVisibility.reset();
        ModCompat.onDisconnect();
        serverEnabled = false;
        serverLodDistance = 0;
        serverCapabilities = 0;
        sessionConfigRevision = 0L;
        waitingForHandshake = false;
        handshakeSent = false;
        handshakeRetryTicks = 0;
        PREDICTION_CAPABILITY_SYNC.reset();
        predictionOptionKnown = false;
        lastPredictionActive = false;
        requestManager = null;
        if (!VSSClientConfig.CONFIG.receiveServerLods) {
            return;
        }
        waitingForHandshake = true;
        handshakeRetryTicks = 0;
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onClientLogout(ClientPlayerNetworkEvent.LoggingOut event) {
        stopClientSessionForWorldShutdown();
        ClientConnectionIdentity.endSession();
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void onClientLevelUnload(net.neoforged.neoforge.event.level.LevelEvent.Unload event) {
        if (event.getLevel() instanceof ClientLevel level) {
            dev.xantha.vss.client.prediction.PredictionTerrainHints.clear();
            ClientPredictionState.onLevelUnload(level);
        }
    }

    @SubscribeEvent
    public static void onTagsUpdated(net.neoforged.neoforge.event.TagsUpdatedEvent event) {
        if (event.getUpdateCause() == net.neoforged.neoforge.event.TagsUpdatedEvent.UpdateCause.CLIENT_PACKET_RECEIVED)
            Minecraft.getInstance().execute(ClientPredictionState::tagsChanged);
    }

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        if (WORLDGEN_ASSEMBLY.expire()) {
            VSSLogger.warn("VSS worldgen profile transfer timed out; discarded incomplete snapshot");
        }
        ModCompat.init();
        ensureHandshakePending();
        tryPendingHandshake();
        PREDICTION_CAPABILITY_SYNC.tick(
                serverEnabled && !waitingForHandshake && VSSClientConfig.CONFIG.receiveServerLods
                        && Minecraft.getInstance().getConnection() != null && isClientWorldReady(),
                VSSClientConfig.CONFIG.enablePrediction,
                () -> sendHandshake("Prediction capability update failed: "));
        LodRequestManager manager = requestManager;
        if (manager != null && serverEnabled) {
            syncPredictionOption(manager);
            manager.tick();
        }
        var anchor = manager != null && serverEnabled && terrainBatchesEnabled() ? manager.terrainAnchor() : null;
        PredictionTerrainHints.tick(anchor != null, anchor == null ? 0 : anchor.cx(), anchor == null ? 0 : anchor.cz(),
                anchor == null ? 0 : manager.serverReadRadius(), terrainRegionsEnabled(), wideTerrainRegionsEnabled(),
                VSSClientNetworking::sendTerrainRegion);
        ClientPredictionState.tick();
        COLUMN_PROCESSOR.scheduleProcessing(serverEnabled);
        ModCompat.clientTick();
    }

    @SubscribeEvent
    public static void onRenderFrame(RenderFrameEvent.Pre event) {
        // PredictionRenderer is called through this registered subscriber.
        // Its per-frame budget and retired GPU resources need the same route.
        PredictionRenderer.onRenderFrame(event);
    }

    @SubscribeEvent
    public static void onPerformanceHud(net.neoforged.neoforge.client.event.RenderGuiEvent.Post event) {
        dev.xantha.vss.client.prediction.PredictionPerformanceMonitor.renderHud(event.getGuiGraphics());
    }

    @SubscribeEvent
    public static void onRenderLevel(RenderLevelStageEvent event) {
        if (event.getStage() == RenderLevelStageEvent.Stage.AFTER_ENTITIES) {
            ModCompat.renderFrame();
        }
        // Keep prediction rendering on the already registered networking
        // subscriber. This avoids depending on static subscriber discovery
        // for a second class and preserves deterministic ordering with Voxy.
        PredictionRenderer.onRenderLevel(event);
    }

    public static void sendBandwidthPreference() {
        if (!serverEnabled) {
            return;
        }
        long desiredRate = VSSClientConfig.CONFIG.desiredBandwidthKbps > 0
                ? (long) VSSClientConfig.CONFIG.desiredBandwidthKbps * 1000L / 8L
                : 0L;
        sendBandwidthUpdate(new BandwidthUpdateC2SPayload(desiredRate));
    }

    public static void stopClientSessionForWorldShutdown() {
        stopClientSession(true);
    }

    static void sendBatchRequest(BatchChunkRequestC2SPayload payload) {
        VSSNetworking.sendToServer(payload);
    }

    static void sendCancelRequest(CancelRequestC2SPayload payload) {
        VSSNetworking.sendToServer(payload);
    }

    static void sendRegionPresence(RegionPresenceC2SPayload payload) {
        VSSNetworking.sendToServer(payload);
    }

    private static void sendBandwidthUpdate(BandwidthUpdateC2SPayload payload) {
        try {
            VSSNetworking.sendToServer(payload);
        } catch (Exception e) {
            VSSLogger.debug("Bandwidth preference send failed: " + e.getMessage());
        }
    }

    private static void tryPendingHandshake() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.getConnection() == null || !shouldAttemptHandshake(
                waitingForHandshake,
                requestManager != null,
                VSSClientConfig.CONFIG.receiveServerLods,
                isClientWorldReady(),
                VSSApi.hasVoxelConsumers())) {
            return;
        }

        if (handshakeRetryTicks > 0) {
            handshakeRetryTicks--;
            return;
        }

        boolean sent = sendHandshake("Handshake send failed: ");
        if (sent) {
            if (!handshakeSent) {
                VSSLogger.debug("VSS handshake sent; waiting for session config");
            }
            handshakeSent = true;
            handshakeRetryTicks = HANDSHAKE_RETRY_INTERVAL_TICKS;
        } else {
            handshakeRetryTicks = HANDSHAKE_FAILED_RETRY_INTERVAL_TICKS;
        }
    }

    private static void ensureHandshakePending() {
        if (waitingForHandshake || handshakeSent || requestManager != null || serverEnabled || !VSSClientConfig.CONFIG.receiveServerLods) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.getConnection() != null && isClientWorldReady()) {
            waitingForHandshake = true;
            handshakeRetryTicks = 0;
        }
    }

    private static boolean sendHandshake(String failurePrefix) {
        var connection = Minecraft.getInstance().getConnection();
        if (connection == null || !connection.hasChannel(HandshakeC2SPayload.TYPE)) return false;
        try {
            int capabilities = clientCapabilities();
            VSSNetworking.sendToServer(new HandshakeC2SPayload(VSSConstants.PROTOCOL_VERSION, capabilities));
            PREDICTION_CAPABILITY_SYNC.sent(capabilities);
            return true;
        } catch (Exception e) {
            VSSLogger.debug(failurePrefix + e.getMessage());
            return false;
        }
    }

    private static int clientCapabilities() {
        int clientCaps = VSSApi.hasVoxelConsumers() ? VSSConstants.CAPABILITY_VOXEL_COLUMNS : 0;
        clientCaps |= VSSConstants.CAPABILITY_QUEUED_ACKNOWLEDGEMENTS;
        if (ModCompat.isVoxyLoaded()) clientCaps |= VSSConstants.CAPABILITY_STRICT_LOD_ORDER;
        if (VSSClientConfig.CONFIG.enablePrediction) {
            clientCaps |= VSSConstants.CAPABILITY_PREDICTIVE_WORLDGEN;
            if (VSSClientConfig.CONFIG.receiveServerLods) clientCaps |= VSSConstants.CAPABILITY_TERRAIN_HINTS
                    | VSSConstants.CAPABILITY_TERRAIN_BATCHES | VSSConstants.CAPABILITY_TERRAIN_REGIONS | VSSConstants.CAPABILITY_TERRAIN_WIDE;
        }
        if (LodByteCompression.isZstdAvailable()) {
            clientCaps |= VSSConstants.CAPABILITY_ZSTD_COLUMNS;
        }
        if (VSSClientConfig.CONFIG.farDynamicRendering) clientCaps |= VSSConstants.CAPABILITY_DYNAMIC
                | VSSConstants.CAPABILITY_WARFARE_REUSE | VSSConstants.CAPABILITY_LOCAL_TURRET
                | VSSConstants.CAPABILITY_SABLE_DETAIL;
        return clientCaps;
    }

    static boolean shouldAttemptHandshake(
            boolean waiting,
            boolean requestManagerPresent,
            boolean receiveServerLods,
            boolean worldReady,
            boolean hasVoxelConsumers) {
        return waiting
                && !requestManagerPresent
                && receiveServerLods
                && worldReady
                && hasVoxelConsumers;
    }

    private static boolean isClientWorldReady() {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        LocalPlayer player = mc.player;
        return level != null && player != null && !player.isRemoved();
    }

    private static void discardSession() {
        stopClientSession(false);
    }

    private static void stopClientSession(boolean resetStats) {
        dev.xantha.vss.client.prediction.PredictionTerrainHints.clear();
        dev.xantha.vss.client.prediction.PredictionTemplateRepository.reset();
        WORLDGEN_ASSEMBLY.clear();
        PREDICTION_CAPABILITY_SYNC.reset();
        predictionOptionKnown = false;
        lastPredictionActive = false;
        ClientPredictionState.clear();
        LodRequestManager manager = requestManager;
        requestManager = null;
        serverEnabled = false;
        serverLodDistance = 0;
        serverCapabilities = 0;
        sessionConfigRevision = 0L;
        waitingForHandshake = false;
        handshakeSent = false;
        handshakeRetryTicks = 0;
        if (manager != null) {
            manager.disconnect();
        }
        dev.xantha.vss.compat.StrictLodVisibility.reset();
        ModCompat.onDisconnect();
        ClientLodPresenceCache.flush();
        FarPlayerClientRenderer.clear();
        COLUMN_PROCESSOR.shutdown();
        if (resetStats) {
            COLUMN_PROCESSOR.resetStats();
            columnsReceived.set(0);
            bytesReceived.set(0);
            encodedBodyBytes.set(0);
            rawBodyBytes.set(0);
            lastColumnReceiveDiagnosticNanos = 0L;
        }
    }

    private static void syncPredictionOption(LodRequestManager manager) {
        boolean active = isPredictionActive();
        if (!predictionOptionKnown) {
            predictionOptionKnown = true;
            lastPredictionActive = active;
            return;
        }
        if (active == lastPredictionActive) {
            return;
        }
        lastPredictionActive = active;
        manager.onPredictionOptionChanged(active);
        VSSLogger.debug("VSS prediction option changed at runtime: "
                + (active ? "enabled; generation priority reset" : "disabled; near generation resumed"));
    }

    private static void logColumnReceive(VoxelColumnS2CPayload payload) {
        if (!VSSLogger.isDebugEnabled()) {
            return;
        }
        long now = System.nanoTime();
        if (now - lastColumnReceiveDiagnosticNanos < COLUMN_RECEIVE_DIAGNOSTIC_INTERVAL_NANOS) {
            return;
        }
        lastColumnReceiveDiagnosticNanos = now;
        VSSLogger.debug("LOD columns received: total=" + columnsReceived.get()
                + ", bytes=" + bytesReceived.get()
                + ", queued=" + COLUMN_PROCESSOR.getQueuedCount()
                + ", last=" + payload.chunkX() + "," + payload.chunkZ()
                + ", sectionsBytes=" + payload.rawSectionBytesLength());
    }
}
