package dev.xantha.vss.networking.client;

import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.networking.payloads.LodAnchorS2CPayload;
import dev.xantha.vss.networking.payloads.BatchResponseS2CPayload;
import dev.xantha.vss.networking.payloads.DirtyColumnsS2CPayload;
import dev.xantha.vss.networking.payloads.FarPlayersS2CPayload;
import dev.xantha.vss.networking.payloads.HandshakeRequestS2CPayload;
import dev.xantha.vss.networking.payloads.ServerIdentityS2CPayload;
import dev.xantha.vss.networking.payloads.SessionConfigS2CPayload;
import dev.xantha.vss.networking.payloads.VoxelColumnS2CPayload;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload;
import dev.xantha.vss.networking.payloads.WorldgenProfileFragmentS2CPayload;
import dev.xantha.vss.networking.payloads.LostCityHintsS2CPayload;
import dev.xantha.vss.networking.payloads.StructureTemplateFragmentS2CPayload;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.server.level.ServerPlayer;

public final class VSSClientPacketHandlers {
    public static void handleDynamic(dev.xantha.vss.networking.dynamic.DynamicFrame frame) {
        runOnClientThread(() -> DynamicRenderer.accept(frame));
    }

    private static final long INTEGRATED_HOST_DELIVERY_DIAGNOSTIC_INTERVAL_NANOS = 5_000_000_000L;
    private static volatile long lastIntegratedHostDeliveryDiagnosticNanos;

    private VSSClientPacketHandlers() {
    }

    public static boolean tryHandleIntegratedHostPayload(ServerPlayer player, CustomPacketPayload payload) {
        Minecraft minecraft = Minecraft.getInstance();
        IntegratedServer server = minecraft.getSingleplayerServer();
        if (server == null || server != player.server) {
            return false;
        }

        LocalPlayer localPlayer = minecraft.player;
        if (localPlayer == null) {
            return false;
        }

        ServerPlayer integratedPlayer = server.getPlayerList().getPlayer(localPlayer.getUUID());
        if (integratedPlayer == null || integratedPlayer != player) {
            return false;
        }

        logIntegratedHostDelivery(payload);
        runOnClientThread(() -> handleDirectPayload(payload));
        return true;
    }

    public static void handleSessionConfig(SessionConfigS2CPayload payload) {
        runOnClientThread(() -> VSSClientNetworking.handleSessionConfig(payload));
    }

    public static void handleServerIdentity(ServerIdentityS2CPayload payload) {
        ClientConnectionIdentity.acceptServerIdentity(payload);
    }

    public static void handleTerrainRegion(dev.xantha.vss.networking.payloads.TerrainRegionS2CPayload payload) {
        runOnClientThread(() -> VSSClientNetworking.handleTerrainRegion(payload));
    }

    public static void handleTerrainBatch(dev.xantha.vss.networking.payloads.TerrainBatchS2CPayload payload) {
        runOnClientThread(() -> VSSClientNetworking.handleTerrainBatch(payload));
    }

    public static void handleTerrainHint(dev.xantha.vss.networking.payloads.TerrainHintS2CPayload payload) {
        runOnClientThread(() -> VSSClientNetworking.handleTerrainHint(payload));
    }

    public static void handleLodAnchor(LodAnchorS2CPayload payload) {
        runOnClientThread(() -> VSSClientNetworking.handleLodAnchor(payload));
    }

    public static void handleBatchResponse(BatchResponseS2CPayload payload) {
        runOnClientThread(() -> VSSClientNetworking.handleBatchResponse(payload));
    }

    public static void handleDirtyColumns(DirtyColumnsS2CPayload payload) {
        runOnClientThread(() -> VSSClientNetworking.handleDirtyColumns(payload));
    }

    public static void handleVoxelColumn(VoxelColumnS2CPayload payload) {
        runOnClientThread(() -> VSSClientNetworking.handleVoxelColumn(payload));
    }

