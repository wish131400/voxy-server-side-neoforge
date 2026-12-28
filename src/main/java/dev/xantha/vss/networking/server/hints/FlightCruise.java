package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSServerConfig;
import dev.xantha.vss.networking.server.hints.FlightPolicy.Course;
import dev.xantha.vss.networking.server.hints.FlightPolicy.Scan;
import dev.xantha.vss.networking.server.state.PlayerRequestRegistry;
import dev.xantha.vss.networking.server.state.PlayerRequestState;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;

/** Only server ticks own tracks. Async reads see immutable, per-rider generation limits. */
public final class FlightCruise {
    private FlightCruise() {}
    public interface Hook {}
    private static final Map<UUID, Track> tracks = new HashMap<>();
    private static final Map<UUID, Window> active = new ConcurrentHashMap<>();
    private static long entries, scans, fallbacks, failures;

    private static final class Support {
        static final FlightVehicle vehicle = FlightVehicle.bind();
        // A short overlap lets ordinary player tickets take over on exit, even after a disconnect.
        static final TicketType<UUID> ticket = TicketType.create("vss_flight", UUID::compareTo, 8);
    }

    // A negative distance also suppresses this player's VSS generation at the center.
    // Cached/disk columns and other players retain their normal access.
    private record Window(ServerPlayer player, ServerLevel level, ChunkPos center, int distance,
                          Object ship, net.minecraft.world.entity.Entity seat) {
        boolean matches(ServerPlayer rider) {
            return player == rider && level == rider.serverLevel() && rider.isAlive()
                    && !rider.isSpectator() && rider.isPassenger() && rider.getVehicle() == seat;
        }
    }

    private static volatile boolean terrainHook;
    private static long skipped;

    public static boolean overGap(ServerPlayer player) {
        return skipping(player) && !player.serverLevel().hasChunkAt(player.blockPosition());
    }

    public static boolean skipping(ServerPlayer player) {
        if (active.isEmpty()) return false;
        Window w = active.get(player.getUUID());
        return w != null && w.ship != null && w.matches(player);
    }

    // Called only from Sable's per-ship terrain ticket pass. No hook means no skip.
    public static boolean skipTerrainTickets(Object ship) {
        if (!terrainHook) terrainHook = true;
        if (active.isEmpty()) return false;
        for (Window w : active.values()) {
            if (w.ship == ship && w.matches(w.player)) {
                skipped++;
                return true;
            }
        }
        return false;
    }

    public static boolean cruising(ServerPlayer player) {
        if (active.isEmpty()) return false;
        var window = active.get(player.getUUID());
        return window != null && window.matches(player);
    }

    public static boolean outside(UUID id, ServerLevel level, int x, int z) {
        if (active.isEmpty()) return false;
        var w = active.get(id);
        return w != null && level == w.level && Math.max(Math.abs((long)x - w.center.x),
                Math.abs((long)z - w.center.z)) > w.distance;
    }

    private static final class Track {
        final ServerPlayer player;
        final ServerLevel level;
        final Object ship;
        final PlayerRequestState session;
        Course last;
        int stable, requested, ready;
        Scan scan;
        CompletableFuture<Scan> pending;

        Track(ServerPlayer player, Object ship, PlayerRequestState session) {
            this.player = player;
            this.level = player.serverLevel();
            this.ship = ship;
            this.session = session;
        }

        private boolean clearForSkip(FlightPolicy.Hull hull) {
            var rider = player.getBoundingBox().getCenter();
            if (!hull.carries(rider.x, rider.y, rider.z)) return false;
            // A second occupant may have no prediction support or a different route.
            for (var other : level.players()) {
                if (other == player || other.isSpectator()) continue;
                var pos = other.getBoundingBox().getCenter();
                if (hull.carries(pos.x, pos.y, pos.z)) return false;
            }
            return FlightTerrain.clearLoaded(level, hull, last);
        }

