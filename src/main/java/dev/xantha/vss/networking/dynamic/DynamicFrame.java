package dev.xantha.vss.networking.dynamic;

import dev.xantha.vss.common.VSSConstants;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.phys.Vec3;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/** Per-viewer deltas. No NBT, arbitrary class names, or entity spawn instructions. */
public record DynamicFrame(ResourceLocation dimension, int flags, List<Item> items) implements CustomPacketPayload {
    public static final Type<DynamicFrame> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath(VSSConstants.MOD_ID, "dynamic"));
    public static final StreamCodec<RegistryFriendlyByteBuf, DynamicFrame> CODEC =
            StreamCodec.ofMember(DynamicFrame::encode, DynamicFrame::decode);
    @Override public Type<DynamicFrame> type() { return TYPE; }

    public static final int BLAST = 1, VEHICLE = 2, SHELL = 3, MISSILE = 4, SHIP = 5, REMOVE = 6, MOTION = 7, LOCAL_TURRET = 8;
    public static final int REUSE = 512, SABLE_DETAIL = 1024;
    public static final int MAX_ITEMS = 512, MAX_BYTES = 49152;

    public record Section(int x, int y, int z, int[] cells, SableDetail.Mesh mesh) {
        public Section(int x, int y, int z, int[] cells) { this(x, y, z, cells, null); }
        public Section coarse() { return mesh == null ? this : new Section(x, y, z, cells); }
    }
    public record Ship(Vec3 pivot, Vec3 scale, float qx, float qy, float qz, float qw, Section patch,
                       SableDetail.Motion parts) {
        public Ship(Vec3 pivot, Vec3 scale, float qx, float qy, float qz, float qw, Section patch) {
            this(pivot, scale, qx, qy, qz, qw, patch, SableDetail.Motion.EMPTY);
        }
    }
    public record Item(int kind, UUID key, int id, ResourceLocation type, Vec3 position,
                       float yaw, float pitch, float roll, float turret, float barrel, Ship ship, VehicleMotion motion) {
        public Item(int kind, UUID key, int id, ResourceLocation type, Vec3 position,
                    float yaw, float pitch, float roll, float turret, float barrel, Ship ship) {
            this(kind, key, id, type, position, yaw, pitch, roll, turret, barrel, ship, null);
        }
        public static Item motion(UUID key, VehicleMotion angles) {
            return new Item(MOTION, key, 0, null, Vec3.ZERO, 0, 0, 0, 0, 0, null, angles);
        }
        public static Item localTurret(UUID key, int id, float yaw, float pitch) {
            return new Item(LOCAL_TURRET, key, id, null, Vec3.ZERO, 0, 0, 0, yaw, pitch, null);
        }
        public int cost() {
            if (kind == LOCAL_TURRET) return 29;
            if (kind == MOTION) return 29;
            return 80 + (type == null ? 0 : type.toString().length()) + (ship == null ? 0 :
                    84 + ship.parts.cost() + (ship.patch == null ? 0 : 4 * ship.patch.cells.length
                    + (ship.patch.mesh == null ? 0 : ship.patch.mesh.cost())));
        }
    }

    public static void encode(DynamicFrame frame, FriendlyByteBuf b) {
        b.writeResourceLocation(frame.dimension);
        b.writeVarInt(frame.flags);
        b.writeVarInt(frame.items.size());
        for (Item i : frame.items) {
            b.writeByte(i.kind);
            b.writeUUID(i.key);
            if (i.kind == REMOVE) continue;
            if (i.kind == LOCAL_TURRET) {
                b.writeInt(i.id).writeFloat(i.turret).writeFloat(i.barrel);
                continue;
            }
            if (i.kind == MOTION) {
                b.writeFloat(i.motion.left()).writeFloat(i.motion.right()).writeFloat(i.motion.rotor());
                continue;
            }
            b.writeInt(i.id);
            if (i.kind == VEHICLE) b.writeResourceLocation(i.type);
            vector(b, i.position);
            b.writeFloat(i.yaw).writeFloat(i.pitch).writeFloat(i.roll).writeFloat(i.turret).writeFloat(i.barrel);
            if (i.kind == SHIP) {
                Ship s = i.ship;
                vector(b, s.pivot);
                vector(b, s.scale);
                b.writeFloat(s.qx).writeFloat(s.qy).writeFloat(s.qz).writeFloat(s.qw);
                Section p = s.patch;
                b.writeBoolean(p != null);
                if (p != null) {
                    b.writeInt(p.x).writeInt(p.y).writeInt(p.z);
                    b.writeVarInt(p.cells.length);
                    for (int color : p.cells) b.writeInt(color);
                }
                if ((frame.flags & SABLE_DETAIL) != 0) SableDetail.write(b, s.parts, p == null ? null : p.mesh);
            }
        }
    }

    public static DynamicFrame decode(FriendlyByteBuf b) {
        if (b.readableBytes() > MAX_BYTES) throw new IllegalArgumentException("dynamic frame size");
        ResourceLocation dimension = b.readResourceLocation();
        int flags = bounded(b.readVarInt(), SABLE_DETAIL | REUSE | 511);
        int count = bounded(b.readVarInt(), MAX_ITEMS);
        List<Item> items = new ArrayList<>(count);
        for (int j = 0; j < count; j++) {
            int kind = bounded(b.readUnsignedByte(), (flags & REUSE) != 0 ? LOCAL_TURRET : REMOVE);
            if (kind == 0) throw new IllegalArgumentException("dynamic kind");
            UUID key = b.readUUID();
            if (kind == REMOVE) {
                items.add(new Item(kind, key, 0, null, Vec3.ZERO, 0, 0, 0, 0, 0, null));
                continue;
            }
            if (kind == LOCAL_TURRET) {
                items.add(Item.localTurret(key, b.readInt(), number(b), number(b)));
                continue;
            }
            if (kind == MOTION) {
                items.add(Item.motion(key, new VehicleMotion(number(b), number(b), number(b))));
                continue;
            }
            int id = b.readInt();
            ResourceLocation type = kind == VEHICLE ? b.readResourceLocation() : null;
            Vec3 pos = vector(b);
            float yaw = number(b), pitch = number(b), roll = number(b), turret = number(b), barrel = number(b);
            Ship ship = null;
            if (kind == SHIP) {
                Vec3 pivot = vector(b), scale = vector(b);
                float x = number(b), y = number(b), z = number(b), w = number(b);
                Section patch = null;
                if (b.readBoolean()) {
                    int sx = b.readInt(), sy = b.readInt(), sz = b.readInt();
                    int[] cells = new int[bounded(b.readVarInt(), 512)];
                    for (int i = 0; i < cells.length; i++) cells[i] = b.readInt();
                    patch = new Section(sx, sy, sz, cells);
                }
                SableDetail.Motion parts = SableDetail.Motion.EMPTY;
                if ((flags & SABLE_DETAIL) != 0) {
                    parts = SableDetail.readMotion(b);
                    SableDetail.Mesh mesh = SableDetail.readMesh(b);
                    if (mesh != null) {
                        if (patch == null || patch.cells.length == 0) throw new IllegalArgumentException("orphan Sable detail");
                        patch = new Section(patch.x, patch.y, patch.z, patch.cells, mesh);
                    }
                }
                ship = new Ship(pivot, scale, x, y, z, w, patch, parts);
            }
            items.add(new Item(kind, key, id, type, pos, yaw, pitch, roll, turret, barrel, ship));
        }
        return new DynamicFrame(dimension, flags, items);
    }

    private static int bounded(int value, int limit) {
        if (value < 0 || value > limit) throw new IllegalArgumentException("dynamic count");
        return value;
    }

    private static float number(FriendlyByteBuf b) {
        float f = b.readFloat();
        if (!Float.isFinite(f)) throw new IllegalArgumentException("nonfinite dynamic field");
        return f;
    }

    private static void vector(FriendlyByteBuf b, Vec3 v) {
        b.writeDouble(v.x).writeDouble(v.y).writeDouble(v.z);
    }

    private static Vec3 vector(FriendlyByteBuf b) {
        Vec3 v = new Vec3(b.readDouble(), b.readDouble(), b.readDouble());
        if (!Double.isFinite(v.lengthSqr())) throw new IllegalArgumentException("nonfinite position");
        return v;
    }
}
