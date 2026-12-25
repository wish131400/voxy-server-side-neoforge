package dev.xantha.vss.networking;

import dev.xantha.vss.networking.payloads.TerrainDemandC2SPayload;
import dev.xantha.vss.networking.payloads.TerrainBatchS2CPayload;
import dev.xantha.vss.networking.payloads.TerrainRegionC2SPayload;
import dev.xantha.vss.networking.payloads.TerrainRegionS2CPayload;
import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload;
import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.networking.payloads.LodAnchorS2CPayload;
import dev.xantha.vss.networking.payloads.BandwidthUpdateC2SPayload;
import dev.xantha.vss.networking.payloads.BatchChunkRequestC2SPayload;
import dev.xantha.vss.networking.payloads.BatchResponseS2CPayload;
import dev.xantha.vss.networking.payloads.CancelRequestC2SPayload;
import dev.xantha.vss.networking.payloads.DirtyColumnsS2CPayload;
import dev.xantha.vss.networking.dynamic.DynamicFrame;
import dev.xantha.vss.networking.dynamic.DynamicSync;
import dev.xantha.vss.networking.dynamic.WarfareReceipt;
import dev.xantha.vss.networking.payloads.FarPlayersS2CPayload;
import dev.xantha.vss.networking.payloads.HandshakeC2SPayload;
import dev.xantha.vss.networking.payloads.HandshakeRequestS2CPayload;
import dev.xantha.vss.networking.payloads.RegionPresenceC2SPayload;
import dev.xantha.vss.networking.payloads.ServerIdentityS2CPayload;
import dev.xantha.vss.networking.payloads.SessionConfigS2CPayload;
import dev.xantha.vss.networking.payloads.VoxelColumnS2CPayload;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload;
import dev.xantha.vss.networking.payloads.WorldgenProfileFragmentS2CPayload;
import dev.xantha.vss.networking.payloads.LostCityHintsC2SPayload;
import dev.xantha.vss.networking.payloads.LostCityHintsS2CPayload;
import dev.xantha.vss.networking.payloads.StructureTemplateRequestC2SPayload;
import dev.xantha.vss.networking.payloads.StructureTemplateFragmentS2CPayload;
import dev.xantha.vss.networking.server.VSSServerNetworking;
import dev.xantha.vss.compat.BandwidthOptimizerCompat;
import io.netty.channel.Channel;
import dev.xantha.vss.networking.server.ServerIdentityConfigurationTask;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.event.RegisterConfigurationTasksEvent;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.registration.HandlerThread;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

public final class VSSNetworking {
    private static final String PROTOCOL = Integer.toString(VSSConstants.PROTOCOL_VERSION);
    private static final String CLIENT_PACKET_HANDLERS_CLASS = "dev.xantha.vss.networking.client.VSSClientPacketHandlers";

    private VSSNetworking() {
    }

