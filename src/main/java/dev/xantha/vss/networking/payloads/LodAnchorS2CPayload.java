package dev.xantha.vss.networking.payloads;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

/** Dedicated server's current chunk. A nonnegative id also completes a downgraded full read. */
public record LodAnchorS2CPayload(ResourceLocation dimension, int cx, int cz, int readMissId)
        implements CustomPacketPayload {
    public static final int UPDATE = -1;
    public static final Type<LodAnchorS2CPayload> TYPE = VSSPayloadCodecs.type("lod_anchor");
    public static final StreamCodec<RegistryFriendlyByteBuf, LodAnchorS2CPayload> STREAM_CODEC =
            VSSPayloadCodecs.codec(LodAnchorS2CPayload::encode, LodAnchorS2CPayload::decode);

    @Override
    public Type<LodAnchorS2CPayload> type() {
        return TYPE;
    }

    public static void encode(LodAnchorS2CPayload payload, FriendlyByteBuf buf) {
        buf.writeResourceLocation(payload.dimension);
        buf.writeInt(payload.cx);
        buf.writeInt(payload.cz);
        buf.writeVarInt(payload.readMissId + 1);
    }

    public static LodAnchorS2CPayload decode(FriendlyByteBuf buf) {
        return new LodAnchorS2CPayload(buf.readResourceLocation(), buf.readInt(), buf.readInt(), buf.readVarInt() - 1);
    }
}
