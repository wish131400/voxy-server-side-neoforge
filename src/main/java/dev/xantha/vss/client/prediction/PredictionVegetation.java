package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSClientConfig;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.neoforged.fml.ModList;

/** World-coordinate vegetation shared by all prediction LOD levels. */
final class PredictionVegetation {
    static final int PREDICATE_SETTINGS_VERSION = 1 << 8;
    // Invalidate incomplete structure placements/finished meshes, keeping raw terrain samples.
    static final int STRUCTURE_RUNTIME_SETTINGS_VERSION = 1 << 12;
    // Reject End surfaces/finished voxels generated with an unseeded biome sampler.
    static final int END_CLIMATE_SETTINGS_VERSION = 1 << 13;
    // Empty decoration/finished voxel records from missing static registries
    // must not survive restoration after the registry context is repaired.
    static final int REGISTRY_CONTEXT_SETTINGS_VERSION = 1 << 14;
    // Visual ground no longer depends on unrelated exact-cache prefetch order.
    static final int STABLE_GROUND_SETTINGS_VERSION = 1 << 15;
    // Old FTF records could be marked complete after their dimension predicates threw.
    static final int DIMENSION_FILTER_SETTINGS_VERSION = 1 << 16;
    // Rebuild old empty NBT-tree decoration and stretched exterior-air voxel records.
    static final int TEMPLATE_FOOTPRINT_SETTINGS_VERSION = 1 << 17;
    static final int TREE_HEIGHT_SETTINGS_VERSION = 1 << 18;
    // Rebuild cached empty decoration only in packs where Streams Reflowing intercepts configured features.
    static final int STREAMS_VIRTUAL_FEATURE_SETTINGS_VERSION = 1 << 19;
    private static final int WWOO_SURFACE_SETTINGS_VERSION = 1 << 20;
    private static final int DIMENSION_FILTER_SETTINGS = ModList.get() != null
            && (ModList.get().isLoaded("freeterraforged") || ModList.get().isLoaded("reterraforged"))
            ? DIMENSION_FILTER_SETTINGS_VERSION : 0;
    private static final int PREDICATE_SETTINGS = ModList.get() != null && ModList.get().isLoaded("byepregen")
            ? PREDICATE_SETTINGS_VERSION : 0;
    private static final int MAX_CHUNKS = 512;
    private static final int MAX_BLOCKS = 262_144;
    private static final GenerationStep.Decoration[] DECORATION_STEPS = GenerationStep.Decoration.values();
    private static final net.minecraft.core.Direction[] EXTERIOR_FACES = {
            net.minecraft.core.Direction.UP, net.minecraft.core.Direction.NORTH,
            net.minecraft.core.Direction.SOUTH, net.minecraft.core.Direction.WEST, net.minecraft.core.Direction.EAST};
    private final ClientTerrainSampler terrain;
    private final ClientTerrainSampler context;
    private final PredictionBiomePruning biomePruning;
    private final RegistryAccess access;
    private final List<List<PlacedFeature>> featureSteps;
    private final Map<PlacedFeature, ResourceLocation> featureIds = new IdentityHashMap<>();
    private volatile EnabledFeatures enabledFeatures;
    private record EnabledFeatures(int[][] indices) { }
    private final Set<PlacedFeature> biomeFiltered = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private final PredictionSurfaceStructures structures;
    private final PredictionTreeModels treeModels;
    private final PredictionDiskCache diskCache;
    private final int settings;
    private final Map<Long, Map<BlockPos, BlockState>> chunks = new LinkedHashMap<>(64, .75F, true);
    private final Map<Long, Generation> generationJobs = new ConcurrentHashMap<>();
    private static final class Generation {
        volatile boolean valid = true;
        final Set<Long> dirtyChunks = new java.util.HashSet<>();
    }
    private final PredictionVegetationDisplayCache displayCache = new PredictionVegetationDisplayCache();
    private final Set<PlacedFeature> loggedFailures = ConcurrentHashMap.newKeySet();
    private final Set<PlacedFeature> missingRegistryFailures = ConcurrentHashMap.newKeySet();
    private final Set<PlacedFeature> unsupportedFeatures = ConcurrentHashMap.newKeySet();
    private volatile String lastFeatureFailure = "none";
    private final java.util.concurrent.ConcurrentMap<String, String> featureFailureDetails = new ConcurrentHashMap<>();
    private final VssLodSampleCache terrainColumns;
    private int cachedBlocks;
    private final java.util.concurrent.atomic.LongAdder generatedChunks = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder generatedBlocks = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder failedFeatures = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder localFailures = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder meshedBlocks = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder memoryHits = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder diskHits = new java.util.concurrent.atomic.LongAdder();

    static int predicateSettings() { return PREDICATE_SETTINGS; }

