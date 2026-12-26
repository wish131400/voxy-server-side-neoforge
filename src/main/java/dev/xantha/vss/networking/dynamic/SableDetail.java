package dev.xantha.vss.networking.dynamic;

import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;

/** Extra visual data negotiated independently of the legacy 2x2x2 Sable snapshot. */
public final class SableDetail {
    private SableDetail() {}
    public static final int MAX_PARTS = 32, MAX_RIDERS = 16, MAX_BLOCKS = 768;
    static final int MAX_DETAIL_BYTES = 3400;
    static final int DETAIL_RANGE = 768;
    static boolean withinRange(double distanceSquared, boolean detailed) {
        int range = detailed ? DETAIL_RANGE + 64 : DETAIL_RANGE;
        return distanceSquared <= range * range;
    }

    // Palette ordinals are local to the named block, never global registry numbers.
    public record Material(ResourceLocation block, int variant) {
        static Material of(BlockState state) {
            var block = state.getBlock();
            return new Material(BuiltInRegistries.BLOCK.getKey(block),
                    block.getStateDefinition().getPossibleStates().indexOf(state));
        }
        public BlockState resolve() {
            var blockType = BuiltInRegistries.BLOCK.getOptional(block).orElse(null);
            if (blockType == null) return null;
            var variants = blockType.getStateDefinition().getPossibleStates();
            return variant >= 0 && variant < variants.size() ? variants.get(variant) : null;
        }
    }

    // Coordinates relative to section origin, or relative to a bearing's first attached block.
    public record Piece(int x, int y, int z, int material) {}
    public enum Kind { BODY, BEARING, PROPELLER, SHAFT }
    public record Group(Kind kind, BlockPos controller, Direction facing, List<Piece> pieces) {}
    public record Mesh(List<Material> palette, List<Group> groups) {
        public int cost() {
            int bytes = 4;
            for (Material m : palette) bytes += 10 + m.block.toString().length();
            for (Group g : groups) bytes += 16 + 4 * g.pieces.size();
            return bytes;
        }

        public int blocks() {
            int blocks = 0;
            for (Group g : groups) blocks += g.pieces.size();
            return blocks;
        }
    }

    public record Spin(BlockPos controller, float angle, float degreesPerTick, float x, float y, float z, float w) {
        public float at(long elapsedNanos) {
            // Extrapolation stops if the server stops refreshing the assembly.
            double ticks = Math.clamp(elapsedNanos * 2e-8, 0, 12);
            return (float)((angle + ticks * degreesPerTick) % 360);
        }
        public Quaternionf tilt() { return new Quaternionf(x, y, z, w).normalize(); }
    }
    public record Rider(UUID id, Vec3 offset) {}
    public record Motion(List<Spin> spins, List<Rider> riders) {
        public static final Motion EMPTY = new Motion(List.of(), List.of());
        public int cost() { return 2 + spins.size() * 36 + riders.size() * 28; }
    }

    static void write(FriendlyByteBuf b, Motion motion, Mesh mesh) {
        b.writeByte(motion.spins.size());
        for (Spin s : motion.spins) {
            position(b, s.controller);
            b.writeFloat(s.angle).writeFloat(s.degreesPerTick);
            b.writeFloat(s.x).writeFloat(s.y).writeFloat(s.z).writeFloat(s.w);
        }
        b.writeByte(motion.riders.size());
        for (Rider r : motion.riders) {
            b.writeUUID(r.id);
            b.writeFloat((float)r.offset.x).writeFloat((float)r.offset.y).writeFloat((float)r.offset.z);
        }
        b.writeBoolean(mesh != null);
        if (mesh == null) return;
        b.writeByte(mesh.palette.size());
        for (Material m : mesh.palette) {
            b.writeUtf(m.block.toString(), 256);
            b.writeVarInt(m.variant);
        }
        b.writeByte(mesh.groups.size());
        for (Group g : mesh.groups) {
            b.writeByte(g.kind.ordinal());
            position(b, g.controller);
            b.writeByte(g.facing.get3DDataValue());
            b.writeShort(g.pieces.size());
            for (Piece p : g.pieces) b.writeByte(p.x).writeByte(p.y).writeByte(p.z).writeByte(p.material);
        }
    }

    static Motion readMotion(FriendlyByteBuf b) {
        int n = check(b.readUnsignedByte(), MAX_PARTS);
        List<Spin> spins = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            BlockPos controller = position(b);
            float angle = finite(b), speed = finite(b);
            float x = finite(b), y = finite(b), z = finite(b), w = finite(b);
            float norm = x*x + y*y + z*z + w*w;
            if (norm < .5f || norm > 1.5f || Math.abs(speed) > 3600) throw new IllegalArgumentException("Sable rotation");
            spins.add(new Spin(controller, angle, speed, x, y, z, w));
        }
        int count = check(b.readUnsignedByte(), MAX_RIDERS);
        if (count == 0 && n == 0) return Motion.EMPTY;
        List<Rider> riders = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            UUID id = b.readUUID();
            Vec3 offset = new Vec3(finite(b), finite(b), finite(b));
            if (offset.lengthSqr() > 2048 * 2048) throw new IllegalArgumentException("Sable seat offset");
            riders.add(new Rider(id, offset));
        }
        return new Motion(spins, riders);
    }

    static Mesh readMesh(FriendlyByteBuf b) {
        if (!b.readBoolean()) return null;
        int start = b.readerIndex();
        int materials = b.readUnsignedByte();
        List<Material> palette = new ArrayList<>(materials);
        for (int i = 0; i < materials; i++) {
            palette.add(new Material(ResourceLocation.parse(b.readUtf(256)), check(b.readVarInt(), 65535)));
        }
        int n = check(b.readUnsignedByte(), MAX_PARTS + 1);
        List<Group> groups = new ArrayList<>(n);
        int remaining = MAX_BLOCKS;
        for (int i = 0; i < n; i++) {
            Kind kind = Kind.values()[check(b.readUnsignedByte(), Kind.values().length - 1)];
            BlockPos controller = position(b);
            Direction dir = Direction.from3DDataValue(check(b.readUnsignedByte(), 5));
            int count = check(b.readUnsignedShort(), remaining);
            remaining -= count;
            List<Piece> pieces = new ArrayList<>(count);
            for (int j = 0; j < count; j++) {
                pieces.add(new Piece(b.readByte(), b.readByte(), b.readByte(), check(b.readUnsignedByte(), materials - 1)));
            }
            groups.add(new Group(kind, controller, dir, pieces));
        }
        check(b.readerIndex() - start, MAX_DETAIL_BYTES);
        return new Mesh(palette, groups);
    }

    // Plot coordinates can lie outside the vanilla packed BlockPos range.
    private static void position(FriendlyByteBuf b, BlockPos pos) {
        b.writeInt(pos.getX()).writeInt(pos.getY()).writeInt(pos.getZ());
    }
    private static BlockPos position(FriendlyByteBuf b) {
        return new BlockPos(b.readInt(), b.readInt(), b.readInt());
    }

    private static int check(int value, int max) {
        if (value < 0 || value > max) throw new IllegalArgumentException("Sable detail bounds");
        return value;
    }
    private static float finite(FriendlyByteBuf b) {
        float f = b.readFloat();
        if (!Float.isFinite(f)) throw new IllegalArgumentException("Sable motion");
        return f;
    }
}
