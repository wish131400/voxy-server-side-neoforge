package dev.xantha.vss.networking.server.request;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

import dev.xantha.vss.common.PositionUtil;
import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.common.processing.EncodedColumnData;
import dev.xantha.vss.common.processing.LodByteCompression;
import dev.xantha.vss.config.VSSServerConfig;
import dev.xantha.vss.networking.VSSNetworking;
import dev.xantha.vss.networking.payloads.BatchChunkRequestC2SPayload;
import dev.xantha.vss.networking.payloads.LodAnchorS2CPayload;
import dev.xantha.vss.networking.payloads.VoxelColumnS2CPayload;
import dev.xantha.vss.networking.server.diagnostics.ServerRequestStats;
import dev.xantha.vss.networking.server.generation.ChunkGenerationService;
import dev.xantha.vss.networking.server.runtime.DiskTaskRuntime;
import dev.xantha.vss.networking.server.runtime.ServerLifecycleGuard;
import dev.xantha.vss.networking.server.sending.ColumnDeliveryService;
import dev.xantha.vss.networking.server.state.PlayerRequestRegistry;
import dev.xantha.vss.networking.server.state.PlayerRequestState;
import dev.xantha.vss.networking.server.storage.ColumnLodCache;
import dev.xantha.vss.networking.server.storage.PersistentColumnWriter;
import java.util.UUID;
import java.util.function.Consumer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.Test;

class ColumnStorageReadPipelineTest {

    @Test
    void untrustedChunkCoordinatesCannotWrapIntoTheReadWindow() {
        assertTrue(ColumnRequestBatchHandler.withinDistance(-10, 3, 150, -157, 160));
        assertFalse(ColumnRequestBatchHandler.withinDistance(0, 0, Integer.MIN_VALUE, 0, 160));
        assertFalse(ColumnRequestBatchHandler.withinDistance(0, -1, 0, Integer.MAX_VALUE, 160));
    }

    @Test
    void explicitNbtSyncAlwaysReadsExistingChunkNbt() {
        assertTrue(ColumnStorageReadPipeline.shouldReadExistingChunkNbt(true, true, true));
        assertTrue(ColumnStorageReadPipeline.shouldReadExistingChunkNbt(true, false, true));
    }

    @Test
    void unavailableGenerationReadsExistingChunkNbt() {
        assertTrue(ColumnStorageReadPipeline.shouldReadExistingChunkNbt(false, true, false));
    }

    @Test
    void disallowedGenerationReadsExistingChunkNbt() {
        assertTrue(ColumnStorageReadPipeline.shouldReadExistingChunkNbt(false, false, true));
    }

    @Test
    void generationPathSkipsExistingChunkNbtWhenNbtSyncIsDisabled() {
        assertFalse(ColumnStorageReadPipeline.shouldReadExistingChunkNbt(false, true, true));
    }

    @Test
    void cacheProbeAlwaysSkipsExistingChunkNbt() {
        assertFalse(ColumnStorageReadPipeline.shouldReadExistingChunkNbt(true, true, true, true));
        assertFalse(ColumnStorageReadPipeline.shouldReadExistingChunkNbt(false, false, false, true));
    }

    @Test
    void automaticGenerationUsesInclusiveChebyshevRadiusWithoutIntegerOverflow() {
        LiveColumnMode mode = LiveColumnMode.request(true, false);
        assertEquals(LiveColumnMode.GENERATE, mode.limit(true, -20, 10, -4, -6));
        assertEquals(LiveColumnMode.RADIUS_LIMITED, mode.limit(true, -20, 10, -37, 10));
        assertEquals(LiveColumnMode.RADIUS_LIMITED, mode.limit(true, -20, 10, -20, 27));
        assertEquals(LiveColumnMode.RADIUS_LIMITED, mode.limit(true, 0, 0, Integer.MIN_VALUE, 0));
        assertEquals(LiveColumnMode.RADIUS_LIMITED, mode.limit(true, 0, 0, 100, 100));
    }