    static int runtimeSettings() {
        return STRUCTURE_RUNTIME_SETTINGS_VERSION | REGISTRY_CONTEXT_SETTINGS_VERSION
                | STABLE_GROUND_SETTINGS_VERSION | PREDICATE_SETTINGS | DIMENSION_FILTER_SETTINGS
                | TEMPLATE_FOOTPRINT_SETTINGS_VERSION | TREE_HEIGHT_SETTINGS_VERSION | WWOO_SURFACE_SETTINGS_VERSION
                | (PredictionConfiguredFeaturePlacement.streamsPresent()
                        ? STREAMS_VIRTUAL_FEATURE_SETTINGS_VERSION : 0);
    }

    static int runtimeSettings(net.minecraft.resources.ResourceLocation dimension) {
        return runtimeSettings() | (dimension.equals(net.minecraft.world.level.Level.END.location())
                ? END_CLIMATE_SETTINGS_VERSION : 0);
    }

    boolean available() {
        for (var step : enabledFeatures().indices()) if (step.length != 0) return true;
        return structures.available();
    }

    /** Counters only: sampling never waits for placement, tree models or display-cache locks. */
    Map<String,Object> performanceSnapshot() {
        return Map.ofEntries(Map.entry("initialized",true),Map.entry("generatedChunks",generatedChunks.sum()),
                Map.entry("generatedBlocks",generatedBlocks.sum()),Map.entry("meshedBlocks",meshedBlocks.sum()),
                Map.entry("memoryHits",memoryHits.sum()),Map.entry("diskHits",diskHits.sum()),
                Map.entry("activeChunks",generationJobs.size()),Map.entry("failedFeatures",failedFeatures.sum()),
                Map.entry("localFailures",localFailures.sum()),Map.entry("unsupportedFeatures",unsupportedFeatures.size()),
                Map.entry("disabledRegistryFeatures",missingRegistryFailures.size()),Map.entry("lastFailure",lastFeatureFailure),
                Map.entry("featureFailureDetails",Map.copyOf(featureFailureDetails)),Map.entry("biomePruning",biomePruning.snapshot()));
    }

    String diagnostics() {
        return "features=" + featureSteps.stream().mapToInt(List::size).sum() + ",chunks=" + generatedChunks.sum()
                + ",blocks=" + generatedBlocks.sum() + ",meshBlocks=" + meshedBlocks.sum()
                + ",surfaceMemoryHits=" + memoryHits.sum() + ",surfaceDiskHits=" + diskHits.sum()
                + "," + displayCache.diagnostics()
                + ",skippedFeatures=" + failedFeatures.sum() + ",disabledRegistryFeatures="
                + missingRegistryFailures.size() + ",unsupportedFeatures=" + unsupportedFeatures.size()
                + ",featureFailure=" + lastFeatureFailure + ",featureFailureDetails=" + featureFailureDetails
                + "," + structures.diagnostics()
                + (treeModels == null ? "" : "," + treeModels.diagnostics());
    }

    PredictionVegetation(ClientTerrainSampler terrain) {
        this(terrain, null);
    }

    PredictionVegetation(ClientTerrainSampler terrain, PredictionDiskCache diskCache) {
        this(terrain, diskCache, true);
    }

    // Exact feature replay remains available to compatibility tests and paired benchmarks.
    PredictionVegetation(ClientTerrainSampler terrain, PredictionDiskCache diskCache, boolean reuseTrees) {
        this.terrain = terrain;
        this.terrainColumns = new VssLodSampleCache(terrain.interiorTerrain() ? 512 : 32_768);
        this.diskCache = diskCache;
        this.settings = 3
                | (reuseTrees ? 28 : 0) | (terrain.interiorTerrain() ? 96 : 0) | runtimeSettings(terrain.profile().dimension());
        this.context = terrain.decorationContext();
        this.biomePruning = new PredictionBiomePruning(terrain,context);
        this.access = context.decorationAccess();
        this.treeModels = reuseTrees ? new PredictionTreeModels(access, context.generatorContext()) : null;
        List<List<PlacedFeature>> found = List.of();
        if (context.generatorContext() != null && context.randomStateContext() != null && access != null) {
            try {
                var generator = context.generatorContext();
                var steps = FeatureSorter.buildFeaturesPerStep(
                        List.copyOf(generator.getBiomeSource().possibleBiomes()),
                        biome -> generator.getBiomeGenerationSettings(biome).features(), true);
                found = steps.stream().map(step -> List.copyOf(step.features())).toList();
            } catch (RuntimeException failure) {
                if (VSSClientConfig.CONFIG.debugLogging) {
                    VSSLogger.debug("VSS vegetation placement context unavailable: " + failure);
                }
            }
        }
        this.featureSteps = List.copyOf(found);
        var placedFeatures = access == null ? null : access.registry(Registries.PLACED_FEATURE).orElse(null);
        for (var step : featureSteps) for (var feature : step) {
            if (placedFeatures != null) {
                var id = placedFeatures.getKey(feature);
                if (id != null) featureIds.put(feature, id);
            }
            for (var modifier : feature.placement()) {
                if (modifier instanceof net.minecraft.world.level.levelgen.placement.BiomeFilter) {
                    biomeFiltered.add(feature);
                    break;
                }
            }
        }
        this.structures = new PredictionSurfaceStructures(context);
    }

