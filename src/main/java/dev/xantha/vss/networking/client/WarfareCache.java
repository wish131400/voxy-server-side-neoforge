package dev.xantha.vss.networking.client;

import dev.xantha.vss.networking.dynamic.DynamicFrame;
import dev.xantha.vss.networking.dynamic.DynamicSync;
import java.lang.reflect.Method;
import java.util.function.Supplier;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

/** Never load the optional renderer on a dedicated server. Unknown APIs keep the VSS path. */
final class WarfareCache {
    record Sample(Entity entity, long timestamp, boolean draws) {}
    private record Api(Method entry, Method entity, Method time, Method draws,
                       Supplier<?> enabled, Supplier<?> height, Supplier<?> distance, Supplier<?> expiry) {}
    private static final Api API = find();
    private static Api find() {
        try {
            String root = "com.atsuishio.superbwarfare.";
            Method entry = Class.forName(root + "client.ClientSyncedEntityHandler")
                    .getMethod("getWorldRenderEntry", Level.class, int.class);
            Class<?> record = entry.getReturnType(), config = Class.forName(root + "config.server.SyncConfig");
            return new Api(entry, record.getMethod("getEntity"), record.getMethod("getTimeStamp"),
                    record.getMethod("getShouldWorldRender"), setting(config, "ENABLE_RENDER_SYNCED_ENTITIES"),
                    setting(config, "MIN_RENDER_HEIGHT"), setting(config, "MAX_RENDER_DISTANCE"),
                    setting(config, "CLIENT_SYNC_EXPIRE_TIME"));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError absent) { return null; }
    }

    private static Supplier<?> setting(Class<?> type, String name) throws ReflectiveOperationException {
        return (Supplier<?>)type.getField(name).get(null);
    }

    static boolean fresh(long age, long expiry) {
        return age >= 0 && age < Math.min(500, expiry);
    }

    static Sample sample(Level level, DynamicFrame.Item item, Vec3 camera) {
        return sample(level, item.id(), item.kind(), item.type(), camera);
    }

    static Sample sample(Level level, int id, int kind, ResourceLocation expectedType, Vec3 camera) {
        if (API == null) return null;
        try {
            Object record = API.entry.invoke(null, level, id);
            if (record == null) return null;
            long time = ((Number)API.time.invoke(record)).longValue();
            if (!fresh(System.currentTimeMillis() - time, ((Number)API.expiry.get()).longValue())) return null;
            Entity e = (Entity)API.entity.invoke(record);
            if (e == null || e.isRemoved() || e.level() != level || e.getId() != id
                    || !Double.isFinite(e.position().lengthSqr())) return null;
            var type = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
            if (type == null || !"superbwarfare".equals(type.getNamespace())) return null;
            if (kind == DynamicFrame.VEHICLE) {
                if (!type.equals(expectedType)) return null;
            } else if (kind != DynamicFrame.MISSILE || DynamicSync.isVehicle(e.getClass())) return null;
            double limit = ((Number)API.distance.get()).doubleValue();
            boolean draws = Boolean.TRUE.equals(API.enabled.get()) && Boolean.TRUE.equals(API.draws.invoke(record))
                    && e.getY() >= ((Number)API.height.get()).doubleValue()
                    && e.position().distanceToSqr(camera) <= limit * limit;
            return new Sample(e, time, draws);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError absent) { return null; }
    }
}
