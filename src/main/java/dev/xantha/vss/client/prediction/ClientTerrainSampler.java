package dev.xantha.vss.client.prediction;

import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import it.unimi.dsi.fastutil.longs.Long2IntLinkedOpenHashMap;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.core.QuartPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import java.util.HashMap;
import java.util.Map;

/**
 * Small deterministic sampler owned by VSS. It deliberately has no dependency
 * on another terrain mod or on client chunk storage, so it can run safely on a
 * worker thread while the authoritative VSS columns arrive in the foreground.
 * Subclasses (the rust graph sampler) replace surfaceY/sample wholesale.
 */
public class ClientTerrainSampler implements AutoCloseable {
    private final long seed;
    private final DimensionProfile profile;
    private long dimensionSalt;
    private java.util.function.Supplier<String> legacyCacheIdentity;
    private String predictionBackend = "kind=legacy";
    private String predictionCacheNamespace;
    private String terrainBackendOverride;
    private String featureNumbering;
    private final NoiseBasedChunkGenerator generator;
    private final RandomState randomState;
    private final LevelHeightAccessor heights;
    private final int seaLevel;
    private final DensityFunction finalDensity;
    private final DensityFunction initialDensity;
    private final DensityCompilation densityCompilation;
    private final boolean initialDensityIsConstant;
    private final boolean lavaOcean;
    private final BiomeSource biomeSource;
    private final net.minecraft.world.level.biome.Climate.Sampler climate;
    private final PredictionClimateSampler climateOptimization;
    private final PredictionBiomeCache biomeCache;
    private final Map<Holder<Biome>, Integer> biomeIndices;
    private net.minecraft.core.RegistryAccess decorationAccess;
    private net.minecraft.world.level.dimension.DimensionType decorationDimensionType;
    private com.google.gson.JsonObject structureTemplates = new com.google.gson.JsonObject();
    private String structurePredictionRejection;
    private final int floorY;
    private final int ceilingY;
    private final TerrainFunction customSurface;
    private final ClientSurfaceResolver surfaceMaterials;
    // Preview-only cache: never used by surfaceY, exact materials or decoration.
    private final ThreadLocal<Long2IntLinkedOpenHashMap> previewHeights = ThreadLocal.withInitial(() -> {
        var cache = new Long2IntLinkedOpenHashMap(256);
        cache.defaultReturnValue(Integer.MIN_VALUE); // Outside the dimension height range.
        return cache;
    });
    // Vanilla allocates one SinglePointContext per density sample. The density
    // march issues dozens of them per column, so reuse one per thread, exactly
    // as NoiseChunk itself is a reusable FunctionContext.
    private final ThreadLocal<MutablePoint> points = ThreadLocal.withInitial(MutablePoint::new);
    private volatile PredictionBiomeCache previewBiomes;
    private boolean cacheExactHeights;
    private final ThreadLocal<PredictionHeightCache> exactHeights = ThreadLocal.withInitial(PredictionHeightCache::new);

    @FunctionalInterface
    public interface TerrainFunction {
        int surfaceY(int blockX, int blockZ);
    }

    private volatile Map<net.minecraft.resources.ResourceLocation, Integer> captureBiomeNames;
    private volatile java.util.List<String> cachedBiomeNames;
    private volatile Map<String,Integer> persistedBiomeIndices;

    int captureBiomeIndex(Holder<Biome> biome, int fallback) {
        if (biome == null) return fallback;
        var context = decorationContext();
        if (context != this) return context.captureBiomeIndex(biome, fallback);
        Integer known = biomeIndices.get(biome);
        if (known != null) return known;
        var names = captureBiomeNames;
        if (names == null) {
            var prepared = new HashMap<net.minecraft.resources.ResourceLocation, Integer>();
            biomeIndices.forEach((holder, index) -> holder.unwrapKey().ifPresent(key -> prepared.put(key.location(), index)));
            captureBiomeNames = names = Map.copyOf(prepared);
        }
        var key = biome.unwrapKey().orElse(null);
        return key == null ? fallback : names.getOrDefault(key.location(), fallback);
    }

    public ClientTerrainSampler(long seed, DimensionProfile profile) {
        this.seed = seed;
        this.profile = profile;
        this.dimensionSalt = PredictionCacheStorage.fingerprint(profile) ^ profile.dimension().hashCode();
        this.generator = null;
        this.randomState = null;
        this.heights = null;
        this.seaLevel = profile.minY() + Math.min(profile.height() - 1, 63 - profile.minY());
        this.finalDensity = null;
        this.initialDensity = null;
        this.densityCompilation = null;
        this.initialDensityIsConstant = false;
        this.lavaOcean = false;
        this.biomeSource = null;
        this.climate = null;
        this.climateOptimization = null;
        this.biomeCache = null;
        this.biomeIndices = Map.of();
        this.floorY = profile.minY();
        this.ceilingY = profile.minY() + profile.height() - 1;
        this.customSurface = null;
        this.surfaceMaterials = null;
    }

    /** Creates a sampler for a third-party terrain backend without exposing
     * VSS internals or requiring reflection into another mod. */
    public static ClientTerrainSampler custom(long seed, DimensionProfile profile,
                                              TerrainFunction surface) {
        if (surface == null) throw new IllegalArgumentException("surface function is null");
        return new ClientTerrainSampler(seed, profile, surface);
    }

    private ClientTerrainSampler(long seed, DimensionProfile profile, TerrainFunction surface) {
        this.seed = seed;
        this.profile = profile;
        this.dimensionSalt = PredictionCacheStorage.fingerprint(profile) ^ profile.dimension().hashCode();
        this.generator = null;
        this.randomState = null;
        this.heights = null;
        this.seaLevel = profile.minY() + Math.min(profile.height() - 1, 63 - profile.minY());
        this.finalDensity = null;
        this.initialDensity = null;
        this.densityCompilation = null;
        this.initialDensityIsConstant = false;
        this.lavaOcean = false;
        this.biomeSource = null;
        this.climate = null;
        this.climateOptimization = null;
        this.biomeCache = null;
        this.biomeIndices = Map.of();
        this.floorY = profile.minY();
        this.ceilingY = profile.minY() + profile.height() - 1;
        this.customSurface = surface;
        this.surfaceMaterials = null;
    }

    /**
     * Copies a fully decoded sampler while replacing only its surface
     * function.  Compatibility adapters use this for generators which keep
     * Minecraft's biome/feature context but replace the terrain height
     * calculation in a mixin (for example BetterEnd's PAULEVS generator).
     */
    static ClientTerrainSampler withSurfaceOverride(ClientTerrainSampler source,
                                                     TerrainFunction surface) {
        if (source == null) throw new IllegalArgumentException("sampler is null");
        if (surface == null) throw new IllegalArgumentException("surface function is null");
        return new ClientTerrainSampler(source, surface);
    }

