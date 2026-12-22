package dev.xantha.vss.networking.payloads;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** Block origin; bit (8 * row + column) requests one missing preview sample. */
public record TerrainDemandC2SPayload(ResourceLocation dimension, int x, int z, int step, long mask)
        implements CustomPacketPayload {
    public static final Type<TerrainDemandC2SPayload> TYPE = VSSPayloadCodecs.type("terrain_demand_v2");
    public static final StreamCodec<RegistryFriendlyByteBuf, TerrainDemandC2SPayload> STREAM_CODEC =
            VSSPayloadCodecs.codec(TerrainDemandC2SPayload::encode, TerrainDemandC2SPayload::decode);

    public TerrainDemandC2SPayload {
        validateGrid(dimension, x, z, step);
        if (mask == 0) throw new IllegalArgumentException("Empty demand");
    }

    static void validateGrid(ResourceLocation dimension, int x, int z, int step) {
        validateGrid(dimension, x, z, step, 64);
    }

    static void validateGrid(ResourceLocation dimension, int x, int z, int step, int maxStep) {
        if (dimension == null || ((x | z) & 3) != 0 || step < 4 || step > maxStep || Integer.bitCount(step) != 1
                || x < -30000000 || z < -30000000 || x >= 30000000 - 7 * step || z >= 30000000 - 7 * step)
            throw new IllegalArgumentException("Invalid terrain grid");
    }

    @Override public Type<TerrainDemandC2SPayload> type() { return TYPE; }
    public static void encode(TerrainDemandC2SPayload p, FriendlyByteBuf b) {
        b.writeResourceLocation(p.dimension);
        b.writeInt(p.x).writeInt(p.z).writeByte(p.step).writeLong(p.mask);
    }
    public static TerrainDemandC2SPayload decode(FriendlyByteBuf b) {
        return new TerrainDemandC2SPayload(b.readResourceLocation(), b.readInt(), b.readInt(), b.readUnsignedByte(), b.readLong());
    }
}
