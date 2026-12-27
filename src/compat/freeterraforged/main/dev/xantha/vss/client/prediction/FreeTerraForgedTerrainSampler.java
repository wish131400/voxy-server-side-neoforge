package dev.xantha.vss.client.prediction;

import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;

/** Ensures density and biome queries can see FreeTerraForged's filtered tiles. */
final class FreeTerraForgedTerrainSampler extends ClientTerrainSampler implements AutoCloseable {
    @Override boolean supportsFarDecorations() { return !interiorTerrain(); }
    private final FreeTerraForgedSamples sparseSamples;
    private final FreeTerraForgedCells cells;
    private final FreeTerraForgedNativeCells nativeCells;
    private final AutoCloseable runtimeOwner;
    private final FreeTerraForgedWater water;
    private final FreeTerraForgedSurfaceRules previewRules;
    private final FreeTerraForgedSamples exactSamples = new FreeTerraForgedSamples(32768);
    // Neighbouring tiles and their refinement grids revisit these small, surface-only samples.
    private final FreeTerraForgedSamples previewSamples = new FreeTerraForgedSamples(32768);
    private volatile FreeTerraForgedExterior exterior;
    private volatile boolean closed;

    FreeTerraForgedTerrainSampler(DimensionProfile profile, NoiseBasedChunkGenerator generator,
            RandomState randomState, LevelHeightAccessor heights,
            ClientWorldgenRegistries registries, RegistryAccess clientRegistries) {
        this(profile, generator, randomState, heights, registries, clientRegistries, null);
    }

    FreeTerraForgedTerrainSampler(DimensionProfile profile, NoiseBasedChunkGenerator generator,
            RandomState randomState, LevelHeightAccessor heights,
            ClientWorldgenRegistries registries, RegistryAccess clientRegistries, AutoCloseable runtimeOwner) {
        super(profile.seed(), profile, generator, randomState, heights,
                generator.generatorSettings().value().seaLevel(), registries, clientRegistries);
        try {
            var api = new FreeTerraForgedCompat.Api(randomState.getClass().getClassLoader(),
                    FreeTerraForgedCompat.variant(randomState));
            Object context = api.context.invoke(randomState);
            cells = context == null ? null : new FreeTerraForgedCells(context);
            nativeCells = FreeTerraForgedNativeCells.create(context, cells);
            sparseSamples = cells != null && cells.supportsSparsePreview() ? new FreeTerraForgedSamples(32768) : null;
            this.runtimeOwner = runtimeOwner;
            water = context == null ? null : new FreeTerraForgedWater(context);
            previewRules = context != null && api.variant == dev.xantha.vss.common.worldgen.FreeTerraForgedVariant.ULTRA
                    ? new FreeTerraForgedSurfaceRules(context) : null;
            dev.xantha.vss.common.VSSLogger.info("VSS FreeTerraForged adapter ready: dimension="
                    + profile.dimension() + ", filteredTerrain=" + (cells != null)
                    + ", sparsePreview=" + (sparseSamples != null)
                    + ", storage=" + (cells == null ? "inactive" : cells.tiled() ? "tile" : "chunk"));
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("FreeTerraForged filtered tile API unavailable", failure);
        }
    }

    @Override FreeTerraForgedNativeCells nativeCells() { return nativeCells; }

    private Object prepare(int blockX, int blockZ) {
        return cells == null || FreeTerraForgedDensity.coarse() ? null : cells.cellAt(blockX, blockZ);
    }

    private synchronized FreeTerraForgedExterior exterior() {
        if (closed) throw new java.util.concurrent.CancellationException();
        if (exterior == null) exterior = new FreeTerraForgedExterior(generatorContext(), randomStateContext(),
                LevelHeightAccessor.create(profile().minY(), profile().height()));
        return exterior;
    }

    @Override boolean[] exteriorFootprint(int x, int z, int step, int bottom, int top,
            java.util.function.BooleanSupplier valid) {
        return exteriorFootprints(new int[]{x}, new int[]{z}, step, new int[]{bottom}, new int[]{top}, 1, valid)[0];
    }

