package dev.xantha.vss.networking.client;

import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.dynamic.DynamicFrame;
import dev.xantha.vss.networking.dynamic.VehicleMotion;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.UUID;
import java.util.WeakHashMap;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

/** Near-vehicle corrections only touch the renderer's per-draw variables, never the live entity. */
public final class WarfareAnimation {
    private WarfareAnimation() {}

    private static final Map<Entity, State> STATES = new WeakHashMap<>();

    static void reset() { STATES.clear(); }

    // EntityCulling's basicTick skips VehicleEntity.handleClientSync. An off-screen
    // empty vehicle then cannot interpolate back into view. Keep render culling intact.
    private static final java.util.Set<Object> ADDED = new java.util.HashSet<>();
    private static java.util.Set<Object> tickWhitelist;

    @SuppressWarnings("unchecked")
    static void keepTicking(Object type) {
        try {
            if (tickWhitelist == null) {
                Class<?> mod = Class.forName("dev.tr7zw.entityculling.EntityCullingModBase");
                Object instance = mod.getField("instance").get(null);
                if (instance == null || !(mod.getField("tickCullWhitelists").get(instance) instanceof java.util.Set<?> set))
                    return;
                tickWhitelist = (java.util.Set<Object>)set;
            }
            if (tickWhitelist.add(type)) ADDED.add(type);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError absent) { }
    }

    static void releaseTicking() {
        try {
            if (tickWhitelist != null) ADDED.forEach(tickWhitelist::remove);
        } catch (RuntimeException ignored) { }
        ADDED.clear();
        tickWhitelist = null;
    }

    static final class State {
        final UUID key;
        Vec3 last;
        float speed = Float.NaN, rolling, left, right;
        float fromYaw, fromPitch, yaw, pitch;
        long received, duration;
        boolean hasPose;

        State(UUID key) { this.key = key; }

        float alpha(long now) {
            return duration == 0 ? 1 : Mth.clamp((float)(now - received) / duration, 0, 1);
        }

        void pose(float nextYaw, float nextPitch, long now, boolean interpolate) {
            float a = alpha(now);
            fromYaw = hasPose ? Mth.rotLerp(a, fromYaw, yaw) : nextYaw;
            fromPitch = hasPose ? Mth.rotLerp(a, fromPitch, pitch) : nextPitch;
            duration = hasPose && interpolate ? Math.min(100_000_000L, now - received) : 0;
            yaw = nextYaw;
            pitch = nextPitch;
            received = now;
            hasPose = true;
        }

        void wheels(Vec3 position, float heading, float nativeLeft, float nativeRight) {
            if (last != null && left == nativeLeft && right == nativeRight)
                rolling += VehicleMotion.wheelDelta(position.subtract(last), heading, speed);
            else rolling = 0;
            last = position;
            left = nativeLeft;
            right = nativeRight;
        }
    }

    private static State state(Entity e) {
        State state = STATES.get(e);
        if (state == null || !state.key.equals(e.getUUID())) {
            state = new State(e.getUUID());
            STATES.put(e, state);
        }
        return state;
    }

    static void turret(ClientLevel level, DynamicFrame.Item item, long now, boolean interpolate) {
        Entity e = level.getEntity(item.id());
        if (e != null && e.getUUID().equals(item.key()) && !e.isVehicle() && !e.isRemoved())
            state(e).pose(item.turret(), item.barrel(), now, interpolate);
    }

    private record Renderer(Method left, Method right, Method setLeft, Method setRight,
                            Method setYaw, Method setPitch) {}
    private static final ClassValue<Renderer> RENDERERS = new ClassValue<>() {
        protected Renderer computeValue(Class<?> c) {
            return new Renderer(find(c, "getLeftWheelRot"), find(c, "getRightWheelRot"),
                    find(c, "setLeftWheelRot", float.class), find(c, "setRightWheelRot", float.class),
                    find(c, "setTurretYRot", float.class), find(c, "setTurretXRot", float.class));
        }
    };

    private static Method find(Class<?> c, String name, Class<?>... args) {
        try { return c.getMethod(name, args); }
        catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) { return null; }
    }

    public static void render(Object renderer, Object vehicle, float partial) {
        if (!(vehicle instanceof Entity e) || !VSSClientConfig.CONFIG.farDynamicRendering
                || !(e.level() instanceof ClientLevel level) || level.getEntity(e.getId()) != e) return;
        if (e.isVehicle() || e.isRemoved()) {
            STATES.remove(e);
            return;
        }
        State s = state(e);
        Renderer r = RENDERERS.get(renderer.getClass());
        try {
            if (s.hasPose && r.setYaw != null && r.setPitch != null) {
                long now = System.nanoTime();
                if (now - s.received > 5_000_000_000L) s.hasPose = false;
                else {
                    float a = s.alpha(now);
                    r.setYaw.invoke(renderer, Mth.rotLerp(a, s.fromYaw, s.yaw));
                    r.setPitch.invoke(renderer, Mth.rotLerp(a, s.fromPitch, s.pitch));
                }
            }
            if (r.left == null || r.right == null || r.setLeft == null || r.setRight == null) return;
            if (Float.isNaN(s.speed)) s.speed = VehicleMotion.wheelSpeed(e);
            s.wheels(e.getPosition(partial), e.getYRot(), (float)r.left.invoke(renderer), (float)r.right.invoke(renderer));
            if (s.rolling != 0) {
                r.setLeft.invoke(renderer, s.left + s.rolling);
                r.setRight.invoke(renderer, s.right + s.rolling);
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {}
    }

    private static final ClassValue<Method> BONES = new ClassValue<>() {
        protected Method computeValue(Class<?> c) { return find(c, "getBone", String.class); }
    };

    public static Object rotorBone(Object model, String name) {
        return rotorBone(model, name, VSSClientConfig.CONFIG.farDynamicRendering);
    }

    static Object rotorBone(Object model, String name, boolean enabled) {
        Method get = BONES.get(model.getClass());
        if (get == null) return null;
        try {
            Object original = get.invoke(model, name);
            if (original != null || !enabled) return original;
            if ("move_propeller".equals(name) || "move_tailPropeller".equals(name))
                return get.invoke(model, name.substring(5));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {}
        return null;
    }
}