    ClientTerrainSampler(ClientTerrainSampler source, TerrainFunction surface) {
        this.seed = source.seed;
        this.profile = source.profile;
        this.dimensionSalt = source.dimensionSalt;
        this.predictionBackend = source.predictionBackend;
        this.predictionCacheNamespace = source.predictionCacheNamespace;
        this.terrainBackendOverride = source.terrainBackendOverride;
        this.featureNumbering = source.featureNumbering;
        this.generator = source.generator;
        this.randomState = source.randomState;
        this.heights = source.heights;
        this.seaLevel = source.seaLevel;
        this.finalDensity = source.finalDensity;
        this.initialDensity = source.initialDensity;
        this.densityCompilation = source.densityCompilation;
        this.initialDensityIsConstant = source.initialDensityIsConstant;
        this.cacheExactHeights = source.cacheExactHeights;
        this.lavaOcean = source.lavaOcean;
        this.biomeSource = source.biomeSource;
        this.climate = source.climate;
        this.climateOptimization = source.climateOptimization;
        this.biomeCache = source.biomeCache;
        this.biomeIndices = source.biomeIndices;
        this.decorationAccess = source.decorationAccess;
        this.decorationDimensionType = source.decorationDimensionType;
        this.structureTemplates = source.structureTemplates;
        this.structurePredictionRejection = source.structurePredictionRejection;
        this.floorY = source.floorY;
        this.ceilingY = source.ceilingY;
        this.customSurface = surface;
        this.surfaceMaterials = source.surfaceMaterials;
    }

    ClientTerrainSampler(long seed, DimensionProfile profile, NoiseBasedChunkGenerator generator,
                         RandomState randomState, LevelHeightAccessor heights, int seaLevel) {
        this(seed, profile, generator, randomState, heights, seaLevel, null, null);
    }

    ClientTerrainSampler(long seed, DimensionProfile profile, NoiseBasedChunkGenerator generator,
                         RandomState randomState, LevelHeightAccessor heights, int seaLevel,
                         ClientWorldgenRegistries registries, net.minecraft.core.RegistryAccess access) {
        this.seed = seed;
        this.profile = profile;
        this.dimensionSalt = PredictionCacheStorage.fingerprint(profile) ^ profile.dimension().hashCode();
        this.generator = generator;
        this.randomState = randomState;
        this.heights = heights;
        this.seaLevel = seaLevel;
        NoiseRouter router = FreeTerraForgedCompat.predictionRouter(randomState);
        // Both router roots share one memo. Minecraft's density graph is a DAG,
        // so a subexpression common to the initial and final density is reached
        // again from a sibling parent and a single-slot memo catches it.
        DensityFunction[] roots = DensityMemo.wrapRoots(PredictionDensityReplacements.apply(
                new dev.xantha.vss.api.worldgen.DensityFunctionReplacements.Context(seed,
                        registries == null ? access : registries.access(), randomState),
                router.finalDensity(), router.initialDensityWithoutJaggedness()));
        var rawProperties = new PredictionRawDensity();
        this.cacheExactHeights = !"off".equals(System.getProperty("vss.javaHeightCache"))
                && rawProperties.inspect(roots[0]).pure() && rawProperties.inspect(roots[1]).pure();
        this.densityCompilation = new DensityCompilation(roots);
        DensityFunction[] compiledRoots = densityCompilation.roots();
        this.finalDensity = compiledRoots[0];
        this.initialDensity = compiledRoots[1];
        this.initialDensityIsConstant = initialDensity.minValue() == initialDensity.maxValue();
        this.lavaOcean = generator.generatorSettings().value().defaultFluid().is(Blocks.LAVA);
        this.biomeSource = generator.getBiomeSource();
        this.climateOptimization = new PredictionClimateSampler(randomState.sampler());
        this.climate = climateOptimization.sampler();
        this.biomeCache = new PredictionBiomeCache(biomeSource, climate);
        Map<Holder<Biome>, Integer> indices = new HashMap<>();
        int index = 0;
        for (Holder<Biome> biome : biomeSource.possibleBiomes()) {
            indices.put(biome, index++);
        }
        this.biomeIndices = Map.copyOf(indices);
        this.decorationAccess = registries == null ? access : registries.access();
        if (registries != null) this.structureTemplates = registries.templates();
        this.structurePredictionRejection = registries == null ? null : registries.structurePredictionRejection();
        this.floorY = heights.getMinBuildHeight();
        this.ceilingY = heights.getMaxBuildHeight() - 1;
        this.customSurface = null;
        this.surfaceMaterials = access == null ? null : new ClientSurfaceResolver(generator, randomState,
                heights, access.registryOrThrow(net.minecraft.core.registries.Registries.BIOME), biomeCache);
    }

    ClientColumnSample resolveSurface(ClientColumnSample sample, int x, int z, TerrainFunction terrain) {
        return surfaceMaterials == null ? sample : surfaceMaterials.resolve(sample, x, z, terrain);
    }

    ClientColumnSample resolvePreviewSurface(ClientColumnSample sample, int x, int z, TerrainFunction terrain) {
        return surfaceMaterials == null ? sample : surfaceMaterials.resolvePreview(sample, x, z, terrain);
    }

    private final java.util.concurrent.ConcurrentMap<Holder<Biome>, Integer> previewGroundMaterials =
            new java.util.concurrent.ConcurrentHashMap<>();

    int previewGroundBlock(int x, int floor, int z) {
        var biome = previewBiome(x, floor - 1, z);
        return previewGroundMaterials.computeIfAbsent(biome, holder -> {
            String path = holder.unwrapKey().map(key -> key.location().getPath()).orElse("");
            if (path.equals("windswept_gravelly_hills")
                    && WwooSurfaceFeatures.gravelPreview(generator.getBiomeGenerationSettings(holder))) {
                return net.minecraft.core.registries.BuiltInRegistries.BLOCK.getId(Blocks.GRAVEL);
            }
            // Runtime hooks can replace vanilla biome materials. A generic grass
            // guess must not overwrite a material already resolved by native rules.
            if (!lavaOcean && (holder.unwrapKey().map(key -> switch (key.location().toString()) {
                        case "terrestria:dunes", "terrestria:canyon" -> true;
                        default -> false;
                    }).orElse(false)
                    || holder.tags().anyMatch(tag -> switch (tag.location().toString()) {
                        case "c:is_desert", "forge:is_desert" -> true;
                        default -> false;
                    }))) return PredictionMaterialPalette.representativeBlock("desert", false, false, false);
            if (path.equals("stony_peaks") || path.equals("stony_shore") || path.equals("windswept_hills"))
                return PredictionMaterialPalette.stoneIndex();
            int block = PredictionMaterialPalette.representativeBlock(path, false, lavaOcean, false);
            return block == PredictionMaterialPalette.grassBlockIndex() ? ClientColumnSample.NO_BLOCK : block;
        });
    }

