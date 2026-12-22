package dev.xantha.vss.networking.payloads;

import dev.xantha.vss.common.VSSConstants;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;

public record SessionConfigS2CPayload(
        int protocolVersion,
        boolean enabled,
        int lodDistanceChunks,
        int serverCapabilities,
        int nearSyncRateLimitPerTick,
        int midSyncRateLimitPerTick,
        int farSyncRateLimitPerTick,
        int distantSyncRateLimitPerTick,
        int generationConcurrencyLimitPerPlayer,
        boolean generationEnabled,
        long serverBandwidthLimit,
        long configRevision) implements CustomPacketPayload {
    public static final CustomPacketPayload.Type<SessionConfigS2CPayload> TYPE = VSSPayloadCodecs.type("session_config");
    public static final StreamCodec<RegistryFriendlyByteBuf, SessionConfigS2CPayload> STREAM_CODEC =
            VSSPayloadCodecs.codec(SessionConfigS2CPayload::encode, SessionConfigS2CPayload::decode);

    /** Advertise the optional extension only on an enabled terrain session with a matching peer. */
    public SessionConfigS2CPayload negotiateTerrainRegions(boolean supported) {
        return negotiateTerrainRegions(supported, false);
    }

    public SessionConfigS2CPayload negotiateTerrainRegions(boolean supported, boolean wide) {
        int caps = serverCapabilities & ~(VSSConstants.CAPABILITY_TERRAIN_REGIONS | VSSConstants.CAPABILITY_TERRAIN_WIDE);
        if (supported && enabled && (caps & VSSConstants.CAPABILITY_TERRAIN_BATCHES) != 0)
            caps |= VSSConstants.CAPABILITY_TERRAIN_REGIONS | (wide ? VSSConstants.CAPABILITY_TERRAIN_WIDE : 0);
        if (caps == serverCapabilities) return this;
        return new SessionConfigS2CPayload(protocolVersion, enabled, lodDistanceChunks, caps,
                nearSyncRateLimitPerTick, midSyncRateLimitPerTick, farSyncRateLimitPerTick, distantSyncRateLimitPerTick,
                generationConcurrencyLimitPerPlayer, generationEnabled, serverBandwidthLimit, configRevision);
    }

    public boolean sharedSyncWindow() {
        return (serverCapabilities & VSSConstants.CAPABILITY_SHARED_SYNC_WINDOW) != 0;
    }

    public int disabledSyncBands() {
        return (midSyncRateLimitPerTick == 0 ? 1 : 0) | (farSyncRateLimitPerTick == 0 ? 2 : 0)
                | (distantSyncRateLimitPerTick == 0 ? 4 : 0);
    }

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }

    public static void encode(SessionConfigS2CPayload payload, FriendlyByteBuf buf) {
        buf.writeVarInt(payload.protocolVersion);
        buf.writeBoolean(payload.enabled);
        buf.writeVarInt(payload.lodDistanceChunks);
        buf.writeVarInt(payload.serverCapabilities);
        buf.writeVarInt(payload.nearSyncRateLimitPerTick);
        buf.writeVarInt(payload.midSyncRateLimitPerTick);
        buf.writeVarInt(payload.farSyncRateLimitPerTick);
        buf.writeVarInt(payload.distantSyncRateLimitPerTick);
        buf.writeVarInt(payload.generationConcurrencyLimitPerPlayer);
        buf.writeBoolean(payload.generationEnabled);
        buf.writeVarLong(payload.serverBandwidthLimit);
        buf.writeVarLong(payload.configRevision);
    }

    public static SessionConfigS2CPayload decode(FriendlyByteBuf buf) {
        return new SessionConfigS2CPayload(
                buf.readVarInt(),
                buf.readBoolean(),
                buf.readVarInt(),
                buf.readVarInt(),
                buf.readVarInt(),
                buf.readVarInt(),
                buf.readVarInt(),
                buf.readVarInt(),
                buf.readVarInt(),
                buf.readBoolean(),
                buf.readVarLong(),
                buf.readVarLong());
    }
}
