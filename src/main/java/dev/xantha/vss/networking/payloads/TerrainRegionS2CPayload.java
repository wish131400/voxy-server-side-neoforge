package dev.xantha.vss.networking.payloads;

import dev.xantha.vss.common.processing.LodByteCompression;
import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload.Point;
import io.netty.buffer.Unpooled;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** Complete row-major grid, X fastest. The list index, not the legacy slot, identifies a sample. */
public final class TerrainRegionS2CPayload implements CustomPacketPayload {
    public static final Type<TerrainRegionS2CPayload> TYPE = VSSPayloadCodecs.type("terrain_region_result_v1");
    public static final StreamCodec<RegistryFriendlyByteBuf, TerrainRegionS2CPayload> STREAM_CODEC =
            VSSPayloadCodecs.codec(TerrainRegionS2CPayload::encode, TerrainRegionS2CPayload::decode);
    @Override public Type<TerrainRegionS2CPayload> type() { return TYPE; }

    public static final int ACCEPTED = 0, REJECTED = 1, COMPLETE = 2;
    // Two shorts, then at most two distinct ASCII ids per sample and nine bytes per point.
    private static final int MAX_BYTES = 4 + 324 * (2 * (128 + 2) + 9);

    private final long id;
    private final int status, method, rawSize;
    private final byte[] body;

    // Only pack/decode create arrays; never expose them or mutate them after construction.
    private TerrainRegionS2CPayload(long id, int status, int method, int rawSize, byte[] body) {
        if (status == COMPLETE) {
            if (rawSize < 4 + 100 * 9 || rawSize > MAX_BYTES || body.length == 0
                    || (method != 0 && method != 1) || (method == 0 ? rawSize != body.length : body.length >= rawSize))
                throw new IllegalArgumentException("Invalid terrain region body");
        } else if ((status != ACCEPTED && status != REJECTED) || method != 0 || rawSize != 0 || body.length != 0) {
            throw new IllegalArgumentException("Invalid terrain region acknowledgement");
        }
        this.id = id;
        this.status = status;
        this.method = method;
        this.rawSize = rawSize;
        this.body = body;
    }

    public long id() { return id; }
    public int status() { return status; }
    public TerrainRegionS2CPayload withId(long id) {
        return id == this.id ? this : new TerrainRegionS2CPayload(id, status, method, rawSize, body);
    }

    public int wireBudget() { return 80 + body.length; }

    public static TerrainRegionS2CPayload ack(long id, boolean accepted) {
        return new TerrainRegionS2CPayload(id, accepted ? ACCEPTED : REJECTED, 0, 0, new byte[0]);
    }

    public static TerrainRegionS2CPayload pack(long id, List<Point> points) {
        if (points.size() != 100 && points.size() != 324) throw new IllegalArgumentException("Incomplete region");
        var palette = new LinkedHashMap<ResourceLocation, Integer>();
        for (Point p : points) {
            if (p == null || p.slot() != 0) throw new IllegalArgumentException("Invalid region sample");
            palette.putIfAbsent(p.biome(), palette.size() + 1);
            if (p.block() != null) palette.putIfAbsent(p.block(), palette.size() + 1);
        }
        var b = new FriendlyByteBuf(Unpooled.buffer(4096, MAX_BYTES));
        try {
            b.writeShort(points.size()).writeShort(palette.size());
            for (var key : palette.keySet()) b.writeUtf(key.toString(), 128);
            for (Point p : points) {
                b.writeShort(p.floor()).writeShort(p.liquidY()).writeByte(p.fluid());
                b.writeShort(palette.get(p.biome())).writeShort(palette.getOrDefault(p.block(), 0));
            }
            byte[] raw = new byte[b.readableBytes()];
            b.readBytes(raw);
            var encoded = LodByteCompression.compressForNetwork(raw, false);
            return new TerrainRegionS2CPayload(id, COMPLETE, encoded.method(), raw.length, encoded.bytes());
        } finally { b.release(); }
    }

    private byte[] inflate() throws IOException {
        if (method == 0) return body;
        // Require exactly one complete zlib stream, including its trailer, with no extra input.
        var inflater = new Inflater();
        try {
            inflater.setInput(body);
            byte[] raw = new byte[rawSize];
            if (inflater.inflate(raw) != rawSize || !inflater.finished() || inflater.getRemaining() != 0)
                throw new IOException("Invalid compressed region length");
            return raw;
        } catch (DataFormatException bad) {
            throw new IOException("Malformed compressed region", bad);
        } finally { inflater.end(); }
    }

    public List<Point> unpack() throws IOException {
        if (status != COMPLETE) return List.of();
        var b = new FriendlyByteBuf(Unpooled.wrappedBuffer(inflate()));
        try {
            int count = b.readUnsignedShort(), size = b.readUnsignedShort();
            if ((count != 100 && count != 324) || size == 0 || size > 2 * count)
                throw new IOException("Invalid region dimensions or palette");
            var palette = new ResourceLocation[size + 1];
            var unique = new HashSet<ResourceLocation>();
            for (int i = 1; i <= size; i++) {
                String key = b.readUtf(128);
                palette[i] = ResourceLocation.parse(key);
                if (!key.equals(palette[i].toString()) || !unique.add(palette[i]))
                    throw new IOException("Invalid region palette entry");
            }
            if (b.readableBytes() != count * 9) throw new IOException("Invalid region sample length");
            var used = new boolean[size + 1];
            var points = new ArrayList<Point>(count);
            for (int i = 0; i < count; i++) {
                int floor = b.readShort(), liquid = b.readShort(), fluid = b.readUnsignedByte();
                int biome = b.readUnsignedShort(), block = b.readUnsignedShort();
                if (biome == 0 || biome > size || block > size) throw new IOException("Invalid region palette index");
                used[biome] = used[block] = true;
                points.add(new Point(0, floor, liquid, fluid, palette[block], palette[biome]));
            }
            for (int i = 1; i <= size; i++) if (!used[i]) throw new IOException("Unused region palette entry");
            return List.copyOf(points);
        } catch (RuntimeException bad) {
            throw new IOException("Malformed region samples", bad);
        } finally { b.release(); }
    }

    public static void encode(TerrainRegionS2CPayload p, FriendlyByteBuf b) {
        b.writeLong(p.id).writeByte(p.status);
        if (p.status == COMPLETE) b.writeByte(p.method).writeInt(p.rawSize).writeInt(p.body.length).writeBytes(p.body);
    }

    public static TerrainRegionS2CPayload decode(FriendlyByteBuf b) {
        long id = b.readLong();
        int status = b.readUnsignedByte();
        if (status != COMPLETE) {
            if (b.isReadable() || (status != ACCEPTED && status != REJECTED))
                throw new IllegalArgumentException("Invalid region acknowledgement");
            return ack(id, status == ACCEPTED);
        }
        int method = b.readUnsignedByte(), rawSize = b.readInt(), length = b.readInt();
        if (length <= 0 || length > MAX_BYTES || length != b.readableBytes())
            throw new IllegalArgumentException("Invalid region frame length");
        byte[] body = new byte[length];
        b.readBytes(body);
        return new TerrainRegionS2CPayload(id, status, method, rawSize, body);
    }
}
