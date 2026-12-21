package dev.xantha.vss.networking.server.request;

import dev.xantha.vss.common.VSSConstants;
import net.minecraft.server.level.ServerPlayer;

/** Per-request permission, never shared between listeners of a coalesced read. */
enum LiveColumnMode {
    PROBE, READ_ONLY, GENERATE, RADIUS_LIMITED;

    static LiveColumnMode request(boolean allowGeneration, boolean cacheProbe) {
        return cacheProbe ? PROBE : allowGeneration ? GENERATE : READ_ONLY;
    }

    LiveColumnMode limit(ServerPlayer player, int cx, int cz) {
        return limit(player.server.isDedicatedServer(), player.getBlockX() >> 4, player.getBlockZ() >> 4, cx, cz);
    }

    LiveColumnMode limit(boolean dedicated, int playerCx, int playerCz, int cx, int cz) {
        if (this != GENERATE || !dedicated) return this;
        long distance = Math.max(Math.abs((long) cx - playerCx), Math.abs((long) cz - playerCz));
        return distance > VSSConstants.NEAR_PRELOAD_RADIUS_CHUNKS ? RADIUS_LIMITED : GENERATE;
    }

    byte missResponse(boolean generationEnabled) {
        // Older clients mark a generation request NOT_GENERATED as unavailable for strict rendering.
        return this == RADIUS_LIMITED && generationEnabled
                ? VSSConstants.RESPONSE_RATE_LIMITED : VSSConstants.RESPONSE_NOT_GENERATED;
    }
}
