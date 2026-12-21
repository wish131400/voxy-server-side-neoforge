package dev.xantha.vss.networking.payloads;

import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload.Point;
import dev.xantha.vss.networking.server.state.PlayerRequestState;
import io.netty.buffer.Unpooled;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TerrainBatchPayloadTest {
    private static final ResourceLocation DIM = ResourceLocation.parse("minecraft:overworld");
    private static final ResourceLocation BIOME = ResourceLocation.parse("minecraft:plains");
    private static Point point(int i) {
        return new Point(i, -42, -40, 1, i % 2 == 0 ? ResourceLocation.parse("minecraft:stone") : null, BIOME);
    }

    @Test void roundTripSparseHighBitAndCapability() throws Exception {
        var b = new FriendlyByteBuf(Unpooled.buffer());
        try {
            var demand = new TerrainDemandC2SPayload(DIM, -12, -4, 64, Long.MIN_VALUE | 1);
            TerrainDemandC2SPayload.encode(demand, b);
            assertEquals(demand, TerrainDemandC2SPayload.decode(b));
            var high = new Point(63, 2048, 2048, 0, null, BIOME);
            var low = new Point(0, -2048, 2048, 2, null, BIOME);
            var reply = TerrainBatchS2CPayload.pack(DIM, -12, -4, 64, List.of(high, low));
            TerrainBatchS2CPayload.encode(reply, b);
            assertTrue(reply.wireBudget() >= b.readableBytes());
            assertEquals(List.of(low, high), TerrainBatchS2CPayload.decode(b).unpack());
            var state = new PlayerRequestState();
            int old = VSSConstants.CAPABILITY_PREDICTIVE_WORLDGEN | VSSConstants.CAPABILITY_TERRAIN_HINTS;
            state.setClientCapabilities(old);
            assertFalse(state.supportsTerrainBatches());
            HandshakeC2SPayload.encode(new HandshakeC2SPayload(1, old | VSSConstants.CAPABILITY_TERRAIN_BATCHES), b);
            state.setClientCapabilities(HandshakeC2SPayload.decode(b).capabilities());
            assertTrue(state.supportsTerrainBatches());
            assertFalse(b.isReadable());
        } finally { b.release(); }
    }

    @Test void densePaletteCompressedAndImmutable() throws Exception {
        var points = IntStream.range(0, 64).mapToObj(TerrainBatchPayloadTest::point).toList();
        var p = TerrainBatchS2CPayload.pack(DIM, 0, 0, 4, points);
        assertEquals(1, p.method());
        Arrays.fill(p.body(), (byte) 0);
        assertEquals(points, p.unpack());
    }

    @Test void rejectsInvalidAndLegacySlots() throws Exception {
        for (int step : new int[]{0, 2, 6, 128})
            assertThrows(IllegalArgumentException.class, () -> new TerrainDemandC2SPayload(DIM, 0, 0, step, 1));
        assertThrows(IllegalArgumentException.class, () -> new TerrainDemandC2SPayload(DIM, 0, 0, 4, 0));
        assertThrows(IllegalArgumentException.class, () -> new TerrainDemandC2SPayload(DIM, 1, 0, 4, 1));
        assertThrows(IllegalArgumentException.class, () -> new TerrainDemandC2SPayload(DIM, Integer.MIN_VALUE, 0, 4, 1));
        assertThrows(IllegalArgumentException.class, () -> TerrainBatchS2CPayload.pack(DIM, 0, 0, 4, List.of(point(63), point(63))));
        assertThrows(IllegalArgumentException.class, () -> TerrainHintS2CPayload.pack(DIM, 0, 0, List.of(point(16))));
        var legacy = TerrainHintS2CPayload.pack(DIM, 0, 0, List.of(point(1))).body();
        legacy[0] = 16;
        assertThrows(IOException.class, () -> new TerrainHintS2CPayload(DIM, 0, 0, 0, legacy.length, legacy).unpack());
    }

    @Test void malformedBodiesFailClosed() {
        var raw = TerrainBatchS2CPayload.pack(DIM, 0, 0, 4, List.of(point(1))).body();
        for (var bytes : List.of(Arrays.copyOf(raw, raw.length - 1), Arrays.copyOf(raw, raw.length + 1), new byte[9]))
            assertThrows(IOException.class, () -> new TerrainBatchS2CPayload(DIM, 0, 0, 4, 0, bytes.length, bytes).unpack());
        raw[raw.length - 1] = 100;
        assertThrows(IOException.class, () -> new TerrainBatchS2CPayload(DIM, 0, 0, 4, 0, raw.length, raw).unpack());
    }
}
