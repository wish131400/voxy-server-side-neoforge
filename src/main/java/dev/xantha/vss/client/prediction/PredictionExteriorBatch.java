package dev.xantha.vss.client.prediction;

import java.util.concurrent.CancellationException;

/** One budget per world. Publish only after the surface hooks and all boundary checks succeed. */
final class PredictionExteriorBatch {
    private final java.util.concurrent.Semaphore exteriorSlots = new java.util.concurrent.Semaphore(2);
    private final java.util.concurrent.atomic.LongAdder exteriorRegions = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder exteriorSkipped = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder exteriorAir = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder exteriorFallbacks = new java.util.concurrent.atomic.LongAdder();
    private volatile boolean exteriorDisabled;
    // A small patch pays a larger boundary cost. Throttle nearby requests
    // when less than a fifth was sealed, then periodically probe again.
    private final java.util.concurrent.atomic.AtomicLongArray exteriorHistory = new java.util.concurrent.atomic.AtomicLongArray(64);

    boolean fill(RustTerrainSampler nativeTerrain, PredictionSurfaceStage surfaces,
                 java.util.function.BooleanSupplier verified, int x, int z, int chunks, ClientColumnSample[] samples,
                 int offset, int stride, java.util.function.BooleanSupplier current) {
        if (nativeTerrain == null || surfaces == null || exteriorDisabled || !verified.getAsBoolean()
                || !"minecraft:overworld".equals(nativeTerrain.profile().dimension().toString())) return false;
        long area = ((long)(x >> 8) << 32) | ((z >> 8) & 0xffffffffL);
        int bucket = Long.hashCode(area) & 63;
        long key = area << 4;
        long recent = exteriorHistory.get(bucket);
        if ((recent & ~15L) == key && (recent & 15L) != 0) {
            exteriorHistory.compareAndSet(bucket, recent, recent - 1);
            return false;
        }
        if (!exteriorSlots.tryAcquire()) return false;
        try {
            if (!current.getAsBoolean()) throw new CancellationException();
            var region = surfaces.prepareExterior(nativeTerrain, x, z, chunks, current);
            if (region == null) {
                if (!current.getAsBoolean()) throw new CancellationException();
                // Declining one patch (e.g. near a world border) does not disable other areas.
                exteriorFallbacks.increment();
                exteriorHistory.set(bucket, key | 15);
                return false;
            }
            int side = chunks * 16;
            var patch = new ClientColumnSample[side * side];
            if (!surfaces.exteriorPatch(region, x, z, chunks, patch, current)) {
                exteriorFallbacks.increment();
                exteriorHistory.set(bucket, key | 8);
                return false;
            }
            if (!current.getAsBoolean()) throw new CancellationException();
            if (!verified.getAsBoolean()) return false;
            for (int dz = 0; dz < side; dz++) for (int dx = 0; dx < side; dx++) {
                int index = offset + dz * stride + dx;
                if (PredictionSurfaceRefinement.required(samples[index])) samples[index] = patch[dz * side + dx];
            }
            exteriorRegions.increment();
            exteriorSkipped.add(region.skipped);
            exteriorAir.add(region.air);
            int total = side * side * nativeTerrain.profile().height() / 128;
            exteriorHistory.set(bucket, key | (region.skipped * 5 < total ? 15 : 0));
            return true;
        } catch (PredictionWorkDeferred | PredictionBiomeCache.LookupFailure | CancellationException retry) {
            throw retry;
        } catch (RuntimeException | LinkageError failure) {
            nativeTerrain.handle();
            if (!current.getAsBoolean()) throw new CancellationException();
            exteriorDisabled = true;
            exteriorFallbacks.increment();
            dev.xantha.vss.common.VSSLogger.warn("VSS retaining full terrain for exterior requests: " + failure);
            return false;
        } finally {
            exteriorSlots.release();
        }
    }

    void describe(java.util.Map<String, Object> statistics) {
        statistics.put("exteriorRegions", exteriorRegions.sum());
        statistics.put("exteriorSkippedCells", exteriorSkipped.sum());
        statistics.put("exteriorAirCells", exteriorAir.sum());
        statistics.put("exteriorFallbacks", exteriorFallbacks.sum());
    }
}