    Tile tile(int baseX, int baseZ, int span, int spacing, boolean trees,
              BiPredicate<Integer, Integer> captured) {
        return tile(baseX, baseZ, span, spacing, trees, captured, () -> true);
    }

    Tile tile(int baseX, int baseZ, int span, int spacing, boolean trees,
              BiPredicate<Integer, Integer> captured, java.util.function.BooleanSupplier current) {
        requireCurrent(current);
        if (spacing > 8 || !available()) return Tile.EMPTY;
        var sources = generationSources(baseX, baseZ, span, current);
        requireCurrent(current);
        Tile tile = PredictionVegetationDisplayCache.merge(baseX, baseZ, span, spacing, trees, sources,
                pos -> captured.test(pos.getX(), pos.getZ()));
        meshedBlocks.add(tile.voxelCount());
        return tile;
    }

    /** Read existing placement only; this path must never trigger world generation. */
    boolean hasCachedChunk(int x, int z) {
        long key = (long)Math.floorDiv(x, 16) << 32 | Math.floorDiv(z, 16) & 0xffffffffL;
        synchronized (chunks) { return chunks.containsKey(key); }
    }

    Tile tileForRendering(int x, int z, int span, int spacing, boolean trees,
            java.util.function.LongPredicate captured, java.util.function.BooleanSupplier current) {
        requireCurrent(current);
        if (spacing > 8 || !available()) return Tile.EMPTY;
        try (var build = displayCache.begin(x, z, span, spacing, trees)) {
            var sources = generationSources(x, z, span, current);
            requireCurrent(current);
            var result = displayCache.tile(build, sources, captured);
            meshedBlocks.add(result.voxelCount());
            return result;
        }
    }

    record CachedTile(Tile tile,boolean complete) { }
    /** Restore every available source without waiting for a missing or generating chunk. */
    CachedTile restoreForRendering(int x,int z,int span,int spacing,boolean trees,
            java.util.function.LongPredicate captured,java.util.function.BooleanSupplier current) {
        requireCurrent(current);
        if(spacing>8 || !available())return new CachedTile(Tile.EMPTY,true);
        try(var build=displayCache.begin(x,z,span,spacing,trees)) {
            var sources=new ArrayList<PredictionVegetationDisplayCache.Source>();boolean complete=true;
            for(int cz=Math.floorDiv(z,16)-1;cz<=Math.floorDiv(z+span-1,16)+1;cz++)
                for(int cx=Math.floorDiv(x,16)-1;cx<=Math.floorDiv(x+span-1,16)+1;cx++) {
                    if (!PredictionDecorationRange.placementChunk(cx, cz)) continue;
                    var cached=chunk(cx,cz,current,true);
                    if(cached==null)complete=false;
                    else sources.add(new PredictionVegetationDisplayCache.Source(
                            PredictionVegetationDisplayCache.chunkKey(cx,cz),cached));
                }
            requireCurrent(current);
            var tile=displayCache.tile(build,sources,captured);meshedBlocks.add(tile.voxelCount());
            return new CachedTile(tile,complete);
        }
    }

    private List<PredictionVegetationDisplayCache.Source> generationSources(int x, int z, int span,
            java.util.function.BooleanSupplier current) {
        var sources = new ArrayList<PredictionVegetationDisplayCache.Source>();
        for (int cz = Math.floorDiv(z, 16) - 1; cz <= Math.floorDiv(z + span - 1, 16) + 1; cz++)
            for (int cx = Math.floorDiv(x, 16) - 1; cx <= Math.floorDiv(x + span - 1, 16) + 1; cx++) {
                requireCurrent(current);
                if (!PredictionDecorationRange.placementChunk(cx, cz)) continue;
                sources.add(new PredictionVegetationDisplayCache.Source(
                        PredictionVegetationDisplayCache.chunkKey(cx, cz), chunk(cx, cz, current)));
            }
        return sources;
    }

    /** Avoid preparing a whole surface tile when one of its required chunks
     * already belongs to another job. This does not reserve or generate work. */
    void deferIfRenderingBusy(int x, int z, int span, int spacing,
                             java.util.function.BooleanSupplier current) {
        requireCurrent(current);
        if (generationJobs.isEmpty() || spacing > 8 || !available()) return;
        // Match tileForRendering's complete source footprint. Captured columns
        // are filtered after gathering sources, so they remain dependencies.
        for (int cz = Math.floorDiv(z, 16) - 1; cz <= Math.floorDiv(z + span - 1, 16) + 1; cz++)
            for (int cx = Math.floorDiv(x, 16) - 1; cx <= Math.floorDiv(x + span - 1, 16) + 1; cx++) {
                if (!PredictionDecorationRange.placementChunk(cx, cz)) continue;
                long key = PredictionVegetationDisplayCache.chunkKey(cx, cz);
                if (!generationJobs.containsKey(key)) continue;
                synchronized (chunks) {
                    if (chunks.containsKey(key)) continue;
                }
                requireCurrent(current);
                throw new PredictionWorkDeferred();
            }
    }