    public DimensionProfile profile() {
        return profile;
    }

    // Set once before publication, only for an untransformed decoder snapshot.
    String decodedGeneratorHash;
    final void bindPredictionBackend(String diagnostics, String cacheNamespace) {
        predictionBackend = diagnostics;
        predictionCacheNamespace = cacheNamespace;
    }
    public final String predictionBackendDiagnostics() { return predictionBackend; }
    final String predictionCacheNamespace() { return predictionCacheNamespace; }
    final void terrainBackendOverride(String id) { terrainBackendOverride = id; }
    final String terrainBackendOverride() { return terrainBackendOverride; }
    /** Bound before the cache is opened: the identity WorldgenFeatureSteps.restore returned for this context's generator. */
    final void bindFeatureNumbering(String identity) { featureNumbering = identity; }
    /** Null when the client sorted the features itself. Ask the decoration context. */
    final String featureNumbering() { return featureNumbering; }

    boolean supportsLodGrid() { return false; }
    boolean sampleLodGrid(int x, int z, int step, int width, int height, ClientColumnSample[] target,
                         int offset, int stride, boolean preview) { return false; }

    /** True when this backend handled the whole request, including a capture change partway through. */
    boolean sampleLodGridRequest(int x, int z, int step, int size, ClientColumnSample[] target,
                                 boolean preview, java.util.function.BooleanSupplier valid) { return false; }

    long cacheFingerprint() { return dimensionSalt ^ profile.dimension().hashCode(); }

    /** Bound before publication; migrated records keep their original sampling salt. */
    final void bindCacheFingerprint(long fingerprint) {
        dimensionSalt = fingerprint ^ profile.dimension().hashCode();
        ClientTerrainSampler context = decorationContext();
        if (context != this) context.bindCacheFingerprint(fingerprint);
    }

    final void legacyCacheIdentity(java.util.function.Supplier<String> identity) { legacyCacheIdentity = identity; }
    final java.util.function.Supplier<String> legacyCacheIdentity() { return legacyCacheIdentity; }

    private volatile Holder<Biome>[] cachedBiomeHolders;
    Holder<Biome> cacheBiomeHolder(int index) {
        var context=decorationContext();
        if(context!=this)return context.cacheBiomeHolder(index);
        var holders=cachedBiomeHolders;
        if(holders==null) {
            @SuppressWarnings("unchecked") Holder<Biome>[] prepared=(Holder<Biome>[])new Holder<?>[biomeIndices.size()];
            biomeIndices.forEach((holder,slot)->prepared[slot]=holder);
            cachedBiomeHolders=holders=prepared;
        }
        return index>=0 && index<holders.length ? holders[index]:null;
    }

    java.util.List<String> cacheBiomes() {
        ClientTerrainSampler context = decorationContext();
        if (context != this) return context.cacheBiomes();
        var cached = cachedBiomeNames;
        if (cached != null) return cached;
        String[] names = new String[biomeIndices.size()];
        biomeIndices.forEach((biome, index) -> names[index] = biome.unwrapKey()
                .map(key -> key.location().toString()).orElse(""));
        return cachedBiomeNames = java.util.List.of(names);
    }

    final Map<String,Integer> cacheBiomeIndices() {
        var indices = persistedBiomeIndices;
        if (indices == null) {
            var names = cacheBiomes();
            var prepared = new HashMap<String,Integer>();
            for (int i=0;i<names.size();i++) if (!names.get(i).isEmpty()) prepared.put(names.get(i),i);
            persistedBiomeIndices = indices = Map.copyOf(prepared);
        }
        return indices;
    }

    /** Batch hook in persisted-palette order; native samplers override climate selection. */
    void sampleBiomeIndices(int[] quartPositions, int count, int[] indices) {
        var palette = cacheBiomeIndices();
        var context = decorationContext();
        for (int i=0;i<count;i++) {
            if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
            var biome = context.noiseBiome(quartPositions[i*3], quartPositions[i*3+1], quartPositions[i*3+2]);
            var key = biome == null ? null : biome.unwrapKey().orElse(null);
            indices[i] = key == null ? -1 : palette.getOrDefault(key.location().toString(), -1);
        }
    }

    /** Resolve missing identity once before persistence, using the same exposed height as Voxy tinting. */
    int resolveBiomeIndices(ClientColumnSample[] samples, int grid, int baseX, int baseZ, int step) {
        var names = cacheBiomes();
        if (names.isEmpty()) return 0;
        boolean missing = false;
        for (var sample : samples) {
            int index=sample.biomeIndex();
            if (index<0 || index>=names.size() || names.get(index).isEmpty()) { missing=true; break; }
        }
        if (!missing) return 0;
        var slots = new HashMap<Long,Integer>();
        int[] positions = new int[samples.length*3], sampleSlots = new int[samples.length];
        java.util.Arrays.fill(sampleSlots, -1);
        int count = 0;
        for (int z=0;z<grid;z++) for (int x=0;x<grid;x++) {
            if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
            int at=z*grid+x; var sample=samples[at];
            int index=sample.biomeIndex();
            if (index>=0 && index<names.size() && !names.get(index).isEmpty()) continue;
            int qx=QuartPos.fromBlock(baseX+(x-1)*step), qz=QuartPos.fromBlock(baseZ+(z-1)*step);
            int qy=QuartPos.fromBlock((sample.hasFluid()?sample.fluidY():sample.surfaceY())-1);
            long key=net.minecraft.core.BlockPos.asLong(qx,qy,qz);
            Integer slot=slots.get(key);
            if (slot==null) {
                slot=count++; slots.put(key,slot);
                positions[slot*3]=qx; positions[slot*3+1]=qy; positions[slot*3+2]=qz;
            }
            sampleSlots[at]=slot;
        }
        if (count==0) return 0;
        int[] indices = new int[count];
        sampleBiomeIndices(positions, count, indices);
        int changed = 0;
        for (int at=0;at<sampleSlots.length;at++) {
            int slot=sampleSlots[at];
            if (slot>=0 && indices[slot]>=0) {
                samples[at]=samples[at].withBiomeIndex(indices[slot]); changed++;
            }
        }
        return changed;
    }

    /** Ceiling worlds need occupancy throughout the column, not an exterior heightfield. */
    boolean stagedSurface() { return false; }
    PredictionCellSource nativeCells() { return null; }
    void reuseSurfaceGrid(int baseX, int baseZ, int step, int grid, ClientColumnSample[] samples,
                          java.util.function.BooleanSupplier current) { }

