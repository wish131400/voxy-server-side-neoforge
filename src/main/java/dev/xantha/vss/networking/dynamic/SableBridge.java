package dev.xantha.vss.networking.dynamic;

import static dev.xantha.vss.networking.dynamic.DynamicFrame.*;
import java.lang.invoke.*;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaterniondc;
import org.joml.Quaterniond;
import org.joml.Vector3d;
import org.joml.Vector3dc;

/** Only reads Sable's already loaded plot chunks. Never requests chunks or starts tracking. */
public final class SableBridge {
    // Resolve by exact descriptor. Enumerating container methods links ClientLevel on dedicated servers.
    private record Api(MethodHandle container, MethodHandle all, MethodHandle byId) {}
    private static final Api CONTAINER = containerMethod();
    private static Api containerMethod() {
        try {
            Class<?> c = Class.forName("dev.ryanhcode.sable.api.sublevel.SubLevelContainer", false,
                    SableBridge.class.getClassLoader());
            var lookup = MethodHandles.publicLookup();
            Class<?> sub = Class.forName("dev.ryanhcode.sable.sublevel.SubLevel", false, c.getClassLoader());
            return new Api(lookup.findStatic(c, "getContainer", MethodType.methodType(c, Level.class)),
                    lookup.findVirtual(c, "getAllSubLevels", MethodType.methodType(List.class)),
                    lookup.findVirtual(c, "getSubLevel", MethodType.methodType(sub, UUID.class)));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError absent) { return null; }
    }

    private static Object call(MethodHandle method, Object argument) throws ReflectiveOperationException {
        try { return method.invoke(argument); }
        catch (Throwable failure) {
            if (failure instanceof Error error && !(error instanceof LinkageError)) throw error;
            throw new ReflectiveOperationException(failure);
        }
    }

    // Keep server types out of the client lookup. getMethods() would also resolve unrelated Veil packets.
    private record ServerApi(MethodHandle pose, MethodHandle position, MethodHandle orientation,
                             MethodHandle pivot, MethodHandle scale, MethodHandle tracking,
                             MethodHandle id, MethodHandle plot, MethodHandle chunks, MethodHandle chunk) {
        private static final ServerApi INSTANCE = resolve();

        private static Class<?> type(String name) throws ClassNotFoundException {
            return Class.forName("dev.ryanhcode.sable." + name, false, SableBridge.class.getClassLoader());
        }

        private static MethodHandle getter(Class<?> owner, String name, Class<?> result)
                throws ReflectiveOperationException {
            return MethodHandles.publicLookup().findVirtual(owner, name, MethodType.methodType(result));
        }

        private static ServerApi resolve() {
            try {
                Class<?> sub = type("sublevel.SubLevel");
                Class<?> server = type("sublevel.ServerSubLevel");
                Class<?> pose = type("companion.math.Pose3dc");
                Class<?> plot = type("sublevel.plot.LevelPlot");
                Class<?> holder = type("sublevel.plot.PlotChunkHolder");
                return new ServerApi(getter(sub, "logicalPose", pose), getter(pose, "position", Vector3dc.class),
                        getter(pose, "orientation", Quaterniondc.class), getter(pose, "rotationPoint", Vector3dc.class),
                        getter(pose, "scale", Vector3dc.class), getter(server, "getTrackingPlayers", Collection.class),
                        getter(sub, "getUniqueId", UUID.class), getter(sub, "getPlot", plot),
                        getter(plot, "getLoadedChunks", Collection.class), getter(holder, "getChunk", LevelChunk.class));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unsupported) {
                dev.xantha.vss.common.VSSLogger.warn("Sable plot API unavailable", unsupported);
                return null;
            }
        }
    }

    private static Vec3 vector(Object value) {
        Vector3dc v = (Vector3dc)value;
        return new Vec3(v.x(), v.y(), v.z());
    }
    public static boolean local(Level level, UUID key) {
        if (CONTAINER == null) return false;
        try {
            Object c = call(CONTAINER.container, level);
            return c != null && CONTAINER.byId.invoke(c, key) != null;
        } catch (Throwable failure) {
            if (failure instanceof Error error && !(error instanceof LinkageError)) throw error;
            return false;
        }
    }

