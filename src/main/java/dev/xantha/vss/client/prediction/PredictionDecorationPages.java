package dev.xantha.vss.client.prediction;

import java.util.concurrent.atomic.AtomicReferenceArray;

/** Immutable native preview pages shared across neighboring decoration jobs.
 * Writes and exact terrain are resolved separately by each decoration level. */
final class PredictionDecorationPages {
    private record Page(int x, int z, long generation, int[][] rows) { }
    // 32,768 columns, about 2 MiB per active native decoration sampler.
    private final AtomicReferenceArray<Page> pages = new AtomicReferenceArray<>(2048);

    @FunctionalInterface interface Loader { int[][] load(int x, int z); }

    int[][] get(int x, int z, long generation, Loader loader) {
        int slot = ((x >> 2) & 63) | (((z >> 2) & 31) << 6);
        Page page = pages.get(slot);
        if (page != null && page.x == x && page.z == z && page.generation == generation) return page.rows;
        int[][] rows = loader.load(x, z);
        pages.set(slot, new Page(x, z, generation, rows));
        return rows;
    }
}
