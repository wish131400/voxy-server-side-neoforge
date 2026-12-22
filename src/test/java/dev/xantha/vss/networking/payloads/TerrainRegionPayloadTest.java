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

class TerrainRegionPayloadTest {
    private static final ResourceLocation DIM = ResourceLocation.parse("minecraft:overworld");
    private static final ResourceLocation BIOME = ResourceLocation.parse("minecraft:plains");
    private static final ResourceLocation BLOCK = ResourceLocation.parse("minecraft:grass_block");
    private static final long ID = 0x1234567887654321L;

    private static List<Point> points(int n) {
        return IntStream.range(0, n).mapToObj(i -> new Point(0, i - 100, i - 100 + i % 3,
                i % 3, i % 2 == 0 ? BLOCK : null, BIOME)).toList();
    }

    @Test void negotiateBothWaysWithoutChangingOldPeers() {
        int old = VSSConstants.CAPABILITY_PREDICTIVE_WORLDGEN | VSSConstants.CAPABILITY_TERRAIN_HINTS
                | VSSConstants.CAPABILITY_TERRAIN_BATCHES;
        int bit = VSSConstants.CAPABILITY_TERRAIN_REGIONS;
        var state = new PlayerRequestState();
        var b = new FriendlyByteBuf(Unpooled.buffer());
        try {
            for (int caps : new int[]{bit, old, old | bit, old}) {
                HandshakeC2SPayload.encode(new HandshakeC2SPayload(VSSConstants.PROTOCOL_VERSION, caps), b);
                state.setClientCapabilities(HandshakeC2SPayload.decode(b).capabilities());
                assertEquals(caps == (old | bit), state.supportsTerrainRegions());
                for (int server : new int[]{0, old}) {
                    var config = new SessionConfigS2CPayload(VSSConstants.PROTOCOL_VERSION, true, 128, server,
                            0, 8, 4, 2, 1, true, 0, 1);
                    int wide = VSSConstants.CAPABILITY_TERRAIN_WIDE;
                    assertFalse(state.supportsWideTerrainRegions());
                    state.setClientCapabilities(caps | wide);
                    assertEquals(caps == (old | bit), state.supportsWideTerrainRegions());
                    assertEquals(server == old && caps == (old | bit) ? old | bit | wide : server,
                            config.negotiateTerrainRegions(state.supportsTerrainRegions(), state.supportsWideTerrainRegions()).serverCapabilities());
                    state.setClientCapabilities(caps);
                    SessionConfigS2CPayload.encode(config.negotiateTerrainRegions(state.supportsTerrainRegions()), b);
                    assertEquals(server == old && caps == (old | bit) ? old | bit : server,
                            SessionConfigS2CPayload.decode(b).serverCapabilities());
                    assertFalse(b.isReadable());
                }
            }
        } finally { b.release(); }
    }

    @Test void requestAndCancellationRoundTrip() {
        var b = new FriendlyByteBuf(Unpooled.buffer());
        try {
            for (int axis : new int[]{8, 16}) for (int step : new int[]{4, 8, 16, 32, 64, 128}) {
                if (step == 128 && axis != 8) continue;
                for (boolean cancel : new boolean[]{true, false}) {
                    var p = new TerrainRegionC2SPayload(DIM, ID, -1024, 2048, step, axis, cancel);
                    TerrainRegionC2SPayload.encode(p, b);
                    assertEquals(p, TerrainRegionC2SPayload.decode(b));
                }
            }
            b.readerIndex(0); // Multiple frames are not a single valid request.
            assertThrows(IllegalArgumentException.class, () -> TerrainRegionC2SPayload.decode(b));
            b.clear();
            TerrainRegionC2SPayload.encode(new TerrainRegionC2SPayload(DIM, ID, 0, 0, 4, 8, false), b);
            b.setByte(b.writerIndex() - 1, 2);
            assertThrows(IllegalArgumentException.class, () -> TerrainRegionC2SPayload.decode(b));
        } finally { b.release(); }
    }

    @Test void validatesInteriorAndHaloEvenForCancel() {
        for (int step : new int[]{-4, 0, 2, 6, 256})
            assertThrows(IllegalArgumentException.class, () -> new TerrainRegionC2SPayload(DIM, ID, 0, 0, step, 8, false));
        assertThrows(IllegalArgumentException.class, () -> new TerrainRegionC2SPayload(DIM, ID, 0, 0, 128, 16, false));
        assertThrows(IllegalArgumentException.class, () -> new TerrainDemandC2SPayload(DIM, 0, 0, 128, 1L));
        for (int axis : new int[]{0, 4, 10, 18, 32, Integer.MAX_VALUE})
            assertThrows(IllegalArgumentException.class, () -> new TerrainRegionC2SPayload(DIM, ID, 0, 0, 4, axis, true));
        for (int x : new int[]{1, Integer.MIN_VALUE, Integer.MAX_VALUE, -30000000, 30000000 - 1024}) {
            assertThrows(IllegalArgumentException.class, () -> new TerrainRegionC2SPayload(DIM, ID, x, 0, 64, 16, false));
            assertThrows(IllegalArgumentException.class, () -> new TerrainRegionC2SPayload(DIM, ID, 0, x, 64, 16, true));
        }
        new TerrainRegionC2SPayload(DIM, ID, -30000000 + 64, 30000000 - 1088, 64, 16, false);
    }