    static boolean needsProxy(Collection<?> tracking, UUID observer, double distanceSquared, double maxSquared) {
        return distanceSquared <= maxSquared && !tracking.contains(observer);
    }

    record Model(Item pose, Collection<?> tracking, Map<BlockPos, Section> sections) {}
    static final class Cache {
        int cursor;
        final Map<BlockPos, List<AeronauticsSnapshot.Drive>> drives = new LinkedHashMap<>();

        SableDetail.Motion motion(long tick, List<SableDetail.Rider> passengers, Vec3 pos, Quaterniondc rotation) {
            if (drives.isEmpty() && passengers.isEmpty()) return SableDetail.Motion.EMPTY;
            var spins = new ArrayList<SableDetail.Spin>();
            outer: for (var group : drives.values()) for (var drive : group) {
                var spin = drive.sample(tick);
                if (spin != null) spins.add(spin);
                if (spins.size() >= SableDetail.MAX_PARTS) break outer;
            }
            var riders = new ArrayList<SableDetail.Rider>();
            for (var player : passengers) {
                Vec3 delta = player.offset().subtract(pos);
                if (!(delta.lengthSqr() < 2048 * 2048)) continue;
                var local = new Quaterniond(rotation).invert().transform(new Vector3d(delta.x, delta.y, delta.z));
                riders.add(new SableDetail.Rider(player.id(), vector(local)));
            }
            return new SableDetail.Motion(spins, riders);
        }
        final Map<BlockPos, Section> sections = new LinkedHashMap<>();
    }
    private final Map<UUID, Cache> meshes = new HashMap<>();
    private int round;
    long failures;

    void clear() { meshes.clear(); }

