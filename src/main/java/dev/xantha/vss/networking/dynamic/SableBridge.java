package dev.xantha.vss.networking.dynamic;

import static dev.xantha.vss.networking.dynamic.DynamicFrame.*;
import java.lang.reflect.Method;
import java.lang.invoke.*;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaterniondc;
import org.joml.Vector3dc;

/** Only reads Sable's already loaded plot chunks. Never requests chunks or starts tracking. */
public final class SableBridge {
    // Resolve by exact descriptor. Enumerating container methods links ClientLevel on dedicated servers.
    private record Api(MethodHandle container, MethodHandle all) {}
    private static final Api CONTAINER = containerMethod();
    private static Api containerMethod() {
        try {
            Class<?> c = Class.forName("dev.ryanhcode.sable.api.sublevel.SubLevelContainer", false,
                    SableBridge.class.getClassLoader());
            var lookup = MethodHandles.publicLookup();
            return new Api(lookup.findStatic(c, "getContainer", MethodType.methodType(c, Level.class)),
                    lookup.findVirtual(c, "getAllSubLevels", MethodType.methodType(List.class)));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError absent) { return null; }
    }

    private static Object call(MethodHandle method, Object argument) throws ReflectiveOperationException {
        try { return method.invoke(argument); }
        catch (Throwable failure) {
            if (failure instanceof VirtualMachineError error) throw error;
            throw new ReflectiveOperationException(failure);
        }
    }

    private static final ClassValue<Map<String, Method>> METHODS = new ClassValue<>() {
        protected Map<String, Method> computeValue(Class<?> type) {
            Map<String, Method> table = new HashMap<>();
            for (Method m : type.getMethods()) if (m.getParameterCount() == 0) table.put(m.getName(), m);
            return table;
        }
    };
    private static Object read(Object o, String name) throws ReflectiveOperationException {
        Method m = METHODS.get(o.getClass()).get(name);
        if (m == null) throw new NoSuchMethodException(name);
        return m.invoke(o);
    }
    private static Vec3 vector(Object value) {
        Vector3dc v = (Vector3dc)value;
        return new Vec3(v.x(), v.y(), v.z());
    }
    public static boolean local(Level level, UUID key) {
        if (CONTAINER == null) return false;
        try {
            Object c = call(CONTAINER.container, level);
            return c != null && c.getClass().getMethod("getSubLevel", UUID.class).invoke(c, key) != null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { return false; }
    }

    record Model(Item pose, Collection<?> tracking, Map<BlockPos, Section> sections) {}
    private static final class Cache {
        int cursor;
        final Map<BlockPos, Section> sections = new LinkedHashMap<>();
    }
    private final Map<UUID, Cache> meshes = new HashMap<>();
    private int round;
    long failures;

    List<Model> sample(ServerLevel level, int max, double range) {
        if (CONTAINER == null) return List.of();
        List<Model> out = new ArrayList<>();
        Set<UUID> active = new HashSet<>();
        try {
            Object c = call(CONTAINER.container, level);
            if (c == null) return List.of();
            List<?> all = (List<?>)call(CONTAINER.all, c);
            int scan = Math.floorMod(round++, Math.max(1, Math.min(max, all.size())));
            for (Object sub : all) {
                if (out.size() >= max) break;
                Object pose = read(sub, "logicalPose");
                Vec3 pos = vector(read(pose, "position"));
                Collection<?> tracking = (Collection<?>)read(sub, "getTrackingPlayers");
                if (level.players().stream().noneMatch(p -> !tracking.contains(p.getUUID())
                        && p.position().distanceToSqr(pos) <= range * range)) continue;
                UUID key = (UUID)read(sub, "getUniqueId");
                active.add(key);
                Quaterniondc q = (Quaterniondc)read(pose, "orientation");
                Ship ship = new Ship(vector(read(pose, "rotationPoint")), vector(read(pose, "scale")),
                        (float)q.x(), (float)q.y(), (float)q.z(), (float)q.w(), null);
                Cache cache = meshes.computeIfAbsent(key, k -> new Cache());
                if (out.size() == scan || cache.sections.isEmpty() && out.size() < 2)
                    refresh(cache, read(sub, "getPlot"), level);
                out.add(new Model(new Item(SHIP, key, 0, null, pos, 0, 0, 0, 0, 0, ship), tracking, cache.sections));
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unsupported) {
            if (failures++ == 0) dev.xantha.vss.common.VSSLogger.warn("Sable visual snapshot unavailable", unsupported);
        }
        meshes.keySet().retainAll(active);
        return out;
    }

    // Rotate through nonempty sections; unchanged patches keep identity for every viewer.
    private static void refresh(Cache cache, Object plot, ServerLevel level) throws ReflectiveOperationException {
        Map<BlockPos, LevelChunkSection> live = new LinkedHashMap<>();
        int visited = 0;
        for (Object holder : (Collection<?>)read(plot, "getLoadedChunks")) {
            if (++visited > 256) break;
            LevelChunk chunk = (LevelChunk)read(holder, "getChunk");
            if (chunk == null) continue;
            LevelChunkSection[] sections = chunk.getSections();
            for (int i = 0; i < sections.length && live.size() < 256; i++) {
                if (!sections[i].hasOnlyAir()) live.put(new BlockPos(chunk.getPos().getMinBlockX(),
                        (level.getMinSection() + i) << 4, chunk.getPos().getMinBlockZ()), sections[i]);
            }
        }
        cache.sections.keySet().retainAll(live.keySet());
        if (live.isEmpty()) return;
        List<BlockPos> keys = new ArrayList<>(live.keySet());
        for (int i = 0; i < Math.min(2, keys.size()); i++) {
            BlockPos origin = keys.get(Math.floorMod(cache.cursor++, keys.size()));
            LevelChunkSection data = live.get(origin);
            int[] cells = new int[512];
            int count = 0;
            for (int k = 0; k < 512; k++) {
                int x = (k & 7) * 2, y = (k >> 3 & 7) * 2, z = (k >> 6) * 2;
                for (int j = 0; j < 8; j++) {
                    int dx = x + (j & 1), dy = y + (j >> 1 & 1), dz = z + (j >> 2);
                    var state = data.getBlockState(dx, dy, dz);
                    if (state.isAir()) continue;
                    int rgb = state.getMapColor(net.minecraft.world.level.EmptyBlockGetter.INSTANCE, BlockPos.ZERO).col;
                    if (rgb == 0) rgb = 0x898989;
                    cells[count++] = k << 16 | (rgb >> 8 & 0xf800) | (rgb >> 5 & 0x7e0) | (rgb >> 3 & 31);
                    break;
                }
            }
            int[] next = Arrays.copyOf(cells, count);
            Section old = cache.sections.get(origin);
            if (old == null || !Arrays.equals(old.cells(), next))
                cache.sections.put(origin, new Section(origin.getX(), origin.getY(), origin.getZ(), next));
        }
    }
}
