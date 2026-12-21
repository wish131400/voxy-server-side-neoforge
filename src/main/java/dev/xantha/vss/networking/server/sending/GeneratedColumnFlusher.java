package dev.xantha.vss.networking.server.sending;

import dev.xantha.vss.networking.server.runtime.ServerLifecycleGuard;

import dev.xantha.vss.networking.server.generation.ChunkGenerationService;
import dev.xantha.vss.networking.server.generation.ChunkyGenerationService;
import dev.xantha.vss.networking.server.dirty.DirtyColumnBroadcaster;
import dev.xantha.vss.networking.server.state.PlayerRequestRegistry;
import dev.xantha.vss.networking.server.state.PlayerRequestState;
import dev.xantha.vss.networking.server.storage.ColumnLodCache;
import dev.xantha.vss.networking.server.storage.PersistentColumnWriter;
import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.common.processing.EncodedColumnData;
import dev.xantha.vss.networking.VSSNetworking;
import dev.xantha.vss.networking.payloads.BatchResponseS2CPayload;
import dev.xantha.vss.networking.payloads.VoxelColumnS2CPayload;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/**
 * 在服务端线程消费生成结果，先交给显式 chunky 作业，再处理普通玩家请求。
 * <p>复核原请求状态身份、取消和维度后，分别委派缓存、持久化与列交付。
 * 不建立第二套生成或发送队列，停止期间不交付结果。
 */
public final class GeneratedColumnFlusher {
    private final ServerLifecycleGuard lifecycle;
    private final ColumnDeliveryService delivery;
    private final PlayerRequestRegistry playerRegistry;
    private final ChunkGenerationService generationService;
    private final ColumnLodCache columnCache;
    private final PersistentColumnWriter persistentColumnWriter;
    private final ChunkyGenerationService chunky;

    public GeneratedColumnFlusher(
            PlayerRequestRegistry playerRegistry,
            ChunkGenerationService generationService,
            ColumnLodCache columnCache,
            PersistentColumnWriter persistentColumnWriter,
            ChunkyGenerationService chunky,
            ServerLifecycleGuard lifecycle,
            ColumnDeliveryService delivery) {
        this.lifecycle = java.util.Objects.requireNonNull(lifecycle, "lifecycle");
        this.delivery = java.util.Objects.requireNonNull(delivery, "delivery");
        this.playerRegistry = playerRegistry;
        this.generationService = generationService;
        this.columnCache = columnCache;
        this.persistentColumnWriter = persistentColumnWriter;
        this.chunky = chunky;
    }

    public void flush(MinecraftServer server) {
        if (lifecycle.isStopping()) {
            return;
        }
        for (ChunkGenerationService.GenerationResult result : generationService.tick(server)) {
            if (chunky.handleResult(result)) continue;
            PlayerRequestState state = playerRegistry.get(result.playerUuid());
            ServerPlayer player = server.getPlayerList().getPlayer(result.playerUuid());
            if (state == null || state != result.requestState() || player == null
                    || state.consumeCancelled(result.requestId()) || !state.isActiveRequest(result.requestId())) {
                continue;
            }

            if (!player.serverLevel().dimension().equals(result.dimension())) {
                state.clearRequest(result.requestId());
                continue;
            }

            if (result.radiusLimited()) {
                sendRateLimited(player, state, result.requestId());
                continue;
            }
            EncodedColumnData columnData = result.columnData();
            if (result.notGenerated() || columnData == null) {
                sendNotGenerated(player, state, result.requestId());
                continue;
            }

            if (!delivery.isColumnStillRelevant(player, result.dimension(), columnData.chunkX(), columnData.chunkZ())) {
                state.clearRequest(result.requestId());
                continue;
            }

            if (!columnData.hasBody() || !columnData.isDeliverable()) {
                if (VSSLogger.isDebugEnabled()) {
                    VSSLogger.debug("LOD column unavailable: reason=" + (!columnData.hasBody() ? "empty-body" : "incomplete")
                            + ", dimension=" + result.dimension().location() + ", chunk=" + columnData.chunkX()
                            + "," + columnData.chunkZ() + ", request=" + result.requestId());
                }
                sendNotGenerated(player, state, result.requestId());
                continue;
            }

            long latestDirtyTimestamp = DirtyColumnBroadcaster.latestDirtyTimestamp(
                    result.dimension(),
                    columnData.chunkX(),
                    columnData.chunkZ());
            if (latestDirtyTimestamp > columnData.columnStamp()) {
                sendRateLimited(player, state, result.requestId());
                continue;
            }

            boolean queued = delivery.queueColumn(player, state, new VoxelColumnS2CPayload(
                    result.requestId(),
                    result.dimension(),
                    columnData), result.priority());
            columnCache.put(result.dimension(), columnData);
            if (!queued && delivery.isColumnStillRelevant(player, result.dimension(), columnData.chunkX(), columnData.chunkZ())) {
                state.addPreloadColumn(new PlayerRequestState.PreloadColumn(
                        columnData.chunkX(),
                        columnData.chunkZ(),
                        columnData.columnStamp()));
            }
            persistentColumnWriter.write(server, result.dimension(), columnData);
        }
    }

    private static void sendNotGenerated(ServerPlayer player, PlayerRequestState state, int requestId) {
        state.clearRequest(requestId);
        VSSNetworking.sendToPlayer(player, new BatchResponseS2CPayload(
                new byte[] {VSSConstants.RESPONSE_NOT_GENERATED},
                new int[] {requestId},
                1));
    }

    private static void sendRateLimited(ServerPlayer player, PlayerRequestState state, int requestId) {
        state.clearRequest(requestId);
        VSSNetworking.sendToPlayer(player, new BatchResponseS2CPayload(
                new byte[] {VSSConstants.RESPONSE_RATE_LIMITED},
                new int[] {requestId},
                1));
    }
}
