package dev.xantha.vss.networking.server.request;

import dev.xantha.vss.networking.server.hints.PlayerFlight;
import dev.xantha.vss.networking.server.hints.FlightCruise;
import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.config.VSSServerConfig;
import net.minecraft.server.level.ServerPlayer;

/** Per-request permission, never shared between listeners of a coalesced read. */
enum LiveColumnMode {
    PROBE, READ_ONLY, GENERATE, RADIUS_LIMITED;

    static LiveColumnMode request(boolean allowGeneration, boolean cacheProbe) {
        return cacheProbe ? PROBE : allowGeneration ? GENERATE : READ_ONLY;
    }

    LiveColumnMode limit(ServerPlayer player, int cx, int cz) {
        if (this == GENERATE && FlightCruise.outside(player.getUUID(), player.serverLevel(), cx, cz)) return RADIUS_LIMITED;
        if (this == GENERATE && PlayerFlight.outside(player.getUUID(), player.level())) return RADIUS_LIMITED;
        if (this != GENERATE) return this;
        return limit(VSSServerConfig.usesMultiplayerRadius(player.serverLevel().getServer(), player),
                player.getBlockX() >> 4, player.getBlockZ() >> 4, cx, cz);
    }

    LiveColumnMode limit(boolean multiplayer, int playerCx, int playerCz, int cx, int cz) {
        if (this != GENERATE) return this;
        int radius = VSSServerConfig.CONFIG.generationRadiusChunks(multiplayer);
        if (radius == VSSServerConfig.MAX_LOD_DISTANCE_CHUNKS) return this;
        long distance = Math.max(Math.abs((long) cx - playerCx), Math.abs((long) cz - playerCz));
        return distance > radius ? RADIUS_LIMITED : GENERATE;
    }

    byte missResponse(boolean generationEnabled) {
        // Older clients mark a generation request NOT_GENERATED as unavailable for strict rendering.
        return this == RADIUS_LIMITED && generationEnabled
                ? VSSConstants.RESPONSE_RATE_LIMITED : VSSConstants.RESPONSE_NOT_GENERATED;
    }
}
