package dev.xantha.vss.client.prediction;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PredictionPreviewRowsTest {
    private static ByteBuffer buffer(int size) { return ByteBuffer.allocateDirect(size).order(ByteOrder.LITTLE_ENDIAN); }
    private static void compute(ByteBuffer input, ByteBuffer output, int count) {
        for (int i = 0; i < count; i++) for (int j = 0; j < 5; j++)
            output.putLong(i * 40 + j * 8, input.getLong(i * 8) + j);
    }
    @Test void mixedRowsRestoreAllTenWordsAndHighBitWithoutAliasingReloads() {
        var cache = new PredictionPreviewRows();
        var input = buffer(512); var output = buffer(5120);
        for (int i = 0; i < 32; i++) input.putLong(i * 8, 2L * i + 1);
        compute(input, output, 32);
        cache.scatter(input, output, 32, 0, 0);
        for (int i = 0; i < 64; i++) input.putLong(i * 8, i);
        long mask = cache.gather(input, output, 64, 0);
        assertTrue(mask < 0); // slot 63
        assertTrue(Long.bitCount(mask) >= 30);
        compute(input, output, 64 - Long.bitCount(mask));
        cache.clear(1);
        cache.scatter(input, output, 64, mask, 0);
        for (int i = 0; i < 64; i++) {
            for (int j = 0; j < 5; j++) assertEquals(i + j, output.getLong(i * 40 + j * 8));
            input.putLong(i * 8, i);
        }
        assertEquals(0, cache.gather(input, output, 64, 1));
        assertEquals(0, cache.gather(input, output, 64, 0));
    }
    @Test void invalidCoordinateCannotHitAnEmptySlot() {
        var input = buffer(8).putLong(0, Long.MIN_VALUE);
        assertEquals(0, new PredictionPreviewRows().gather(input, buffer(5120), 1, 0));
    }
    @Test void scalarAndBatchShareRawRecordsButReloadRejectsLateWrites() {
        var cache = new PredictionPreviewRows();
        var input = buffer(8).putLong(0, -123456789L);
        var output = buffer(40);
        compute(input, output, 1);
        cache.scatter(input, output, 1, 0, 0);
        var copy = buffer(40);
        assertTrue(cache.readOne(input, copy, 0));
        assertEquals(output, copy);
        assertEquals(1, cache.gather(input, buffer(5120), 1, 0));
        cache.clear(1);
        cache.scatter(input, output, 1, 0, 0);
        assertFalse(cache.readOne(input, copy, 1));
        assertFalse(cache.readOne(input, copy, 0));
    }
}
