package dev.xantha.vss.networking.dynamic;

import java.lang.reflect.Method;
import net.minecraft.world.entity.Entity;

/** Optional Kotlin property access. Missing setters leave the mod's defaults intact. */
public record VehiclePose(float roll, float yaw, float pitch) {
    private record Access(Method roll, Method prev, Method set, Method turret, Method yaw, Method pitch,
                          Method setYaw, Method setPitch, Method oldYaw, Method oldPitch) {}
    private static final ClassValue<Access> METHODS = new ClassValue<>() {
        protected Access computeValue(Class<?> c) {
            boolean direct = find(c, "getTurretYRot") != null;
            return new Access(find(c, "getRoll"), find(c, "setPrevRoll", float.class), find(c, "setRoll", float.class),
                    find(c, "mainTurretRuntime"), find(c, direct ? "getTurretYRot" : "getYaw"), find(c, direct ? "getTurretXRot" : "getPitch"),
                    find(c, direct ? "setTurretYRot" : "setYaw", float.class),
                    find(c, direct ? "setTurretXRot" : "setPitch", float.class),
                    find(c, direct ? "setTurretYRotO" : "setYawO", float.class),
                    find(c, direct ? "setTurretXRotO" : "setPitchO", float.class));
        }
    };

    private static Method find(Class<?> c, String name, Class<?>... args) {
        try { return c.getMethod(name, args); }
        catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) { return null; }
    }

    private static Object call(Object o, Method m, Object... args) {
        if (m == null) return null;
        try { return m.invoke(o, args); }
        catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) { return null; }
    }

    private static float read(Object o, Method m) {
        Object value = call(o, m);
        return value instanceof Number n && Float.isFinite(n.floatValue()) ? n.floatValue() : 0;
    }

    public static VehiclePose capture(Entity e) {
        Access a = METHODS.get(e.getClass());
        Object t = call(e, a.turret);
        float roll = read(e, a.roll);
        if (t == null) t = e;
        Access b = METHODS.get(t.getClass());
        return new VehiclePose(roll, read(t, b.yaw), read(t, b.pitch));
    }

    public void apply(Entity e) {
        Access a = METHODS.get(e.getClass());
        call(e, a.prev, roll);
        call(e, a.set, roll);
        Object t = call(e, a.turret);
        if (t == null) t = e;
        Access b = METHODS.get(t.getClass());
        call(t, b.oldYaw, yaw);
        call(t, b.setYaw, yaw);
        call(t, b.oldPitch, pitch);
        call(t, b.setPitch, pitch);
    }
}