    /** Dense grids can use a chunk's actual columns directly when that is cheaper than two passes. */
    boolean preferChunkSurfaceGrid(int stepBlocks) { return false; }
    /** Display templates are independent of the full-volume surface implementation. */
    boolean supportsFarDecorations() {
        // A height callback alone has no biome feature graph or trustworthy planting surface.
        return generator != null && customSurface == null && surfaceMaterials != null && !biomeIndices.isEmpty()
                && (profile.dimension().equals(net.minecraft.world.level.Level.NETHER.location())
                    || !interiorTerrain() && (decorationDimensionType == null || !decorationDimensionType.hasCeiling()))
                && decorationAccess != null
                && decorationAccess.registry(net.minecraft.core.registries.Registries.PLACED_FEATURE).isPresent();
    }

    void refineSurfaceChunk(int baseX,int baseZ,int step,int grid,ClientColumnSample[] samples,
                            int fromX,int toX,int fromZ,int toZ,java.util.function.BooleanSupplier current) {
        for(int z=fromZ;z<toZ;z++)for(int x=fromX;x<toX;x++) {
            int i=z*grid+x;
            if(!PredictionSurfaceRefinement.required(samples[i]))continue;
            if(!current.getAsBoolean() || Thread.currentThread().isInterrupted())throw new java.util.concurrent.CancellationException();
            samples[i]=sampleInterior(baseX+(x-VssLodLayout.SAMPLE_MARGIN)*step,baseZ+(z-VssLodLayout.SAMPLE_MARGIN)*step);
        }
    }
    boolean basicInteriorTerrain() { return interiorTerrain(); }
    ClientColumnSample sampleBasicInterior(int x, int z) { return sampleInterior(x,z); }

    boolean interiorTerrain() {
        return profile.dimension().equals(net.minecraft.world.level.Level.NETHER.location());
    }

    /** Floating islands need full columns even when their top is flat or very distant. */
    boolean floatingTerrain() {
        return profile.dimension().equals(net.minecraft.world.level.Level.END.location())
                && generator != null && customSurface == null;
    }

    /** A LOD source can supply the same vertical coverage through its own grid dispatch. */
    boolean providesFullColumns() { return floatingTerrain(); }

    int interiorMinY() { return floorY; }

    PredictionColumnVolume exteriorColumn(int x, int z) {
        if (generatorContext() == null || randomStateContext() == null || customSurface != null) return null;
        var column = generatorContext().getBaseColumn(x, z, heights, randomStateContext());
        int rock = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getId(Blocks.STONE);
        return PredictionColumnVolume.sample(floorY, ceilingY - floorY + 1,
                y -> column.getBlock(y).isAir() ? -1 : rock, ignored -> 0);
    }

    private volatile PredictionJavaExterior exteriorSampler;
    private PredictionJavaExterior exteriorSampler() {
        var result=exteriorSampler;
        if(result==null)synchronized(this){
            result=exteriorSampler;
            if(result==null)exteriorSampler=result=new PredictionJavaExterior(generator,randomState,heights);
        }
        return result;
    }

    /** Exact union over the whole coarse footprint; null means the anchor roof is untrusted. */
    boolean[] exteriorFootprint(int x, int z, int step, int bottom, int top,
                                java.util.function.BooleanSupplier valid) {
        if (top <= bottom) return null;
        if (generator != null && randomState != null && customSurface == null)
            return exteriorSampler().sample(x,z,step,bottom,top,valid);
        boolean[] occupied = new boolean[top - bottom];
        int missing = occupied.length;
        for (int dz = 0; dz < step; dz++) for (int dx = 0; dx < step; dx++) {
            if (!valid.getAsBoolean() || Thread.currentThread().isInterrupted())
                throw new java.util.concurrent.CancellationException();
            var column = exteriorColumn(x + dx, z + dz);
            if (column == null || dx == 0 && dz == 0 && !column.occupied(top - 1, false)) return null;
            for (int r = 0; r < column.size(); r++)
                for (int y = Math.max(bottom, column.bottom(r)); y < Math.min(top, column.top(r)); y++)
                    if (!occupied[y - bottom]) { occupied[y - bottom] = true; missing--; }
            if (missing == 0) return occupied;
        }
        return occupied;
    }

    interface SamplingScope extends AutoCloseable { @Override void close(); }

    /** Mutable sampling work belongs to this worker request and ends even on cancellation. */
    SamplingScope exteriorRequest() { return () -> {}; }

    /** Own backend scratch across terrain, biome, exterior and decoration phases of one task. */
    SamplingScope terrainRequest() { return surfaceMaterials == null ? () -> {} : surfaceMaterials.request(); }

    /** A backend may retain immutable seed terrain when authoritative captures change. */
    ClientColumnSample retainAfterCapture(ClientColumnSample sample) {
        // Staged generation builds seed-only volumes. Captures and derived samples
        // have separate provenance and must be resolved again from their sources.
        return stagedSurface() && sample != null && !sample.captured()
                && sample.reusableFor(false) && sample.volume() != null ? sample : null;
    }

    boolean[][] exteriorFootprints(int[] x, int[] z, int step, int[] bottom, int[] top, int count,
                                   java.util.function.BooleanSupplier valid) {
        boolean[][] result = new boolean[count][];
        for (int index = 0; index < count; index++)
            result[index] = exteriorFootprint(x[index], z[index], step, bottom[index], top[index], valid);
        return result;
    }

    ClientColumnSample resolveStagedColumn(ClientColumnSample sample, int x, int z, TerrainFunction terrain) {
        if (surfaceMaterials == null) return null;
        surfaceMaterials.bindStagedZoom(seed);
        return surfaceMaterials.resolveStagedColumn(sample, x, z, terrain);
    }

    ClientColumnSample resolveInterior(ClientColumnSample sample, int x, int z) {
        return resolveInterior(sample,x,z,this::surfaceY);
    }

    ClientColumnSample resolveInterior(ClientColumnSample sample, int x, int z, TerrainFunction terrain) {
        return surfaceMaterials == null ? sample : surfaceMaterials.resolveInterior(sample,x,z,terrain);
    }

    ClientColumnSample sampleInterior(int x, int z) {
        if (generator == null || finalDensity == null) throw new IllegalStateException("No interior density backend");
        var registry = net.minecraft.core.registries.BuiltInRegistries.BLOCK;
        // Minecraft's interpolated density column; no chunk, structures or decoration generation.
        var column = generator.getBaseColumn(x, z, heights, randomState);
        return resolveInterior(PredictionColumnVolume.sample(floorY, ceilingY - floorY + 1,
                y -> column.getBlock(y).isAir() ? -1 : registry.getId(column.getBlock(y).getBlock()),
                block -> {
                    var state = registry.byId(block).defaultBlockState();
                    return state.getFluidState().isEmpty() ? 0 : state.is(Blocks.LAVA) ? 2 : 1;
                }).asSample(), x, z);
    }

