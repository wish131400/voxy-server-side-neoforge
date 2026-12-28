package dev.xantha.vss.networking.server.hints;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;

final class FlightPlatform {
    private static final TicketType<java.util.UUID> RECOVERY = TicketType.create("vss_player_flight", java.util.UUID::compareTo, 8);

    static long tickNanos(MinecraftServer server) { return server.getAverageTickTimeNanos(); }
    static int minY(ServerLevel level) { return level.getMinBuildHeight(); }

    static void recover(ServerLevel level, ServerPlayer player) {
        level.getChunkSource().addRegionTicket(RECOVERY, player.chunkPosition(), 3, player.getUUID());
    }
}