    public static void register(RegisterPayloadHandlersEvent event) {
        // Missing VSS is allowed; installed peers still negotiate this protocol version.
        PayloadRegistrar registrar = event.registrar(PROTOCOL).optional().executesOn(HandlerThread.MAIN);

        registrar.configurationToClient(
                ServerIdentityS2CPayload.TYPE,
                ServerIdentityS2CPayload.STREAM_CODEC,
                VSSNetworking::handleServerIdentity);

        registrar.playToServer(HandshakeC2SPayload.TYPE, HandshakeC2SPayload.STREAM_CODEC, VSSServerNetworking::handleHandshake);
        registrar.playToServer(BatchChunkRequestC2SPayload.TYPE, BatchChunkRequestC2SPayload.STREAM_CODEC, VSSServerNetworking::handleBatchRequest);
        registrar.playToServer(CancelRequestC2SPayload.TYPE, CancelRequestC2SPayload.STREAM_CODEC, VSSServerNetworking::handleCancel);
        registrar.playToServer(BandwidthUpdateC2SPayload.TYPE, BandwidthUpdateC2SPayload.STREAM_CODEC, VSSServerNetworking::handleBandwidthUpdate);
        registrar.playToServer(RegionPresenceC2SPayload.TYPE, RegionPresenceC2SPayload.STREAM_CODEC, VSSServerNetworking::handleRegionPresence);
        registrar.playToServer(LostCityHintsC2SPayload.TYPE, LostCityHintsC2SPayload.STREAM_CODEC,
                VSSServerNetworking::handleLostCityHints);
        registrar.playToServer(StructureTemplateRequestC2SPayload.TYPE, StructureTemplateRequestC2SPayload.STREAM_CODEC,
                VSSServerNetworking::handleStructureTemplateRequest);

        registrar.playToClient(SessionConfigS2CPayload.TYPE, SessionConfigS2CPayload.STREAM_CODEC, VSSNetworking::handleSessionConfig);
        registrar.playToServer(TerrainDemandC2SPayload.TYPE, TerrainDemandC2SPayload.STREAM_CODEC,
                (p, context) -> {
                    if (context.player() instanceof ServerPlayer player)
                        dev.xantha.vss.networking.server.hints.TerrainHintService.demand(player, p);
                });
        registrar.playToClient(TerrainBatchS2CPayload.TYPE, TerrainBatchS2CPayload.STREAM_CODEC,
                (p, context) -> invokeClientHandler("handleTerrainBatch", new Class<?>[] {TerrainBatchS2CPayload.class}, p));
        registrar.playToClient(TerrainHintS2CPayload.TYPE, TerrainHintS2CPayload.STREAM_CODEC,
                (p, context) -> invokeClientHandler("handleTerrainHint", new Class<?>[] {TerrainHintS2CPayload.class}, p));
        registrar.playToClient(LodAnchorS2CPayload.TYPE, LodAnchorS2CPayload.STREAM_CODEC, VSSNetworking::handleLodAnchor);
        registrar.playToClient(BatchResponseS2CPayload.TYPE, BatchResponseS2CPayload.STREAM_CODEC, VSSNetworking::handleBatchResponse);
        registrar.playToClient(DirtyColumnsS2CPayload.TYPE, DirtyColumnsS2CPayload.STREAM_CODEC, VSSNetworking::handleDirtyColumns);
        registrar.playToClient(VoxelColumnS2CPayload.TYPE, VoxelColumnS2CPayload.STREAM_CODEC, VSSNetworking::handleVoxelColumn);
        registrar.playToServer(WarfareReceipt.TYPE, WarfareReceipt.CODEC,
                (packet, context) -> DynamicSync.receipt((ServerPlayer)context.player(), packet));
        registrar.playToClient(DynamicFrame.TYPE, DynamicFrame.CODEC,
                (packet, context) -> invokeClientHandler("handleDynamic", new Class<?>[] {DynamicFrame.class}, packet));
        registrar.playToClient(FarPlayersS2CPayload.TYPE, FarPlayersS2CPayload.STREAM_CODEC, VSSNetworking::handleFarPlayers);
        registrar.playToClient(HandshakeRequestS2CPayload.TYPE, HandshakeRequestS2CPayload.STREAM_CODEC, VSSNetworking::handleHandshakeRequest);
        registrar.playToClient(WorldgenProfileS2CPayload.TYPE, WorldgenProfileS2CPayload.STREAM_CODEC, VSSNetworking::handleWorldgenProfile);
        registrar.playToClient(WorldgenProfileFragmentS2CPayload.TYPE, WorldgenProfileFragmentS2CPayload.STREAM_CODEC,
                VSSNetworking::handleWorldgenFragment);
        registrar.playToClient(LostCityHintsS2CPayload.TYPE, LostCityHintsS2CPayload.STREAM_CODEC,
                VSSNetworking::handleLostCityHints);
        registrar.playToClient(StructureTemplateFragmentS2CPayload.TYPE, StructureTemplateFragmentS2CPayload.STREAM_CODEC,
                VSSNetworking::handleStructureTemplateFragment);
        registrar.playToServer(TerrainRegionC2SPayload.TYPE, TerrainRegionC2SPayload.STREAM_CODEC,
                (p, context) -> {
                    if (context.player() instanceof ServerPlayer player && supportsTerrainRegions(player))
                        dev.xantha.vss.networking.server.hints.TerrainHintService.region(player, p);
                });
        registrar.playToClient(TerrainRegionS2CPayload.TYPE, TerrainRegionS2CPayload.STREAM_CODEC,
                (p, context) -> invokeClientHandler("handleTerrainRegion", new Class<?>[] {TerrainRegionS2CPayload.class}, p));
    }

    public static void registerConfigurationTasks(RegisterConfigurationTasksEvent event) {
        if (event.getListener().hasChannel(ServerIdentityS2CPayload.TYPE)) {
            event.register(new ServerIdentityConfigurationTask(event.getListener()));
        }
    }

    public static void sendToServer(CustomPacketPayload payload) {
        PacketDistributor.sendToServer(payload);
    }

    private static boolean supportsWideTerrainRegions(ServerPlayer player) {
        var state = VSSServerNetworking.terrainHintSession(player);
        return state != null && state.supportsWideTerrainRegions();
    }

    private static boolean supportsTerrainRegions(ServerPlayer player) {
        var state = VSSServerNetworking.terrainHintSession(player);
        return state != null && state.supportsTerrainRegions() && player.connection.hasChannel(TerrainRegionS2CPayload.TYPE);
    }

    public static void sendToPlayer(ServerPlayer player, CustomPacketPayload payload) {
        if (payload instanceof SessionConfigS2CPayload config)
            payload = config.negotiateTerrainRegions(supportsTerrainRegions(player), supportsWideTerrainRegions(player));
        if (trySendToIntegratedHost(player, payload)) {
            return;
        }
        if (payload instanceof WorldgenProfileS2CPayload profile) {
            WorldgenProfileTransfer.send(profile, part -> PacketDistributor.sendToPlayer(player, part));
        } else {
            PacketDistributor.sendToPlayer(player, payload);
        }
    }

