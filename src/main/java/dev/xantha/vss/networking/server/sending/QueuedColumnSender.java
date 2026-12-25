package dev.xantha.vss.networking.server.sending;

import dev.xantha.vss.networking.server.hints.TerrainHintService;
import dev.xantha.vss.networking.server.runtime.ServerLifecycleGuard;

import dev.xantha.vss.networking.server.state.PlayerRequestRegistry;
import dev.xantha.vss.networking.server.state.PlayerRequestState;
import dev.xantha.vss.common.BandwidthLimiter;
import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSServerConfig;
import dev.xantha.vss.networking.VSSNetworking;
import dev.xantha.vss.networking.payloads.BatchResponseS2CPayload;
import dev.xantha.vss.networking.server.diagnostics.ServerRequestStats;
import dev.xantha.vss.networking.server.dirty.DirtyColumnBroadcaster;
import dev.xantha.vss.networking.payloads.VoxelColumnS2CPayload;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/**
 * 服务端 tick 的发送窗口：轮询玩家队列，应用带宽、优先级与确认窗口规则。
 * <p>列内容与请求归属由玩家状态持有，本类只拥有发送游标和带宽计数。
 * 发送前通过交付服务复核范围；停止或重置时清理自身调度状态，不关闭共享服务。
 */
public final class QueuedColumnSender {
    private final ServerRequestStats requestStats;
    private final ServerLifecycleGuard lifecycle;
    private final ColumnDeliveryService delivery;
    private final PlayerRequestRegistry playerRegistry;
    private final int priorityColumnsPerTick;
    private final long diagnosticIntervalNanos;
    private final BandwidthLimiter totalBandwidthLimiter = new BandwidthLimiter(System::nanoTime);
    private final RoundRobinPlayerCursor roundRobinCursor = new RoundRobinPlayerCursor();
    private final Map<UUID, Boolean> priorityFirstByPlayer = new HashMap<>();
    private volatile long lastSendDiagnosticNanos;

    public QueuedColumnSender(
            PlayerRequestRegistry playerRegistry,
            int priorityColumnsPerTick,
            long diagnosticIntervalNanos,
            ServerLifecycleGuard lifecycle,
            ColumnDeliveryService delivery,
            ServerRequestStats requestStats) {
        this.requestStats = requestStats;
        this.lifecycle = java.util.Objects.requireNonNull(lifecycle, "lifecycle");
        this.delivery = java.util.Objects.requireNonNull(delivery, "delivery");
        this.playerRegistry = playerRegistry;
        this.priorityColumnsPerTick = priorityColumnsPerTick;
        this.diagnosticIntervalNanos = diagnosticIntervalNanos;
    }

    public void applyRuntimeConfig() {
        totalBandwidthLimiter.reset();
        totalBandwidthLimiter.primeSendCredit(VSSServerConfig.CONFIG.totalBandwidthBytesPerSecond());
    }

    public void reset() {
        TerrainHintService.reset();
        totalBandwidthLimiter.reset();
        roundRobinCursor.reset();
        priorityFirstByPlayer.clear();
    }

