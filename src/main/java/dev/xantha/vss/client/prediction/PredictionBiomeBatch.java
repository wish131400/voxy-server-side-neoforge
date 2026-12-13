package dev.xantha.vss.client.prediction;

import java.util.Arrays;

/** One native grid (at most 64 columns). Input is scratch; results expand in reverse in place. */
final class PredictionBiomeBatch {
    private final int[] table = new int[128];
    private final int[] slots = new int[64];

    int compact(int[] xyz, int count) {
        Arrays.fill(table, 0);
        int unique = 0;
        for (int i = 0; i < count; i++) {
            int x = xyz[3*i], y = xyz[3*i+1], z = xyz[3*i+2];
            int hash = (x * 31 + y) * 31 + z;
            int pos = (hash ^ (hash >>> 16)) & 127;
            while (true) {
                int index = table[pos] - 1;
                if (index < 0) {
                    index = unique++;
                    table[pos] = index + 1;
                    xyz[3*index] = x; xyz[3*index+1] = y; xyz[3*index+2] = z;
                } else if (xyz[3*index] != x || xyz[3*index+1] != y || xyz[3*index+2] != z) {
                    pos = (pos + 1) & 127;
                    continue;
                }
                slots[i] = index;
                break;
            }
        }
        return unique;
    }

    void expand(int[] indices, int count) {
        // Every source index is <= its destination, including interleaved duplicates.
        for (int i = count - 1; i >= 0; i--) indices[i] = indices[slots[i]];
    }
}
