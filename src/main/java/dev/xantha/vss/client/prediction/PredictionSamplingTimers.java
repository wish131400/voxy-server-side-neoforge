package dev.xantha.vss.client.prediction;

import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/** Per sampler. Only the JNI call is timed, excluding staging, GPU preparation and Java conversion. */
final class PredictionSamplingTimers {
    private final LongAdder nativeGrid = new LongAdder();
    private final LongAdder nativeRaw = new LongAdder();
    private final LongAdder nativeBiome = new LongAdder();
    // Count requested inputs separately from elapsed time: different LODs do not
    // generate equal amounts of work. No per-point allocations or timer reads.
    private final LongAdder previewNanos = new LongAdder(), previewCalls = new LongAdder(),
            previewInputs = new LongAdder(), previewSingles = new LongAdder(), rawChunks = new LongAdder();
    final LongAdder javaBiome = new LongAdder();
    final LongAdder biomeReused = new LongAdder();

    Map<String, Object> snapshot() {
        long grid = nativeGrid.sum(), raw = nativeRaw.sum(), biome = nativeBiome.sum();
        var out = new java.util.LinkedHashMap<String, Object>();
        out.put("nativeNanos", grid + raw + biome);
        out.put("nativeGridNanos", grid);
        out.put("nativeRawNanos", raw);
        out.put("nativeRawChunksRequested", rawChunks.sum());
        out.put("nativePreviewNanos", previewNanos.sum()); // subset of nativeGridNanos
        out.put("nativePreviewCalls", previewCalls.sum());
        out.put("nativePreviewInputs", previewInputs.sum());
        out.put("nativePreviewSingles", previewSingles.sum());
        out.put("nativeBiomeNanos", biome);
        out.put("javaBiomeNanos", javaBiome.sum());
        out.put("biomeReused", biomeReused.sum());
        return out;
    }

    int surfacePoints(long world, ByteBuffer xz, ByteBuffer output, int count) {
        long start = System.nanoTime();
        try { return RustWorldgenBackend.surfacePoints(world, xz, output, count); }
        finally { nativeGrid.add(System.nanoTime() - start); }
    }

    int decorationPoints(long world, ByteBuffer xz, ByteBuffer output, int count) {
        long start = System.nanoTime();
        try { return RustWorldgenBackend.decorationPoints(world, xz, output, count); }
        finally { nativeGrid.add(System.nanoTime() - start); }
    }

    int previewPoints(long world, ByteBuffer input, ByteBuffer output, int count) {
        return previewPoints(world, input, output, count, false);
    }

    int previewPoints(long world, ByteBuffer input, ByteBuffer output, int count, boolean withHeights) {
        long start = System.nanoTime();
        try {
            return withHeights ? RustWorldgenBackend.previewHeightPoints(world, input, output, count)
                    : RustWorldgenBackend.previewPoints(world, input, output, count);
        }
        finally {
            long elapsed = System.nanoTime() - start;
            nativeGrid.add(elapsed);
            previewNanos.add(elapsed);
            previewCalls.increment();
            previewInputs.add(count);
            if (count == 1) previewSingles.increment();
        }
    }

    int tints(long world, int x, int y, int z, ByteBuffer output) {
        long start = System.nanoTime();
        try { return RustWorldgenBackend.tints(world, x, y, z, output); }
        finally { nativeGrid.add(System.nanoTime() - start); }
    }

    int biomeIndices(long world, ByteBuffer quartXyz, ByteBuffer output, int count) {
        long start = System.nanoTime();
        try { return RustWorldgenBackend.biomeIndices(world, quartXyz, output, count); }
        finally { nativeBiome.add(System.nanoTime() - start); }
    }

    int possibleBiomes(long world,int minQuartX,int minQuartZ, int maxQuartX,int maxQuartZ,ByteBuffer output) {
        long start = System.nanoTime();
        try { return RustWorldgenBackend.possibleBiomes(world, minQuartX, minQuartZ, maxQuartX, maxQuartZ, output); }
        finally { nativeBiome.add(System.nanoTime() - start); }
    }

    int displayGrid(long world, int x, int z, int spacing, long missing, ByteBuffer output) {
        long start = System.nanoTime();
        try { return RustWorldgenBackend.displayGrid(world, x, z, spacing, missing, output); }
        finally { nativeGrid.add(System.nanoTime() - start); }
    }

    int displayPoints(long world, ByteBuffer xz, ByteBuffer output, int count) {
        return displayPoints(world,xz,output,count,false);
    }

    int displayPoints(long world, ByteBuffer xz, ByteBuffer output, int count, boolean guided) {
        long start = System.nanoTime();
        try { return guided ? RustWorldgenBackend.displayHeightPoints(world, xz, output, count)
                : RustWorldgenBackend.displayPoints(world, xz, output, count); }
        finally { nativeGrid.add(System.nanoTime() - start); }
    }

    int columns(long world, ByteBuffer xz, ByteBuffer output, int count) {
        long start = System.nanoTime();
        try { return RustWorldgenBackend.columns(world, xz, output, count); }
        finally { nativeGrid.add(System.nanoTime() - start); }
    }

    int exteriorFootprints(long world, ByteBuffer requests, ByteBuffer output, int count) {
        long start = System.nanoTime();
        try { return RustWorldgenBackend.exteriorFootprints(world, requests, output, count); }
        finally { nativeGrid.add(System.nanoTime() - start); }
    }

    int exteriorFootprint(long world, int x, int z, int step, int bottom, int top, ByteBuffer output) {
        long start = System.nanoTime();
        try { return RustWorldgenBackend.exteriorFootprint(world, x, z, step, bottom, top, output); }
        finally { nativeGrid.add(System.nanoTime() - start); }
    }

    int interiorColumns(long world, ByteBuffer xz, ByteBuffer output, int count) {
        long start = System.nanoTime();
        try { return RustWorldgenBackend.interiorColumns(world, xz, output, count); }
        finally { nativeGrid.add(System.nanoTime() - start); }
    }

    int rawChunk(long world,int chunkX,int chunkZ,ByteBuffer output) {
        long start = System.nanoTime();
        try { return RustWorldgenBackend.rawChunk(world, chunkX, chunkZ, output); }
        finally { nativeRaw.add(System.nanoTime() - start); rawChunks.increment(); }
    }
}
