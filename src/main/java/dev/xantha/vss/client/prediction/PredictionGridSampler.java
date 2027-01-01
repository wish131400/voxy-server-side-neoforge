package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTerrainHints.Gate;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTile;

/** Reads the live sampler and generation on each pass, including after a backend handoff. */
final class PredictionGridSampler {
    private final PredictionTileManager owner;

    PredictionGridSampler(PredictionTileManager owner) {
        this.owner = owner;
    }

    static ClientColumnSample[] cropMargin(ClientColumnSample[] source,
                                            int sourceGridSize, int targetGridSize) {
        int margin = VssLodLayout.SAMPLE_MARGIN;
        validateCrop(sourceGridSize, targetGridSize, margin);
        ClientColumnSample[] result = new ClientColumnSample[targetGridSize * targetGridSize];
        for (int z = 0; z < targetGridSize; z++) {
            for (int x = 0; x < targetGridSize; x++) {
                result[z * targetGridSize + x] =
                        source[(z + margin) * sourceGridSize + x + margin];
            }
        }
        return result;
    }

    static int[] cropMargin(int[] source, int sourceGridSize, int targetGridSize) {
        int margin = VssLodLayout.SAMPLE_MARGIN;
        validateCrop(sourceGridSize, targetGridSize, margin);
        int[] result = new int[targetGridSize * targetGridSize];
        for (int z = 0; z < targetGridSize; z++) {
            System.arraycopy(source, (z + margin) * sourceGridSize + margin,
                    result, z * targetGridSize, targetGridSize);
        }
        return result;
    }

    private static void validateCrop(int sourceGridSize, int targetGridSize, int margin) {
        if (sourceGridSize <= 0 || targetGridSize <= 0 || margin < 0
                || margin + targetGridSize > sourceGridSize) {
            throw new IllegalArgumentException("invalid the sample crop");
        }
    }

    /**
     * Batched native grid sampling fast path.  The grid origin includes the
     * one-sample the margin, matching the per-column loop's
     * {@code (dx - SAMPLE_MARGIN) * step} coordinates.  Returns null when no
     * native sampler is active so the caller keeps the per-column path.
     */
    static ClientColumnSample retainedSample(PredictionTile resident, int x, int z, int step) {
        return retainedSample(resident,x,z,step,false);
    }

    static ClientColumnSample retainedSample(PredictionTile resident, int x, int z, int step, boolean preview) {
        return retainedSample(resident,x,z,step,preview,false);
    }

    static ClientColumnSample retainedSample(PredictionTile resident, int x, int z, int step, boolean preview, boolean display) {
        if (resident == null || resident.spacingBlocks() <= 0 || resident.samples() == null || resident.data().exteriorOnly) return null;
        int localX = (x - VssLodLayout.SAMPLE_MARGIN) * step;
        int localZ = (z - VssLodLayout.SAMPLE_MARGIN) * step;
        int oldStep = resident.spacingBlocks(), axis = resident.cellAxis() + 1;
        var progress=resident.data().surfaceRefinement;
        int fullGrid=axis+1;
        if(progress!=null && progress.length==fullGrid*fullGrid && localX%oldStep==0 && localZ%oldStep==0
                && localX>=-oldStep && localZ>=-oldStep && localX/oldStep<axis && localZ/oldStep<axis) {
            var sample=progress[(localZ/oldStep+1)*fullGrid+localX/oldStep+1];
            if(sample!=null && (display?sample.reusableForDisplay():sample.reusableFor(preview)))return sample;
        }
        if (localX < 0 || localZ < 0 || localX % oldStep != 0 || localZ % oldStep != 0
                || localX / oldStep >= axis || localZ / oldStep >= axis
                || resident.samples().length != axis * axis) return null;
        ClientColumnSample sample = resident.samples()[localZ / oldStep * axis + localX / oldStep];
        return sample != null && (display ? sample.reusableForDisplay() : sample.reusableFor(preview)) ? sample : null;
    }

    // Refinement passes never acquire new approximate server seeds.
    ClientColumnSample[] sampleGridFast(int x, int z, int step, int size, ClientColumnSample[] samples,
            boolean preview, boolean display, boolean basic, java.util.function.BooleanSupplier current) {
        return sampleGridFast(x, z, step, size, samples, preview, display, basic, false, current);
    }

