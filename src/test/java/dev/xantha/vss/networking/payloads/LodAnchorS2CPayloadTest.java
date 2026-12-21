package dev.xantha.vss.networking.payloads;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

class LodAnchorS2CPayloadTest {
    @Test
    void customDimensionNegativeChunksAndFullRequestIdRangeRoundTrip() {
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            for (int id : new int[] {LodAnchorS2CPayload.UPDATE, 0, Integer.MAX_VALUE}) {
                var payload = new LodAnchorS2CPayload(ResourceLocation.parse("test:sky/flight"), -230, 8192, id);
                LodAnchorS2CPayload.encode(payload, buf);
                assertEquals(payload, LodAnchorS2CPayload.decode(buf));
                assertEquals(0, buf.readableBytes());
            }
        } finally {
            buf.release();
        }
    }
}