    Tile cachedDisplayForRendering(int x, int z, int span, int spacing, java.util.function.LongPredicate captured) {
        if (spacing > 8) return Tile.EMPTY;
        try (var build = displayCache.begin(x, z, span, spacing, true)) {
            return displayCache.tile(build, cachedSources(x, z, span), captured);
        }
    }

    private List<PredictionVegetationDisplayCache.Source> cachedSources(int x, int z, int span) {
        var sources = new ArrayList<PredictionVegetationDisplayCache.Source>();
        int minX = Math.floorDiv(x, 16) - 1, maxX = Math.floorDiv(x + span - 1, 16) + 1;
        int minZ = Math.floorDiv(z, 16) - 1, maxZ = Math.floorDiv(z + span - 1, 16) + 1;
        synchronized (chunks) {
            if ((long) (maxX - minX + 1) * (maxZ - minZ + 1) > chunks.size()) {
                for (var entry : chunks.entrySet()) {
                    int cx = (int) (entry.getKey() >> 32), cz = (int) (long) entry.getKey();
                    if (cx >= minX && cx <= maxX && cz >= minZ && cz <= maxZ)
                        sources.add(new PredictionVegetationDisplayCache.Source(entry.getKey(), entry.getValue()));
                }
            } else for (int cz = minZ; cz <= maxZ; cz++) for (int cx = minX; cx <= maxX; cx++) {
                long key = PredictionVegetationDisplayCache.chunkKey(cx, cz);
                var cached = chunks.get(key);
                if (cached != null) sources.add(new PredictionVegetationDisplayCache.Source(key, cached));
            }
        }
        sources.sort(Comparator.<PredictionVegetationDisplayCache.Source>comparingInt(s -> (int) s.key())
                .thenComparingInt(s -> (int) (s.key() >> 32)));
        return sources;
    }

    /** Read existing placement only; this path must never trigger world generation. */
    Tile cachedDisplay(int baseX, int baseZ, int span, int spacing,
                       BiPredicate<Integer,Integer> captured) {
        if (spacing > 8) return Tile.EMPTY;
        return PredictionVegetationDisplayCache.merge(baseX, baseZ, span, spacing,
                true, cachedSources(baseX, baseZ, span),
                pos -> captured.test(pos.getX(), pos.getZ()));
    }

    Map<BlockPos, BlockState> chunk(int x, int z) {
        return chunk(x, z, () -> true);
    }

    private Map<BlockPos, BlockState> chunk(int x, int z, java.util.function.BooleanSupplier current) {
        return chunk(x,z,current,false);
    }
    private Map<BlockPos, BlockState> chunk(int x,int z,java.util.function.BooleanSupplier current,boolean cacheOnly) {
        requireCurrent(current);
        long key = (long) x << 32 | z & 0xFFFFFFFFL;
        Generation job;
        // Reservation and local invalidation registration must be atomic.
        synchronized (chunks) {
            var cached = chunks.get(key);
            if (cached != null) { memoryHits.increment(); return cached; }
            if (generationJobs.containsKey(key)) {
                if(cacheOnly)return null;
                throw new PredictionWorkDeferred();
            }
            job = new Generation();
            generationJobs.put(key, job);
        }
        java.util.function.BooleanSupplier generationCurrent = () -> job.valid && current.getAsBoolean();
        try {
            requireCurrent(generationCurrent);
            Map<BlockPos, BlockState> result;
            try (var lease = diskCache == null ? null : diskCache.lease(PredictionDiskCache.Key.surface(x, z, settings))) {
                var data = lease == null ? null : diskCache.readSurfaceData(lease);
                // Legacy weather recovery invokes world generation and belongs to the generation lane.
                if(cacheOnly && (data==null || !data.weatherChecked()))return null;
                result = data == null ? null : data.blocks();
                if (result != null) {
                    diskHits.increment();
                    if (!data.canonical()) {
                        result = PredictionBamboo.normalize(result);
                        if (treeModels != null) result = PredictionLeafStates.settle(result);
                    }
                    if (!data.weatherChecked()) result = restoreWeather(x, z, result, generationCurrent);
                    if (!data.canonical() || !data.weatherChecked()) {
                        diskCache.writeSurfaceLater(lease, result, true);
                    }
                }
                if (result == null) {
                    result = generate(x, z, generationCurrent);
                    if (lease != null) diskCache.writeSurfaceLater(lease, result, true);
                }
            }
            requireCurrent(generationCurrent);
            synchronized (chunks) {
                requireCurrent(generationCurrent);
                chunks.put(key, result);
                cachedBlocks += result.size();
                while (chunks.size() > MAX_CHUNKS || cachedBlocks > MAX_BLOCKS) {
                    var first = chunks.entrySet().iterator();
                    var retired = first.next();
                    cachedBlocks -= retired.getValue().size();
                    first.remove();
                }
            }
            return result;
        } finally {
            synchronized (chunks) {
                generationJobs.remove(key, job);
                // A factory can finish after the first local eviction. Do not retain
                // its old ground assumptions for a subsequent job in this footprint.
                for (long dirty : job.dirtyChunks)
                    terrainColumns.removeChunk((int) (dirty >> 32), (int) dirty);
            }
        }
    }