    ClientColumnSample[] sampleGridFast(int baseBlockX, int baseBlockZ,
                                                int stepBlocks, int gridSize, ClientColumnSample[] samples, boolean preview, boolean display, boolean basicSurface, boolean allowPreviewSeeds,
                                                java.util.function.BooleanSupplier captureCurrent) {
        if (!captureCurrent.getAsBoolean()) return samples;
        boolean staged = owner.sampler().stagedSurface();
        boolean initialPreview = preview && allowPreviewSeeds && !display;
        if (staged || basicSurface) {
            owner.sampler().reuseSurfaceGrid(baseBlockX, baseBlockZ, stepBlocks, gridSize, samples, captureCurrent);
            if (!captureCurrent.getAsBoolean()) return samples;
        }
        if (staged && !basicSurface) {
            // A filtered LOD grid warms the regions needed by its surface hooks. Run
            // it first when dense. Sparse holes and other height grids need no warm-up.
            boolean grid = owner.sampler().supportsLodGrid();
            boolean volume = owner.sampler().floatingTerrain() || owner.sampler().basicInteriorTerrain();
            boolean previewFirst = volume || grid && stepBlocks < 16;
            if (!previewFirst) PredictionSurfaceRefinement.completeGridSlice(owner.sampler(),
                    baseBlockX, baseBlockZ, stepBlocks, gridSize, samples, captureCurrent);
            if (!captureCurrent.getAsBoolean()) return samples;
            if (volume || missingLodSamples(samples, 0, gridSize, gridSize, gridSize)) {
                // Even at the target resolution the surface wrapper marks holes pending.
                // Only its temporary fill may use the camera. Hooks always run in full.
                boolean pendingGrid = grid && owner.sampler() instanceof PredictionSurfaceTerrainSampler;
                fillGrid(baseBlockX, baseBlockZ, stepBlocks, gridSize, samples, true, false, true,
                        false, initialPreview || pendingGrid && allowPreviewSeeds, captureCurrent);
                if (!captureCurrent.getAsBoolean()) return samples;
            }
            for (int i = 0; i < samples.length; i++) {
                if (samples[i] != null && !samples[i].reusableFor(false))
                    samples[i] = PredictionSurfaceRefinement.basic(samples[i]);
            }
            if (previewFirst) PredictionSurfaceRefinement.completeGridSlice(owner.sampler(),
                    baseBlockX, baseBlockZ, stepBlocks, gridSize, samples, captureCurrent);
            return samples;
        }
        return fillGrid(baseBlockX, baseBlockZ, stepBlocks, gridSize, samples, preview, display,
                basicSurface, initialPreview, initialPreview, captureCurrent);
    }