    public void flush(MinecraftServer server) {
        if (lifecycle.isStopping()) {
            return;
        }
        long configuredLimit = VSSServerConfig.CONFIG.totalBandwidthBytesPerSecond();
        // Refill before any queued-request confirmations debit the buckets. Even a player
        // with no real columns needs current credit for region admission and rejections.
        totalBandwidthLimiter.canSend(configuredLimit);
        priorityFirstByPlayer.keySet().retainAll(playerRegistry.playerIds());
        List<PlayerTarget> targets = new ArrayList<>();
        List<Map.Entry<UUID, PlayerRequestState>> entries = new ArrayList<>(playerRegistry.entries());
        entries.sort((left, right) -> left.getKey().compareTo(right.getKey()));
        for (Map.Entry<UUID, PlayerRequestState> entry : entries) {
            PlayerRequestState state = entry.getValue();
            ServerPlayer player = server.getPlayerList().getPlayer(entry.getKey());
            if (player == null) {
                priorityFirstByPlayer.remove(entry.getKey());
                continue;
            }

            int playerCx = player.getBlockX() >> 4;
            int playerCz = player.getBlockZ() >> 4;
            state.canSend(Long.MAX_VALUE);
            state.prepareSendOrder(playerCx, playerCz);
            acknowledgeQueuedRequests(player, state);
            if (state.queuedPayloadCount() == 0) {
                continue;
            }
            targets.add(new PlayerTarget(entry.getKey(), player, state, playerCx, playerCz));
        }
        int packetCap = VSSServerConfig.CONFIG.sendPacketsPerTick;
        int dynamic = dev.xantha.vss.networking.dynamic.DynamicSync.flush(server, totalBandwidthLimiter, Math.max(1, packetCap / 4));
        packetCap -= dynamic;
        int controls = TerrainHintService.flushControls(
                server, playerRegistry, totalBandwidthLimiter, packetCap, !targets.isEmpty());
        if (targets.isEmpty()) {
            TerrainHintService.afterReal(controls < packetCap, totalBandwidthLimiter);
            TerrainHintService.tick(server, playerRegistry, totalBandwidthLimiter, packetCap - controls);
            return;
        }

        List<UUID> playerOrder = new ArrayList<>(targets.size());
        for (PlayerTarget target : targets) {
            playerOrder.add(target.id);
        }
        int index = roundRobinCursor.startIndex(playerOrder);
        int noSendAttempts = 0;
        Map<UUID, Integer> prioritySentByPlayer = new HashMap<>();
        int sentPackets = 0;
        while (noSendAttempts < targets.size() && sentPackets < packetCap - controls
                && totalBandwidthLimiter.canSend(configuredLimit)) {
            PlayerTarget target = targets.get(index);
            int prioritySent = prioritySentByPlayer.getOrDefault(target.id, 0);
            long expiryLimit = effectiveExpiryBandwidth(configuredLimit, target.state, targets.size());
            SendResult result = sendOneQueuedPayload(
                    target.player,
                    target.state,
                    target.playerCx,
                    target.playerCz,
                    prioritySent,
                    priorityFirstByPlayer.getOrDefault(target.id, true),
                    expiryLimit);
            if (result.sent) {
                sentPackets++;
                totalBandwidthLimiter.recordSend(result.wireBytes);
                if (result.priority && result.startedColumn) {
                    prioritySentByPlayer.put(target.id, prioritySent + 1);
                }
                if (result.hadBothQueues) {
                    priorityFirstByPlayer.put(target.id, !result.priority);
                }
                noSendAttempts = 0;
            } else {
                noSendAttempts++;
            }
            roundRobinCursor.advance(playerOrder, index);
            index = (index + 1) % targets.size();
        }
        // Observe the loop exit without calling canSend again (it refills credit).
        // Hitting a limit on the last queued part did not block any further work.
        boolean fullRound = noSendAttempts >= targets.size();
        if (!fullRound || sentPackets == 0) {
            for (int i = 0; i < targets.size(); i++) {
                if (targets.get(i).state.queuedPayloadCount() == 0) continue;
                requestStats.recordLodPressure(fullRound, sentPackets >= packetCap - controls,
                        totalBandwidthLimiter.availableBytes());
                break;
            }
        }
        boolean drained = targets.stream().noneMatch(t -> t.state.queuedPayloadCount() != 0);
        boolean opportunity = drained && sentPackets + controls < packetCap;
        TerrainHintService.afterReal(opportunity, totalBandwidthLimiter);
        if (opportunity) {
            TerrainHintService.tick(server, playerRegistry, totalBandwidthLimiter, packetCap - controls - sentPackets);
        }
    }

    private long effectiveExpiryBandwidth(long totalBandwidth, PlayerRequestState state, int activePlayers) {
        long desired = state.desiredBandwidth();
        long fairShare = Math.max(1L, totalBandwidth / Math.max(1, activePlayers));
        return Math.min(desired, fairShare);
    }

    private SendResult sendOneQueuedPayload(
            ServerPlayer player,
            PlayerRequestState state,
            int playerCx,
            int playerCz,
            int prioritySent,
            boolean priorityFirst,
            long expiryLimit) {
        if (!VSSNetworking.canSendQueuedToPlayer(player)) return SendResult.NO_SEND;
        boolean hasPriority = state.priorityQueuedPayloadCount() > 0;
        boolean hasNormal = state.normalQueuedPayloadCount() > 0;
        PlayerRequestState.QueuedPayloadBatch priorityBatch = hasPriority
                    ? state.peekPriorityQueuedBatch(playerCx, playerCz)
                    : null;
        PlayerRequestState.QueuedPayloadBatch normalBatch = hasNormal
                    ? state.peekNormalQueuedBatch(playerCx, playerCz)
                    : null;
        PlayerRequestState.QueuedPayloadBatch batch = chooseBatch(
                    priorityBatch,
                    normalBatch,
                    playerCx,
                    playerCz,
                    priorityFirst,
                    prioritySent,
                    priorityColumnsPerTick);
        if (batch == null || !state.canSend(Long.MAX_VALUE)
                || batch.priority() && !canSendPriority(state, batch, prioritySent)) {
            return SendResult.NO_SEND;
        }
        boolean startedColumn = !batch.hasSentPayloads();
        int wireBytes = sendQueuedPayloadBatch(player, state, batch, expiryLimit);
        return wireBytes > 0 ? new SendResult(wireBytes, batch.priority(), hasPriority && hasNormal, startedColumn)
                : SendResult.NO_SEND;
    }