    /** Returns a stable surface estimate in absolute block coordinates. */
    public int surfaceY(int blockX, int blockZ) {
        if (customSurface != null) {
            // A custom generator may use the dimension floor to represent a
            // genuine void column (BetterEnd's outer End does this).  Do not
            // turn that void into a one-block phantom floor.
            return Math.max(profile.minY(),
                    Math.min(profile.minY() + profile.height() - 1,
                            customSurface.surfaceY(blockX, blockZ)));
        }
        if (generator != null) {
            // Keep the raw solid boundary. the uses this value to decide
            // whether a column needs a sea/lava surface; the mesh builder
            // raises fluid cells to seaLevel separately.
            return densitySurfaceY(blockX, blockZ);
        }
        double continental = valueNoise(blockX * 0.0018, blockZ * 0.0018, 0x243F6A8885A308D3L);
        double erosion = valueNoise(blockX * 0.0065, blockZ * 0.0065, 0x13198A2E03707344L);
        double detail = valueNoise(blockX * 0.021, blockZ * 0.021, 0xA4093822299F31D0L);
        double normalized = continental * 0.62 + erosion * 0.26 + detail * 0.12;
        int amplitude = Math.max(12, Math.min(96, profile.height() / 5));
        int result = seaLevel + (int) Math.round(normalized * amplitude);
        return Math.max(profile.minY() + 1, Math.min(profile.minY() + profile.height() - 1, result));
    }

    public int groundY(int blockX, int blockZ) {
        if (customSurface != null || generator == null) {
            return surfaceY(blockX, blockZ);
        }
        return densitySurfaceY(blockX, blockZ);
    }

    /** Decoded generator context for optional terrain compatibility adapters. */
    NoiseBasedChunkGenerator generatorContext() {
        return generator;
    }

    /** Decoded random state whose climate sampler is used by modded biomes. */
    RandomState randomStateContext() {
        return randomState;
    }

    /** Decoded biome source, including modded End biome-source implementations. */
    BiomeSource biomeSourceContext() {
        return biomeSource;
    }

    /** Null only for height-only sources without a biome context. Subclasses may supply their own source. */
    Holder<Biome> noiseBiome(int quartX, int quartY, int quartZ) {
        if (biomeCache != null) return biomeCache.get(quartX, quartY, quartZ);
        var source = biomeSourceContext();
        var state = randomStateContext();
        return source == null || state == null ? null
                : PredictionBiomeCache.sample(source, state.sampler(), quartX, quartY, quartZ);
    }

    ClientTerrainSampler decorationContext() { return this; }

    ClientColumnSample wallEvidence(int x, int z, ClientColumnSample sample) {
        if (generatorContext() == null || randomStateContext() == null) return sample;
        var column = generatorContext().getBaseColumn(x, z,
                net.minecraft.world.level.LevelHeightAccessor.create(profile.minY(), profile.height()), randomStateContext());
        return PredictionWallEvidence.inspect(sample, profile.minY(), y -> {
            var state = column.getBlock(y);
            return !state.isAir() && state.getFluidState().isEmpty();
        });
    }

    String biomeCacheDiagnostics() {
        return biomeCache == null ? "unavailable" : biomeCache.diagnostics();
    }

    java.util.Map<String, ?> samplingPerformance() { return java.util.Map.of(); }

    String densityCompilerDiagnostics() {
        return densityCompilation == null ? "state=unavailable" : densityCompilation.diagnostics();
    }

    java.util.Map<String, Object> compiledClimateStats() {
        return climateOptimization == null ? java.util.Map.of() : climateOptimization.compiledClimate.snapshot();
    }

    String climateCompilerDiagnostics() {
        return climateOptimization == null ? "state=unavailable" : climateOptimization.diagnostics() + "," + climateOptimization.horizontalDiagnostics();
    }

    void cancelDensityCompilation() {
        if (densityCompilation != null) densityCompilation.close();
        if (climateOptimization != null) climateOptimization.close();
    }

    void bindHorizontalClimate(long world, com.google.gson.JsonObject document) { if (climateOptimization != null) climateOptimization.bindHorizontal(world, randomState, document, seed); }
    void detachHorizontalClimate() { if (climateOptimization != null) climateOptimization.detachHorizontal(); }

    @Override public void close() { cancelDensityCompilation(); }

    com.google.gson.JsonObject structureTemplates() { return structureTemplates; }
    String structurePredictionRejection() { return structurePredictionRejection; }

    net.minecraft.core.RegistryAccess decorationAccess() {
        return decorationAccess;
    }

    /** See ClientSurfaceResolver.bindBiomeZoom; the resolver is shared with samplers derived from this one. */
    void bindSurfaceBiomeZoom(long seed) {
        if (surfaceMaterials != null) surfaceMaterials.bindBiomeZoom(seed);
    }

    void bindDimensionType(com.google.gson.JsonObject generatorRoot) {
        if (generatorRoot != null && generatorRoot.has("vss_dimension_type"))
            decorationContext().decorationDimensionType = net.minecraft.world.level.dimension.DimensionType.DIRECT_CODEC
                    .parse(com.mojang.serialization.JsonOps.INSTANCE, generatorRoot.get("vss_dimension_type")).getOrThrow();
    }

    net.minecraft.world.level.dimension.DimensionType dimensionTypeContext() {
        if (decorationDimensionType != null) return decorationDimensionType;
        // Compatibility with old snapshots. A custom dimension may share a
        // differently named type, so never silently substitute the overworld.
        var access = decorationAccess();
        if (access != null) {
            var registry = access.registry(net.minecraft.core.registries.Registries.DIMENSION_TYPE);
            if (registry.isPresent()) {
                var type = registry.get().getOptional(profile.dimension());
                if (type.isPresent()) return type.get();
            }
        }
        throw new UnsupportedOperationException("Missing prediction dimension type snapshot for " + profile.dimension());
    }

    /** Stable resource-colormap identity, or unavailable for opaque color providers. */
    long colorCacheFingerprint() {
        return colorCacheFingerprint(PredictionColorCache.RESOURCES);
    }

    long colorCacheFingerprint(PredictionColorCache resources) {
        // Only our decoded resolver is covered by the worldgen snapshot and
        // these colormaps. Opaque integrations must opt in with their own identity.
        return getClass() == ClientTerrainSampler.class && biomeSource != null && randomState != null
                ? resources.fingerprint() : Long.MIN_VALUE;
    }

    /** Expensive backends can publish a smaller coverage grid before final refinement. */
    int initialTerrainCellAxis(int lod) { return generator == null ? VssLodLayout.TILE_QUADS : PredictionWorkOrder.initialCellAxis(lod); }

