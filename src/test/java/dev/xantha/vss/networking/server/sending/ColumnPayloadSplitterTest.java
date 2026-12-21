package dev.xantha.vss.networking.server.sending;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.xantha.vss.common.processing.EncodedColumnData;
import dev.xantha.vss.common.processing.LodByteCompression;
import dev.xantha.vss.networking.payloads.VoxelColumnS2CPayload;
import java.util.Arrays;
import java.util.List;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.Test;

class ColumnPayloadSplitterTest {

    @Test
    void targetWireBytesShrinksBelowOldTwentyFourKilobyteFloorAtLowBandwidth() {
        int target = ColumnPayloadSplitter.targetWireBytes(64L * 1024L);

        assertTrue(target < 24 * 1024);
        assertEquals(16 * 1024, target);
    }

    @Test
    void targetWireBytesKeepsSmallFloorForVeryLowBandwidth() {
        assertEquals(8 * 1024, ColumnPayloadSplitter.targetWireBytes(4L * 1024L));
    }

    @Test
    void targetWireBytesStillCapsLargeBandwidthPayloads() {
        assertEquals(256 * 1024, ColumnPayloadSplitter.targetWireBytes(4L * 1024L * 1024L));
    }

    @Test
    void oversizedEncodedColumnUsesLengthManifestWithoutParsingSections() {
        byte[] raw = new byte[1 + 5000 + 3000 + 2000];
        raw[0] = 3;
        Arrays.fill(raw, 1, 5001, (byte) 11);
        Arrays.fill(raw, 5001, 8001, (byte) 22);
        Arrays.fill(raw, 8001, raw.length, (byte) 33);
        byte[] original = raw.clone();
        EncodedColumnData encoded = new EncodedColumnData(
                2,
                3,
                LodByteCompression.METHOD_NONE,
                raw.length,
                raw,
                9L,
                EncodedColumnData.SCHEMA_VERSION,
                true,
                new int[] {-1, 0, 2},
                new int[] {5000, 3000, 2000},
                EncodedColumnData.crc32c(raw));
        VoxelColumnS2CPayload payload = new VoxelColumnS2CPayload(5, Level.OVERWORLD, encoded)
                .withTransferMetadata(7L, 0, 1, encoded.sectionYs());

        List<VoxelColumnS2CPayload> parts = ColumnPayloadSplitter.splitForBandwidth(
                null,
                payload,
                4L * 1024L,
                false);

        assertEquals(2, parts.size());
        assertEquals(2, parts.get(0).partCount());
        byte[] first = new byte[5001];
        first[0] = 2;
        Arrays.fill(first, 1, 2001, (byte) 33);
        Arrays.fill(first, 2001, first.length, (byte) 22);
        byte[] second = new byte[5001];
        second[0] = 1;
        Arrays.fill(second, 1, second.length, (byte) 11);
        assertArrayEquals(first, parts.get(0).decompressedSections());
        assertArrayEquals(second, parts.get(1).decompressedSections());
        assertArrayEquals(original, raw);
        assertArrayEquals(new int[0], parts.get(0).replacementSectionYs());
        assertArrayEquals(new int[] {-1, 0, 2}, parts.get(1).replacementSectionYs());
    }
}