    void invalidate(int chunkX, int chunkZ) {
        synchronized (chunks) {
            displayCache.invalidate(chunkX, chunkZ);
            terrainColumns.removeChunk(chunkX, chunkZ);
            for (int z = chunkZ - 2; z <= chunkZ + 2; z++) for (int x = chunkX - 2; x <= chunkX + 2; x++) {
                long key = (long)x << 32 | z & 0xFFFFFFFFL;
                var job = generationJobs.get(key);
                if (job != null) {
                    job.valid = false;
                    job.dirtyChunks.add(PredictionVegetationDisplayCache.chunkKey(chunkX, chunkZ));
                }
                var removed = chunks.remove(key);
                if (removed != null) cachedBlocks -= removed.size();
            }
        }
        // Only raw per-coordinate terrain is shared here, never placed blocks or
        // captures. A local edit cannot change an unrelated raw column sample.
    }

    private Map<BlockPos, BlockState> restoreWeather(int chunkX, int chunkZ, Map<BlockPos, BlockState> blocks,
                                                       java.util.function.BooleanSupplier current) {
        int step = GenerationStep.Decoration.TOP_LAYER_MODIFICATION.ordinal();
        if (step >= featureSteps.size()) return blocks;
        var features = featureSteps.get(step);
        if (features.stream().noneMatch(feature -> feature.feature().value().feature()
                == net.minecraft.world.level.levelgen.feature.Feature.FREEZE_TOP_LAYER)) return blocks;
        var level = new PredictionDecorationLevel(terrain, context, access, chunkX, chunkZ, terrainColumns);
        level.restoreSurface(blocks);
        var origin = new BlockPos(chunkX * 16, terrain.profile().minY(), chunkZ * 16);
        var random = new WorldgenRandom(new XoroshiroRandomSource(0));
        long seed = random.setDecorationSeed(terrain.profile().seed(), origin.getX(), origin.getZ());
        for (int index = 0; index < features.size(); index++) {
            requireCurrent(current);
            var feature = features.get(index);
            if (feature.feature().value().feature() != net.minecraft.world.level.levelgen.feature.Feature.FREEZE_TOP_LAYER
                    || !belongsToColumn(level, feature, origin)) continue;
            random.setFeatureSeed(seed, index, step);
            level.beginFeature();
            boolean success = false;
            try {
                if (PredictionConfiguredFeaturePlacement.requiresVirtualPlacement(level))
                    PredictionSurfaceFeatureAdapters.place(feature, level, context.generatorContext(), random, origin);
                else feature.placeWithBiomeCheck(level, context.generatorContext(), random, origin);
                success = true;
            } catch (PredictionWorkDeferred | PredictionBiomeCache.LookupFailure | java.util.concurrent.CancellationException cancelled) {
                throw cancelled;
            } catch (RuntimeException failure) {
                if (VSSClientConfig.CONFIG.debugLogging) VSSLogger.debug("VSS cached snow upgrade skipped: " + failure);
            } finally { level.endFeature(success); }
        }
        // Keep cached structures, cuts and exact leaf states. Only replay the
        // bounded weather feature; never rebuild trees, terrain or structures.
        return Map.copyOf(level.placed());
    }

