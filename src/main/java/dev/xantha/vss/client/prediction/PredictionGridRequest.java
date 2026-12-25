package dev.xantha.vss.client.prediction;

import java.util.function.BooleanSupplier;

/** Cancellation plus an optional, coherent camera snapshot for temporary preview columns.
 * Backends called with just a cancellation predicate must not assume a distant camera. */
record PredictionGridRequest(Origin origin, BooleanSupplier current) implements BooleanSupplier {
    @Override public boolean getAsBoolean() { return current.getAsBoolean(); }

    record Origin(double x, double z) {
        boolean distant(int blockX, int blockZ) {
            double dx = blockX - x, dz = blockZ - z;
            double distanceSquared = dx * dx + dz * dz;
            return Double.isFinite(distanceSquared) && distanceSquared >= 1024.0 * 1024.0;
        }
    }

    static Origin sparseOrigin(boolean preview, int step, BooleanSupplier valid) {
        return preview && step >= 16 && valid instanceof PredictionGridRequest request ? request.origin : null;
    }
}