    List<Model> sample(ServerLevel level, int max, double range) {
        if (CONTAINER == null || ServerApi.INSTANCE == null) return List.of();
        ServerApi api = ServerApi.INSTANCE;
        List<Model> out = new ArrayList<>();
        Set<UUID> active = new HashSet<>();
        try {
            Object c = call(CONTAINER.container, level);
            if (c == null) { clear(); return List.of(); }
            List<?> all = (List<?>)call(CONTAINER.all, c);
            if (all.isEmpty()) { meshes.clear(); return List.of(); }
            // Skip new snapshots when no observer can use their detail.
            boolean wantDetail = level.players().stream().anyMatch(player -> {
                var session = dev.xantha.vss.networking.server.VSSServerNetworking.terrainHintSession(player);
                return session != null && session.supportsSableDetail();
            });
            var riders = !wantDetail ? Map.<Object,List<SableDetail.Rider>>of() : AeronauticsSnapshot.riders(level);
            int scan = Math.floorMod(round++, Math.max(1, Math.min(max, all.size())));
            for (Object sub : all) try {
                if (out.size() >= max) break;
                Object pose = call(api.pose, sub);
                Vec3 pos = vector(call(api.position, pose));
                Collection<?> tracking = (Collection<?>)call(api.tracking, sub);
                if (level.players().stream().noneMatch(p -> needsProxy(tracking, p.getUUID(),
                        p.position().distanceToSqr(pos), range * range))) continue;
                UUID key = (UUID)call(api.id, sub);
                active.add(key);
                Quaterniondc q = (Quaterniondc)call(api.orientation, pose);
                Cache cache = meshes.computeIfAbsent(key, k -> new Cache());
                if (out.size() == scan || cache.sections.isEmpty() && out.size() < 2)
                    refresh(api, cache, call(api.plot, sub), level, wantDetail);
                Ship ship = new Ship(vector(call(api.pivot, pose)), vector(call(api.scale, pose)),
                        (float)q.x(), (float)q.y(), (float)q.z(), (float)q.w(), null,
                        wantDetail ? cache.motion(level.getGameTime(), riders.getOrDefault(sub, List.of()), pos, q) : SableDetail.Motion.EMPTY);
                out.add(new Model(new Item(SHIP, key, 0, null, pos, 0, 0, 0, 0, 0, ship), tracking, cache.sections));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unsupported) {
                // A broken plot must not drop the remaining ships from every observer's frame.
                if (failures++ == 0) dev.xantha.vss.common.VSSLogger.warn("Skipping unavailable Sable plot", unsupported);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unsupported) {
            if (failures++ == 0) dev.xantha.vss.common.VSSLogger.warn("Sable visual snapshot unavailable", unsupported);
        }
        meshes.keySet().retainAll(active);
        return out;
    }

    // Rotate through nonempty sections; unchanged patches keep identity for every viewer.
    private static void refresh(ServerApi api, Cache cache, Object plot, ServerLevel level, boolean wantDetail) throws ReflectiveOperationException {
        Map<BlockPos, LevelChunkSection> live = new LinkedHashMap<>();
        Map<BlockPos, LevelChunk> owners = new HashMap<>();
        int visited = 0;
        for (Object holder : (Collection<?>)call(api.chunks, plot)) {
            if (++visited > 256) break;
            LevelChunk chunk = (LevelChunk)call(api.chunk, holder);
            if (chunk == null) continue;
            LevelChunkSection[] sections = chunk.getSections();
            for (int i = 0; i < sections.length && live.size() < 256; i++) {
                if (sections[i].hasOnlyAir()) continue;
                BlockPos origin = new BlockPos(chunk.getPos().getMinBlockX(),
                        (level.getMinSection() + i) << 4, chunk.getPos().getMinBlockZ());
                live.put(origin, sections[i]);
                owners.put(origin, chunk);
            }
        }
        cache.sections.keySet().retainAll(live.keySet());
        cache.drives.keySet().retainAll(live.keySet());
        if (live.isEmpty()) return;
        List<BlockPos> keys = new ArrayList<>(live.keySet());
        for (int i = 0; i < Math.min(2, keys.size()); i++) {
            BlockPos origin = keys.get(Math.floorMod(cache.cursor++, keys.size()));
            LevelChunkSection data = live.get(origin);
            var detail = wantDetail ? new AeronauticsSnapshot.Builder() : null;
            var entities = wantDetail ? owners.get(origin).getBlockEntities() : null;
            var cursor = new BlockPos.MutableBlockPos();
            int[] cells = new int[512];
            int count = 0;
            for (int k = 0; k < 512; k++) {
                int x = (k & 7) * 2, y = (k >> 3 & 7) * 2, z = (k >> 6) * 2;
                boolean occupied = false;
                for (int j = 0; j < 8; j++) {
                    int dx = x + (j & 1), dy = y + (j >> 1 & 1), dz = z + (j >> 2);
                    var state = data.getBlockState(dx, dy, dz);
                    if (state.isAir()) continue;
                    if (detail != null) detail.add(dx, dy, dz, state, state.hasBlockEntity()
                            ? entities.get(cursor.setWithOffset(origin, dx, dy, dz)) : null);
                    if (occupied) continue;
                    occupied = true;
                    int rgb = state.getMapColor(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col;
                    if (rgb == 0) rgb = 0x898989;
                    cells[count++] = k << 16 | (rgb >> 8 & 0xf800) | (rgb >> 5 & 0x7e0) | (rgb >> 3 & 31);
                    if (detail == null) break;
                }
            }
            int[] next = Arrays.copyOf(cells, count);
            Section old = cache.sections.get(origin);
            var mesh = detail == null ? null : detail.finish(SableDetail.MAX_DETAIL_BYTES - 4 * count);
            if (mesh == null || detail.drives.isEmpty()) cache.drives.remove(origin);
            else cache.drives.put(origin, detail.drives);
            if (old == null || !Arrays.equals(old.cells(), next) || !Objects.equals(old.mesh(), mesh))
                cache.sections.put(origin, new Section(origin.getX(), origin.getY(), origin.getZ(), next, mesh));
        }
    }
}
