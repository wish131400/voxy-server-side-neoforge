package dev.xantha.vss.client.prediction;

import java.util.function.BooleanSupplier;

/** Optional surface-only pass. Never request an entire region for a halo or a point query. */
interface PredictionExteriorGrid {
    boolean fillExterior(int x, int z, int chunks, ClientColumnSample[] samples,
                         int offset, int stride, BooleanSupplier current);

    static boolean prepare(PredictionExteriorGrid source, int x, int z, int grid, ClientColumnSample[] samples,
                           boolean sliced, BooleanSupplier current) {
        if (grid != 66 || (x & 15) != 0 || (z & 15) != 0) return false;
        // Reuse and capture lookups ran first. Every chunk must still need a
        // generation call. Never overwrite a captured column or a finished slice.
        int mask = 0;
        for (int cz = 0; cz < 4; cz++) for (int cx = 0; cx < 4; cx++) {
            int needed = 0;
            for (int dz = 0; dz < 16; dz++) {
                int row = (1 + cz * 16 + dz) * grid + 1 + cx * 16;
                for (int dx = 0; dx < 16; dx++) {
                    var sample = samples[row + dx];
                    if (sample != null && sample.captured()) return false;
                    if (PredictionSurfaceRefinement.required(sample)) needed++;
                }
            }
            if (needed >= 128) mask |= 1 << (cz * 4 + cx);
        }
        for (int n = sliced ? 2 : 4; n >= 2; n--) {
            int square = n == 4 ? 0xffff : n == 3 ? 0x777 : 0x33;
            for (int dz = 0; dz <= 4 - n; dz++) for (int dx = 0; dx <= 4 - n; dx++) {
                if (((mask >>> (dz * 4 + dx)) & square) != square) continue;
                return source.fillExterior(x + dx * 16, z + dz * 16, n, samples,
                        (1 + dz * 16) * grid + 1 + dx * 16, grid, current);
            }
        }
        return false;
    }
}