        Window advance(int now, int view) throws Throwable {
            double x = player.getX(), z = player.getZ();
            var hull = Support.vehicle.hull(ship);
            Course old = last;
            boolean continuous = old != null && now - old.tick() == 1;
            if (continuous && VSSServerConfig.CONFIG.sableFlightSkip) {
                hull = hull.align(x, player.getBoundingBox().getCenter().y, z, x - old.x(), z - old.z());
            }
            int radius = hull.radius(x, player.getY(), z);
            last = new Course(now, x, hull.minY(), z, continuous ? x - old.x() : 0,
                    continuous ? hull.minY() - old.bottom() : 0, continuous ? z - old.z() : 0, radius);
            var config = VSSServerConfig.CONFIG;
            boolean allowSkip = config.sableFlightSkip && terrainHook && FlightVehicle.protectsRiders();
            boolean allowCruise = config.sableFlightCruise && last.ticketDistance() < view;
            if (!last.eligible() || !last.follows(old) || !(allowCruise || allowSkip)) {
                stable = ready = 0;
                scan = null;
                pending = null;
                return null;
            }
            if (++stable < FlightPolicy.STABLE) return null;
            if (pending != null && pending.isDone()) {
                scan = pending.getNow(null);
                pending = null;
            }
            if (pending == null && (scan == null || now - requested >= FlightPolicy.REFRESH)) {
                requested = now;
                pending = FlightTerrain.predict(level, last);
                if (pending != null) scans++;
                if (pending == null) { ready = 0; return null; }
            }
            if (!last.clear(scan)) { ready = 0; return null; }

            ChunkPos center = player.chunkPosition();
            if (allowSkip && last.canSkip(scan) && clearForSkip(hull)) {
                ready = 0;
                return new Window(player, level, center, -1, ship, player.getVehicle());
            }
            if (!allowCruise) return null;
            int distance = last.ticketDistance();
            var chunks = level.getChunkSource();
            // Check the swept physical footprint without loading anything. An unready
            // edge returns to ordinary player loading and stops renewing both tickets.
            var swept = hull.swept(last);
            for (int cx = swept.minX(); cx <= swept.maxX(); cx++) {
                for (int cz = swept.minZ(); cz <= swept.maxZ(); cz++) {
                    if (!level.isPositionEntityTicking(new BlockPos(cx << 4, player.getBlockY(), cz << 4))
                            || !chunks.isPositionTicking(ChunkPos.asLong(cx, cz))) {
                        ready = 0;
                        return null;
                    }
                }
            }
            // Begin advancing real tickets even while the vanilla player ticket is still
            // present. Waiting for the trailing edge to finish first can starve the nose.
            int leadTicks = last.leadTicks(view);
            ChunkPos lead = new ChunkPos((int)Math.floor(x + leadTicks * last.dx()) >> 4,
                    (int)Math.floor(z + leadTicks * last.dz()) >> 4);
            if (!center.equals(lead)) chunks.addRegionTicket(Support.ticket, lead, distance, player.getUUID());
            chunks.addRegionTicket(Support.ticket, center, distance, player.getUUID());
            ready = Math.min(3, ready + 1);
            if (ready < 3) return null;
            return new Window(player, level, center, distance, null, player.getVehicle());
        }
    }

    static void tick(MinecraftServer server, PlayerRequestRegistry registry) {
        var config = VSSServerConfig.CONFIG;
        if ((!config.sableFlightCruise && !config.sableFlightSkip) || !TerrainHintService.enabled(config)
                || !config.enableMissingTerrainHints || !config.enableChunkGeneration
                || registry.isEmpty() || Support.vehicle == null
                || TerrainHintService.budget(1, server.getAverageTickTimeNanos(), config.generationPauseAboveMspt, 0) == 0) {
            reset();
            return;
        }
        var players = server.getPlayerList();
        tracks.entrySet().removeIf(e -> {
            if (players.getPlayer(e.getKey()) == e.getValue().player) return false;
            active.remove(e.getKey());
            return true;
        });
        for (var player : players.getPlayers()) {
            UUID id = player.getUUID();
            if (player.noPhysics || !player.isPassenger() || player.isSpectator() || !player.isAlive()
                    || player.serverLevel().dimension() != Level.OVERWORLD || player.serverLevel().dimensionType().hasCeiling()
                    || !(player.serverLevel().getChunkSource().chunkMap instanceof Hook)
                    || !PlayerFlight.allowsFlight(player.serverLevel(), player)) {
                forget(id);
                continue;
            }
            var session = registry.get(id);
            if (session == null || !session.supportsPredictiveWorldgen()) {
                forget(id);
                continue;
            }
            Window next;
            try {
                Object ship = Support.vehicle.ship(player);
                if (ship == null) {
                    forget(id);
                    continue;
                }
                Track track = tracks.get(id);
                if (track == null || track.ship != ship || track.level != player.serverLevel() || track.session != session) {
                    track = new Track(player, ship, session);
                    tracks.put(id, track);
                }
                next = track.advance(server.getTickCount(), players.getViewDistance());
            } catch (Throwable failure) {
                if (failure instanceof Error fatal && !(failure instanceof LinkageError)) throw fatal;
                if (failures++ == 0) VSSLogger.warn("Disabling flight reduction for failed lookup or scan: " + failure);
                forget(id);
                continue;
            }
            if (next == null) restore(id);
            else if (active.put(id, next) == null) {
                entries++;
                // ChunkMap.move reconciles ignored status even without crossing a section boundary.
                next.level.getChunkSource().move(player);
            }
        }
    }

    private static void restore(UUID id) {
        var old = active.remove(id);
        if (old == null) return;
        fallbacks++;
        if (old.player.serverLevel() == old.level && !old.player.isRemoved()
                && old.level.getServer().getPlayerList().getPlayer(id) == old.player
                && PlayerFlight.allowsFlight(old.level, old.player)) {
            var chunks = old.level.getChunkSource();
            if (old.ship != null && old.player.isAlive() && !old.player.noPhysics) {
                // Bridge the interval between rejoining player tracking and the
                // ordinary view becoming ready. Never issue this ticket mid-flight.
                chunks.addRegionTicket(Support.ticket, old.player.chunkPosition(), 3, id);
            }
            chunks.move(old.player);
        }
    }

    static void forget(UUID id) {
        tracks.remove(id);
        restore(id);
    }

    static void reset() {
        if (!active.isEmpty()) for (UUID id : java.util.List.copyOf(active.keySet())) restore(id);
        tracks.clear();
    }

    static String diagnostics() {
        return " flightSkipped=" + skipped + " flightHook=" + terrainHook + " flightCruise=" + active.size() + " flightEntries=" + entries + " flightScans=" + scans
                + " flightRestores=" + fallbacks + " flightFailures=" + failures;
    }
}