    @Override boolean[][] exteriorFootprints(int[] xs, int[] zs, int step, int[] bottoms, int[] tops, int count,
            java.util.function.BooleanSupplier valid) {
        return FreeTerraForgedDensity.coarse(false, () -> exterior().sample(xs, zs, step, bottoms, tops, count, valid));
    }

    @Override SamplingScope exteriorRequest() { return exterior().request(); }

    @Override SamplingScope terrainRequest() {
        var surface = super.terrainRequest();
        if (cells == null) return surface;
        var region = cells.request();
        return () -> { try { region.close(); } finally { surface.close(); } };
    }

    @Override ClientColumnSample retainAfterCapture(ClientColumnSample sample) {
        // Captures, area mips and city summaries belong to mutable inputs. Seed-only
        // surfaces and their sampled occupancy remain valid within this sampler.
        // Enrichment still visits new cliffs and floods from retained overhangs.
        return sample == null || sample.captured() || !sample.reusableFor(false)
                || sample.floating() || PredictionExteriorColumns.interiorVolume(sample)
                ? null : sample;
    }

    private final java.util.concurrent.atomic.LongAdder surfaceRuleNanos = new java.util.concurrent.atomic.LongAdder();

    @Override java.util.Map<String, ?> samplingPerformance() {
        return java.util.Map.of("ftf", java.util.Map.of(
                "sparse", sparseSamples == null ? java.util.Map.of() : sparseSamples.performanceSnapshot(),
                "exact", exactSamples.performanceSnapshot(), "preview", previewSamples.performanceSnapshot(),
                "filteredStorage", cells == null ? java.util.Map.of() : cells.performanceSnapshot(),
                "taskChunks", cells == null ? java.util.Map.of() : cells.requestPerformance(),
                "columnSurfaceRuleNanos", surfaceRuleNanos.sum()));
    }

    @Override String densityCompilerDiagnostics() {
        var active = exterior;
        return super.densityCompilerDiagnostics() + ",ftfExterior={" + (active == null ? "state=idle" : active.diagnostics()) + "}"
                + ",ftfSamples={" + exactSamples.diagnostics() + "},ftfPreviews={" + previewSamples.diagnostics() + "}"
                + ",ftfRegions={" + (cells == null ? "state=idle" : cells.diagnostics()) + "}";
    }

    @Override public int surfaceY(int x, int z) { prepare(x, z); return super.surfaceY(x, z); }
    @Override public int groundY(int x, int z) { prepare(x, z); return super.groundY(x, z); }
    @Override Holder<Biome> noiseBiome(int x, int y, int z) {
        if (cells != null && !FreeTerraForgedDensity.coarse()) cells.load(x << 2, z << 2);
        return super.noiseBiome(x, y, z);
    }

    @Override public ClientColumnSample sampleForLod(int x, int z, int stepBlocks) {
        return sampleSurface(x, z);
    }

    @Override ClientColumnSample sampleDisplay(int x, int z) { return samplePreview(x, z); }

    @Override public ClientColumnSample sampleSurface(int x, int z) {
        return exactSamples.get(x, z, () -> FreeTerraForgedDensity.coarse(false, () -> super.sampleSurface(x, z)));
    }

    @Override int previewSurfaceY(int x, int z) {
        // Normal previews retain filtered geometry. Only the gated sparse grid bypasses this method.
        return FreeTerraForgedDensity.coarse(false, () -> {
            prepare(x, z);
            return super.previewSurfaceY(x, z);
        });
    }

    @Override public ClientColumnSample samplePreview(int x, int z) {
        return previewSamples.get(x, z, () -> FreeTerraForgedDensity.coarse(true, () -> previewRules == null
                ? super.samplePreview(x,z) : previewRules.preview(() -> super.samplePreview(x,z))));
    }

    private ClientColumnSample distantPreview(int x, int z) {
        // Reuse a finished filtered answer, but never wait for a filtered region to be generated.
        var filtered = previewSamples.cached(x, z);
        return filtered != null ? filtered : sparseSamples.get(x, z,
                () -> FreeTerraForgedDensity.coarse(true, () -> sampleSparsePreview(x, z)));
    }

    @Override boolean supportsLodGrid() { return true; }

