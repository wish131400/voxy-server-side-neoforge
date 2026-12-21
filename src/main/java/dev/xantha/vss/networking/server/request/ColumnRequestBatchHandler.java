package dev.xantha.vss.networking.server.request;

import dev.xantha.vss.networking.server.runtime.ServerLifecycleGuard;
import dev.xantha.vss.networking.server.sending.ColumnDeliveryService;

import dev.xantha.vss.networking.server.diagnostics.ServerRequestStats;
import dev.xantha.vss.networking.server.dirty.DirtyColumnBroadcaster;
import dev.xantha.vss.networking.server.runtime.DiskTaskRuntime;
import dev.xantha.vss.networking.server.state.PlayerRequestRegistry;
import dev.xantha.vss.networking.server.state.PlayerRequestState;
import dev.xantha.vss.networking.server.storage.ColumnLodCache;
import dev.xantha.vss.common.PositionUtil;
import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSServerConfig;
import dev.xantha.vss.networking.VSSNetworking;
import dev.xantha.vss.networking.payloads.BatchChunkRequestC2SPayload;
import dev.xantha.vss.networking.payloads.VoxelColumnS2CPayload;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * 服务端线程上的批量请求入口：校验请求、处理内存命中并汇总即时响应。
 * <p>磁盘读取和生成回退交给 ColumnStorageReadPipeline，已完成列交给交付服务；
 * 共享 registry 与 lifecycle 由装配入口注入，不能自行创建另一份请求状态。
 */
public final class ColumnRequestBatchHandler {
    private final ServerLifecycleGuard lifecycle;
    private final ColumnDeliveryService delivery;
    private final PlayerRequestRegistry playerRegistry;
    private final ColumnLodCache columnCache;
    private final ColumnStorageReadPipeline storageReadPipeline;
    private final ServerRequestStats requestStats;
    private final DiskTaskRuntime diskRuntime;
    private final long diagnosticIntervalNanos;
    private volatile long lastRequestDiagnosticNanos;

    public ColumnRequestBatchHandler(
            PlayerRequestRegistry playerRegistry,
            ColumnLodCache columnCache,
            ColumnStorageReadPipeline storageReadPipeline,
            ServerRequestStats requestStats,
            DiskTaskRuntime diskRuntime,
            long diagnosticIntervalNanos,
            ServerLifecycleGuard lifecycle,
            ColumnDeliveryService delivery) {
        this.lifecycle = java.util.Objects.requireNonNull(lifecycle, "lifecycle");
        this.delivery = java.util.Objects.requireNonNull(delivery, "delivery");
        this.playerRegistry = playerRegistry;
        this.columnCache = columnCache;
        this.storageReadPipeline = storageReadPipeline;
        this.requestStats = requestStats;
        this.diskRuntime = diskRuntime;
        this.diagnosticIntervalNanos = diagnosticIntervalNanos;
    }

    public void handle(ServerPlayer player, BatchChunkRequestC2SPayload payload) {
        if (lifecycle.isStopping()) {
            return;
        }
        PlayerRequestState state = playerRegistry.get(player.getUUID());
        if (state == null) {
            return;
        }

        ServerLevel level = player.serverLevel();
        BatchResponseAccumulator responses = new BatchResponseAccumulator(payload.count());
        logRequestBatch(player, payload.count());

        for (int i = 0; i < payload.count(); i++) {
            handleColumnRequest(player, state, level, payload, responses, i);
        }

        if (responses.hasResponses()) {
            VSSNetworking.sendToPlayer(player, responses.toPayload());
        }
    }

    private void handleColumnRequest(
            ServerPlayer player,
            PlayerRequestState state,
            ServerLevel level,
            BatchChunkRequestC2SPayload payload,
            BatchResponseAccumulator responses,
            int index) {
        requestStats.recordColumnRequest();
        int requestId = payload.requestIds()[index];
        if (state.consumeCancelled(requestId)) {
            return;
        }

        long packed = payload.packedPositions()[index];
        int cx = PositionUtil.unpackX(packed);
        int cz = PositionUtil.unpackZ(packed);
        logFirstColumn(player, payload.count(), index, cx, cz);

        if (!state.beginRequest(requestId, level.dimension(), packed)) {
            requestStats.recordDuplicateRequest();
            return;
        }
        if (!isWithinRequestDistance(player, cx, cz)) {
            requestStats.recordDistanceRejectedRequest();
            responses.add(VSSConstants.RESPONSE_RATE_LIMITED, requestId);
            state.clearRequest(requestId);
            return;
        }

        long clientTimestamp = payload.clientTimestamps()[index];
        if (clientTimestamp > 0L) {
            state.markClientKnownColumn(level.dimension(), packed, clientTimestamp);
        }
        boolean allowGeneration = index < payload.allowGeneration().length && payload.allowGeneration()[index];
        boolean cacheProbe = index < payload.cacheProbe().length && payload.cacheProbe()[index];
        if (cacheProbe) {
            // A cache probe is explicitly non-generating, even for malformed or
            // future clients that accidentally set both flags.
            allowGeneration = false;
        }
        if (allowGeneration) requestStats.recordGenerationRequested();
        long dirtyTimestamp = DirtyColumnBroadcaster.latestDirtyTimestamp(level.dimension(), cx, cz);
        boolean priorityRefresh = clientTimestamp > 0L;
        if (!priorityRefresh && state.shouldBackpressureNormalRequests()) {
            responses.add(VSSConstants.RESPONSE_BACKPRESSURE, requestId);
            state.clearRequest(requestId);
            return;
        }
        if (tryServeCachedColumn(player, state, level, responses, requestId, cx, cz, clientTimestamp, dirtyTimestamp, priorityRefresh)) {
            return;
        }

        long columnTimestamp = Math.max(VSSConstants.columnVersion(), dirtyTimestamp);
        if (clientTimestamp >= columnTimestamp) {
            requestStats.recordUpToDateResponse();
            responses.add(VSSConstants.RESPONSE_UP_TO_DATE, requestId);
            state.clearRequest(requestId);
            return;
        }

        submitColumnWork(
                player,
                state,
                level,
                requestId,
                cx,
                cz,
                columnTimestamp,
                dirtyTimestamp,
                allowGeneration,
                cacheProbe,
                priorityRefresh,
                index);
    }

