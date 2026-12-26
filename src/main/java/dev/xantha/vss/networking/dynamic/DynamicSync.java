package dev.xantha.vss.networking.dynamic;

import static dev.xantha.vss.networking.dynamic.DynamicFrame.*;
import dev.xantha.vss.common.BandwidthLimiter;
import dev.xantha.vss.config.VSSServerConfig;
import dev.xantha.vss.mixin.minecraft.*;
import dev.xantha.vss.networking.VSSNetworking;
import dev.xantha.vss.networking.server.VSSServerNetworking;
import dev.xantha.vss.networking.server.dirty.DirtyColumnBroadcaster;
import java.util.*;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.phys.Vec3;

/** Main-thread only. No world scans, tickets, physics or background jobs. */
public final class DynamicSync {
    private DynamicSync() {}
    private static final Map<ServerLevel, Scene> SCENES = new IdentityHashMap<>();
    private static final Map<UUID, Viewer> VIEWERS = new HashMap<>();
    private static long frames, bytes, dropped, blasts, sentBlasts, shipsSent, vehiclesSent, trailsSent;
    private static long motionUpdates, reusedVehicles, reusedMissiles, shipMeshes, shipSpins;
    private static int cursor;
    private static boolean wasEnabled;

    private record Target(Entity entity, ResourceLocation type, boolean vehicle) {}
    private record Sent(Item item, int tick) {}
    private record Blast(Item item, int tick) {}
    private static final class Scene {
        final Map<Integer, Target> entities = new LinkedHashMap<>();
        final ArrayDeque<Blast> pending = new ArrayDeque<>();
        final SableBridge sable = new SableBridge();
        final Map<Long, List<Target>> grid = new HashMap<>();
        final Map<Integer, Item> shared = new HashMap<>();
        final Map<Integer, VehiclePose> localPoses = new HashMap<>();
        List<SableBridge.Model> ships = List.of();
        int sampled = Integer.MIN_VALUE;

        void prepare(ServerLevel level, int tick, VSSServerConfig c, double range) {
            if (sampled == tick) return;
            sampled = tick;
            grid.clear();
            shared.clear();
            localPoses.clear();
            entities.values().removeIf(t -> t.entity.isRemoved() || t.entity.level() != level);
            for (Target target : entities.values()) {
                Entity e = target.entity;
                grid.computeIfAbsent(bucket(e.getBlockX() >> 9, e.getBlockZ() >> 9), k -> new ArrayList<>()).add(target);
            }
            if (!c.farSableSyncEnabled) clearShips();
            else ships = sable.sample(level, c.farSableMaxVisible, range);
        }

        void clearShips() {
            ships = List.of();
            sable.clear();
        }
    }

    private static long bucket(int x, int z) { return ((long)x << 32) ^ (z & 0xffffffffL); }

    private static final class Viewer {
        final UUID player;
        final Object connection;
        final ServerLevel level;
        final Map<UUID, Sent> sent = new LinkedHashMap<>();
        final Map<UUID, Map<BlockPos, Section>> patches = new HashMap<>();
        final Set<UUID> detailedShips = new HashSet<>();
        final Set<Integer> received = new HashSet<>();
        final Map<UUID, VehicleMotion> motion = new HashMap<>();
        final Set<UUID> suppressed = new HashSet<>();
        final Map<UUID, Sent> localTurrets = new HashMap<>();
        boolean reuse, localTurret, detail;
        int tick, credit, receiptTick = Integer.MIN_VALUE;
        long lastBlast;
        Viewer(ServerPlayer p, int time) {
            player = p.getUUID();
            connection = p.connection;
            level = p.serverLevel();
            tick = time - 2;
        }
    }

    public static void receipt(ServerPlayer player, WarfareReceipt packet) {
        if (player == null) return;
        Viewer v = VIEWERS.get(player.getUUID());
        if (v == null || !v.reuse || v.connection != player.connection || v.level != player.serverLevel()
                || !packet.dimension().equals(v.level.dimension().location())) return;
        int now = v.level.getServer().getTickCount();
        if (v.receiptTick == now) return;
        v.receiptTick = now;
        v.received.clear();
        for (int id : packet.ids()) v.received.add(id);
    }