    @Test
    void integratedGenerationUsesTheOriginalDefaultAndSupportsUnlimitedRange() {
        var config = dev.xantha.vss.config.VSSServerConfig.CONFIG;
        int saved = config.singleplayerGenerationRadiusChunks, distance = config.lodDistanceChunks;
        try {
            config.lodDistanceChunks = 2048;
            var mode = LiveColumnMode.GENERATE;
            assertEquals(16, saved);
            assertEquals(mode, mode.limit(false, 0, 0, 16, 16));
            assertEquals(LiveColumnMode.RADIUS_LIMITED, mode.limit(false, 0, 0, 17, 0));
            config.singleplayerGenerationRadiusChunks = 2048;
            assertEquals(mode, mode.limit(false, 0, 0, 2048, 2048));
            config.singleplayerGenerationRadiusChunks = 48;
            assertEquals(mode, mode.limit(false, 0, 0, 47, -47));
            assertEquals(mode, mode.limit(false, 0, 0, 48, 0));
            assertEquals(LiveColumnMode.RADIUS_LIMITED, mode.limit(false, 0, 0, 0, 49));
            assertEquals(mode, mode.limit(true, 0, 0, 16, 0));
            assertEquals(LiveColumnMode.RADIUS_LIMITED, mode.limit(true, 0, 0, 17, 0));
            config.singleplayerGenerationRadiusChunks = 512;
            assertEquals(mode, mode.limit(false, 0, 0, 0, 49));
        } finally {
            config.singleplayerGenerationRadiusChunks = saved;
            config.lodDistanceChunks = distance;
        }
    }

    @Test
    void dedicatedServerUsesItsOwnConfiguredRadius() {
        var config = dev.xantha.vss.config.VSSServerConfig.CONFIG;
        int saved = config.multiplayerGenerationRadiusChunks, distance = config.lodDistanceChunks;
        try {
            assertEquals(16, saved);
            config.lodDistanceChunks = 128;
            config.multiplayerGenerationRadiusChunks = 64;
            var mode = LiveColumnMode.GENERATE;
            assertEquals(mode, mode.limit(true, 0, 0, 63, 0));
            assertEquals(LiveColumnMode.RADIUS_LIMITED, mode.limit(true, 0, 0, 65, 0));
        } finally {
            config.multiplayerGenerationRadiusChunks = saved;
            config.lodDistanceChunks = distance;
        }
    }