    private boolean canSendPriority(
            PlayerRequestState state,
            PlayerRequestState.QueuedPayloadBatch priorityBatch,
            int prioritySent) {
        if (priorityBatch == null) {
            return false;
        }
        if (!priorityBatch.hasSentPayloads() && prioritySent >= priorityColumnsPerTick) {
            return false;
        }
        return state.canSend(Long.MAX_VALUE);
    }

    static PlayerRequestState.QueuedPayloadBatch chooseBatch(
            PlayerRequestState.QueuedPayloadBatch priorityBatch,
            PlayerRequestState.QueuedPayloadBatch normalBatch,
            int playerCx,
            int playerCz,
            boolean priorityFirst,
            int prioritySent,
            int priorityColumnsPerTick) {
        if (priorityBatch == null) {
            return normalBatch;
        }
        if (normalBatch == null) {
            return priorityBatch;
        }

        boolean priorityInProgress = priorityBatch.hasSentPayloads();
        boolean normalInProgress = normalBatch.hasSentPayloads();
        if (priorityInProgress && normalInProgress) {
            return priorityBatch.sequence() <= normalBatch.sequence() ? priorityBatch : normalBatch;
        }
        if (priorityInProgress) {
            return priorityBatch;
        }
        if (normalInProgress) {
            return normalBatch;
        }

        // A closer but exhausted priority queue must not stall a writable normal queue.
        if (prioritySent >= priorityColumnsPerTick) return normalBatch;
        int priorityRing = ring(priorityBatch, playerCx, playerCz);
        int normalRing = ring(normalBatch, playerCx, playerCz);
        if (priorityRing < normalRing) {
            return priorityBatch;
        }
        if (normalRing < priorityRing) {
            return normalBatch;
        }
        return priorityFirst ? priorityBatch : normalBatch;
    }

    private static int ring(PlayerRequestState.QueuedPayloadBatch batch, int playerCx, int playerCz) {
        VoxelColumnS2CPayload payload = batch.firstPayload().payload();
        return Math.max(Math.abs(payload.chunkX() - playerCx), Math.abs(payload.chunkZ() - playerCz));
    }

    // Once the first fragment is on the wire, finish the transfer; dirty refresh handles the next version.
    static boolean superseded(VoxelColumnS2CPayload payload, long dirtyStamp) {
        return dirtyStamp > 0 && dirtyStamp > payload.columnTimestamp();
    }

    private int sendQueuedPayloadBatch(
            ServerPlayer player,
            PlayerRequestState state,
            PlayerRequestState.QueuedPayloadBatch batch,
            long effectiveLimit) {
        VoxelColumnS2CPayload firstPayload = batch.firstPayload().payload();
        int requestId = batch.requestId();
        if (state.consumeCancelled(requestId)) {
            discardQueuedBatch(state, batch);
            return 0;
        }
        if (!state.isActiveRequest(requestId)) {
            discardQueuedBatch(state, batch);
            return 0;
        }
        if (!isPayloadStillRelevant(player, firstPayload)
                || !batch.hasSentPayloads() && superseded(firstPayload,
                        DirtyColumnBroadcaster.latestDirtyTimestamp(
                                firstPayload.dimension(), firstPayload.chunkX(), firstPayload.chunkZ()))) {
            sendBackpressured(player, requestId);
            state.clearRequest(requestId);
            discardQueuedBatch(state, batch);
            return 0;
        }
        if (!state.supportsQueuedAcknowledgements() && QueuedPayloadExpiryPolicy.isExpired(
                batch.queuedNanos(),
                System.nanoTime(),
                batch.wireBytes(),
                batch.queuedBytesAheadAtEnqueue(),
                effectiveLimit)) {
            sendBackpressured(player, requestId);
            state.clearRequest(requestId);
            discardQueuedBatch(state, batch);
            return 0;
        }
        Runnable encoded = state.sendWindow().acquire(batch.nextPayload().wireBytes());
        if (encoded == null) return 0;
        PlayerRequestState.QueuedPayload queuedPayload = state.consumeQueuedPayload(batch);
        if (queuedPayload == null) {
            encoded.run();
            return 0;
        }
        VoxelColumnS2CPayload payload = queuedPayload.payload();
        VSSNetworking.sendQueuedToPlayer(player, payload, encoded);
        requestStats.recordSentPart(queuedPayload.wireBytes(), payload.rawSectionBytesLength(), payload.completesRequest());
        if (payload.completesRequest()) {
            state.clearRequest(requestId);
        }
        state.recordSend(batch.priority(), queuedPayload.wireBytes());
        logColumnSend(player, batch, queuedPayload, state);
        return queuedPayload.wireBytes();
    }

