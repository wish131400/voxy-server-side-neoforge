package dev.xantha.vss.networking.dynamic;

import static dev.xantha.vss.networking.dynamic.SableDetail.*;
import java.lang.invoke.*;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate.StructureBlockInfo;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;

/** Read-only, server-thread view of the mechanics attached to a loaded Sable plot. */
final class AeronauticsSnapshot {
    private static final MethodHandles.Lookup LOOKUP = MethodHandles.publicLookup();
    private static final VehicleLookup VEHICLE = vehicleLookup();

    record VehicleLookup(MethodHandle lookup, boolean bySeat) {
        static VehicleLookup bind(Object helper, Class<?> sub) throws ReflectiveOperationException {
            try {
                return new VehicleLookup(getter(helper.getClass(), "getVehicleSubLevel", sub, Entity.class)
                        .bindTo(helper), false);
            } catch (NoSuchMethodException legacy) {
                // Older Sable exposes only getContaining. The seat is in plot space, the rider is not.
                return new VehicleLookup(getter(helper.getClass(), "getContaining", sub, Entity.class)
                        .bindTo(helper), true);
            }
        }

        Object ship(Entity rider) throws Throwable {
            Entity target = bySeat ? rider.getVehicle() : rider;
            return target == null ? null : lookup.invoke(target);
        }
    }

    private static VehicleLookup vehicleLookup() {
        try {
            Class<?> sable = Class.forName("dev.ryanhcode.sable.Sable", false, AeronauticsSnapshot.class.getClassLoader());
            var field = sable.getField("HELPER");
            Class<?> sub = Class.forName("dev.ryanhcode.sable.sublevel.SubLevel", false, sable.getClassLoader());
            return VehicleLookup.bind(field.get(null), sub);
        } catch (ReflectiveOperationException | LinkageError | RuntimeException absent) { return null; }
    }

    static Map<Object, List<Rider>> riders(ServerLevel level) {
        if (VEHICLE == null || !dev.xantha.vss.config.VSSServerConfig.CONFIG.farPlayerSyncEnabled) return Map.of();
        var result = new IdentityHashMap<Object, List<Rider>>();
        for (var player : level.players()) {
            if (!player.isPassenger() || player.isSpectator() || player.isInvisible()) continue;
            try {
                Object ship = VEHICLE.ship(player);
                if (ship == null) continue;
                var list = result.computeIfAbsent(ship, k -> new ArrayList<>());
                if (list.size() < MAX_RIDERS) list.add(new Rider(player.getUUID(), player.position()));
            } catch (Throwable e) { propagateFatal(e); }
        }
        return result;
    }

    // Exact descriptors avoid resolving client-only signatures when running a dedicated server.
    private static Class<?> type(String name) throws ClassNotFoundException {
        return Class.forName(name, false, AeronauticsSnapshot.class.getClassLoader());
    }
    private static MethodHandle getter(Class<?> c, String name, Class<?> result, Class<?>... args)
            throws ReflectiveOperationException {
        return LOOKUP.findVirtual(c, name, MethodType.methodType(result, args));
    }
    private record Access(Kind kind, MethodHandle angle, MethodHandle speed, MethodHandle moved,
                          MethodHandle stalled, MethodHandle contraption, MethodHandle blocks, MethodHandle tilt) {}
    private static final ClassValue<Optional<Access>> ACCESS = new ClassValue<>() {
        protected Optional<Access> computeValue(Class<?> c) {
            try {
                String root = "com.simibubi.create.content.contraptions.";
                if (inherits(c, root + "bearing.MechanicalBearingBlockEntity")) {
                    Class<?> entity = type(root + "ControlledContraptionEntity");
                    Class<?> contraption = type(root + "Contraption");
                    MethodHandle tilt = null;
                    try {
                        tilt = LOOKUP.findGetter(type("dev.eriksonn.aeronautics.content.blocks.propeller.bearing.contraption.PropellerBearingContraptionEntity"),
                                "tiltQuat", Quaternionf.class);
                    } catch (ReflectiveOperationException | LinkageError ignored) {}
                    return Optional.of(new Access(Kind.BEARING, getter(entity, "getAngle", float.class, float.class),
                            getter(c, "getAngularSpeed", float.class), getter(c, "getMovedContraption", entity),
                            getter(entity, "isStalled", boolean.class), getter(entity, "getContraption", contraption),
                            getter(contraption, "getBlocks", Map.class), tilt));
                }
                if (inherits(c, "dev.eriksonn.aeronautics.content.blocks.propeller.small.BasePropellerBlockEntity")) {
                    return Optional.of(new Access(Kind.PROPELLER, getter(c, "getAngle", float.class),
                            LOOKUP.findGetter(c, "rotationSpeed", float.class), null, null, null, null, null));
                }
                if (inherits(c, "com.simibubi.create.content.kinetics.base.KineticBlockEntity")) {
                    return Optional.of(new Access(Kind.SHAFT, null, getter(c, "getSpeed", float.class),
                            null, null, null, null, null));
                }
            } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {}
            return Optional.empty();
        }
    };
    private static boolean inherits(Class<?> c, String name) {
        for (; c != null; c = c.getSuperclass()) if (name.equals(c.getName())) return true;
        return false;
    }
    private static void propagateFatal(Throwable t) {
        if (t instanceof Error error && !(error instanceof LinkageError)) throw error;
    }