    private ClientColumnSample[] fillGrid(int baseBlockX, int baseBlockZ, int stepBlocks, int gridSize,
            ClientColumnSample[] samples, boolean preview, boolean display, boolean basicSurface,
            boolean allowHints, boolean allowSparse, java.util.function.BooleanSupplier captureCurrent) {
        boolean floating = owner.sampler().floatingTerrain();
        boolean staged = owner.sampler().stagedSurface();
        if ((basicSurface ? owner.sampler().basicInteriorTerrain() : owner.sampler().interiorTerrain()) || floating) {
            long revision = owner.meshRevision.get();
            for (int z = 0; z < gridSize; z++) for (int x = 0; x < gridSize; x++) {
                if (!captureCurrent.getAsBoolean()) return samples;
                if (owner.closed || owner.paused || revision != owner.meshRevision.get() || Thread.currentThread().isInterrupted())
                    throw new java.util.concurrent.CancellationException();
                int i = z * gridSize + x;
                // End captures keep their real-world authority; generated islands need complete
                // columns from the first preview, without an earlier surface-only sampling pass.
                if (floating && samples[i] != null && samples[i].captured()) continue;
                // A captured height alone cannot replace the entire underground column.
                if (samples[i] == null || samples[i].volume() == null
                        || floating && PredictionExteriorColumns.profiled(samples[i]))
                    samples[i] = (basicSurface ? owner.sampler().sampleBasicInterior(baseBlockX + (x - VssLodLayout.SAMPLE_MARGIN) * stepBlocks,
                            baseBlockZ + (z - VssLodLayout.SAMPLE_MARGIN) * stepBlocks) : owner.sampler().sampleInterior(baseBlockX + (x - VssLodLayout.SAMPLE_MARGIN) * stepBlocks,
                            baseBlockZ + (z - VssLodLayout.SAMPLE_MARGIN) * stepBlocks));
            }
            return samples;
        }
        boolean hintPreview = allowHints && !owner.sampler().supportsLodGrid()
                && stepBlocks >= 4 && PredictionTerrainHints.supportedStep(stepBlocks, gridSize - 2 * VssLodLayout.SAMPLE_MARGIN) && Integer.bitCount(stepBlocks) == 1;
        if (hintPreview) {
            if (PredictionTerrainHints.demandEnabled()) Gate.GRID.hit();
            if (!captureCurrent.getAsBoolean()) return samples;
            if (PredictionTerrainHints.seedGrid(owner.sampler(), baseBlockX - VssLodLayout.SAMPLE_MARGIN * stepBlocks,
                    baseBlockZ - VssLodLayout.SAMPLE_MARGIN * stepBlocks, stepBlocks, gridSize, samples, staged)) {
                Gate.GRID_BYPASSES.hit();
                return samples;
            }
        }
        if (owner.sampler().supportsLodGrid()) {
            long revision = owner.meshRevision.get();
            if (!captureCurrent.getAsBoolean()) return samples;
            // LOD providers preserve occupied points. A completed checkpoint needs no dispatch.
            if (!missingLodSamples(samples, 0, gridSize, gridSize, gridSize)) return samples;
            // FTF can finish each filtered region across the full tile. Other backends keep small batches.
            if (owner.sampler().sampleLodGridRequest(baseBlockX - VssLodLayout.SAMPLE_MARGIN * stepBlocks,
                    baseBlockZ - VssLodLayout.SAMPLE_MARGIN * stepBlocks, stepBlocks,
                    gridSize, samples, preview, new PredictionGridRequest(allowSparse ? owner.gridOrigin : null, () -> {
                        if (owner.closed || owner.paused || Thread.currentThread().isInterrupted() || owner.meshRevision.get() != revision)
                            throw new java.util.concurrent.CancellationException();
                        return captureCurrent.getAsBoolean();
                    }))) return samples;
            sampleMissingLodPatches(samples, gridSize, owner.nearPreload.transit() != null, captureCurrent,
                    (x, z, width, height) -> {
                        if (owner.closed || owner.paused || Thread.currentThread().isInterrupted() || owner.meshRevision.get() != revision)
                            throw new java.util.concurrent.CancellationException();
                        owner.sampler().sampleLodGrid(baseBlockX + (x - VssLodLayout.SAMPLE_MARGIN) * stepBlocks,
                                baseBlockZ + (z - VssLodLayout.SAMPLE_MARGIN) * stepBlocks, stepBlocks,
                                width, height, samples, z * gridSize + x, gridSize, preview);
                    });
            return samples;
        }
        boolean firstFarGrid = preview && !display && allowSparse && allowHints && stepBlocks >= 32
                && gridSize == GpuTerrainKernel.SIDE && !strictDisplaySampling();
        if (firstFarGrid && owner.gpuPreviews.fill(baseBlockX, baseBlockZ, stepBlocks, samples,
                staged, captureCurrent)) return samples;
        if (!(owner.sampler() instanceof RustTerrainSampler rust)) {
            if (display && stepBlocks >= 4 && !strictDisplaySampling()) {
                return sampleJavaDisplayGrid(baseBlockX, baseBlockZ, stepBlocks, gridSize, samples,
                        captureCurrent);
            }
            if (!preview) return samples;
            long revision = owner.meshRevision.get();
            var terrain = owner.sampler();
            var materials = firstFarGrid && terrain.getClass() == ClientTerrainSampler.class
                    && ((baseBlockX | baseBlockZ | stepBlocks) & 15) == 0 ? terrain.previewBatch() : null;
            // Keep each 16x16 surface context hot across adjacent preview rows.
            // Never reorder unknown samplers, sparse one-point chunks or small grids.
            boolean group = staged && owner.sampler() instanceof PredictionSurfaceTerrainSampler
                    && stepBlocks > 0 && stepBlocks < 16 && (long)(gridSize-1)*stepBlocks >= 8*16;
            for (int z0=0,z1;z0<gridSize;z0=z1) {
                z1=group ? PredictionSurfaceRefinement.end(baseBlockZ,z0,stepBlocks,gridSize) : gridSize;
                for (int x0=0,x1;x0<gridSize;x0=x1) {
                    x1=group ? PredictionSurfaceRefinement.end(baseBlockX,x0,stepBlocks,gridSize) : gridSize;
                    for (int z=z0;z<z1;z++) for (int x=x0;x<x1;x++) {
                        if (!captureCurrent.getAsBoolean()) return samples;
                        if (owner.closed || owner.paused || revision != owner.meshRevision.get() || Thread.currentThread().isInterrupted()) {
                            throw new java.util.concurrent.CancellationException();
                        }
                        if (samples[z * gridSize + x] == null) {
                            int bx = baseBlockX + (x - VssLodLayout.SAMPLE_MARGIN) * stepBlocks;
                            int bz = baseBlockZ + (z - VssLodLayout.SAMPLE_MARGIN) * stepBlocks;
                            samples[z * gridSize + x] = materials == null ? terrain.samplePreview(bx, bz, stepBlocks)
                                    : terrain.batchedPreview(bx, bz, materials);
                        }
                    }
                }
            }
            return samples;
        }
        // Near staged previews still need interpolated density.
        boolean displayGrid = display || staged && basicSurface && stepBlocks <= 4;
        long revision = owner.meshRevision.get();
        if (displayGrid && !hintPreview && !strictDisplaySampling()
                && owner.gpuPreviews.display.fill(owner,rust,baseBlockX,baseBlockZ,stepBlocks,
                        gridSize,samples,captureCurrent)) return samples;
        // A distant 10x10 preview fits in two full-width JNI calls. Preserve
        // aligned 8x8 windows for staged surfaces, display and exact data.
        boolean wide = firstFarGrid && !staged;
        int batchWidth = wide ? gridSize : 8;
        int batchHeight = 64 / batchWidth;
        int region = displayGrid ? rust.displayRegionSize(gridSize) : gridSize;
        for (int bz = 0; bz < gridSize; bz += region) for (int bx = 0; bx < gridSize; bx += region) {
            for (int z = bz; z < Math.min(gridSize, bz + region); z += batchHeight) {
                for (int x = bx; x < Math.min(gridSize, bx + region); x += batchWidth) {
                    if (!captureCurrent.getAsBoolean()) return samples;
                    if (owner.closed || owner.paused || revision != owner.meshRevision.get() || Thread.currentThread().isInterrupted()) {
                        throw new java.util.concurrent.CancellationException();
                    }
                    int width = Math.min(batchWidth, gridSize - x), height = Math.min(batchHeight, gridSize - z);
                    int originX = baseBlockX + (x - VssLodLayout.SAMPLE_MARGIN) * stepBlocks;
                    int originZ = baseBlockZ + (z - VssLodLayout.SAMPLE_MARGIN) * stepBlocks;
                    if (displayGrid && hintPreview) rust.sampleBasicPreviewGridInPlace(originX, originZ, stepBlocks,
                            width, height, samples, z * gridSize + x, gridSize);
                    else if (displayGrid) rust.sampleDisplayGridInPlace(originX, originZ, stepBlocks,
                            width, height, samples, z * gridSize + x, gridSize);
                    else rust.sampleGridInPlace(originX, originZ, stepBlocks,
                            width, height, samples, z * gridSize + x, gridSize, preview);
                }
            }
        }
        return samples;
    }

