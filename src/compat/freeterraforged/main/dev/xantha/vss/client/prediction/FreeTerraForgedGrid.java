package dev.xantha.vss.client.prediction;

import java.util.function.BooleanSupplier;

/** Visit complete 64-block filtered regions without allocating a map or boxed point lists. */
final class FreeTerraForgedGrid {
    @FunctionalInterface interface Query { ClientColumnSample sample(int x, int z); }
    // One 8-block grid per 64x64 region. A denser grid can still have a thin border
    // or only a few holes after capture and surface reuse.
    private static final int MAX_POINT_PROBES = 64;

    static boolean sample(int x, int z, int step, int width, int height,
                          ClientColumnSample[] target, int offset, int stride,
                          BooleanSupplier valid, Query query) {
        return sample(x, z, step, width, height, target, offset, stride, valid, query, null, null);
    }

    static boolean sample(int x, int z, int step, int width, int height,
                          ClientColumnSample[] target, int offset, int stride, BooleanSupplier valid,
                          Query filtered, PredictionGridRequest.Origin origin, Query distant) {
        if (step <= 0) throw new IllegalArgumentException("FTF grid step must be positive");
        for (int rz = 0; rz < height;) {
            int endZ = end(z, rz, step, height);
            for (int rx = 0; rx < width;) {
                int endX = end(x, rx, step, width);
                Query query = origin != null && sparseRegion(x, z, step, rx, endX, rz, endZ,
                        target, offset, stride, origin) ? distant : filtered;
                for (int dz = rz; dz < endZ; dz++) for (int dx = rx; dx < endX; dx++) {
                    if (!valid.getAsBoolean()) return false;
                    int i = offset + dz * stride + dx;
                    if (target[i] == null) target[i] = query.sample(x + dx * step, z + dz * step);
                }
                rx = endX;
            }
            rz = endZ;
        }
        return true;
    }

    private static boolean sparseRegion(int x, int z, int step, int x0, int x1, int z0, int z1,
                                        ClientColumnSample[] target, int offset, int stride,
                                        PredictionGridRequest.Origin origin) {
        // If even one hole needs filtered terrain, amortize the same region over every probe.
        int missing = 0;
        for (int dz = z0; dz < z1; dz++) for (int dx = x0; dx < x1; dx++) {
            if (target[offset + dz * stride + dx] != null) continue;
            if (++missing > MAX_POINT_PROBES || !origin.distant(x + dx * step, z + dz * step)) return false;
        }
        return missing != 0;
    }

    private static int end(int origin, int start, int step, int size) {
        int toBoundary = 64 - Math.floorMod(origin + start * step, 64);
        return Math.min(size, start + (toBoundary - 1) / step + 1);
    }

    private FreeTerraForgedGrid() {}
}