    // The cache can outlive a plot's loaded chunks between refreshes.
    record Drive(java.lang.ref.WeakReference<BlockEntity> target, Access access) {
        Spin sample(long tick) {
            BlockEntity source = target.get();
            if (source == null || source.isRemoved()) return null;
            try {
                var p = source.getBlockPos();
                var a = access;
                float speed = (float)a.speed.invoke(source);
                float angle;
                Quaternionf tilt = new Quaternionf();
                if (a.kind == Kind.BEARING) {
                    Object moved = a.moved.invoke(source);
                    if (moved == null || ((Entity)moved).isRemoved()) return null;
                    angle = (float)a.angle.invoke(moved, 1f);
                    if ((boolean)a.stalled.invoke(moved)) speed = 0;
                    if (a.tilt != null && a.tilt.type().parameterType(0).isInstance(moved)) {
                        Quaternionf q = (Quaternionf)a.tilt.invoke(moved);
                        if (q != null && q.isFinite() && q.lengthSquared() > .001f) tilt.set(q).normalize();
                    }
                } else if (a.kind == Kind.PROPELLER) {
                    angle = (float)a.angle.invoke(source);
                } else {
                    speed *= .3f; // Create reports RPM. One game tick is 1/1200 minute.
                    angle = (float)((tick * (double)speed) % 360);
                }
                if (!Float.isFinite(angle) || !Float.isFinite(speed) || Math.abs(speed) > 3600) return null;
                return new Spin(p, angle % 360, speed, tilt.x, tilt.y, tilt.z, tilt.w);
            } catch (Throwable e) { propagateFatal(e); return null; }
        }
    }

    static final class Builder {
        final List<Drive> drives = new ArrayList<>();
        private final Map<BlockState, Integer> indices = new IdentityHashMap<>();
        private final List<Material> palette = new ArrayList<>();
        private final List<Group> groups = new ArrayList<>();
        private final List<Piece> body = new ArrayList<>();
        private boolean overflow;
        private int count;

        private Piece piece(int x, int y, int z, BlockState state) {
            int id = indices.computeIfAbsent(state, key -> {
                Material m = Material.of(key);
                if (m.variant() < 0 || m.variant() > 65535 || m.block().toString().length() > 256) overflow = true;
                palette.add(m);
                return palette.size() - 1;
            });
            if (++count > MAX_BLOCKS || id >= 255 || (byte)x != x || (byte)y != y || (byte)z != z) overflow = true;
            return new Piece(x, y, z, id);
        }

        void add(int x, int y, int z, BlockState state, BlockEntity be) {
            if (overflow) return;
            Piece fixed = piece(x, y, z, state);
            if (be != null && !be.isRemoved() && drives.size() < MAX_PARTS) {
                Access a = ACCESS.get(be.getClass()).orElse(null);
                if (a != null) {
                    try {
                        if (attach(be, a, fixed, state)) {
                            drives.add(new Drive(new java.lang.ref.WeakReference<>(be), a));
                            if (a.kind == Kind.SHAFT) return;
                        }
                    } catch (Throwable e) { propagateFatal(e); }
                }
            }
            body.add(fixed);
        }

        private boolean attach(BlockEntity be, Access a, Piece fixed, BlockState state) throws Throwable {
            BlockPos key = be.getBlockPos();
            if (a.kind == Kind.SHAFT) {
                var id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
                if (!id.getNamespace().equals("create") || !switch (id.getPath()) {
                    case "shaft", "cogwheel", "large_cogwheel" -> true;
                    default -> false;
                } || !state.hasProperty(BlockStateProperties.AXIS)) return false;
                Direction axis = Direction.fromAxisAndDirection(state.getValue(BlockStateProperties.AXIS), Direction.AxisDirection.POSITIVE);
                groups.add(new Group(a.kind, key, axis, List.of(new Piece(0, 0, 0, fixed.material()))));
                return true;
            }
            if (!state.hasProperty(BlockStateProperties.FACING)) return false;
            Direction facing = state.getValue(BlockStateProperties.FACING);
            if (a.kind == Kind.PROPELLER) {
                groups.add(new Group(a.kind, key, facing, List.of(new Piece(0, 0, 0, fixed.material()))));
                return true;
            }
            Object moved = a.moved.invoke(be);
            if (moved == null || ((Entity)moved).isRemoved()) return false;
            Object contraption = a.contraption.invoke(moved);
            if (contraption == null) return false;
            Map<?, ?> blocks = (Map<?, ?>)a.blocks.invoke(contraption);
            if (blocks.isEmpty() || blocks.size() > MAX_BLOCKS - count) return false;
            var pieces = new ArrayList<Piece>(blocks.size());
            for (var entry : blocks.entrySet()) {
                if (!(entry.getKey() instanceof BlockPos p) || !(entry.getValue() instanceof StructureBlockInfo info)) return false;
                if (!info.state().isAir()) pieces.add(piece(p.getX(), p.getY(), p.getZ(), info.state()));
            }
            if (pieces.isEmpty()) return false;
            groups.add(new Group(a.kind, key, facing, pieces));
            return true;
        }

        Mesh finish(int maxBytes) {
            if (overflow || count == 0) return null;
            if (!body.isEmpty()) groups.add(new Group(Kind.BODY, BlockPos.ZERO, Direction.UP, body));
            Mesh mesh = new Mesh(palette, groups);
            return mesh.cost() <= maxBytes ? mesh : null;
        }
    }
}
