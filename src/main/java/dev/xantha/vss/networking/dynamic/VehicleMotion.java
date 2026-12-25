package dev.xantha.vss.networking.dynamic;

import com.google.gson.JsonObject;
import java.lang.reflect.Method;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

/** Optional animation channels, independent of world position and turret updates. */
public record VehicleMotion(float left, float right, float rotor) {
    public static final VehicleMotion ZERO = new VehicleMotion(0, 0, 0);

    private record Channel(Method get, Method old, Method set) {
        Channel(Class<?> type, String name) {
            this(find(type, "get" + name), find(type, "set" + name + "O", float.class),
                    find(type, "set" + name, float.class));
        }
        private static Method find(Class<?> type, String name, Class<?>... args) {
            try { return type.getMethod(name, args); }
            catch (ReflectiveOperationException | RuntimeException | LinkageError absent) { return null; }
        }
        float read(Entity entity) {
            try {
                if (get != null && get.invoke(entity) instanceof Number n && Float.isFinite(n.floatValue()))
                    return n.floatValue();
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {}
            return 0;
        }
        void write(Entity entity, float value) {
            try {
                if (old != null) old.invoke(entity, value);
                if (set != null) set.invoke(entity, value);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {}
        }
    }
    private record Access(Channel left, Channel right, Channel rotor) {}
    private static final ClassValue<Access> METHODS = new ClassValue<>() {
        protected Access computeValue(Class<?> type) {
            return new Access(new Channel(type, "LeftWheelRot"), new Channel(type, "RightWheelRot"),
                    new Channel(type, "PropellerRot"));
        }
    };

    public static VehicleMotion capture(Entity entity) {
        Access a = METHODS.get(entity.getClass());
        return new VehicleMotion(a.left.read(entity), a.right.read(entity), a.rotor.read(entity));
    }

    public void apply(Entity entity, boolean wheels, boolean propeller) {
        Access a = METHODS.get(entity.getClass());
        if (wheels) {
            a.left.write(entity, left);
            a.right.write(entity, right);
        }
        if (propeller) a.rotor.write(entity, rotor);
    }

    public VehicleMotion interpolate(VehicleMotion next, float alpha) {
        return new VehicleMotion(left + alpha * (next.left - left), right + alpha * (next.right - right),
                rotor + alpha * (next.rotor - rotor));
    }

    // Detached render entities do not tick, so their engine may not have been initialized.
    private record Engine(Method info, Method data, Method scale) {}
    private static final ClassValue<Engine> ENGINE = new ClassValue<>() {
        protected Engine computeValue(Class<?> type) {
            return new Engine(Channel.find(type, "getEngineInfo"), Channel.find(type, "computed"),
                    Channel.find(type, "getWheelRotSpeed"));
        }
    };

    public static float wheelSpeed(Object entity) {
        try {
            Engine methods = ENGINE.get(entity.getClass());
            Object live = methods.info == null ? null : methods.info.invoke(entity);
            if (live != null) {
                Method scale = ENGINE.get(live.getClass()).scale;
                if (scale != null && scale.invoke(live) instanceof Number value && Float.isFinite(value.floatValue()))
                    return value.floatValue();
            }
            Object data = methods.data == null ? null : methods.data.invoke(entity);
            if (data != null) {
                Method info = ENGINE.get(data.getClass()).info;
                if (info != null && info.invoke(data) instanceof JsonObject json && json.has("WheelRotSpeed")) {
                    float speed = json.get("WheelRotSpeed").getAsFloat();
                    if (Float.isFinite(speed)) return speed;
                }
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {}
        return 1;
    }

    public static float wheelDelta(Vec3 delta, float yaw, float speed) {
        // The native wheel engine subtracts forward travel. The model scales the resulting angle.
        return -travel(delta, yaw) * speed;
    }

    // Approximate signed rolling distance for command-driven vehicles with no wheel input.
    public static float travel(Vec3 delta, float yaw) {
        if (delta.lengthSqr() > 16 * 16) return 0;
        double angle = Math.toRadians(yaw);
        return (float)(delta.z * Math.cos(angle) - delta.x * Math.sin(angle));
    }
}