    public static void handleFarPlayers(FarPlayersS2CPayload payload) {
        runOnClientThread(() -> FarPlayerClientRenderer.handleFarPlayers(payload));
    }

    public static void handleHandshakeRequest(HandshakeRequestS2CPayload payload) {
        runOnClientThread(() -> VSSClientNetworking.handleHandshakeRequest(payload));
    }

    public static void handleWorldgenProfile(WorldgenProfileS2CPayload payload) {
        runOnClientThread(() -> VSSClientNetworking.handleWorldgenProfile(payload));
    }

    public static void handleWorldgenFragment(WorldgenProfileFragmentS2CPayload payload) {
        runOnClientThread(() -> VSSClientNetworking.handleWorldgenFragment(payload));
    }

    public static void handleLostCityHints(LostCityHintsS2CPayload payload) {
        runOnClientThread(() -> dev.xantha.vss.client.prediction.ClientPredictionState.onLostCityHints(payload));
    }

    public static void handleStructureTemplateFragment(StructureTemplateFragmentS2CPayload payload) {
        dev.xantha.vss.client.prediction.PredictionTemplateRepository.receive(payload);
    }

    private static void handleDirectPayload(CustomPacketPayload payload) {
        if (payload instanceof SessionConfigS2CPayload sessionConfig) {
            VSSClientNetworking.handleSessionConfig(sessionConfig);
        } else if (payload instanceof LodAnchorS2CPayload anchor) {
            VSSClientNetworking.handleLodAnchor(anchor);
        } else if (payload instanceof BatchResponseS2CPayload batchResponse) {
            VSSClientNetworking.handleBatchResponse(batchResponse);
        } else if (payload instanceof DirtyColumnsS2CPayload dirtyColumns) {
            VSSClientNetworking.handleDirtyColumns(dirtyColumns);
        } else if (payload instanceof VoxelColumnS2CPayload voxelColumn) {
            VSSClientNetworking.handleVoxelColumn(voxelColumn);
        } else if (payload instanceof dev.xantha.vss.networking.dynamic.DynamicFrame frame) {
            DynamicRenderer.accept(frame);
        } else if (payload instanceof FarPlayersS2CPayload farPlayers) {
            FarPlayerClientRenderer.handleFarPlayers(farPlayers);
        } else if (payload instanceof HandshakeRequestS2CPayload handshakeRequest) {
            VSSClientNetworking.handleHandshakeRequest(handshakeRequest);
        } else if (payload instanceof WorldgenProfileS2CPayload worldgenProfile) {
            VSSClientNetworking.handleWorldgenProfile(worldgenProfile);
        } else if (payload instanceof WorldgenProfileFragmentS2CPayload fragment) {
            VSSClientNetworking.handleWorldgenFragment(fragment);
        } else if (payload instanceof LostCityHintsS2CPayload hints) {
            dev.xantha.vss.client.prediction.ClientPredictionState.onLostCityHints(hints);
        } else if (payload instanceof StructureTemplateFragmentS2CPayload fragment) {
            handleStructureTemplateFragment(fragment);
        } else if (payload instanceof dev.xantha.vss.networking.payloads.TerrainRegionS2CPayload region) {
            VSSClientNetworking.handleTerrainRegion(region);
        }
    }

    private static void runOnClientThread(Runnable task) {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.isSameThread()) {
            task.run();
        } else {
            minecraft.execute(task);
        }
    }

    private static void logIntegratedHostDelivery(CustomPacketPayload payload) {
        if (!VSSLogger.isDebugEnabled()) {
            return;
        }
        long now = System.nanoTime();
        if (now - lastIntegratedHostDeliveryDiagnosticNanos < INTEGRATED_HOST_DELIVERY_DIAGNOSTIC_INTERVAL_NANOS) {
            return;
        }
        lastIntegratedHostDeliveryDiagnosticNanos = now;
        VSSLogger.debug("Integrated host direct S2C delivered: " + payload.getClass().getSimpleName());
    }
}
