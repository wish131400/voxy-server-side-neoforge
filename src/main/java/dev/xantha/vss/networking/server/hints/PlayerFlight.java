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
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;

/** On-foot flight only. Mounted physics and its terrain tickets belong to the vehicle integration. */
public final class PlayerFlight {
    private PlayerFlight() {}
    public interface Hook {
        boolean vss$allowsFlight(ServerPlayer player);
    }

    static boolean allowsFlight(ServerLevel level, ServerPlayer player) {
        if (!(level.getChunkSource().chunkMap instanceof Hook hook)) return false;
        try {
            return hook.vss$allowsFlight(player);
        } catch (RuntimeException | LinkageError failure) {
            if (failures++ == 0) VSSLogger.warn("Skipping flight after chunk policy lookup failed: " + failure);
            return false;
        }
    }
    private static final Map<UUID, Track> tracks = new HashMap<>();
    private static final Map<UUID, Window> active = new ConcurrentHashMap<>();
    private static long entries, restores, failures;

    private record Window(ServerPlayer player, ServerLevel level, Course course, boolean powered) {}

    // Async generation only reads the immutable window, never the live entity.
    public static boolean outside(UUID id, Level level) {
        if (active.isEmpty()) return false;
        Window window = active.get(id);
        return window != null && window.level == level;
    }

    public static boolean skipping(ServerPlayer player) {
        if (active.isEmpty()) return false;
        Window window = active.get(player.getUUID());
        return window != null && window.player == player && window.level == player.level()
                && airborne(player) && window.powered == powered(player)
                && window.course.near(player.getX(), player.getY(), player.getZ());
    }

    private static boolean powered(ServerPlayer player) {
        return player.isFallFlying() || player.getAbilities().flying;
    }

    private static boolean airborne(ServerPlayer player) {
        return !player.noPhysics && !player.isPassenger() && !player.isSpectator() && player.isAlive() && !player.isRemoved()
                && !player.onGround() && !player.isSleeping() && !player.isSwimming()
                && !player.isInWater() && !player.isInLava();
    }

    private static final class Track {
        final ServerPlayer player;
        final ServerLevel level;
        final PlayerRequestState session;
        final boolean powered;
        final FlightPolicy.Motion motion;
        int stable, requested;
        Scan scan;
        CompletableFuture<Scan> pending;

        Track(ServerPlayer player, ServerLevel level, PlayerRequestState session, boolean powered) {
            this.player = player;
            this.level = level;
            this.session = session;
            this.powered = powered;
            this.motion = new FlightPolicy.Motion(player.getX(), player.getY(), player.getZ());
        }

        Window advance(int now) {
            // Some equipment moves the player directly on the server.
            motion.record(player.getX(), player.getY(), player.getZ(), powered);
            Course last = motion.finish(now);
            if (last == null) {
                stable = 0;
                scan = null;
                pending = null;
                return null;
            }
            int required = FlightPolicy.playerWarmup(powered);
            stable = Math.min(required, stable + motion.samples());
            if (stable < required || (motion.samples() == 0 && !active.containsKey(player.getUUID()))) return null;
            if (pending != null && pending.isDone()) {
                scan = pending.getNow(null);
                pending = null;
            }
            if (pending == null && (scan == null || now - requested >= FlightPolicy.REFRESH)) {
                requested = now;
                pending = FlightTerrain.predict(level, last);
                if (pending == null) return null;
            }
            if (!last.canSkip(scan)) return null;
            var box = player.getBoundingBox();
            var hull = new FlightPolicy.Hull(box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ);
            if (box.getXsize() > 4 || box.getZsize() > 4 || box.getYsize() > 6
                    || !FlightTerrain.clearLoaded(level, hull, last)) return null;
            return new Window(player, level, last, powered);
        }
    }

    public static void moved(ServerPlayer player) {
        if (tracks.isEmpty()) return;
        Track track = tracks.get(player.getUUID());
        if (track != null && track.player == player && track.level == player.level())
            track.motion.record(player.getX(), player.getY(), player.getZ(), track.powered);
    }

    static void tick(MinecraftServer server, PlayerRequestRegistry registry) {
        var config = VSSServerConfig.CONFIG;
        if (!config.playerFlightSkip || !TerrainHintService.enabled(config) || !config.enableMissingTerrainHints
                || !config.enableChunkGeneration || registry.isEmpty()
                || TerrainHintService.budget(1, FlightPlatform.tickNanos(server), config.generationPauseAboveMspt, 0) == 0) {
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
            Level world = player.level();
            if (!airborne(player) || !(world instanceof ServerLevel level)
                    || level.dimension() != Level.OVERWORLD || level.dimensionType().hasCeiling()) {
                forget(id);
                continue;
            }
            PlayerRequestState session = registry.get(id);
            if (session == null || !session.supportsPredictiveWorldgen() || !allowsFlight(level, player)) {
                forget(id);
                continue;
            }
            boolean powered = powered(player);
            Track track = tracks.get(id);
            if (track == null || track.level != level || track.session != session || track.powered != powered) {
                forget(id);
                track = new Track(player, level, session, powered);
                tracks.put(id, track);
            }
            Window next;
            try {
                next = track.advance(server.getTickCount());
            } catch (RuntimeException | LinkageError failure) {
                if (failures++ == 0) VSSLogger.warn("Restoring player chunk loading after flight scan failure: " + failure);
                forget(id);
                continue;
            }
            if (next == null) restore(id);
            else if (active.put(id, next) == null) {
                entries++;
                level.getChunkSource().move(player);
            }
        }
    }

    private static void restore(UUID id) {
        Window old = active.remove(id);
        if (old == null) return;
        restores++;
        if (old.player.level() == old.level && !old.player.isRemoved()
                && old.level.getServer().getPlayerList().getPlayer(id) == old.player
                && allowsFlight(old.level, old.player)) {
            old.level.getChunkSource().move(old.player);
            if (old.player.isAlive() && !old.player.noPhysics && !old.player.isSpectator()) FlightPlatform.recover(old.level, old.player);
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
        return " playerFlight=" + active.size() + " playerFlightEntries=" + entries
                + " playerFlightRestores=" + restores + " playerFlightFailures=" + failures;
    }
}
