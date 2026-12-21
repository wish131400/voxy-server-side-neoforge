package dev.xantha.vss.client.prediction;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** Per-world raw preview rows only. Never expose these to display, exact, or decoration lookups. */
final class PredictionPreviewRows {
    private static final int SIZE = 16384, BYTES = 40, STAGING = 64 * BYTES;
    private final long[] keys = new long[SIZE];
    private final byte[] records = new byte[SIZE * BYTES];
    private long hits, generation;

    PredictionPreviewRows() { clear(0); }
    synchronized void clear(long generation) {
        this.generation = generation;
        Arrays.fill(keys, Long.MIN_VALUE); // z == Integer.MIN_VALUE is outside the native world
    }
    synchronized long hits() { return hits; }
    private static int slot(long key) {
        long h = (key ^ (key >>> 33)) * 0xff51afd7ed558ccdL;
        h = (h ^ (h >>> 33)) * 0xc4ceb9fe1a85ec53L;
        return (int)(h ^ (h >>> 33)) & (SIZE - 1);
    }

    // Compact the JNI input in place. Staging past row 63 keeps a stable snapshot
    // even if another worker replaces the same cache slot while JNI is running.
    synchronized long gather(ByteBuffer input, ByteBuffer output, int count, long epoch) {
        if (epoch != generation) return 0;
        long mask = 0;
        int missing = 0;
        for (int i = 0; i < count; i++) {
            long key = input.getLong(i * 8);
            int at = slot(key);
            if (key != Long.MIN_VALUE && keys[at] == key) {
                output.put(STAGING + i * BYTES, records, at * BYTES, BYTES);
                mask |= 1L << i;
            } else {
                if (missing != i) input.putLong(missing * 8, key);
                missing++;
            }
        }
        hits += count - missing;
        return mask;
    }

    // Restore original order before the Java biome and surface passes. Never
    // publish an incomplete JNI response or repopulate after a colormap reload.
    synchronized void scatter(ByteBuffer input, ByteBuffer output, int count, long mask, long epoch) {
        int missing = count - Long.bitCount(mask);
        for (int i = count - 1; i >= 0; i--) {
            if ((mask & (1L << i)) != 0) {
                output.put(i * BYTES, output, STAGING + i * BYTES, BYTES);
            } else {
                int row = --missing;
                if (epoch == generation) {
                    long key = input.getLong(row * 8);
                    int at = slot(key);
                    output.get(row * BYTES, records, at * BYTES, BYTES);
                    keys[at] = key;
                }
                if (i != row) output.put(i * BYTES, output, row * BYTES, BYTES);
            }
        }
    }
}