    private void acknowledgeQueuedRequests(ServerPlayer player, PlayerRequestState state) {
        if (!VSSNetworking.canSendQueuedToPlayer(player) || !state.sendWindow().hasRoom(32 * 1024)) return;
        int[] requests = state.queuedRequestIdsForAck(System.nanoTime());
        // Configured queues may exceed the response codec's batch limit.
        for (int offset = 0; offset < requests.length; offset += VSSConstants.MAX_BATCH_RESPONSES) {
            int count = Math.min(VSSConstants.MAX_BATCH_RESPONSES, requests.length - offset);
            byte[] responses = new byte[count];
            Arrays.fill(responses, VSSConstants.RESPONSE_COLUMN_QUEUED);
            Runnable encoded = state.sendWindow().acquire(count * 6 + 32);
            if (encoded == null) break;
            VSSNetworking.sendQueuedToPlayer(player, new BatchResponseS2CPayload(responses,
                    Arrays.copyOfRange(requests, offset, offset + count), count), encoded);
            totalBandwidthLimiter.recordSend(count * 6 + 32);
            state.recordSend(count * 6 + 32);
        }
    }

    private static void discardQueuedBatch(PlayerRequestState state, PlayerRequestState.QueuedPayloadBatch batch) {
        if (batch.priority()) {
            state.pollPriorityQueuedBatch(batch);
        } else {
            state.pollNormalQueuedBatch(batch);
        }
    }

    private static void sendBackpressured(ServerPlayer player, int requestId) {
        if (requestId < 0) {
            return;
        }
        VSSNetworking.sendToPlayer(
                player,
                new BatchResponseS2CPayload(
                        new byte[] {VSSConstants.RESPONSE_BACKPRESSURE},
                        new int[] {requestId},
                        1));
    }

    private boolean isPayloadStillRelevant(ServerPlayer player, VoxelColumnS2CPayload payload) {
        return delivery.isColumnStillRelevant(player, payload.dimension(), payload.chunkX(), payload.chunkZ());
    }

    private void logColumnSend(
            ServerPlayer player,
            PlayerRequestState.QueuedPayloadBatch batch,
            PlayerRequestState.QueuedPayload queuedPayload,
            PlayerRequestState state) {
        if (!VSSLogger.isDebugEnabled()) {
            return;
        }
        long now = System.nanoTime();
        if (now - lastSendDiagnosticNanos < diagnosticIntervalNanos) {
            return;
        }
        lastSendDiagnosticNanos = now;
        VoxelColumnS2CPayload payload = queuedPayload.payload();
        VSSLogger.debug("LOD column sent to " + player.getGameProfile().getName()
                + ": chunk=" + payload.chunkX() + "," + payload.chunkZ()
                + ", remainingParts=" + batch.payloadCount()
                + ", partWireBytes=" + queuedPayload.wireBytes()
                + ", remainingWireBytes=" + batch.wireBytes()
                + ", partRawBytes=" + queuedPayload.rawBytes()
                + ", queued=" + state.queuedPayloadCount()
                + ", queuedWireBytes=" + state.queuedBytes()
                + ", personalSendCreditBytes=" + state.personalSendCreditBytes()
                + ", priorityWireBytes=" + state.priorityBytesSent()
                + ", totalSentWireBytes=" + state.totalBytesSent());
    }

    private static final class PlayerTarget {
        private final UUID id;
        private final ServerPlayer player;
        private final PlayerRequestState state;
        private final int playerCx;
        private final int playerCz;

        private PlayerTarget(
                UUID id,
                ServerPlayer player,
                PlayerRequestState state,
                int playerCx,
                int playerCz) {
            this.id = id;
            this.player = player;
            this.state = state;
            this.playerCx = playerCx;
            this.playerCz = playerCz;
        }
    }

    private static final class SendResult {
        private static final SendResult NO_SEND = new SendResult(0, false, false, false);

        private final int wireBytes;
        private final boolean priority;
        private final boolean hadBothQueues;
        private final boolean sent;
        private final boolean startedColumn;

        private SendResult(int wireBytes, boolean priority, boolean hadBothQueues, boolean startedColumn) {
            this.wireBytes = wireBytes;
            this.priority = priority;
            this.hadBothQueues = hadBothQueues;
            this.sent = wireBytes > 0;
            this.startedColumn = startedColumn;
        }
    }
}