    @FunctionalInterface
    interface LodPatch {
        void sample(int x, int z, int width, int height);
    }

    private static boolean missingLodSamples(ClientColumnSample[] samples, int offset, int stride,
                                             int width, int height) {
        for (int row = 0; row < height; row++, offset += stride)
            for (int i = offset; i < offset + width; i++) if (samples[i] == null) return true;
        return false;
    }

    static void sampleMissingLodPatches(ClientColumnSample[] samples, int size, boolean transit,
                                        java.util.function.BooleanSupplier current, LodPatch patch) {
        // The fallback provider has no cancellation callback inside a batch. In transit
        // bound its unchecked work to eight queries, without splitting whole-grid providers.
        int rows = transit ? 1 : 8;
        for (int z = 0; z < size; z += rows) for (int x = 0; x < size; x += 8) {
            int width = Math.min(8, size - x), height = Math.min(rows, size - z);
            if (!missingLodSamples(samples, z * size + x, size, width, height)) continue;
            if (!current.getAsBoolean()) return;
            patch.sample(x, z, width, height);
        }
    }

    static boolean strictDisplaySampling() {
        return Boolean.getBoolean("vss.strictDisplay")
                || System.getenv("VSS_STRICT_DISPLAY") != null;
    }

    /**
     * Java backends do not have the native display envelope.  Apply the same
     * conservative spatial reduction to their distant exterior grids while
     * keeping preview, near and interior paths unchanged.
     */
    private ClientColumnSample[] sampleJavaDisplayGrid(int baseBlockX, int baseBlockZ,
                                                        int stepBlocks, int gridSize,
                                                        ClientColumnSample[] samples,
                                                        java.util.function.BooleanSupplier captureCurrent) {
        long revision = owner.meshRevision.get();
        for (int z = 0; z < gridSize; z += 8) {
            for (int x = 0; x < gridSize; x += 8) {
                if (!captureCurrent.getAsBoolean()) return samples;
                if (owner.closed || owner.paused || revision != owner.meshRevision.get()
                        || Thread.currentThread().isInterrupted()) {
                    throw new java.util.concurrent.CancellationException();
                }
                int width = Math.min(8, gridSize - x);
                int height = Math.min(8, gridSize - z);
                ClientColumnSample[] retained = new ClientColumnSample[width * height];
                for (int row = 0; row < height; row++) {
                    System.arraycopy(samples, (z + row) * gridSize + x, retained, row * width, width);
                }
                final int patchX = x;
                final int patchZ = z;
                ClientColumnSample[] batch = PredictionAdaptiveDisplayGrid.sample(stepBlocks, retained,
                        index -> {
                            if (!captureCurrent.getAsBoolean()
                                    || owner.closed || owner.paused || revision != owner.meshRevision.get()
                                    || Thread.currentThread().isInterrupted()) {
                                throw new java.util.concurrent.CancellationException();
                            }
                            int localX = index % width;
                            int localZ = index / width;
                            ClientColumnSample existing = retained[index];
                            if (existing != null && !existing.approximate()
                                    && (existing.flags() & ClientColumnSample.FLAG_DISPLAY) == 0
                                    && !existing.captured()) return existing;
                            return owner.sampler().sampleForLod(
                                    baseBlockX + (patchX + localX - VssLodLayout.SAMPLE_MARGIN) * stepBlocks,
                                    baseBlockZ + (patchZ + localZ - VssLodLayout.SAMPLE_MARGIN) * stepBlocks,
                                    stepBlocks);
                        });
                if (width == 8 && height == 8) {
                    boolean accepted = java.util.Arrays.stream(batch)
                            .allMatch(value -> value != null
                                    && (value.flags() & ClientColumnSample.FLAG_DISPLAY) != 0);
                    if (accepted) {
                        owner.metrics.adaptiveDisplayAccepted.increment();
                        owner.metrics.adaptiveDisplayFilled.add(28);
                    } else {
                        owner.metrics.adaptiveDisplayRejected.increment();
                    }
                }
                for (int row = 0; row < height; row++) {
                    System.arraycopy(batch, row * width, samples, (z + row) * gridSize + x, width);
                }
            }
        }
        return samples;
    }

