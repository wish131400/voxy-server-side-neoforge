package dev.xantha.vss.networking.server.session;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.networking.VSSNetworking;
import dev.xantha.vss.networking.payloads.LodAnchorS2CPayload;
import org.junit.jupiter.api.Test;

class PlayerSessionManagerTest {
    @org.junit.jupiter.api.BeforeAll static void bootstrap() {dev.xantha.vss.testutil.MinecraftTestBootstrap.initialize();}
    @Test void defaultRadiusKeepsTheOriginalCapabilitiesOnBothServerTypes() throws Exception {
        var config = dev.xantha.vss.config.VSSServerConfig.CONFIG;
        int saved = config.singleplayerGenerationRadiusChunks, distance = config.lodDistanceChunks;
        var caps = PlayerSessionManager.class.getDeclaredMethod("serverCapabilities", boolean.class, boolean.class);
        caps.setAccessible(true);
        try {
            config.lodDistanceChunks = 2048;
            int original = (int) caps.invoke(null, false, false);
            assertEquals(VSSConstants.CAPABILITY_NEAR_GENERATION_ONLY, original & (VSSConstants.GENERATION_RADIUS_MASK | VSSConstants.CAPABILITY_NEAR_GENERATION_ONLY));
            int dedicated = (int) caps.invoke(null, true, true);
            assertEquals(VSSConstants.CAPABILITY_NEAR_GENERATION_ONLY, dedicated &
                    (VSSConstants.CAPABILITY_NEAR_GENERATION_ONLY | VSSConstants.GENERATION_RADIUS_MASK));
            config.singleplayerGenerationRadiusChunks = 48;
            int limited = (int) caps.invoke(null, false, false);
            assertEquals(original | VSSConstants.CAPABILITY_NEAR_GENERATION_ONLY | (48 << 16), limited);
            assertEquals(dedicated, (int) caps.invoke(null, true, true));
            config.singleplayerGenerationRadiusChunks = 2048;
            assertEquals(2048, VSSConstants.generationRadiusChunks((int) caps.invoke(null, false, false)));
            assertEquals(2048, VSSConstants.generationRadiusChunks(VSSConstants.generationCapabilities(2048)));
        } finally {
            config.singleplayerGenerationRadiusChunks = saved;
            config.lodDistanceChunks = distance;
        }
    }

    @Test void dedicatedFullRangeStillAdvertisesNearGenerationAndSendsAnAnchor() {
        var config = dev.xantha.vss.config.VSSServerConfig.CONFIG;
        int range = config.multiplayerGenerationRadiusChunks, sync = config.lodDistanceChunks;
        var registry = new dev.xantha.vss.networking.server.state.PlayerRequestRegistry();
        var manager = new PlayerSessionManager(registry, null, () -> {},
                new dev.xantha.vss.networking.server.runtime.ServerLifecycleGuard());
        var server = org.mockito.Mockito.mock(net.minecraft.server.MinecraftServer.class);
        var level = org.mockito.Mockito.mock(net.minecraft.server.level.ServerLevel.class);
        var player = org.mockito.Mockito.mock(net.minecraft.server.level.ServerPlayer.class);
        var id = java.util.UUID.randomUUID();
        org.mockito.Mockito.when(server.isDedicatedServer()).thenReturn(true);
        org.mockito.Mockito.when(player.getUUID()).thenReturn(id);
        org.mockito.Mockito.when(player.serverLevel()).thenReturn(level);
        org.mockito.Mockito.when(level.getServer()).thenReturn(server);
        org.mockito.Mockito.when(level.dimension()).thenReturn(net.minecraft.world.level.Level.OVERWORLD);
        player.connection = org.mockito.Mockito.mock(net.minecraft.server.network.ServerGamePacketListenerImpl.class);
        org.mockito.Mockito.when(player.connection.hasChannel(LodAnchorS2CPayload.TYPE)).thenReturn(true);
        registry.put(id, new dev.xantha.vss.networking.server.state.PlayerRequestState());
        try (var network = org.mockito.Mockito.mockStatic(VSSNetworking.class)) {
            config.multiplayerGenerationRadiusChunks = config.lodDistanceChunks = 128;
            var payload = manager.createSessionConfig(player, true);
            assertEquals(128, payload.lodDistanceChunks());
            assertTrue((payload.serverCapabilities() & VSSConstants.CAPABILITY_NEAR_GENERATION_ONLY) != 0);
            assertEquals(128, VSSConstants.generationRadiusChunks(payload.serverCapabilities()));
            manager.sendLodAnchor(server, player);
            network.verify(() -> VSSNetworking.sendToPlayer(player, new LodAnchorS2CPayload(
                    net.minecraft.world.level.Level.OVERWORLD.location(), 0, 0, LodAnchorS2CPayload.UPDATE)));
        } finally {
            config.multiplayerGenerationRadiusChunks = range;
            config.lodDistanceChunks = sync;
        }
    }