    private Map<BlockPos, BlockState> generate(int chunkX, int chunkZ, java.util.function.BooleanSupplier current) {
        var level = new PredictionDecorationLevel(terrain, context, access, chunkX, chunkZ, terrainColumns);
        var random = new WorldgenRandom(new XoroshiroRandomSource(0));
        BlockPos origin = new BlockPos(chunkX * 16, terrain.profile().minY(), chunkZ * 16);
        long seed = random.setDecorationSeed(terrain.profile().seed(), origin.getX(), origin.getZ());
        Map<Boolean, List<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>>> columnBiomes = null;
        var enabled = enabledFeatures().indices();
        var pruning = biomePruning.job();
        // Native and Java placements share complete cave columns and ordered edits.
        try (var nativeStage = terrain instanceof RustTerrainSampler rust && rust.nativeDecorationCompatible()
                ? new RustVegetationStage(rust, level, chunkX, chunkZ, treeModels != null) : null) {
            for (int step = 0; step < Math.max(featureSteps.size(), DECORATION_STEPS.length); step++) {
                requireCurrent(current);
                level.useDisplayTerrain(false);
                var far=PredictionFarDecoration.current();
                if(far!=null)far.structures=true;
                try { level.useDisplayTerrain(false); structures.place(level,chunkX,chunkZ,seed,step); }
                finally { if(far!=null)far.structures=false; }
                List<PlacedFeature> features = step < featureSteps.size() ? featureSteps.get(step) : List.of();
                if (step >= enabled.length || enabled[step].length == 0) continue;
                if (nativeStage != null) nativeStage.selectStep(features, step);
                for (int index : enabled[step]) {
                    requireCurrent(current);
                    PlacedFeature feature = features.get(index);
                    if(PredictionFarDecoration.replace(feature))continue;
                    if (!missingRegistryFailures.isEmpty() && missingRegistryFailures.contains(feature)) continue;
                    if (pruning.excludes(feature,level,origin)) continue;
                    boolean reusableTree = treeModels != null && treeModels.supports(feature);
                    level.useDisplayTerrain(reusableTree);
                    if (!biomeFiltered.contains(feature)) {
                        // Unfiltered modded features must still belong to a local biome.
                        if (columnBiomes == null) columnBiomes = new HashMap<>();
                        if (!belongsToColumn(level, feature, origin, columnBiomes)) continue;
                    }
                    if (!reusableTree && nativeStage != null && nativeStage.place(index)) continue;
                    if (!reusableTree && PredictionFarPlacementCount.firstRarityRejects(feature, random, seed, index, step, origin)) continue;
                    if (nativeStage != null) nativeStage.beforeJava();
                    level.useDisplayTerrain(reusableTree);
                    // Keep the global index even when other features were filtered.
                    random.setFeatureSeed(seed, index, step);
                    level.beginFeature();
                    boolean success = false;
                    long javaStarted = nativeStage == null ? 0 : System.nanoTime();
                    try {
                        if (reusableTree) treeModels.place(feature, level, random, origin);
                        else PredictionSurfaceFeatureAdapters.place(feature,level,context.generatorContext(),random,origin);
                        success = true;
                    } catch (PredictionWorkDeferred | PredictionBiomeCache.LookupFailure | java.util.concurrent.CancellationException cancelled) {
                        throw cancelled;
                    } catch (RuntimeException failure) {
                        if (failure instanceof PredictionDecorationLevel.LocalPlacementFailure) localFailures.increment();
                        else if (PredictionMissingRegistry.permanent(failure, access)) missingRegistryFailures.add(feature);
                        else if (failure instanceof UnsupportedOperationException) {
                            // A conditional world access may be unsupported at this position only.
                            // Retain the diagnostic, never blacklist every other chunk in this world.
                            unsupportedFeatures.add(feature);
                            localFailures.increment();
                        }
                        StackTraceElement caller = java.util.Arrays.stream(failure.getStackTrace())
                                .filter(frame -> !frame.getClassName().contains("FeatureStampLevel"))
                                .findFirst().orElse(null);
                        lastFeatureFailure = failure + (caller == null ? "" : " at " + caller);
                        if (featureFailureDetails.size() < 32) {
                            String name = access.registry(net.minecraft.core.registries.Registries.PLACED_FEATURE)
                                    .map(registry -> registry.getKey(feature)).map(Object::toString)
                                    .orElse("unregistered-feature");
                            featureFailureDetails.putIfAbsent(name, lastFeatureFailure);
                        }
                        failedFeatures.increment();
                        if (VSSClientConfig.CONFIG.debugLogging && loggedFailures.add(feature))
                            VSSLogger.debug("VSS skipped unsupported surface placement: " + feature + ": " + failure);
                    } finally {
                        level.endFeature(success);
                        if (nativeStage != null)
                            nativeStage.afterJava(index, reusableTree, success, System.nanoTime() - javaStarted);
                    }
                }
                if (nativeStage != null) nativeStage.finish();
            }
        }
        requireCurrent(current);
        Map<BlockPos, BlockState> exterior = PredictionBamboo.normalize(surfaceBlocks(level));
        if (treeModels != null) exterior = PredictionLeafStates.settle(exterior);
        generatedChunks.increment();
        generatedBlocks.add(exterior.size());
        return Map.copyOf(exterior);
    }

    private static void requireCurrent(java.util.function.BooleanSupplier current) {
        if (Thread.currentThread().isInterrupted() || !current.getAsBoolean()) {
            throw new java.util.concurrent.CancellationException("prediction decoration changed");
        }
    }

    private EnabledFeatures enabledFeatures() {
        var cached = enabledFeatures;
        if (cached != null) return cached;
        var indices = new int[featureSteps.size()][];
        for (int step = 0; step < indices.length; step++) {
            var features = featureSteps.get(step);
            var selected = new int[features.size()];
            int count = 0;
            for (int index = 0; index < features.size(); index++)
                if (enabled(step, features.get(index), true, true)) selected[count++] = index;
            indices[step] = java.util.Arrays.copyOf(selected, count);
        }
        var result = new EnabledFeatures(indices);
        enabledFeatures = result;
        return result;
    }

    private boolean enabled(int step, PlacedFeature feature, boolean trees, boolean structures) {
        return surfaceFeature(step,feature,context.profile().dimension().equals(net.minecraft.world.level.Level.NETHER.location()),
                trees, structures, featureIds.get(feature));
    }

    private boolean belongsToColumn(PredictionDecorationLevel level, PlacedFeature feature, BlockPos origin) {
        return belongsToColumn(level, feature, origin, new HashMap<>());
    }