    ClientColumnSample sampleAt(int blockX, int blockZ, int lod, int stepBlocks) {
        if (owner.sampler().interiorTerrain()) return owner.sampler().sampleInterior(blockX, blockZ);
        ClientColumnSample point = cachedSample(blockX, blockZ);
        // Four supersampled heights cannot stand in for the missing anchor's runs.
        if (point == null && owner.sampler().providesFullColumns())
            point = owner.sampler().floatingTerrain() ? owner.sampler().sampleInterior(blockX, blockZ)
                    : owner.sampler().sampleForLod(blockX, blockZ, stepBlocks);
        if (point != null && stepBlocks == 1) return point;
        if (stepBlocks > 1) {
            ClientColumnSample base = point != null ? point : owner.sampler().sampleForLod(blockX, blockZ, stepBlocks);
            return owner.capturedTerrain.sample(blockX, blockZ, stepBlocks, base);
        }
        // Keep the LOD hook for custom backends. Both Java paths sample only
        // the exterior surface; near tiles also reuse the column cache.
        if (stepBlocks >= 16) {
            return owner.sampler().sampleForLod(blockX, blockZ, stepBlocks);
        }
        // The full the sample grid resolves one column per grid node at
        // every level, so intermediate spacings keep their own sample instead
        // of blending four neighbours: a blended representative erases the
        // per-column steps that give distant terrain its block structure.
        if (stepBlocks >= 2) {
            return sampleSingle(blockX, blockZ);
        }
        if (VSSClientConfig.CONFIG.predictionSupersample && lod <= 1) {
            ClientColumnSample a = sampleSingle(blockX - 1, blockZ - 1);
            ClientColumnSample b = sampleSingle(blockX + 1, blockZ - 1);
            ClientColumnSample c = sampleSingle(blockX - 1, blockZ + 1);
            ClientColumnSample d = sampleSingle(blockX + 1, blockZ + 1);
            int surface = (a.surfaceY() + b.surfaceY() + c.surfaceY() + d.surfaceY()) / 4;
            int fluidY = (a.fluidY() + b.fluidY() + c.fluidY() + d.fluidY()) / 4;
            return new ClientColumnSample(surface, fluidY, a.biomeIndex(), a.topBlockIndex(),
                    a.structureIndex(), a.treeKind(), a.treeDensity(), a.treeHeight(), a.fluid(),
                    a.flags(), a.groundFeatureKind(), a.underBlockIndex(), a.deepBlockIndex(),
                    a.surfaceBottom(), a.lowerTop(), a.lowerBottom(), a.spanFloor());
        }
        return sampleSingle(blockX, blockZ);
    }

