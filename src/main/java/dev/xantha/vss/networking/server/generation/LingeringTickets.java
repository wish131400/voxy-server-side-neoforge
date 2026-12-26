package dev.xantha.vss.networking.server.generation;

import dev.xantha.vss.common.DiagnosticCounters;
import dev.xantha.vss.common.PositionUtil;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.UUID;
import java.util.function.BiConsumer;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;

/**
 * Tickets of finished chunks, kept for a few seconds. A full chunk needs the 23 by 23 chunks around it. Without a ticket the game
 * unloads and saves them all, then reads most of them back for the next chunk, which is usually the one beside it.
 *
 * <p>A kept ticket stays at the level its chunk was generated with, so it loads nothing and lets nothing tick. Server thread only,
 * under the lock of the service.
 */
final class LingeringTickets {
    /** Kept tickets hold at most the chunks of this many separate ones: 1,058, which is also a row of 24 finished chunks. */
    static final int MAX_NEIGHBOURHOODS = 2;
    static final int MAX_AGE_TICKS = 100;
    /** Past this distance the player asks for chunks around another place. A teleport passes it within one tick. */
    static final int MAX_PLAYER_MOVE_CHUNKS = 8;

    private final BiConsumer<ServerLevel, ChunkPos> remover;
    private final DiagnosticCounters diagnostics;
    private final ArrayDeque<Kept> kept = new ArrayDeque<>(); // oldest first

    LingeringTickets(BiConsumer<ServerLevel, ChunkPos> remover, DiagnosticCounters diagnostics) {
        this.remover = remover;
        this.diagnostics = diagnostics;
    }

    /**
     * Takes over the ticket of a finished chunk if a player who asked for it is still in its level, and gives back the oldest
     * tickets above the limit.
     *
     * @return false if the ticket stays with the caller
     */
    boolean keep(MinecraftServer server, ServerLevel level, ChunkPos pos, Iterable<UUID> requesters) {
        for (UUID requester : requesters) {
            ServerPlayer player = playerIn(server, level, requester);
            if (player == null) continue;
            kept.addLast(new Kept(level, pos, requester, player.getBlockX() >> 4, player.getBlockZ() >> 4, server.getTickCount()));
            diagnostics.record("ticketKept");
            while (chunks() > MAX_NEIGHBOURHOODS * side() * side()) giveBack(kept.removeFirst(), "keptTicketOverLimit");
            return true;
        }
        return false;
    }

    /** The chunk is generated again, so its ticket belongs to that generation. */
    void take(ServerLevel level, ChunkPos pos) {
        kept.removeIf(ticket -> ticket.level() == level && ticket.pos().equals(pos));
    }

    /** Every tick: gives back tickets that are old or whose player left, changed level or moved away; on a busy server all of them. */
    void giveBackStale(MinecraftServer server, boolean busy) {
        for (Iterator<Kept> tickets = kept.iterator(); tickets.hasNext(); ) {
            Kept ticket = tickets.next();
            String reason = busy ? "keptTicketServerBusy"
                    : server.getTickCount() - ticket.sinceTick() >= MAX_AGE_TICKS ? "keptTicketOld"
                    : !playerStayed(server, ticket) ? "keptTicketPlayerGone" : null;
            if (reason == null) continue;
            tickets.remove();
            giveBack(ticket, reason);
        }
    }

    void giveBackAll() {
        while (!kept.isEmpty()) giveBack(kept.removeFirst(), "keptTicketReset");
    }

    int size() { return kept.size(); }

    /** Upper bound of the chunks the kept tickets hold: each ticket without the most it shares with one before it. */
    int chunks() {
        int side = side(), chunks = 0;
        for (Kept ticket : kept) {
            int shared = 0;
            for (Kept earlier : kept) {
                if (earlier == ticket) break;
                if (earlier.level() != ticket.level()) continue;
                shared = Math.max(shared, Math.max(0, side - Math.abs(ticket.pos().x - earlier.pos().x))
                        * Math.max(0, side - Math.abs(ticket.pos().z - earlier.pos().z)));
            }
            chunks += side * side - shared;
        }
        return chunks;
    }

    private static int side() { return 2 * ChunkLevel.RADIUS_AROUND_FULL_CHUNK + 1; }

    private static ServerPlayer playerIn(MinecraftServer server, ServerLevel level, UUID uuid) {
        ServerPlayer player = server.getPlayerList().getPlayer(uuid);
        return player != null && player.serverLevel() == level ? player : null;
    }

    private static boolean playerStayed(MinecraftServer server, Kept ticket) {
        ServerPlayer player = playerIn(server, ticket.level(), ticket.player());
        return player != null && PositionUtil.chebyshevDistance(player.getBlockX() >> 4, player.getBlockZ() >> 4,
                ticket.playerChunkX(), ticket.playerChunkZ()) <= MAX_PLAYER_MOVE_CHUNKS;
    }

    private void giveBack(Kept ticket, String reason) {
        remover.accept(ticket.level(), ticket.pos());
        diagnostics.record(reason);
    }

    private record Kept(ServerLevel level, ChunkPos pos, UUID player, int playerChunkX, int playerChunkZ, int sinceTick) {
    }
}
