package dev.xantha.vss.networking.payloads;

import dev.xantha.vss.common.processing.LodByteCompression;
import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload.Point;
import io.netty.buffer.Unpooled;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** Sparse preview grid. Missing slots remain local; never grants real LOD coverage. */
public record TerrainBatchS2CPayload(ResourceLocation dimension, int x, int z, int step, int method,
                                    int rawSize, byte[] body) implements CustomPacketPayload {
    public static final Type<TerrainBatchS2CPayload> TYPE = VSSPayloadCodecs.type("terrain_batch_v2");
    public static final StreamCodec<RegistryFriendlyByteBuf, TerrainBatchS2CPayload> STREAM_CODEC =
            VSSPayloadCodecs.codec(TerrainBatchS2CPayload::encode, TerrainBatchS2CPayload::decode);
    private static final int MAX_BYTES = 18432;

    public TerrainBatchS2CPayload {
        TerrainDemandC2SPayload.validateGrid(dimension, x, z, step);
        if (method < 0 || method > 1 || rawSize <= 0 || rawSize > MAX_BYTES || body.length == 0
                || (method == 0 ? rawSize != body.length : body.length >= rawSize))
            throw new IllegalArgumentException("Invalid terrain batch");
        body = body.clone();
    }
    @Override public byte[] body() { return body.clone(); }
    @Override public Type<TerrainBatchS2CPayload> type() { return TYPE; }
    public int wireBudget() { return 80 + dimension.toString().length() + body.length; }

    public static TerrainBatchS2CPayload pack(ResourceLocation dimension, int x, int z, int step, List<Point> points) {
        if (points.isEmpty() || points.size() > 64) throw new IllegalArgumentException("Invalid point count");
        Point[] slots = new Point[64];
        var palette = new ArrayList<ResourceLocation>();
        long mask = 0;
        for (Point p : points) {
            if (slots[p.slot()] != null) throw new IllegalArgumentException("Duplicate sample");
            slots[p.slot()] = p;
            mask |= 1L << p.slot();
            if (!palette.contains(p.biome())) palette.add(p.biome());
            if (p.block() != null && !palette.contains(p.block())) palette.add(p.block());
        }
        var b = new FriendlyByteBuf(Unpooled.buffer(512, MAX_BYTES));
        try {
            b.writeLong(mask).writeByte(palette.size());
            for (var id : palette) b.writeUtf(id.toString(), 128);
            int last = 0;
            for (Point p : slots) {
                if (p == null) continue;
                int delta = p.floor() - last;
                last = p.floor();
                b.writeVarInt((delta << 1) ^ (delta >> 31));
                b.writeVarInt(((p.liquidY() - last) << 2) | p.fluid());
                b.writeByte(palette.indexOf(p.biome())).writeByte(1 + palette.indexOf(p.block()));
            }
            byte[] raw = new byte[b.readableBytes()];
            b.readBytes(raw);
            var encoded = LodByteCompression.compressForNetwork(raw, false);
            return new TerrainBatchS2CPayload(dimension, x, z, step, encoded.method(), raw.length, encoded.bytes());
        } finally { b.release(); }
    }

    public List<Point> unpack() throws IOException {
        var b = new FriendlyByteBuf(Unpooled.wrappedBuffer(LodByteCompression.decompress(body, method, rawSize, MAX_BYTES)));
        try {
            long mask = b.readLong();
            int size = b.readUnsignedByte();
            if (size == 0 || size > Long.bitCount(mask) * 2) throw new IOException("Invalid palette size");
            var palette = new ResourceLocation[size];
            for (int i = 0; i < size; i++) palette[i] = ResourceLocation.parse(b.readUtf(128));
            var points = new ArrayList<Point>(Long.bitCount(mask));
            int floor = 0;
            for (; mask != 0; mask &= mask - 1) {
                int delta = b.readVarInt(), water = b.readVarInt();
                if (delta < 0 || delta > 8192 || water < 0 || water > 16386) throw new IOException("Invalid heights");
                floor += (delta >>> 1) ^ -(delta & 1);
                int biome = b.readUnsignedByte(), block = b.readUnsignedByte();
                points.add(new Point(Long.numberOfTrailingZeros(mask), floor, floor + (water >>> 2), water & 3,
                        block == 0 ? null : palette[block - 1], palette[biome]));
            }
            if (b.isReadable()) throw new IOException("Trailing terrain data");
            return points;
        } catch (RuntimeException bad) {
            throw new IOException("Malformed terrain batch", bad);
        } finally { b.release(); }
    }

    public static void encode(TerrainBatchS2CPayload p, FriendlyByteBuf b) {
        b.writeResourceLocation(p.dimension);
        b.writeInt(p.x).writeInt(p.z).writeByte(p.step).writeByte(p.method).writeShort(p.rawSize);
        b.writeByteArray(p.body);
    }
    public static TerrainBatchS2CPayload decode(FriendlyByteBuf b) {
        return new TerrainBatchS2CPayload(b.readResourceLocation(), b.readInt(), b.readInt(), b.readUnsignedByte(),
                b.readUnsignedByte(), b.readUnsignedShort(), b.readByteArray(MAX_BYTES));
    }
}