    /** Samples all metadata needed by the Packed-quad mesh pipeline. */
    public ClientColumnSample sample(int blockX, int blockZ) {
        if (generator != null && biomeSource != null && climate != null)
            return sampleDecodedSurface(blockX, blockZ);
        int surface = surfaceY(blockX, blockZ);
        return new ClientColumnSample(surface, surface, -1,
                PredictionMaterialPalette.representativeBlock(null, false, false, false), 0,
                0, 0, 0, 0, 0, 0,
                PredictionMaterialPalette.dirtIndex(),
                PredictionMaterialPalette.stoneIndex(),
                ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN,
                ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN);
    }

    /**
     * Prediction displays the outer surface at every LOD. Placed features
     * generate decoration separately; neither stage needs underground spans.
     */
    /** Stable display-only ground; exact placement and captured terrain use their own samples. */
    ClientColumnSample sampleDisplay(int x, int z) { return sampleForLod(x, z, 1); }

    public ClientColumnSample sampleForLod(int blockX, int blockZ, int stepBlocks) {
        return sampleSurface(blockX, blockZ);
    }

    /** Coarse/medium stage only; spacing alone must never select approximation. */
    public ClientColumnSample samplePreview(int x, int z, int stepBlocks) {
        if (generator == null || biomeSource == null || climate == null) {
            // Opaque integrations retain their existing LOD hook and deferral
            // semantics; a noise preview cannot replace an unknown generator.
            return stepBlocks >= 16 ? sampleForLod(x,z,stepBlocks) : sampleSurface(x,z);
        }
        return samplePreview(x,z);
    }

    public ClientColumnSample samplePreview(int x, int z) {
        if (generator == null || biomeSource == null || climate == null) return sampleSurface(x, z);
        return previewColumn(x, z, this::previewSurfaceY, false);
    }

    // Neither the primary probe nor material-rule neighbours may seed the normal height caches.
    final ClientColumnSample sampleSparsePreview(int x, int z) {
        if (customSurface != null || finalDensity == null || generator == null || biomeSource == null || climate == null)
            return samplePreview(x, z);
        // Preview material rules can ask for this same height several times. Keep it local:
        // sparse probes must never populate the filtered height caches.
        int floor = uncachedPreviewHeight(x, z);
        return previewColumn(x, z, (bx, bz) -> bx == x && bz == z ? floor : uncachedPreviewHeight(bx, bz), true);
    }

    GpuDensityPlan gpuPlan() throws ReflectiveOperationException {
        if (customSurface != null || finalDensity == null || initialDensityIsConstant || generator == null
                || biomeSource == null || climate == null || floorY != -64 || ceilingY != 319 || lavaOcean)
            throw new IllegalArgumentException("unsupported terrain");
        return GpuDensityPlan.compile(initialDensity, finalDensity, floorY, ceilingY);
    }

    final ClientSurfaceResolver.PreviewBatch previewBatch() {
        return customSurface == null && generator != null && biomeSource != null && climate != null
                && surfaceMaterials != null && surfaceMaterials.reusablePreview()
                ? surfaceMaterials.new PreviewBatch(this::uncachedPreviewHeight) : null;
    }

    final ClientColumnSample batchedPreview(int x, int z, ClientSurfaceResolver.PreviewBatch batch) {
        batch.column(x, z, previewSurfaceY(x, z));
        return previewColumn(x, z, batch, false);
    }

    final ClientColumnSample gpuPreview(int x, int z, int height, ClientSurfaceResolver.PreviewBatch batch) {
        if (batch != null) {
            batch.column(x, z, height);
            return previewColumn(x, z, batch, true);
        }
        return previewColumn(x, z, (bx, bz) -> bx == x && bz == z ? height : uncachedPreviewHeight(bx, bz), true);
    }

    private int uncachedPreviewHeight(int x, int z) {
        if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
        return computeDensitySurfaceY(x, z);
    }

    private ClientColumnSample previewColumn(int x, int z, TerrainFunction heights, boolean sparse) {
        int floor = heights.surfaceY(x, z);
        boolean empty = floor == floorY;
        var fluidState = generator.generatorSettings().value().defaultFluid();
        int fluid = !empty && floor < seaLevel && !fluidState.getFluidState().isEmpty()
                ? (lavaOcean ? 2 : 1) : 0;
        int fluidY = fluid == 0 ? floor : seaLevel;
        // Under deep water the bed can lie in a cave biome. The ice and the colour of the water follow the biome at its surface.
        int biomeY = Math.max(floor, fluidY) - 1;
        var biome = sparse ? PredictionBiomeCache.sample(biomeSource, climate, x >> 2, biomeY >> 2, z >> 2)
                : previewBiome(x, biomeY, z);
        boolean snow = biome.value().coldEnoughToSnow(new net.minecraft.core.BlockPos(x,
                fluid == 0 ? floor : fluidY - 1, z));
        int flags = ClientColumnSample.FLAG_APPROXIMATE | (sparse ? ClientColumnSample.FLAG_SPARSE_PREVIEW : 0)
                | (empty ? ClientColumnSample.FLAG_NO_SURFACE : 0)
                | (snow ? (fluid == 1 ? ClientColumnSample.FLAG_SNOW | ClientColumnSample.FLAG_ICE
                : ClientColumnSample.FLAG_SNOW) : 0);
        String path = biome.unwrapKey().map(k -> k.location().getPath()).orElse("");
        var sample = basicSample(floor, biomeIndices.getOrDefault(biome, ClientColumnSample.NO_BLOCK),
                fluidY, fluid, PredictionMaterialPalette.representativeBlock(path, snow, lavaOcean, false), flags);
        // Bypass overrides that request exact columns/erosion/river correction.
        return empty || surfaceMaterials == null ? sample
                : surfaceMaterials.resolvePreview(sample, x, z, heights);
    }

    int previewSurfaceY(int x, int z) {
        if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
        // Opaque custom terrain must retain its own generator, never the base router.
        if (customSurface != null || finalDensity == null) return surfaceY(x, z);
        long key = (long)x << 32 | z & 0xffffffffL;
        var cache = previewHeights.get();
        int cached = cache.getAndMoveToLast(key);
        if (cached != Integer.MIN_VALUE) return cached;
        // Sparse vertical probes can skip an upper terrain layer and keep a cave floor.
        // Reuse the initial-density guided solver; preview still skips full surface/decoration work.
        int floor = densitySurfaceY(x, z);
        cache.putAndMoveToLast(key, floor);
        if (cache.size() > 4096) cache.removeFirstInt();
        return floor;
    }

