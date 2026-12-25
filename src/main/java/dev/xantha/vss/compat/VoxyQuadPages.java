package dev.xantha.vss.compat;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.Arrays;

/**
 * One allocation per native section. Header word 0 stores the position, followed by two
 * descriptors per word. Each descriptor has a 24-bit relative offset and an 8-bit distance
 * to its dictionary in words. Distance zero means an unmodified page of native quads.
 */
final class VoxyQuadPages {
    static final int LIMIT = 65536;
    private static final long LOW = (1L << 26) - 1;
    private final Long2IntOpenHashMap ids = new Long2IntOpenHashMap(65);
    private final long[] dictionary = new long[64];
    final long[] input = new long[LIMIT];
    final long[] packed = new long[LIMIT + 130];
    int pages, rawPages, tail, keys, maxKeys, smallPages;

    int encode(long position, int count) {
        if (count <= 0 || count > LIMIT) throw new IllegalArgumentException("quad count");
        pages = (count + 255) >>> 8;
        tail = count & 255;
        keys = rawPages = maxKeys = smallPages = 0;
        int at = 1 + ((pages + 1) >>> 1);
        Arrays.fill(packed, 1, at, 0);
        packed[0] = Long.rotateLeft(position, 32);
        for (int page = 0; page < pages; page++) {
            int start = page << 8;
            int length = Math.min(count - start, 256);
            int words = (length + 1) >>> 1;
            int descriptor = at;
            ids.clear();
            for (int j = 0; j < length; j++) {
                long quad = input[start + j];
                long high = quad & ~LOW;
                int next = ids.size();
                int known = ids.putIfAbsent(high, next + 1);
                if (known == 0) {
                    if (next == 64) break;
                    dictionary[next] = high;
                }
                int id = known == 0 ? next : known - 1;
                long record = (quad & LOW) | ((long) id << 26);
                if ((j & 1) == 0) packed[at + (j >>> 1)] = record;
                else packed[at + (j >>> 1)] |= record << 32;
            }
            int unique = ids.size(); // 65 denotes saturation.
            keys += unique;
            maxKeys = Math.max(maxKeys, unique);
            if (unique <= 8) smallPages++;
            if (unique > 64 || words + unique >= length) {
                System.arraycopy(input, start, packed, at, length);
                rawPages++;
                at += length;
            } else {
                descriptor |= words << 24;
                System.arraycopy(dictionary, 0, packed, at + words, unique);
                at += words + unique;
            }
            packed[1 + (page >>> 1)] |= Integer.toUnsignedLong(descriptor) << ((page & 1) * 32);
        }
        return at;
    }
}