    public static boolean canSendQueuedToPlayer(ServerPlayer player) {
        Channel channel = player.connection.getConnection().channel();
        return channel != null && channel.isActive() && channel.isWritable()
                && !BandwidthOptimizerCompat.isWaitingForClient(channel);
    }

    public static void sendQueuedToPlayer(ServerPlayer player, CustomPacketPayload payload, Runnable encoded) {
        try {
            sendToPlayer(player, payload);
            // Connection schedules encoding on this event loop. Release our
            // reservation only after that work, without changing BO's batching.
            player.connection.getConnection().channel().eventLoop().execute(encoded);
        } catch (RuntimeException | Error e) {
            encoded.run();
            throw e;
        }
    }

    private static boolean trySendToIntegratedHost(ServerPlayer player, CustomPacketPayload payload) {
        if (!FMLEnvironment.dist.isClient()) {
            return false;
        }
        Object handled = invokeClientHandler(
                "tryHandleIntegratedHostPayload",
                new Class<?>[] {ServerPlayer.class, CustomPacketPayload.class},
                player,
                payload);
        return Boolean.TRUE.equals(handled);
    }

    private static void handleSessionConfig(SessionConfigS2CPayload payload, IPayloadContext context) {
        invokeClientHandler("handleSessionConfig", new Class<?>[] {SessionConfigS2CPayload.class}, payload);
    }

    private static void handleLodAnchor(LodAnchorS2CPayload payload, IPayloadContext context) {
        invokeClientHandler("handleLodAnchor", new Class<?>[] {LodAnchorS2CPayload.class}, payload);
    }

    private static void handleBatchResponse(BatchResponseS2CPayload payload, IPayloadContext context) {
        invokeClientHandler("handleBatchResponse", new Class<?>[] {BatchResponseS2CPayload.class}, payload);
    }

    private static void handleDirtyColumns(DirtyColumnsS2CPayload payload, IPayloadContext context) {
        invokeClientHandler("handleDirtyColumns", new Class<?>[] {DirtyColumnsS2CPayload.class}, payload);
    }

    private static void handleVoxelColumn(VoxelColumnS2CPayload payload, IPayloadContext context) {
        invokeClientHandler("handleVoxelColumn", new Class<?>[] {VoxelColumnS2CPayload.class}, payload);
    }

    private static void handleFarPlayers(FarPlayersS2CPayload payload, IPayloadContext context) {
        invokeClientHandler("handleFarPlayers", new Class<?>[] {FarPlayersS2CPayload.class}, payload);
    }

    private static void handleHandshakeRequest(HandshakeRequestS2CPayload payload, IPayloadContext context) {
        invokeClientHandler("handleHandshakeRequest", new Class<?>[] {HandshakeRequestS2CPayload.class}, payload);
    }

    private static void handleWorldgenProfile(WorldgenProfileS2CPayload payload, IPayloadContext context) {
        invokeClientHandler("handleWorldgenProfile", new Class<?>[] {WorldgenProfileS2CPayload.class}, payload);
    }

    private static void handleWorldgenFragment(WorldgenProfileFragmentS2CPayload payload, IPayloadContext context) {
        invokeClientHandler("handleWorldgenFragment", new Class<?>[] {WorldgenProfileFragmentS2CPayload.class}, payload);
    }

    private static void handleLostCityHints(LostCityHintsS2CPayload payload, IPayloadContext context) {
        invokeClientHandler("handleLostCityHints", new Class<?>[] {LostCityHintsS2CPayload.class}, payload);
    }

    private static void handleStructureTemplateFragment(StructureTemplateFragmentS2CPayload payload, IPayloadContext context) {
        invokeClientHandler("handleStructureTemplateFragment", new Class<?>[] {StructureTemplateFragmentS2CPayload.class}, payload);
    }

    private static void handleServerIdentity(ServerIdentityS2CPayload payload, IPayloadContext context) {
        invokeClientHandler("handleServerIdentity", new Class<?>[] {ServerIdentityS2CPayload.class}, payload);
    }

    private static Object invokeClientHandler(String methodName, Class<?>[] parameterTypes, Object... args) {
        if (!FMLEnvironment.dist.isClient()) {
            return null;
        }
        try {
            Class<?> handlersClass = Class.forName(CLIENT_PACKET_HANDLERS_CLASS);
            Method method = dev.xantha.vss.common.ReflectionAccess.method(handlersClass, methodName, parameterTypes);
            return method.invoke(null, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new IllegalStateException("VSS client packet handler failed: " + methodName, cause);
        } catch (ReflectiveOperationException e) {
            VSSLogger.error("Unable to invoke VSS client packet handler: " + methodName, e);
            return null;
        }
    }
}
