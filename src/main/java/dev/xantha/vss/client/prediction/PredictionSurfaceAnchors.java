package dev.xantha.vss.client.prediction;

import java.util.BitSet;
import java.util.LinkedHashMap;

/** Exact eight-block grid intersections retained after a full surface chunk is evicted.
 * Only accessed under the stage's completion lock. Never used as a volume page. */
final class PredictionSurfaceAnchors {
    static final long BUDGET = 3L << 20;
    private final LinkedHashMap<Long, Page> pages = new LinkedHashMap<>(64, .75f, true);
    private final long limit;
    private long bytes, evictions;

    record Page(PredictionColumnVolume[] columns, int[] biomes, BitSet ice, long bytes) {
        static int slot(int x, int z) {
            return ((x | z) & 7) == 0 ? ((x & 8) >> 3) | ((z & 8) >> 2) : -1;
        }
    }

    PredictionSurfaceAnchors(long limit) { this.limit = limit; }

    void retain(long key, PredictionColumnVolume[] columns, int[] biomes, BitSet frozen) {
        remove(key);
        if (biomes == null) return;
        var selected = new PredictionColumnVolume[4];
        var indices = new int[4];
        var ice = new BitSet(4);
        long cost = 272; // Page, two arrays, bit set, boxed key and linked map entry.
        for (int i = 0; i < 4; i++) {
            int slot = (i & 1) * 8 + (i >> 1) * 128;
            selected[i] = columns[slot];
            indices[i] = biomes[slot];
            ice.set(i, frozen.get(slot));
            cost += selected[i].bytes();
        }
        if (cost > limit) return;
        pages.put(key, new Page(selected, indices, ice, cost));
        bytes += cost;
        while (bytes > limit) {
            remove(pages.keySet().iterator().next());
            evictions++;
        }
    }

    Page get(long key) { return pages.get(key); }
    void remove(long key) {
        var old = pages.remove(key);
        if (old != null) bytes -= old.bytes;
    }
    long bytes() { return bytes; }
    long evictions() { return evictions; }
    void clear() { pages.clear(); bytes = 0; }
}