    boolean belongsToColumn(PredictionDecorationLevel level, PlacedFeature feature, BlockPos origin,
            Map<Boolean, List<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>>> columnBiomes) {
        var biomes = columnBiomes.computeIfAbsent(level.usesDisplayTerrain(), ignored -> {
            var column = level.column(origin.getX(), origin.getZ());
            var found = new java.util.LinkedHashSet<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>>();
            if (column.volume() != null) {
                var volume = column.volume();
                for (int i = 0; i < volume.size(); i++) {
                    int y = volume.top(i);
                    if (!volume.occupied(y, false))
                        found.add(level.getBiome(new BlockPos(origin.getX(), y, origin.getZ())));
                }
            } else {
                found.add(level.getBiome(new BlockPos(origin.getX(), column.surfaceY(), origin.getZ())));
            }
            return List.copyOf(found);
        });
        for (var biome : biomes) {
            if (context.generatorContext().getBiomeGenerationSettings(biome).hasFeature(feature)) return true;
        }
        return false;
    }

    static boolean surfaceFeature(int step, PlacedFeature feature, boolean nether, boolean trees, boolean structures,
                                  ResourceLocation id) {
        if (step < 0 || step >= DECORATION_STEPS.length) return false;
        var stage = DECORATION_STEPS[step];
        return switch (stage) {
            case RAW_GENERATION, LAKES, LOCAL_MODIFICATIONS, TOP_LAYER_MODIFICATION -> true;
            case SURFACE_STRUCTURES -> structures;
            case STRONGHOLDS -> WwooSurfaceFeatures.windsweptTerrain(feature, id);
            case VEGETAL_DECORATION -> trees;
            case UNDERGROUND_ORES -> feature.feature().value().feature() == net.minecraft.world.level.levelgen.feature.Feature.DISK;
            case UNDERGROUND_DECORATION -> nether;
            default -> false;
        };
    }

    /** Keep surface replacements and contiguous cuts, including air and irrigation water.
     * Disconnected underground writes are not part of a surface-only prediction. */
    static Map<BlockPos, BlockState> surfaceBlocks(PredictionDecorationLevel level) {
        if (level.interiorTerrain()) {
            Map<BlockPos, BlockState> interior = new HashMap<>();
            level.placed().forEach((pos, state) -> {
                // The volume mesher applies these edits at their exact footprint,
                // including rooms carved into rock and fluid replacements.
                if (renderable(state) || state.isAir() || state.getBlock() instanceof net.minecraft.world.level.block.LiquidBlock)
                    interior.put(pos, state);
            });
            return interior;
        }
        Map<Long, Integer> floors = new HashMap<>();
        Map<BlockPos, BlockState> exterior = new HashMap<>();
        level.placed().forEach((pos, state) -> {
            if (state.isAir() && pos.getY() >= level.exteriorColumn(pos.getX(), pos.getZ()).surfaceY()) return;
            long key = (long) pos.getX() << 32 | pos.getZ() & 0xFFFFFFFFL;
            int floor = floors.computeIfAbsent(key, ignored -> {
                int y = level.exteriorColumn(pos.getX(), pos.getZ()).surfaceY();
                var cursor = new BlockPos.MutableBlockPos(pos.getX(), y - 1, pos.getZ());
                while (y > level.getMinBuildHeight() && level.placed().containsKey(cursor.setY(y - 1))) y--;
                return y;
            });
            if (pos.getY() >= floor && (renderable(state) || state.isAir()
                    || state.getBlock() instanceof net.minecraft.world.level.block.LiquidBlock))
                exterior.put(pos, state);
        });
        return exterior;
    }

    // Terrain edits, roads, crops and structure shapes retain exact footprints.
    // Snapping farmland and air cuts into tree-sized voxels buries their models.
    static int voxelSize(BlockState state, int treeSize) { return woody(state) ? treeSize : 1; }

    static boolean woody(BlockState state) {
        return PredictionVegetationTraits.of(state).woody();
    }

    static boolean solid(BlockState state) { return PredictionVegetationTraits.of(state).solid(); }

    static boolean fire(BlockState state) { return state.is(Blocks.FIRE) || state.is(Blocks.SOUL_FIRE); }

    static boolean renderable(BlockState state) {
        return PredictionVegetationTraits.of(state).renderable();
    }

    static boolean vegetation(BlockState state) {
        return PredictionVegetationTraits.of(state).vegetation();
    }

    record Voxel(int x, int y, int z, int size, BlockState state) { }