    @Test void lanOwnerAndGuestReceiveDifferentGenerationWindowsFromTheSameServer() {
        var manager = new PlayerSessionManager(null, null, () -> {},
                new dev.xantha.vss.networking.server.runtime.ServerLifecycleGuard());
        var server = org.mockito.Mockito.mock(net.minecraft.server.MinecraftServer.class);
        var level = org.mockito.Mockito.mock(net.minecraft.server.level.ServerLevel.class);
        org.mockito.Mockito.when(level.getServer()).thenReturn(server);
        var owner = org.mockito.Mockito.mock(net.minecraft.server.level.ServerPlayer.class);
        var guest = org.mockito.Mockito.mock(net.minecraft.server.level.ServerPlayer.class);
        var profile = new com.mojang.authlib.GameProfile(java.util.UUID.randomUUID(), "host");
        org.mockito.Mockito.when(owner.getGameProfile()).thenReturn(profile);
        org.mockito.Mockito.when(server.isSingleplayerOwner(profile)).thenReturn(true);
        org.mockito.Mockito.when(owner.serverLevel()).thenReturn(level);
        org.mockito.Mockito.when(guest.serverLevel()).thenReturn(level);
        var config = dev.xantha.vss.config.VSSServerConfig.CONFIG;
        int previous = config.singleplayerGenerationRadiusChunks;
        try {
            config.singleplayerGenerationRadiusChunks = 48;
            int local = manager.createSessionConfig(owner,true).serverCapabilities();
            int remote = manager.createSessionConfig(guest,true).serverCapabilities();
            assertEquals(48, VSSConstants.generationRadiusChunks(local));
            assertEquals(16, VSSConstants.generationRadiusChunks(remote));
        } finally {
            config.singleplayerGenerationRadiusChunks = previous;
        }
    }

    @Test void advertisedConcurrencyMatchesTheHostingServer() throws Exception {
        var config=dev.xantha.vss.config.VSSServerConfig.CONFIG;
        int local=config.singleplayerGenerationConcurrencyLimit, dedicated=config.generationConcurrencyLimitPerPlayer;
        try {
            config.singleplayerGenerationConcurrencyLimit=2;config.generationConcurrencyLimitPerPlayer=4;
            var manager=new PlayerSessionManager(null,null,()->{},new dev.xantha.vss.networking.server.runtime.ServerLifecycleGuard());
            var server=org.mockito.Mockito.mock(net.minecraft.server.MinecraftServer.class);
            var player=org.mockito.Mockito.mock(net.minecraft.server.level.ServerPlayer.class);
            var level=org.mockito.Mockito.mock(net.minecraft.server.level.ServerLevel.class);
            org.mockito.Mockito.when(player.serverLevel()).thenReturn(level);
            org.mockito.Mockito.when(level.getServer()).thenReturn(server);
            org.mockito.Mockito.when(server.isSingleplayerOwner(org.mockito.ArgumentMatchers.isNull())).thenReturn(true);
            org.mockito.Mockito.when(server.isDedicatedServer()).thenReturn(false);
            var payload=manager.createSessionConfig(player,true);
            assertEquals(2,payload.generationConcurrencyLimitPerPlayer());
            assertTrue(payload.sharedSyncWindow());
            assertTrue((payload.serverCapabilities() & VSSConstants.CAPABILITY_NEAR_GENERATION_ONLY) != 0);
            org.mockito.Mockito.when(server.isDedicatedServer()).thenReturn(true);
            payload=manager.createSessionConfig(player,true);
            assertEquals(4,payload.generationConcurrencyLimitPerPlayer());
            assertTrue(payload.sharedSyncWindow());
            assertTrue((payload.serverCapabilities() & VSSConstants.CAPABILITY_NEAR_GENERATION_ONLY) != 0);
            var buf = new net.minecraft.network.FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
            try {
                dev.xantha.vss.networking.payloads.SessionConfigS2CPayload.encode(payload, buf);
                assertEquals(VSSConstants.PROTOCOL_VERSION, buf.readVarInt());
                assertTrue(buf.readBoolean());
                assertEquals(payload.lodDistanceChunks(), buf.readVarInt());
                assertEquals(payload.serverCapabilities(), buf.readVarInt());
                assertEquals(0, buf.readVarInt());
                assertEquals(8, buf.readVarInt());
                assertEquals(4, buf.readVarInt());
                assertEquals(2, buf.readVarInt());
                assertEquals(4, buf.readVarInt());
                assertEquals(payload.generationEnabled(), buf.readBoolean());
                assertEquals(payload.serverBandwidthLimit(), buf.readVarLong());
                assertEquals(payload.configRevision(), buf.readVarLong());
                assertFalse(buf.isReadable());
            } finally {
                buf.release();
            }
        } finally {config.singleplayerGenerationConcurrencyLimit=local;config.generationConcurrencyLimitPerPlayer=dedicated;}
    }


    @Test
    void voxelColumnClientWithCurrentProtocolIsCompatible() {
        assertTrue(PlayerSessionManager.isCompatibleClient(
                VSSConstants.PROTOCOL_VERSION,
                VSSConstants.CAPABILITY_VOXEL_COLUMNS));
    }

    @Test
    void extraCapabilitiesRemainCompatible() {
        assertTrue(PlayerSessionManager.isCompatibleClient(
                VSSConstants.PROTOCOL_VERSION,
                VSSConstants.CAPABILITY_VOXEL_COLUMNS | VSSConstants.CAPABILITY_ZSTD_COLUMNS));
    }

    @Test
    void mismatchedProtocolIsRejected() {
        assertFalse(PlayerSessionManager.isCompatibleClient(
                VSSConstants.PROTOCOL_VERSION + 1,
                VSSConstants.CAPABILITY_VOXEL_COLUMNS));
    }

    @Test
    void missingVoxelColumnCapabilityIsRejected() {
        assertFalse(PlayerSessionManager.isCompatibleClient(
                VSSConstants.PROTOCOL_VERSION,
                VSSConstants.CAPABILITY_ZSTD_COLUMNS));
    }
}