    ClientColumnSample cachedGridSample(int blockX, int blockZ, int step, PredictionCapturedTerrain.GridReader reader) {
        if (step < 16) {
            ClientColumnSample real = reader.exact(blockX, blockZ);
            return owner.capturedTerrain.gridSeed(real != null ? real : cachedPrediction(blockX, blockZ));
        }
        // Coarse grids read area mips later, without probing thousands of unrelated fine chunk records.
        return owner.sampleStore == null ? null
                : owner.capturedTerrain.gridSeed(owner.sampleStore.get(PredictionTileManager.pack(blockX, blockZ)));
    }

    private ClientColumnSample cachedSample(int blockX, int blockZ) {
        ClientColumnSample real = owner.capturedTerrain.exact(blockX, blockZ);
        return owner.capturedTerrain.gridSeed(real != null ? real : cachedPrediction(blockX, blockZ));
    }

    private ClientColumnSample cachedPrediction(int blockX, int blockZ) {
        long sampleKey = PredictionTileManager.pack(blockX, blockZ);
        ClientColumnSample sample = owner.sampleCache.get(sampleKey);
        if (sample == null && owner.sampleStore != null) {
            sample = owner.sampleStore.get(sampleKey);
            if (sample != null) owner.sampleCache.put(sampleKey, sample);
        }
        return sample;
    }

    private ClientColumnSample sampleSingle(int blockX, int blockZ) {
        long sampleKey = PredictionTileManager.pack(blockX, blockZ);
        ClientColumnSample sample = owner.sampler().interiorTerrain() ? null : cachedSample(blockX, blockZ);
        if (sample == null) {
            sample = owner.sampler().sampleSurface(blockX, blockZ);
            owner.sampleCache.put(sampleKey, sample);
            // Prediction grids persist in compressed tile files. The small
            // legacy sample store now contains authoritative captures only.
        }
        return sample;
    }
}