    @Test
    void guestAt2048GetsSavedColumnsButCannotGenerateBeyondTheServerRadius() throws Exception {
        dev.xantha.vss.testutil.MinecraftTestBootstrap.initialize();
        var server = mock(MinecraftServer.class);
        var level = mock(ServerLevel.class);
        var player = mock(ServerPlayer.class);
        var id = UUID.randomUUID();
        when(player.getUUID()).thenReturn(id);
        when(player.getGameProfile()).thenReturn(new com.mojang.authlib.GameProfile(id, "guest"));
        when(player.serverLevel()).thenReturn(level);
        player.connection = mock(net.minecraft.server.network.ServerGamePacketListenerImpl.class);
        when(player.connection.hasChannel(LodAnchorS2CPayload.TYPE)).thenReturn(true);
        when(level.getServer()).thenReturn(server);
        when(level.dimension()).thenReturn(Level.OVERWORLD);
        when(level.getChunkSource()).thenReturn(mock(net.minecraft.server.level.ServerChunkCache.class));
        when(server.getPlayerList()).thenReturn(mock(net.minecraft.server.players.PlayerList.class));
        when(server.getPlayerList().getPlayer(id)).thenReturn(player);
        doAnswer(call -> { call.<Runnable>getArgument(0).run(); return null; }).when(server).execute(any(Runnable.class));

        var registry = new PlayerRequestRegistry();
        var state = new PlayerRequestState();
        registry.put(id, state);
        var cache = mock(ColumnLodCache.class);
        var generation = mock(ChunkGenerationService.class);
        var delivery = mock(ColumnDeliveryService.class);
        when(delivery.isColumnStillRelevant(eq(player), eq(Level.OVERWORLD), eq(17), anyInt())).thenReturn(true);
        var disk = mock(DiskTaskRuntime.class);
        var stats = new ServerRequestStats();
        var lifecycle = new ServerLifecycleGuard();
        var pipeline = new ColumnStorageReadPipeline(registry, generation, cache, null, mock(PersistentColumnWriter.class),
                stats, disk, lifecycle, delivery);
        var handler = new ColumnRequestBatchHandler(registry, cache, pipeline, stats, disk, 0L, lifecycle, delivery);

        // Both miss the LOD store. Return an existing chunk at (17,0) and an absent one at (17,1).
        when(disk.submitCoalescedRead(any(), anyBoolean(), anyInt(), anyInt(), any(), any(), any())).thenAnswer(call -> {
            call.<Consumer<Object>>getArgument(5).accept(null);
            return true;
        });
        byte[] bytes = {3, 7, 9};
        var saved = new EncodedColumnData(17, 0, LodByteCompression.METHOD_NONE, bytes.length, bytes,
                0L, EncodedColumnData.SCHEMA_VERSION, true);
        var result = Class.forName(ColumnStorageReadPipeline.class.getName() + "$DiskNbtReadResult");
        var hit = result.getDeclaredMethod("hit", EncodedColumnData.class);
        var miss = result.getDeclaredMethod("miss", boolean.class);
        hit.setAccessible(true);
        miss.setAccessible(true);
        when(disk.submitCoalescedNbtRead(any(), anyInt(), anyInt(), anyInt(), any(), any(), any(), any())).thenAnswer(call -> {
            int z = call.<DiskTaskRuntime.ReadKey>getArgument(0).chunkZ();
            call.<Consumer<Object>>getArgument(6).accept(z == 0 ? hit.invoke(null, saved) : miss.invoke(null, true));
            return true;
        });

        var guestConfig = new VSSServerConfig();
        guestConfig.singleplayerGenerationRadiusChunks = 2048;
        boolean generate = 17 <= guestConfig.singleplayerGenerationRadiusChunks;
        assertEquals(16, VSSServerConfig.CONFIG.multiplayerGenerationRadiusChunks);
        var request = new BatchChunkRequestC2SPayload(new int[]{1, 2},
                new long[]{PositionUtil.packPosition(17, 0), PositionUtil.packPosition(17, 1)},
                new long[2], new boolean[]{generate, generate}, new boolean[2], 2);
        try (var network = mockStatic(VSSNetworking.class)) {
            handler.handle(player, request);
            var sent = org.mockito.ArgumentCaptor.forClass(VoxelColumnS2CPayload.class);
            verify(delivery).queueColumn(eq(player), eq(state), sent.capture(), eq(false));
            assertEquals(1, sent.getValue().requestId());
            assertArrayEquals(bytes, sent.getValue().decompressedSections());
            network.verify(() -> VSSNetworking.sendToPlayer(player,
                    new LodAnchorS2CPayload(Level.OVERWORLD.location(), 0, 0, 2)));
            network.verifyNoMoreInteractions();
            assertFalse(state.isActiveRequest(2));
            verifyNoInteractions(generation);
        }
    }

    @Test
    void movingAwayDuringReadDowngradesButReturningDoesNotUpgrade() {
        LiveColumnMode initial = LiveColumnMode.request(true, false).limit(true, 0, 0, 16, 0);
        LiveColumnMode moved = initial.limit(true, -1, 0, 16, 0);
        assertEquals(LiveColumnMode.RADIUS_LIMITED, moved);
        assertEquals(moved, moved.limit(true, 0, 0, 16, 0));
        assertTrue(ColumnStorageReadPipeline.shouldReadExistingChunkNbt(
                false, moved == LiveColumnMode.GENERATE, true, moved == LiveColumnMode.PROBE));
        assertEquals(VSSConstants.RESPONSE_RATE_LIMITED, moved.missResponse(true));
        assertEquals(VSSConstants.RESPONSE_NOT_GENERATED, moved.missResponse(false));
    }

    @Test
    void remoteSyncAndProbeKeepTheirOriginalMissSemantics() {
        LiveColumnMode sync = LiveColumnMode.request(false, false).limit(true, 0, 0, 17, 0);
        LiveColumnMode probe = LiveColumnMode.request(true, true).limit(true, 0, 0, 17, 0);
        assertEquals(LiveColumnMode.READ_ONLY, sync);
        assertEquals(LiveColumnMode.PROBE, probe);
        assertEquals(VSSConstants.RESPONSE_NOT_GENERATED, sync.missResponse(true));
        assertEquals(VSSConstants.RESPONSE_NOT_GENERATED, probe.missResponse(true));
    }
}
