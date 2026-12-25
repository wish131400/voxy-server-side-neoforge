package dev.xantha.vss.networking.dynamic;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

/** Snapshot of this viewer's recently observed remote entities. Never requests new targets. */
public record WarfareReceipt(ResourceLocation dimension, int[] ids) implements CustomPacketPayload {
    public static final Type<WarfareReceipt> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath("vss", "warfare_receipt"));
    public static final StreamCodec<RegistryFriendlyByteBuf, WarfareReceipt> CODEC =
            StreamCodec.ofMember(WarfareReceipt::encode, WarfareReceipt::decode);
    @Override public Type<WarfareReceipt> type() { return TYPE; }

    public static void encode(WarfareReceipt receipt, FriendlyByteBuf buf) {
        buf.writeResourceLocation(receipt.dimension);
        buf.writeVarIntArray(receipt.ids);
    }

    public static WarfareReceipt decode(FriendlyByteBuf buf) {
        return new WarfareReceipt(buf.readResourceLocation(), buf.readVarIntArray(DynamicFrame.MAX_ITEMS));
    }
}