    private boolean tryServeCachedColumn(
            ServerPlayer player,
            PlayerRequestState state,
            ServerLevel level,
            BatchResponseAccumulator responses,
            int requestId,
            int cx,
            int cz,
            long clientTimestamp,
            long dirtyTimestamp,
            boolean priorityRefresh) {
        ColumnLodCache.Entry cachedColumn = columnCache.get(level.dimension(), cx, cz);
        if (cachedColumn != null && !cachedColumn.isDeliverable()) {
            columnCache.invalidate(level.dimension(), cx, cz);
            cachedColumn = null;
        }
        if (cachedColumn == null) {
            return false;
        }

        long requiredTimestamp = Math.max(cachedColumn.timestamp(), dirtyTimestamp);
        if (clientTimestamp >= requiredTimestamp) {
            requestStats.recordUpToDateResponse();
            responses.add(VSSConstants.RESPONSE_UP_TO_DATE, requestId);
            state.clearRequest(requestId);
            return true;
        }
        if (dirtyTimestamp > cachedColumn.timestamp()) {
            columnCache.invalidate(level.dimension(), cx, cz);
            return false;
        }

        requestStats.recordCacheHit();
        delivery.queueColumn(player, state, new VoxelColumnS2CPayload(
                requestId,
                level.dimension(),
                cachedColumn.columnData().withColumnStamp(requiredTimestamp)), priorityRefresh);
        return true;
    }

    private void submitColumnWork(
            ServerPlayer player,
            PlayerRequestState state,
            ServerLevel level,
            int requestId,
            int cx,
            int cz,
            long columnTimestamp,
            long dirtyTimestamp,
            boolean allowGeneration,
            boolean cacheProbe,
            boolean priorityRefresh,
            int index) {
        LevelChunk chunk = cacheProbe ? null : level.getChunkSource().getChunkNow(cx, cz);
        if (chunk != null) {
            if (storageReadPipeline.submitLoadedColumn(player, state, level, chunk, requestId, cx, cz, columnTimestamp, priorityRefresh)) {
                if (index == 0) {
                    VSSLogger.debug("Submitted loaded column for " + cx + "," + cz);
                }
                return;
            }
            storageReadPipeline.submitStorageRead(
                    player,
                    state,
                    requestId,
                    cx,
                    cz,
                    columnTimestamp,
                    dirtyTimestamp,
                    true,
                    allowGeneration,
                    cacheProbe,
                    priorityRefresh);
            return;
        }

        if (allowGeneration && index == 0) {
            VSSLogger.debug("Chunk not loaded at " + cx + "," + cz + ", allowGeneration=" + allowGeneration);
        }
        storageReadPipeline.submitStorageRead(
                player,
                state,
                requestId,
                cx,
                cz,
                columnTimestamp,
                dirtyTimestamp,
                false,
                allowGeneration,
                cacheProbe,
                priorityRefresh);
    }

    private static boolean isWithinRequestDistance(ServerPlayer player, int cx, int cz) {
        int playerCx = player.getBlockX() >> 4;
        int playerCz = player.getBlockZ() >> 4;
        int maxDistance = VSSServerConfig.CONFIG.effectiveColumnSyncDistanceChunks() + VSSConstants.LOD_DISTANCE_BUFFER;
        return withinDistance(playerCx, playerCz, cx, cz, maxDistance);
    }

    static boolean withinDistance(int playerCx, int playerCz, int cx, int cz, int maxDistance) {
        // Widen before subtraction: both coordinates are untrusted signed ints.
        return Math.abs((long) cx - playerCx) <= maxDistance && Math.abs((long) cz - playerCz) <= maxDistance;
    }

    private static void logFirstColumn(ServerPlayer player, int count, int index, int cx, int cz) {
        if (index == 0) {
            VSSLogger.debug("Processing batch request from " + player.getGameProfile().getName()
                    + ": count=" + count + ", first chunk=" + cx + "," + cz);
        }
    }

    private void logRequestBatch(ServerPlayer player, int count) {
        if (!VSSLogger.isDebugEnabled()) {
            return;
        }
        long now = System.nanoTime();
        if (now - lastRequestDiagnosticNanos < diagnosticIntervalNanos) {
            return;
        }
        lastRequestDiagnosticNanos = now;
        ServerRequestStats.Snapshot stats = requestStats.snapshot();
        VSSLogger.debug("LOD requests received from " + player.getGameProfile().getName()
                + ": batch=" + count
                + ", total=" + stats.columnRequests()
                + ", diskPending=" + diskRuntime.pendingReads()
                + ", cacheHits=" + stats.cacheHits()
                + ", diskHits=" + stats.diskReadHits()
                + ", diskMisses=" + stats.diskReadMisses()
                + ", distanceRejected=" + stats.distanceRejectedRequests());
    }
}
