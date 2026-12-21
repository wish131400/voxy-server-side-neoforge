package dev.xantha.vss.networking.payloads;

import dev.xantha.vss.common.processing.LodByteCompression;
import io.netty.buffer.Unpooled;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** Optional v1, one 4-block lattice per chunk. No request id, stamp or real-column ownership. */
public record TerrainHintS2CPayload(ResourceLocation dimension, int cx, int cz, int method,
                                    int rawSize, byte[] body) implements CustomPacketPayload {
    public static final Type<TerrainHintS2CPayload> TYPE = VSSPayloadCodecs.type("terrain_hint_v1");
    public static final StreamCodec<RegistryFriendlyByteBuf, TerrainHintS2CPayload> STREAM_CODEC =
            VSSPayloadCodecs.codec(TerrainHintS2CPayload::encode, TerrainHintS2CPayload::decode);
    private static final int MAX_BYTES = 4096;
    public record Point(int slot, int floor, int liquidY, int fluid, ResourceLocation block, ResourceLocation biome) {
        public Point {
            if (slot < 0 || slot >= 64 || floor < -2048 || liquidY > 2048 || floor > liquidY
                    || fluid < 0 || fluid > 2 || (fluid == 0) != (floor == liquidY) || biome == null)
                throw new IllegalArgumentException("Invalid terrain sample");
        }
    }
    public TerrainHintS2CPayload {
        if (Math.abs((long) cx) >= 1875000 || Math.abs((long) cz) >= 1875000 || method < 0 || method > 1
                || rawSize < 0 || rawSize > MAX_BYTES || body.length > MAX_BYTES
                || (method == 0 ? rawSize != body.length : body.length == 0 || body.length >= rawSize))
            throw new IllegalArgumentException("Invalid terrain hint");
        body = body.clone();
    }
    @Override public byte[] body() { return body.clone(); }
    @Override public Type<TerrainHintS2CPayload> type() { return TYPE; }
    public int wireBudget() { return 80 + dimension.toString().length() + body.length; }
    public static TerrainHintS2CPayload pack(ResourceLocation dim, int x, int z, List<Point> points) {
        var buf = new FriendlyByteBuf(Unpooled.buffer(256, MAX_BYTES));
        try {
            int mask = 0;
            for (Point p : points) {
                if (p.slot >= 16) throw new IllegalArgumentException("Invalid v1 slot");
                if ((mask & 1 << p.slot) != 0) throw new IllegalArgumentException("Duplicate sample");
                mask |= 1 << p.slot;
                buf.writeByte(p.slot).writeShort(p.floor).writeShort(p.liquidY).writeByte(p.fluid);
                buf.writeUtf(p.block == null ? "" : p.block.toString(), 128);
                buf.writeUtf(p.biome.toString(), 128);
            }
            byte[] raw = new byte[buf.readableBytes()];
            buf.readBytes(raw);
            var compressed = LodByteCompression.compressForNetwork(raw, false);
            return new TerrainHintS2CPayload(dim, x, z, compressed.method(), raw.length, compressed.bytes());
        } finally { buf.release(); }
    }
    /** Empty body revokes a preview. A missing slot always means sample locally. */
    public List<Point> unpack() throws IOException {
        if (rawSize == 0) return List.of();
        var buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(LodByteCompression.decompress(body, method, rawSize, MAX_BYTES)));
        try {
            var points = new ArrayList<Point>(16);
            int mask = 0;
            while (buf.isReadable()) {
                int slot = buf.readUnsignedByte(), floor = buf.readShort(), liquid = buf.readShort(), fluid = buf.readUnsignedByte();
                String block = buf.readUtf(128);
                Point p = new Point(slot, floor, liquid, fluid, block.isEmpty() ? null : ResourceLocation.parse(block),
                        ResourceLocation.parse(buf.readUtf(128)));
                if (slot >= 16) throw new IOException("Invalid v1 slot");
                if ((mask & 1 << slot) != 0) throw new IOException("Duplicate terrain hint");
                mask |= 1 << slot;
                points.add(p);
            }
            return points;
        } finally { buf.release(); }
    }
    public static void encode(TerrainHintS2CPayload p, FriendlyByteBuf b) {
        b.writeResourceLocation(p.dimension);
        b.writeInt(p.cx).writeInt(p.cz).writeByte(p.method).writeShort(p.rawSize);
        b.writeByteArray(p.body);
    }
    public static TerrainHintS2CPayload decode(FriendlyByteBuf b) {
        return new TerrainHintS2CPayload(b.readResourceLocation(), b.readInt(), b.readInt(), b.readUnsignedByte(),
                b.readUnsignedShort(), b.readByteArray(MAX_BYTES));
    }
}