    @Test void ackHasNoBody() throws Exception {
        var b = new FriendlyByteBuf(Unpooled.buffer());
        try {
            for (boolean accepted : new boolean[]{true, false}) {
                TerrainRegionS2CPayload.encode(TerrainRegionS2CPayload.ack(ID, accepted), b);
                assertEquals(9, b.readableBytes());
                var p = TerrainRegionS2CPayload.decode(b);
                assertEquals(ID, p.id());
                assertEquals(accepted ? TerrainRegionS2CPayload.ACCEPTED : TerrainRegionS2CPayload.REJECTED, p.status());
                assertTrue(p.unpack().isEmpty());
            }
            b.writeLong(ID).writeByte(3);
            assertThrows(IllegalArgumentException.class, () -> TerrainRegionS2CPayload.decode(b));
            b.writeLong(ID).writeByte(TerrainRegionS2CPayload.ACCEPTED).writeByte(0);
            assertThrows(IllegalArgumentException.class, () -> TerrainRegionS2CPayload.decode(b));
        } finally { b.release(); }
    }

    @Test void compressedCompletePreservesOrderAndCanBeReaddressed() throws Exception {
        var b = new FriendlyByteBuf(Unpooled.buffer());
        try {
            for (int count : new int[]{100, 324}) {
                var expected = points(count);
                var p = TerrainRegionS2CPayload.pack(ID, expected);
                assertSame(p, p.withId(ID));
                b.clear();
                TerrainRegionS2CPayload.encode(p, b);
                assertTrue(p.wireBudget() >= b.readableBytes());
                assertEquals(1, b.getUnsignedByte(9));
                byte[] bytes = new byte[b.readableBytes() - 8];
                b.getBytes(8, bytes);
                b.clear();
                TerrainRegionS2CPayload.encode(p.withId(ID + 1), b);
                assertEquals(ID, p.id());
                byte[] reused = new byte[b.readableBytes() - 8];
                b.getBytes(8, reused);
                assertArrayEquals(bytes, reused);
                var decoded = TerrainRegionS2CPayload.decode(b);
                assertEquals(ID + 1, decoded.id());
                assertEquals(TerrainRegionS2CPayload.COMPLETE, decoded.status());
                assertEquals(expected, decoded.unpack());
            }
        } finally { b.release(); }
    }

    @Test void fullPaletteUsesWideIndices() throws Exception {
        var samples = IntStream.range(0, 324).mapToObj(i -> new Point(0, -2048, 2048, 2,
                ResourceLocation.parse("vss:block_" + i), ResourceLocation.parse("vss:biome_" + i))).toList();
        assertEquals(samples, TerrainRegionS2CPayload.pack(0, samples).withId(ID).unpack());
    }

    @Test void rejectsSparseOrLegacySamples() {
        for (int n : new int[]{0, 64, 99, 101, 323, 325})
            assertThrows(IllegalArgumentException.class, () -> TerrainRegionS2CPayload.pack(ID, points(n)));
        var invalid = points(100).toArray(Point[]::new);
        invalid[99] = new Point(1, 0, 0, 0, null, BIOME);
        assertThrows(IllegalArgumentException.class, () -> TerrainRegionS2CPayload.pack(ID, Arrays.asList(invalid)));
    }

    @Test void malformedLengthsAndZlibStreamsFailClosed() {
        var b = new FriendlyByteBuf(Unpooled.buffer());
        try {
            var p = TerrainRegionS2CPayload.pack(ID, points(324));
            for (int offset : new int[]{10, 14}) {
                b.clear();
                TerrainRegionS2CPayload.encode(p, b);
                b.setInt(offset, Integer.MAX_VALUE);
                assertThrows(IllegalArgumentException.class, () -> TerrainRegionS2CPayload.decode(b));
            }
            for (int change : new int[]{-1, 1}) {
                b.clear();
                TerrainRegionS2CPayload.encode(p, b);
                b.setInt(14, b.getInt(14) + change);
                if (change > 0) b.writeByte(0); else b.writerIndex(b.writerIndex() - 1);
                var bad = TerrainRegionS2CPayload.decode(b);
                assertThrows(IOException.class, bad::unpack);
            }
        } finally { b.release(); }
    }

    @Test void validatesRawCountPaletteAndPointFields() throws Exception {
        var b = new FriendlyByteBuf(Unpooled.buffer());
        try {
            b.writeLong(ID).writeByte(TerrainRegionS2CPayload.COMPLETE).writeByte(0).writeLong(0);
            b.writeShort(100).writeShort(1);
            b.writeUtf(BIOME.toString());
            int first = b.writerIndex();
            for (int i = 0; i < 100; i++) b.writeInt(0).writeByte(0).writeShort(1).writeShort(0);
            b.setInt(10, b.writerIndex() - 18).setInt(14, b.writerIndex() - 18);
            assertEquals(100, TerrainRegionS2CPayload.decode(b).unpack().size());
            for (int pos : new int[]{19, 21, first + 4, first + 6, first + 8}) {
                byte old = b.getByte(pos);
                b.readerIndex(0).setByte(pos, 255);
                var bad = TerrainRegionS2CPayload.decode(b);
                assertThrows(IOException.class, bad::unpack);
                b.setByte(pos, old);
            }
        } finally { b.release(); }
    }
}
