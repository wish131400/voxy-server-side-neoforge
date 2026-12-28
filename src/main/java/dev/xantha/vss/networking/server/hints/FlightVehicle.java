package dev.xantha.vss.networking.server.hints;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import net.minecraft.world.entity.Entity;

/** Bind only the common server signatures. Sable 1.0 exposes plot-space seat lookup. */
record FlightVehicle(MethodHandle helper, MethodHandle lookup, boolean bySeat, MethodHandle bounds,
                     MethodHandle minX, MethodHandle minY, MethodHandle minZ,
                     MethodHandle maxX, MethodHandle maxY, MethodHandle maxZ) {
    private static final String ROOT = "dev.ryanhcode.sable.";

    private static Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName(ROOT + name, false, FlightVehicle.class.getClassLoader());
    }

    private static MethodHandle axis(Class<?> box, String name) throws ReflectiveOperationException {
        return MethodHandles.publicLookup().findVirtual(box, name, MethodType.methodType(double.class));
    }

    static FlightVehicle bind() {
        try {
            var access = MethodHandles.publicLookup();
            var field = type("Sable").getField("HELPER");
            var sub = type("sublevel.SubLevel");
            var box = type("companion.math.BoundingBox3dc");
            var signature = MethodType.methodType(sub, Entity.class);
            MethodHandle lookup;
            boolean bySeat = false;
            try {
                lookup = access.findVirtual(field.getType(), "getVehicleSubLevel", signature);
            } catch (NoSuchMethodException legacy) {
                lookup = access.findVirtual(field.getType(), "getContaining", signature);
                bySeat = true;
            }
            return new FlightVehicle(access.unreflectGetter(field), lookup, bySeat,
                    access.findVirtual(sub, "boundingBox", MethodType.methodType(box)),
                    axis(box, "minX"), axis(box, "minY"), axis(box, "minZ"),
                    axis(box, "maxX"), axis(box, "maxY"), axis(box, "maxZ"));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    // On older builds a missing terrain chunk immediately unloads the entire ship.
    // Only opt in when Sable can keep occupied ships alive during the handoff.
    private static final class Protection {
        static final MethodHandle enabled = bindProtection();

        static MethodHandle bindProtection() {
            try {
                var field = type("SableConfig").getField("SUB_LEVELS_WITH_PLAYERS_CANNOT_UNLOAD");
                var access = MethodHandles.publicLookup();
                var value = access.findVirtual(field.getType(), "getAsBoolean", MethodType.methodType(boolean.class));
                return MethodHandles.collectArguments(value, 0, access.unreflectGetter(field));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError absent) {
                return null;
            }
        }
    }

    static boolean protectsRiders() throws Throwable {
        return Protection.enabled != null && (boolean)Protection.enabled.invokeExact();
    }

    Object ship(Entity rider) throws Throwable {
        Entity subject = bySeat ? rider.getVehicle() : rider;
        return subject == null ? null : lookup.invoke(helper.invoke(), subject);
    }

    FlightPolicy.Hull hull(Object ship) throws Throwable {
        Object b = bounds.invoke(ship);
        return new FlightPolicy.Hull((double)minX.invoke(b), (double)minY.invoke(b), (double)minZ.invoke(b),
                (double)maxX.invoke(b), (double)maxY.invoke(b), (double)maxZ.invoke(b));
    }
}
