package dev.xantha.vss.networking.payloads;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** Interior block origin. Samples run from -1 through axis inclusive on both axes. */
public record TerrainRegionC2SPayload(ResourceLocation dimension, long id, int x, int z, int step, int axis,
                                      boolean cancel) implements CustomPacketPayload {
    public static final Type<TerrainRegionC2SPayload> TYPE = VSSPayloadCodecs.type("terrain_region_request_v1");
    public static final StreamCodec<RegistryFriendlyByteBuf, TerrainRegionC2SPayload> STREAM_CODEC =
            VSSPayloadCodecs.codec(TerrainRegionC2SPayload::encode, TerrainRegionC2SPayload::decode);
    @Override public Type<TerrainRegionC2SPayload> type() { return TYPE; }

    public TerrainRegionC2SPayload {
        TerrainDemandC2SPayload.validateGrid(dimension, x, z, step, axis == 8 ? 128 : 64);
        if ((axis != 8 && axis != 16) || x - step < -30000000 || z - step < -30000000
                || x + axis * step >= 30000000 || z + axis * step >= 30000000)
            throw new IllegalArgumentException("Invalid terrain region or halo");
    }

    public static void encode(TerrainRegionC2SPayload p, FriendlyByteBuf b) {
        b.writeResourceLocation(p.dimension);
        b.writeLong(p.id).writeInt(p.x).writeInt(p.z).writeByte(p.step).writeByte(p.axis).writeBoolean(p.cancel);
    }

    public static TerrainRegionC2SPayload decode(FriendlyByteBuf b) {
        var dimension = b.readResourceLocation();
        long id = b.readLong();
        int x = b.readInt(), z = b.readInt(), step = b.readUnsignedByte(), axis = b.readUnsignedByte();
        int cancel = b.readUnsignedByte();
        if (cancel > 1 || b.isReadable()) throw new IllegalArgumentException("Invalid terrain region request");
        return new TerrainRegionC2SPayload(dimension, id, x, z, step, axis, cancel == 1);
    }
}