    @Override boolean sampleLodGridRequest(int x, int z, int step, int size, ClientColumnSample[] target,
                                          boolean preview, java.util.function.BooleanSupplier valid) {
        sampleLodGrid(x, z, step, size, size, target, 0, size, preview, valid);
        return true;
    }

    @Override boolean sampleLodGrid(int x, int z, int step, int width, int height,
            ClientColumnSample[] target, int offset, int stride, boolean preview) {
        return sampleLodGrid(x, z, step, width, height, target, offset, stride, preview, () -> true);
    }

    boolean sampleLodGrid(int x, int z, int step, int width, int height,
            ClientColumnSample[] target, int offset, int stride, boolean preview,
            java.util.function.BooleanSupplier valid) {
        var origin = sparseSamples == null ? null : PredictionGridRequest.sparseOrigin(preview, step, valid);
        FreeTerraForgedGrid.Query query = preview ? this::samplePreview : this::sampleSurface;
        return FreeTerraForgedGrid.sample(x, z, step, width, height, target, offset, stride, () -> {
            if (closed || Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
            return valid.getAsBoolean();
        }, query, origin, this::distantPreview);
    }

    @Override Holder<Biome> noiseBiomeForLod(int x, int y, int z, boolean preview) {
        return FreeTerraForgedDensity.coarse(preview, () -> super.noiseBiomeForLod(x, y, z, preview));
    }
    @Override int surfaceColorForLod(int x,int y,int z,boolean preview) {
        return FreeTerraForgedDensity.coarse(preview, () -> super.surfaceColorForLod(x,y,z,preview));
    }
    @Override int foliageColorForLod(int x,int y,int z,boolean preview) {
        return FreeTerraForgedDensity.coarse(preview, () -> super.foliageColorForLod(x,y,z,preview));
    }
    @Override int waterTintForLod(int x,int y,int z,boolean preview) {
        return FreeTerraForgedDensity.coarse(preview, () -> super.waterTintForLod(x,y,z,preview));
    }

    @Override ClientColumnSample resolveSurface(ClientColumnSample sample, int x, int z, TerrainFunction terrain) {
        if (water != null && !FreeTerraForgedDensity.coarse()) {
            try {
                Object cell = prepare(x, z);
                int waterY = cell == null ? Integer.MIN_VALUE : Math.min(
                        profile().minY() + profile().height(), water.surfaceY(cell));
                if (waterY > sample.surfaceY() && waterY > sample.fluidY()) {
                    int flags = sample.flags() & ~(ClientColumnSample.FLAG_SNOW | ClientColumnSample.FLAG_ICE);
                    if (noiseBiome(x >> 2, (waterY - 1) >> 2, z >> 2).value().coldEnoughToSnow(
                            new net.minecraft.core.BlockPos(x, waterY - 1, z))) {
                        flags |= ClientColumnSample.FLAG_SNOW | ClientColumnSample.FLAG_ICE;
                    }
                    sample = new ClientColumnSample(sample.surfaceY(), waterY, sample.biomeIndex(), sample.topBlockIndex(),
                            sample.structureIndex(), sample.treeKind(), sample.treeDensity(), sample.treeHeight(), 1, flags,
                            sample.groundFeatureKind(), sample.underBlockIndex(), sample.deepBlockIndex(),
                            sample.surfaceBottom(), sample.lowerTop(), sample.lowerBottom(), sample.spanFloor());
                }
            } catch (RuntimeException | Error failure) { throw failure; }
            catch (Throwable failure) { throw new IllegalStateException("FreeTerraForged surface water sampling failed", failure); }
        }
        long started = System.nanoTime();
        try { return super.resolveSurface(sample, x, z, terrain); }
        finally { surfaceRuleNanos.add(System.nanoTime() - started); }
    }

    @Override public void close() {
        synchronized (this) {
            closed = true;
            if (nativeCells != null) nativeCells.close();
            exactSamples.close(); previewSamples.close();
            if (sparseSamples != null) sparseSamples.close();
            if (exterior != null) exterior.close();
        }
        try {
            if (runtimeOwner != null) runtimeOwner.close();
            else if (cells != null) cells.close();
        }
        catch (Exception failure) {
            dev.xantha.vss.common.VSSLogger.warn("Could not release FreeTerraForged prediction tile cache", failure);
        }
        finally { super.close(); }
    }
}