    public static void join(ServerLevel level, Entity entity) {
        ResourceLocation type = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType());
        if (type == null || !type.getNamespace().equals("superbwarfare")) return;
        if (!level.getServer().isSameThread()) return;
        boolean vehicle = isVehicle(entity.getClass());
        if (!vehicle && DynamicRules.projectile(type.getPath(), true, true, entity.getId()) == 0
                && (!(entity instanceof Projectile) || type.getPath().equals("projectile") || type.getPath().contains("bullet"))) return;
        Scene scene = SCENES.computeIfAbsent(level, k -> new Scene());
        if (scene.entities.size() < 8192) scene.entities.put(entity.getId(), new Target(entity, type, vehicle));
    }

    public static boolean isVehicle(Class<?> type) {
        for (; type != null; type = type.getSuperclass()) {
            String name = type.getName();
            if (name.startsWith("com.atsuishio.superbwarfare.") && name.endsWith(".VehicleEntity")) return true;
        }
        return false;
    }

    public static void leave(ServerLevel level, Entity e) {
        if (!level.getServer().isSameThread()) return;
        Scene scene = SCENES.get(level);
        if (scene != null) scene.entities.remove(e.getId());
    }

    public static void blast(ServerLevel level, Explosion explosion) {
        VSSServerConfig c = VSSServerConfig.CONFIG;
        if (!c.enabled || !c.farDynamicSyncEnabled || !level.getServer().isSameThread()
                || !VSSServerNetworking.hasRegisteredPlayers(level) || !(explosion instanceof ExplosionAccess a)) return;
        float radius = Math.min(128, a.vss$radius());
        Vec3 pos = new Vec3(a.vss$x(), a.vss$y(), a.vss$z());
        if (!Float.isFinite(radius) || radius < c.farExplosionMinRadius || !Double.isFinite(pos.lengthSqr())) return;
        if (c.farTerrainDamagePriority) DirtyColumnBroadcaster.impact(level, (int)Math.floor(pos.x),
                (int)Math.floor(pos.z), Math.min(64, (int)Math.ceil(radius) + 1));
        if (!c.farExplosionSyncEnabled) return;
        Scene scene = SCENES.computeIfAbsent(level, k -> new Scene());
        if (scene.pending.size() >= 128) { scene.pending.removeFirst(); dropped++; }
        long sequence = ++blasts;
        int tick = level.getServer().getTickCount();
        scene.pending.add(new Blast(new Item(BLAST, new UUID(tick, sequence), (int)sequence, null, pos,
                radius, explosion.getClass().getName().contains("superbwarfare") ? 1 : 0, 0, 0, 0, null), tick));
    }

    public static void clear() {
        SCENES.clear();
        wasEnabled = false;
        VIEWERS.clear();
        motionUpdates = reusedVehicles = reusedMissiles = shipMeshes = shipSpins = 0;
        frames = bytes = dropped = blasts = sentBlasts = shipsSent = vehiclesSent = trailsSent = cursor = 0;
    }

    public static String stats() {
        return "viewers=" + VIEWERS.size() + " targets=" + SCENES.values().stream().mapToInt(s -> s.entities.size()).sum()
                + " queued=" + SCENES.values().stream().mapToInt(s -> s.pending.size()).sum()
                + " explosions=" + blasts + " delivered=" + sentBlasts + " frames=" + frames
                + " shipUpdates=" + shipsSent + " vehicleUpdates=" + vehiclesSent + " trailUpdates=" + trailsSent
                + " motionUpdates=" + motionUpdates + " reusedVehicles=" + reusedVehicles + " reusedMissiles=" + reusedMissiles
                + " shipMeshes=" + shipMeshes + " shipSpins=" + shipSpins
                + " estimatedBytes=" + bytes + " dropped=" + dropped + " sableErrors="
                + SCENES.values().stream().mapToLong(s -> s.sable.failures).sum();
    }

    public static int flush(MinecraftServer server, BandwidthLimiter total, int slots) {
        int tick = server.getTickCount();
        if ((tick & 1) != 0) return 0;
        VSSServerConfig c = VSSServerConfig.CONFIG;
        if (!c.enabled || !c.farDynamicSyncEnabled) {
            if (!wasEnabled) return 0;
            SCENES.values().forEach(s -> { s.pending.clear(); s.clearShips(); });
            int resets = 0;
            var viewers = VIEWERS.values().iterator();
            while (viewers.hasNext() && resets < slots) {
                Viewer v = viewers.next();
                ServerPlayer p = server.getPlayerList().getPlayer(v.player);
                if (p != null && p.connection == v.connection && p.serverLevel() == v.level) {
                    var state = VSSServerNetworking.terrainHintSession(p);
                    if (state != null && state.supportsDynamic() && VSSNetworking.canSendQueuedToPlayer(p)) {
                        int cost = 64 + v.level.dimension().location().toString().length();
                        if (Math.min(total.availableBytes(), state.personalSendCreditBytes()) < cost) continue;
                        VSSNetworking.sendToPlayer(p, new DynamicFrame(v.level.dimension().location(), 0, List.of()));
                        total.recordSend(cost);
                        state.recordSend(cost);
                        resets++;
                    }
                }
                viewers.remove();
            }
            wasEnabled = !VIEWERS.isEmpty();
            return resets;
        }
        wasEnabled = true;
        SCENES.keySet().removeIf(l -> server.getLevel(l.dimension()) != l);
        for (Scene s : SCENES.values()) {
            if (!c.farSableSyncEnabled || s.sampled != Integer.MIN_VALUE && tick - s.sampled > 120) s.clearShips();
            while (!s.pending.isEmpty() && tick - s.pending.peek().tick > 8) s.pending.remove();
        }
        VIEWERS.entrySet().removeIf(entry -> {
            ServerPlayer p = server.getPlayerList().getPlayer(entry.getKey());
            return p == null || entry.getValue().connection != p.connection || entry.getValue().level != p.serverLevel();
        });
        List<ServerPlayer> players = server.getPlayerList().getPlayers();
        int sent = 0;
        double range = Math.min(c.lodDistanceChunks, c.farDynamicDistanceChunks) * 16.0;
        for (int i = 0; i < players.size() && sent < slots; i++) {
            ServerPlayer p = players.get(Math.floorMod(cursor + i, players.size()));
            var state = VSSServerNetworking.terrainHintSession(p);
            if (state == null || !state.supportsDynamic() || !VSSNetworking.canSendQueuedToPlayer(p)) continue;
            if (!p.connection.hasChannel(DynamicFrame.TYPE)) continue;

            ServerLevel level = p.serverLevel();
            Scene scene = SCENES.computeIfAbsent(level, k -> new Scene());
            scene.prepare(level, tick, c, range);
            Viewer v = VIEWERS.computeIfAbsent(p.getUUID(), k -> new Viewer(p, tick));
            v.credit = DynamicRules.allowance(c.farDynamicBandwidthMbps, tick - v.tick, v.credit);
            v.tick = tick;
            v.reuse = state.supportsWarfareReuse() && p.connection.hasChannel(WarfareReceipt.TYPE);
            v.detail = state.supportsSableDetail();
            v.localTurret = v.reuse && state.supportsLocalTurret();
            if (!v.reuse || tick - v.receiptTick > 24) v.received.clear();
            if (scene.pending.isEmpty() && scene.grid.isEmpty() && scene.ships.isEmpty() && v.sent.isEmpty()) continue;
            int limit = (int)Math.min(v.credit, Math.min(total.availableBytes(), state.personalSendCreditBytes()));
            if (limit < 256) continue;
            Batch batch = new Batch(limit, level.dimension().location());
            collect(p, v, scene, c, tick, range, batch);
            if (batch.items.isEmpty()) continue;
            Runnable release = state.sendWindow().acquire(batch.cost);
            if (release == null) continue;
            int flags = (v.detail ? SABLE_DETAIL : 0) | (v.reuse ? REUSE : 0) | (c.farExplosionMaxVisible << 2) | (c.farVehicleInterpolation ? 1 : 0) | (c.farExplosionSmokeEnabled ? 2 : 0);
            VSSNetworking.sendQueuedToPlayer(p, new DynamicFrame(batch.dimension, flags, batch.items), release);
            total.recordSend(batch.cost);
            state.recordSend(batch.cost);
            bytes += batch.cost;
            frames++;
            for (Item item : batch.items) switch (item.kind()) {
                case SHIP -> {
                    shipsSent++;
                    if (item.ship().patch() != null && item.ship().patch().mesh() != null) shipMeshes++;
                    shipSpins += item.ship().parts().spins().size();
                }
                case VEHICLE -> vehiclesSent++;
                case MOTION, LOCAL_TURRET -> motionUpdates++;
                case SHELL, MISSILE -> trailsSent++;
            }
            v.credit -= batch.cost;
            batch.commits.forEach(Runnable::run);
            sent++;
        }
        cursor++;
        return sent;
    }

    private static final class Batch {
        final List<Item> items = new ArrayList<>();
        final List<Runnable> commits = new ArrayList<>();
        final int limit;
        final ResourceLocation dimension;
        int cost;
        Batch(int limit, ResourceLocation dimension) {
            this.limit = limit;
            this.dimension = dimension;
            cost = 64 + dimension.toString().length();
        }
        boolean add(Item item, Runnable commit) {
            if (items.size() >= MAX_ITEMS || cost + item.cost() > limit) return false;
            cost += item.cost();
            items.add(item);
            commits.add(commit);
            return true;
        }
    }

    private static void collect(ServerPlayer p, Viewer v, Scene s, VSSServerConfig c, int tick, double range, Batch b) {
        double max = range * range;
        int explosions = 0;
        if (c.farExplosionSyncEnabled) for (Blast blast : s.pending) {
            Item event = blast.item;
            long seq = event.key().getLeastSignificantBits();
            if (seq <= v.lastBlast) continue;
            double d = p.position().distanceToSqr(event.position());
            if (d <= 4096 || d > max) continue;
            if (++explosions > c.farExplosionMaxVisible || !b.add(event, () -> {
                v.lastBlast = seq;
                sentBlasts++;
            })) break;
        }
        Set<UUID> visible = new HashSet<>();
        Set<UUID> local = new HashSet<>();
        if (c.farSuperbWarfareSyncEnabled && !s.grid.isEmpty()) {
            int vehicles = 0, shots = 0;
            List<Target> nearby = new ArrayList<>();
            int r = (int)Math.ceil(range / 512);
            for (int x = -r; x <= r; x++) for (int z = -r; z <= r; z++) {
                var bucket = s.grid.get(bucket((p.getBlockX() >> 9) + x, (p.getBlockZ() >> 9) + z));
                if (bucket != null) nearby.addAll(bucket);
            }
            nearby.sort(Comparator.comparingDouble(t -> t.entity.distanceToSqr(p)));
            for (Target target : nearby) {
                Entity e = target.entity;
                double distance = e.distanceToSqr(p);
                if (distance > max) break;
                if (e.isInvisibleTo(p) || e.isRemoved() || !e.broadcastToPlayer(p)) continue;
                Tracking tracking = nativeTracking(p, e);
                if (tracking != Tracking.ABSENT) {
                    // Only angles for tracked empty vehicles. Never register a second vehicle track.
                    if (tracking == Tracking.CONFIRMED && v.localTurret && target.vehicle && !e.isVehicle() && c.farVehicleSyncEnabled
                            && c.farUnoccupiedVehicleSync && local.size() < c.farVehicleMaxVisible) {
                        local.add(e.getUUID());
                        localTurret(v, b, s, e, tick);
                    }
                    continue;
                }
                int kind;
                if (target.vehicle) {
                    if (!c.farVehicleSyncEnabled || (!c.farUnoccupiedVehicleSync && !e.isVehicle())
                            || ++vehicles > c.farVehicleMaxVisible) continue;
                    kind = VEHICLE;
                } else {
                    if (!c.farProjectileSyncEnabled || shots >= c.farProjectileMaxVisible) continue;
                    kind = projectileKind(target, c);
                    if (kind == 0) continue;
                    shots++;
                }
                visible.add(e.getUUID());
                Sent old = v.sent.get(e.getUUID());
                if (v.reuse && kind == VEHICLE && old != null && (tick % DynamicRules.interval(distance)) == 0)
                    motion(v, b, e);
                // Require an initial full frame. Acknowledgement expires independently per connection.
                if (old != null && old.item.id() == e.getId() && v.received.contains(e.getId())
                        && (kind == VEHICLE || kind == MISSILE)) {
                    v.suppressed.add(e.getUUID());
                    if (kind == VEHICLE) reusedVehicles++; else reusedMissiles++;
                    continue;
                }
                boolean resume = v.suppressed.contains(e.getUUID());
                if (!resume && old != null && tick - old.tick < DynamicRules.interval(distance)) continue;
                Item item = s.shared.computeIfAbsent(e.getId(), k -> {
                    VehiclePose rot = kind == VEHICLE ? VehiclePose.capture(e) : new VehiclePose(0, 0, 0);
                    return new Item(kind, e.getUUID(), e.getId(), kind == VEHICLE ? target.type : null, e.position(),
                            e.getYRot(), e.getXRot(), rot.roll(), rot.yaw(), rot.pitch(), null);
                });
                if (resume || old == null || !old.item.equals(item) || tick - old.tick >= (kind == VEHICLE ? 40 : 10)) {
                    boolean added = b.add(item, () -> {
                        v.suppressed.remove(item.key());
                        v.sent.put(item.key(), new Sent(item, tick));
                    });
                    if (added && v.reuse && kind == VEHICLE && old == null) motion(v, b, e);
                }
            }
        }
        v.localTurrets.keySet().retainAll(local);
        for (SableBridge.Model model : s.ships) {
            Item pose = model.pose();
            double distance = p.position().distanceToSqr(pose.position());
            if (!SableBridge.needsProxy(model.tracking(), p.getUUID(), distance, max)) continue;
            UUID id = pose.key();
            visible.add(id);
            Map<BlockPos, Section> known = v.patches.computeIfAbsent(id, k -> new LinkedHashMap<>());
            boolean before = v.detailedShips.contains(id);
            boolean detail = v.detail && SableDetail.withinRange(distance, before);
            if (before != detail) {
                if (detail) v.detailedShips.add(id);
                else v.detailedShips.remove(id);
                // Keep keys until deletion is delivered. Force replacement on a representation change.
                known.replaceAll((key, value) -> null);
            }
            Section patch = nextPatch(known, model.sections());
            Sent old = v.sent.get(id);
            var parts = detail ? pose.ship().parts() : SableDetail.Motion.EMPTY;
            Item base = shipItem(pose, parts, null);
            boolean moving = parts.spins().stream().anyMatch(spin -> spin.degreesPerTick() != 0);
            if (patch == null && old != null && tick - old.tick <
                    (!moving && base.equals(old.item) ? 40 : DynamicRules.interval(distance))) continue;
            Section delta = patch;
            Item item = shipItem(pose, parts, !detail && patch != null ? patch.coarse() : patch);
            // Preserve pose updates when a patch will not fit. Never acknowledge an unsent patch.
            if (patch != null && item.cost() + b.cost > b.limit) {
                if (old != null && tick - old.tick < DynamicRules.interval(distance)) continue;
                if (item.cost() + 128 > Math.max(4096, (int)(c.farDynamicBandwidthMbps * 12500))
                        && patch.mesh() != null) {
                    item = shipItem(pose, parts, patch.coarse());
                }
                if (item.cost() + b.cost > b.limit) {
                    // Allow credit to accumulate for the first section instead of spending it on invisible poses.
                    if (known.isEmpty() || old != null && tick - old.tick < 10) continue;
                    item = base;
                    delta = null;
                }
            }
            Section delivered = delta;
            b.add(item, () -> {
                v.sent.put(id, new Sent(base, tick));
                if (delivered == null) return;
                BlockPos key = new BlockPos(delivered.x(), delivered.y(), delivered.z());
                if (delivered.cells().length == 0) known.remove(key);
                else known.put(key, delivered);
            });
        }
        // Native tracking can end again before a bandwidth-limited REMOVE is queued.
        // Retain delivered sections until the commit so missing blocks can still be deleted.
        v.patches.keySet().removeIf(id -> !visible.contains(id) && !v.sent.containsKey(id));
        v.detailedShips.retainAll(v.patches.keySet());
        for (UUID id : v.sent.keySet()) if (!visible.contains(id))
            b.add(new Item(REMOVE, id, 0, null, Vec3.ZERO, 0, 0, 0, 0, 0, null), () -> {
                Sent removed = v.sent.remove(id);
                if (removed.item.kind() != SHIP) v.received.remove(removed.item.id());
                else {
                    v.patches.remove(id);
                    v.detailedShips.remove(id);
                }
                v.suppressed.remove(id);
                v.motion.remove(id);
            });
    }

    static Section nextPatch(Map<BlockPos, Section> known, Map<BlockPos, Section> live) {
        for (BlockPos key : known.keySet()) if (!live.containsKey(key))
            return new Section(key.getX(), key.getY(), key.getZ(), new int[0]);
        for (var entry : live.entrySet())
            if (entry.getValue() != known.get(entry.getKey())) return entry.getValue();
        return null;
    }

    private static Item shipItem(Item pose, SableDetail.Motion parts, Section patch) {
        Ship a = pose.ship();
        return new Item(SHIP, pose.key(), 0, null, pose.position(), 0, 0, 0, 0, 0,
                new Ship(a.pivot(), a.scale(), a.qx(), a.qy(), a.qz(), a.qw(), patch, parts));
    }

    private static void localTurret(Viewer v, Batch b, Scene scene, Entity e, int tick) {
        UUID key = e.getUUID();
        Sent previous = v.localTurrets.get(key);
        VehiclePose pose = scene.localPoses.computeIfAbsent(e.getId(), id -> VehiclePose.capture(e));
        if (previous == null && pose.yaw() == 0 && pose.pitch() == 0) return;
        if (previous != null && previous.item.id() == e.getId() && previous.item.turret() == pose.yaw()
                && previous.item.barrel() == pose.pitch() && tick - previous.tick < 40) return;
        Item item = Item.localTurret(key, e.getId(), pose.yaw(), pose.pitch());
        b.add(item, () -> v.localTurrets.put(key, new Sent(item, tick)));
    }

    private static void motion(Viewer v, Batch b, Entity e) {
        UUID id = e.getUUID();
        VehicleMotion angles = VehicleMotion.capture(e);
        if (!angles.equals(v.motion.getOrDefault(id, VehicleMotion.ZERO)))
            b.add(Item.motion(id, angles), () -> v.motion.put(id, angles));
    }

    private static int projectileKind(Target target, VSSServerConfig c) {
        int kind = DynamicRules.projectile(target.type.getPath(), c.farBulletSyncEnabled,
                c.farMissileSyncEnabled, target.entity.getId());
        if (kind != 0 || !(target.entity instanceof Projectile)) return kind;
        for (Class<?> type = target.entity.getClass(); type != Projectile.class; type = type.getSuperclass()) {
            kind = DynamicRules.projectile(type.getSimpleName().toLowerCase(Locale.ROOT),
                    c.farBulletSyncEnabled, c.farMissileSyncEnabled, target.entity.getId());
            if (kind != 0) return kind;
        }
        return 0;
    }

    private enum Tracking { ABSENT, ESTIMATED_NEAR, CONFIRMED }

    private static Tracking nativeTracking(ServerPlayer p, Entity e) {
        Object map = p.serverLevel().getChunkSource().chunkMap;
        if (!(map instanceof ChunkMapEntityTrackingAccessor access))
            return e.distanceToSqr(p) < 128 * 128 ? Tracking.ESTIMATED_NEAR : Tracking.ABSENT;
        Object tracked = access.vss$getEntityMap().get(e.getId());
        return tracked instanceof TrackedEntitySeenByAccessor t && t.vss$getSeenBy().contains(p.connection)
                ? Tracking.CONFIRMED : Tracking.ABSENT;
    }
}