    static final class Tile {
        @FunctionalInterface interface Visitor {void accept(int x,int y,int z,int size,int height,BlockState state);}
        private final PredictionVegetationBlocks blocks;
        private final int baseX,baseZ,voxelSize,maxY,span,spacing;
        private final int[] order;
        private volatile Map<Integer,List<Voxel>> cells;
        static final Tile EMPTY=of(Map.of(),0,0,1,1,1);
        private Tile(PredictionVegetationBlocks blocks,int baseX,int baseZ,int span,int spacing,int voxelSize) {
            this.blocks=blocks;this.baseX=baseX;this.baseZ=baseZ;this.span=span;this.spacing=spacing;this.voxelSize=voxelSize;
            var selected=new it.unimi.dsi.fastutil.ints.IntArrayList();int top=Integer.MIN_VALUE;
            for(int i=0;i<blocks.size();i++) {
                int x=blocks.x(i)-baseX,z=blocks.z(i)-baseZ;
                if(x<0 || z<0 || x>=span || z>=span)continue;
                selected.add(i);top=Math.max(top,blocks.y(i)+PredictionVegetation.voxelSize(blocks.state(i),voxelSize));
            }
            maxY=top;order=selected.toIntArray();
            // Bucket by cell once, then sort short cell ranges. Comparing cell
            // divisions in a whole-tile comparison sort costs more than the old lists.
            it.unimi.dsi.fastutil.ints.IntComparator within=(a,b)->{
                int compare=Integer.compare(blocks.y(a),blocks.y(b));if(compare!=0)return compare;
                compare=Integer.compare(blocks.z(a),blocks.z(b));return compare!=0?compare:Integer.compare(blocks.x(a),blocks.x(b));
            };
            int lastCell=-1;for(int i:order)lastCell=Math.max(lastCell,cellIndex(i));
            if(lastCell>=0 && lastCell<2L*order.length+4096) {
                int[] ends=new int[lastCell+1];for(int i:order)ends[cellIndex(i)]++;
                for(int i=1;i<ends.length;i++)ends[i]+=ends[i-1];
                int[] grouped=new int[order.length];for(int i:order)grouped[--ends[cellIndex(i)]]=i;
                System.arraycopy(grouped,0,order,0,order.length);
                for(int cell=0;cell<ends.length;cell++)it.unimi.dsi.fastutil.ints.IntArrays.quickSort(order,ends[cell],cell+1<ends.length?ends[cell+1]:order.length,within);
            } else it.unimi.dsi.fastutil.ints.IntArrays.quickSort(order,(a,b)->{
                int compare=Integer.compare(cellIndex(a),cellIndex(b));return compare!=0?compare:within.compare(a,b);
            });
        }
        static Tile of(Map<BlockPos,BlockState> blocks,int baseX,int baseZ,int span,int spacing,int voxelSize) {
            return new Tile(PredictionVegetationBlocks.copyOf(blocks),baseX,baseZ,span,spacing,voxelSize);
        }
        int baseX(){return baseX;} int baseZ(){return baseZ;} int voxelSize(){return voxelSize;} int maxY(){return maxY;}
        Map<BlockPos,BlockState> blocks(){return blocks;}
        int voxelCount(){return order.length;}
        boolean hasCellObjects(){return cells!=null;}
        long bytes(){return 96L+blocks.bytes()+order.length*4L+(cells==null?0:order.length*48L+cells.size()*96L);}
        private int cellIndex(int i){return (blocks.z(i)-baseZ)/spacing*(span/spacing)+(blocks.x(i)-baseX)/spacing;}
        void forEachVoxel(Visitor visitor) {
            if(voxelSize!=1) { // Preserve legacy overwrite order for enlarged, overlapping proxies.
                for (var cell : cells().values()) for (var voxel : cell)
                    visitor.accept(voxel.x(), voxel.y(), voxel.z(), voxel.size(), voxel.size(), voxel.state());
                return;
            }
            // Exact display tiles are already ordered by column and height. Emit
            // consecutive edits of the same state as one box, including air cuts.
            for (int start = 0; start < order.length;) {
                int index = order[start];
                int x = blocks.x(index), y = blocks.y(index), z = blocks.z(index);
                BlockState state = blocks.state(index);
                int end = start + 1;
                // Each fluid block has its own surface encoding at coarser Voxy levels.
                while (state.getFluidState().isEmpty() && end < order.length) {
                    int next = order[end];
                    if (blocks.x(next) != x || blocks.z(next) != z || blocks.y(next) != y + end - start
                            || blocks.state(next) != state) break;
                    end++;
                }
                visitor.accept(x - baseX, y, z - baseZ, 1, end - start, state);
                start = end;
            }
        }
        Map<Integer,List<Voxel>> cells() {
            var result=cells;if(result!=null)return result;
            synchronized(this) {
                if(cells==null) {
                    var grouped=new HashMap<Integer,List<Voxel>>();
                    for(int i:order)grouped.computeIfAbsent(cellIndex(i),ignored->new ArrayList<>()).add(new Voxel(
                            blocks.x(i)-baseX,blocks.y(i),blocks.z(i)-baseZ,
                            PredictionVegetation.voxelSize(blocks.state(i),voxelSize),blocks.state(i)));
                    grouped.replaceAll((key,value)->List.copyOf(value));cells=Map.copyOf(grouped);
                }
                return cells;
            }
        }
        List<Voxel> cell(int cell){return cells().getOrDefault(cell,List.of());}
    }


}