    private Holder<Biome> previewBiome(int x,int y,int z) {
        var cache = previewBiomes;
        if (cache == null) synchronized (this) {
            if (previewBiomes == null) previewBiomes = new PredictionBiomeCache(biomeSource,climate);
            cache = previewBiomes;
        }
        return cache.get(x >> 2,y >> 2,z >> 2);
    }

    /** As noiseBiome. A preview may take the biome from unfiltered terrain, as its columns do, and so waits for no terrain. */
    Holder<Biome> noiseBiomeForLod(int quartX, int quartY, int quartZ, boolean preview) {
        return preview && biomeSource != null ? previewBiome(quartX << 2, quartY << 2, quartZ << 2) : noiseBiome(quartX, quartY, quartZ);
    }

    private volatile PredictionBedPatches bedPatches;
    private volatile PredictionSeaIce seaIce;

    /**
     * Gives the predicted water of a finished grid what the game's decoration steps leave there: patches in its bed and ice.
     * The first sample stands one step, in blocks, before baseX and baseZ; the array changes in place. Captured columns stay as
     * they are, and a repeated call changes nothing. Any prediction worker may call this; it may wait for terrain as noiseBiome does.
     */
    void finishWater(ClientColumnSample[] samples, int grid, int baseX, int baseZ, int step) {
        var context = decorationContext();
        if (context != this) {
            context.finishWater(samples, grid, baseX, baseZ, step);
            return;
        }
        if (generatorContext() == null || biomeSourceContext() == null) return;
        boolean wet = false;
        for (var sample : samples) if (PredictionSeaIce.predictedWater(sample)) { wet = true; break; }
        if (!wet) return;
        prepareWater();
        bedPatches.apply(samples, grid, baseX, baseZ, step);
        seaIce.apply(samples, grid, baseX, baseZ, step);
    }

    /** What a sample of a finished grid becomes in a cell of this size, in blocks. Finished grids of larger cells lack some details. */
    ClientColumnSample reducedWater(ClientColumnSample sample, int step) {
        if ((sample.flags() & ClientColumnSample.FLAG_BED_PATCH) == 0) return sample;
        var context = decorationContext();
        if (context != this) return context.reducedWater(sample, step);
        if (step <= PredictionBedPatches.COARSEST_STEP_BLOCKS || !PredictionSeaIce.predictedWater(sample)
                || generatorContext() == null || biomeSourceContext() == null) return sample;
        prepareWater();
        return bedPatches.reduced(sample, step);
    }

    private void prepareWater() {
        if (seaIce == null) synchronized (this) {
            if (seaIce == null) {
                bedPatches = new PredictionBedPatches(this, PredictionPlacementExecutor.unmodified(net.minecraft.world.level.levelgen.feature.DiskFeature.class));
                seaIce = new PredictionSeaIce(this);
            }
        }
    }

    int surfaceColorForLod(int x, int y, int z, boolean preview) {
        return preview && biomeSource != null ? previewBiome(x,y,z).value().getGrassColor(x,z) : surfaceColor(x,y,z);
    }
    int foliageColorForLod(int x, int y, int z, boolean preview) {
        return preview && biomeSource != null ? 0xff000000 | previewBiome(x,y,z).value().getFoliageColor() : foliageColor(x,y,z);
    }
    int waterTintForLod(int x, int y, int z, boolean preview) {
        return preview && biomeSource != null ? 0xb2000000 | previewBiome(x,y,z).value().getWaterColor() : waterTint(x,y,z);
    }

    /** Real surface rules and fluid/weather data, without underground or placement-hint scans. */
    public ClientColumnSample sampleSurface(int blockX, int blockZ) {
        // Native/custom samplers override sample and must keep that backend.
        if (generator == null || biomeSource == null || climate == null) return sample(blockX, blockZ);
        return sampleDecodedSurface(blockX, blockZ);
    }

    private ClientColumnSample sampleDecodedSurface(int blockX, int blockZ) {
        int surface = surfaceY(blockX, blockZ);
        boolean submerged = surface < seaLevel;
        int fluidKind = submerged ? (lavaOcean ? 2 : 1) : 0;
        int fluidY = submerged ? seaLevel : surface;
        int biomeY = Math.max(surface, fluidY) - 1;
        Holder<Biome> biome = noiseBiome(
                QuartPos.fromBlock(blockX), QuartPos.fromBlock(biomeY),
                QuartPos.fromBlock(blockZ));
        String biomePath = biome.unwrapKey().map(key -> key.location().getPath()).orElse("");
        boolean snow = (fluidKind == 1 && biome.value().coldEnoughToSnow(
                new net.minecraft.core.BlockPos(blockX, fluidY - 1, blockZ)))
                || (fluidKind == 0 && biome.value().coldEnoughToSnow(
                new net.minecraft.core.BlockPos(blockX, surface, blockZ)));
        int biomeIndex = biomeIndices.getOrDefault(biome, ClientColumnSample.NO_BLOCK);
        int flags = snow ? (fluidKind == 1
                ? ClientColumnSample.FLAG_SNOW | ClientColumnSample.FLAG_ICE
                : ClientColumnSample.FLAG_SNOW) : 0;
        int topBlock = PredictionMaterialPalette.representativeBlock(biomePath,
                snow, lavaOcean, false);
        return resolveSurface(basicSample(surface, biomeIndex, fluidY, fluidKind, topBlock, flags),
                blockX, blockZ, this::surfaceY);
    }

    private ClientColumnSample basicSample(int surface, int biomeIndex, int fluidY,
                                            int fluidKind, int topBlock, int flags) {
        return new ClientColumnSample(surface, fluidY, biomeIndex, topBlock,
                0, 0, 0, 0, fluidKind, flags | ClientColumnSample.FLAG_SURFACE_ONLY, 0,
                PredictionMaterialPalette.dirtIndex(), PredictionMaterialPalette.stoneIndex(),
                ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN,
                ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN);
    }

    boolean snowAt(int index, net.minecraft.core.BlockPos pos) {
        var holder = cacheBiomeHolder(index);
        if (holder == null) return false;
        // Prediction describes generated terrain. Live precipitation can be
        // redirected to a season or a world that the prediction holder never joined.
        var biome = holder.value();
        return biome.getModifiedClimateSettings().hasPrecipitation() && biome.coldEnoughToSnow(pos);
    }

    public int seaLevel() {
        return seaLevel;
    }

    public boolean exactWorldgen() {
        return generator != null || customSurface != null;
    }

    public int fluidColor() {
        return lavaOcean ? 0xE0D9572B : 0xB22D78C5;
    }

    /** Vanilla biome water multiplier; texture luminance is applied by the mesh palette. */
    public int waterTint(int blockX, int y, int blockZ) {
        if (biomeSource == null || randomState == null) return 0xB23F76E4;
        Holder<Biome> biome = noiseBiome(QuartPos.fromBlock(blockX),
                QuartPos.fromBlock(y), QuartPos.fromBlock(blockZ));
        return 0xB2000000 | biome.value().getWaterColor();
    }

