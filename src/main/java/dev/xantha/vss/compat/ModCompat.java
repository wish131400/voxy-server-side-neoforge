package dev.xantha.vss.compat;

import java.util.OptionalInt;
import net.neoforged.fml.ModList;

public final class ModCompat {
    private static volatile boolean voxyLoaded;
    private static volatile boolean xaeroLoaded;
    private static volatile boolean xaeroInitialized;
    private static volatile long nextInitAttemptNanos;
    private static final long INIT_RETRY_INTERVAL_NANOS = 5_000_000_000L;

    private ModCompat() {
    }

    public static void init() {
        if (voxyLoaded && xaeroInitialized) {
            return;
        }
        long now = System.nanoTime();
        if (nextInitAttemptNanos != 0L && now - nextInitAttemptNanos < 0L) {
            return;
        }
        nextInitAttemptNanos = now + INIT_RETRY_INTERVAL_NANOS;
        if (!voxyLoaded && (ModList.get().isLoaded("voxy") || classExists("me.cortex.voxy.common.world.service.VoxelIngestService"))) {
            voxyLoaded = VoxyCompat.init();
        }
        if (!xaeroInitialized && (ModList.get().isLoaded("xaeroworldmap") || classExists("xaero.map.WorldMapSession"))) {
            xaeroInitialized = true;
            xaeroLoaded = XaeroMapCompat.init();
        }
    }

    public static OptionalInt getVoxyViewDistanceChunks() {
        return voxyLoaded ? VoxyCompat.getViewDistanceChunks() : OptionalInt.empty();
    }

    /** Diagnostics for the exact-coverage sweep; empty when Voxy is absent. */
    public static String voxyLocalIndexDiagnostics() {
        return voxyLoaded ? VoxyCompat.localIndexDiagnostics() : "voxy-absent";
    }

    public static boolean isVoxyLoaded() {
        return voxyLoaded;
    }

    /** False while Voxy is switched off in its settings, when it refuses every column. True if that cannot be read. */
    public static boolean isVoxyIngestAvailable() {
        return VoxyCompat.isIngestAvailable();
    }

    public static boolean isXaeroMapBridgeActive() {
        return XaeroMapCompat.isActive();
    }

    public static boolean shouldBackpressureXaeroMapInput() {
        return XaeroMapCompat.shouldBackpressureInput();
    }

    /** Optional real-map replay; does not enter Voxy's voxel consumer. */
    public static boolean replayRealXaeroColumn(net.minecraft.client.multiplayer.ClientLevel level,
            net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dimension,
            int chunkX, int chunkZ, dev.xantha.vss.api.VoxelColumnData data) {
        return XaeroMapCompat.replayRealColumn(level, dimension, chunkX, chunkZ, data);
    }

    public static String xaeroDiagnostics() { return XaeroMapCompat.diagLine(); }

    public static void auditXaero(net.minecraft.client.multiplayer.ClientLevel level, int x, int z, Runnable missing) {
        XaeroMapCompat.audit(level, x, z, missing);
    }

    public static boolean repairXaero(net.minecraft.client.multiplayer.ClientLevel level, int x, int z,
                                      dev.xantha.vss.api.VoxelColumnData data, java.util.function.BooleanSupplier valid) {
        return XaeroMapCompat.repair(level, x, z, data, valid);
    }

    public static boolean hasPendingXaeroMapWork() {
        return XaeroMapCompat.hasPendingWork();
    }

    public static LocalColumnState getVoxyLocalColumnState(net.minecraft.world.level.Level level, int chunkX, int chunkZ) {
        return voxyLoaded ? VoxyCompat.getLocalColumnState(level, chunkX, chunkZ) : LocalColumnState.UNKNOWN;
    }

    public static void clientTick() {
        // Prediction-to-Xaero projection is temporarily suspended.
        if (voxyLoaded) {
            VoxyCompat.clientTick();
        }
        if (xaeroLoaded) {
            XaeroMapCompat.clientTick();
        }
    }

    public static void renderFrame() {
        if (xaeroLoaded) {
            XaeroMapCompat.renderFrame();
        }
    }

    public static void onDisconnect() {
        XaeroPredictionBridge.reset();
        VoxyPredictionBridge.reset();
        if (voxyLoaded) {
            VoxyCompat.onDisconnect();
        }
        if (xaeroLoaded) {
            XaeroMapCompat.onDisconnect();
        }
    }

    private static boolean classExists(String name) {
        try {
            Class.forName(name, false, ModCompat.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    public enum LocalColumnState {
        PRESENT,
        MISSING,
        UNKNOWN
    }
}