    /** Returns a biome-derived land tint, leaving mesh shading to the builder. */
    public int surfaceColor(int blockX, int y, int blockZ) {
        if (biomeSource == null || randomState == null) {
            return 0;
        }
        Holder<Biome> biome = noiseBiome(
                QuartPos.fromBlock(blockX), QuartPos.fromBlock(y), QuartPos.fromBlock(blockZ));
        int grass = biome.value().getGrassColor(blockX, blockZ);
        // The seed prediction decides the biome; the visible colour must come
        // from Minecraft's own biome resolver.  Do not replace it with a
        // path-name palette: modded biomes and resource packs can use colors
        // that have no relationship to their registry path.
        return grass;
    }

    /**
     * The column biome's foliage colour (the tint vanilla applies to leaves),
     * 0 when no biome context exists.  Feature stamps use it so predicted
     * canopies match the trees the world actually generates instead of the
     * spawn biome's registry tint.
     */
    public int foliageColor(int blockX, int y, int blockZ) {
        if (biomeSource == null || randomState == null) {
            return 0;
        }
        Holder<Biome> biome = noiseBiome(
                QuartPos.fromBlock(blockX), QuartPos.fromBlock(y),
                QuartPos.fromBlock(blockZ));
        return 0xFF000000 | biome.value().getFoliageColor();
    }

    /** Two-stage density march: a coarse estimate followed by an 8-block
     * march and binary boundary refinement. This avoids constructing a chunk
     * for every LOD sample while evaluating Minecraft's real final density. */
    int densitySurfaceY(int blockX, int blockZ) {
        if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
        if (!cacheExactHeights) return computeDensitySurfaceY(blockX, blockZ);
        var cache = exactHeights.get();
        int found = cache.get(blockX, blockZ);
        if (found != Integer.MIN_VALUE) return found;
        int result = computeDensitySurfaceY(blockX, blockZ);
        cache.put(blockX, blockZ, result);
        return result;
    }

    private int computeDensitySurfaceY(int blockX, int blockZ) {
        if (initialDensityIsConstant) {
            return fullMarch(blockX, blockZ);
        }
        int estimate = estimateSurface(blockX, blockZ);
        int upper = Math.min(ceilingY, estimate + 40);
        if (solid(blockX, upper, blockZ)) {
            return scanUp(blockX, blockZ, upper);
        }
        int lower = Math.max(floorY, estimate - 40);
        int found = marchDown(blockX, blockZ, upper, lower);
        return found == Integer.MIN_VALUE ? fullMarch(blockX, blockZ) : found;
    }

    private int fullMarch(int blockX, int blockZ) {
        if (solid(blockX, ceilingY, blockZ)) {
            return ceilingY + 1;
        }
        int found = marchDown(blockX, blockZ, ceilingY, floorY);
        return found == Integer.MIN_VALUE ? floorY : found;
    }

    private int estimateSurface(int blockX, int blockZ) {
        int low = floorY;
        int high = ceilingY + 1;
        while (high - low > 1) {
            int mid = low + (high - low) / 2;
            if (initialDensity.compute(context(blockX, mid, blockZ)) > 0.0D) {
                low = mid;
            } else {
                high = mid;
            }
        }
        return low;
    }

    private boolean solid(int blockX, int y, int blockZ) {
        return finalDensity.compute(context(blockX, y, blockZ)) > 0.0D;
    }

    private DensityFunction.FunctionContext context(int blockX, int y, int blockZ) {
        MutablePoint point = points.get();
        point.x = blockX;
        point.y = y;
        point.z = blockZ;
        return point;
    }

    private int scanUp(int blockX, int blockZ, int startY) {
        int current = startY;
        while (current < ceilingY) {
            int next = Math.min(ceilingY, current + 8);
            if (!solid(blockX, next, blockZ)) {
                return refine(blockX, current, next, blockZ) + 1;
            }
            current = next;
        }
        return ceilingY + 1;
    }

    private int marchDown(int blockX, int blockZ, int startY, int stopY) {
        int previous = startY;
        for (int y = startY - 8; y >= stopY; y -= 8) {
            if (solid(blockX, y, blockZ)) {
                return refine(blockX, y, previous, blockZ) + 1;
            }
            previous = y;
        }
        return Integer.MIN_VALUE;
    }

    private int refine(int blockX, int low, int high, int blockZ) {
        while (high - low > 1) {
            int mid = low + (high - low) / 2;
            if (solid(blockX, mid, blockZ)) {
                low = mid;
            } else {
                high = mid;
            }
        }
        return low;
    }

    public int[] sampleChunk(int chunkX, int chunkZ) {
        int[] heights = new int[256];
        int index = 0;
        int baseX = chunkX << 4;
        int baseZ = chunkZ << 4;
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                heights[index++] = surfaceY(baseX + x, baseZ + z);
            }
        }
        return heights;
    }

    private double valueNoise(double x, double z, long salt) {
        int x0 = floor(x);
        int z0 = floor(z);
        double tx = smooth(x - x0);
        double tz = smooth(z - z0);
        double a = lattice(x0, z0, salt);
        double b = lattice(x0 + 1, z0, salt);
        double c = lattice(x0, z0 + 1, salt);
        double d = lattice(x0 + 1, z0 + 1, salt);
        return lerp(lerp(a, b, tx), lerp(c, d, tx), tz);
    }

    private double lattice(int x, int z, long salt) {
        long value = seed ^ dimensionSalt ^ salt;
        value += 0x9E3779B97F4A7C15L * x;
        value += 0xC2B2AE3D27D4EB4FL * z;
        value ^= value >>> 30;
        value *= 0xBF58476D1CE4E5B9L;
        value ^= value >>> 27;
        value *= 0x94D049BB133111EBL;
        value ^= value >>> 31;
        return (value / (double) Long.MAX_VALUE) * 0.5;
    }

    private static int floor(double value) {
        int truncated = (int) value;
        return value < truncated ? truncated - 1 : truncated;
    }

    private static double smooth(double value) {
        return value * value * (3.0 - 2.0 * value);
    }

    private static double lerp(double a, double b, double t) {
        return a + (b - a) * t;
    }

    /**
     * Reusable single-point context. The vanilla record allocates a new one per
     * density sample; NoiseChunk itself is a reusable mutable FunctionContext,
     * so callers are already required not to retain the context.
     */
    private static final class MutablePoint implements DensityFunction.FunctionContext {
        private int x, y, z;

        @Override public int blockX() { return x; }
        @Override public int blockY() { return y; }
        @Override public int blockZ() { return z; }
    }
}
