package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.feature.FeatureStampLevel;
import dev.xantha.vss.common.worldgen.FreeTerraForgedRuntime;
import dev.xantha.vss.common.worldgen.FreeTerraForgedVariant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;

/** Executes the epoch's surface rules and its chunk-local material features on VSS terrain. */
record FreeTerraForgedSurfaceStage(NoiseGeneratorSettings settings, SurfaceRules.RuleSource rules,
        List<ColumnFeature> columns, Set<Holder<Biome>> possibleBiomes,
        Map<ResourceKey<Biome>, Set<PlacedFeature>> byBiome) {
    record ColumnFeature(PlacedFeature feature, int index) { }

    @SuppressWarnings("unchecked")
    static FreeTerraForgedSurfaceStage create(NoiseBasedChunkGenerator generator) {
        if (generator == null || !FreeTerraForgedRuntime.supports(generator)) return null;
        try {
            var plan = ((Optional<?>) call(generator, "plan")).orElseThrow();
            var density = (Holder<NoiseGeneratorSettings>) ((Optional<?>) call(call(plan, "densitySettings"), "settings")).orElseThrow();
            var rules = (SurfaceRules.RuleSource) ((Optional<?>) call(call(plan, "surface"), "root")).orElseThrow();
            String prefix = FreeTerraForgedVariant.CURRENT.worldgenClass("runtime.");
            Class<?> columnType;
            try {
                columnType = generator.getClass().getClassLoader().loadClass(prefix + "SurfaceColumnPlan");
            } catch (ClassNotFoundException earlierEpoch) {
                return new FreeTerraForgedSurfaceStage(density.value(), rules, List.of(), Set.of(), Map.of());
            }
            var placed = call(plan, "placedFeatures");
            var compiled = columnType.getMethod("compile", List.class, Map.class)
                    .invoke(null, call(placed, "steps"), call(placed, "generationSettings"));
            var roots = new java.util.ArrayList<ColumnFeature>();
            for (Object root : (List<?>) call(compiled, "roots"))
                roots.add(new ColumnFeature((PlacedFeature) call(root, "feature"), (int) call(root, "originalIndex")));
            var biomeSelection = generator.getClass().getClassLoader().loadClass(prefix + "WorldgenBiomeSelection");
            var possible = (Set<Holder<Biome>>) biomeSelection.getMethod("possibleBiomes", plan.getClass())
                    .invoke(null, plan);
            return new FreeTerraForgedSurfaceStage(density.value(), rules, List.copyOf(roots), possible,
                    (Map<ResourceKey<Biome>, Set<PlacedFeature>>) call(compiled, "byBiome"));
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("FreeTerraForged surface plan unavailable", failure);
        }
    }

    private static Object call(Object owner, String method) throws ReflectiveOperationException {
        return owner.getClass().getMethod(method).invoke(owner);
    }

    void applyColumns(ClientTerrainSampler context, ProtoChunk chunk, BiomeManager biomes) {
        if (columns.isEmpty() || SharedConstants.debugVoidTerrain(chunk.getPos())) return;
        var active = new HashSet<PlacedFeature>();
        for (var section : chunk.getSections())
            section.getBiomes().getAll(biome -> addFeatures(active, biome));
        // FTF selects column features from the biome palettes of the surrounding
        // 3×3 chunks. Read only the missing biome data if the center does not
        // already enable every feature. No neighbor terrain needs building.
        if (active.size() < columns.size()) findNeighborFeatures(context, chunk, active);
        if (active.isEmpty()) return;
        var origin = new BlockPos(chunk.getPos().getMinBlockX(), chunk.getMinBuildHeight(), chunk.getPos().getMinBlockZ());
        var random = new WorldgenRandom(new XoroshiroRandomSource(0L));
        long seed = random.setDecorationSeed(context.profile().seed(), origin.getX(), origin.getZ());
        var level = new ColumnLevel(context, chunk, biomes);
        for (var column : columns) {
            if (!active.contains(column.feature())) continue;
            random.setFeatureSeed(seed, column.index(), GenerationStep.Decoration.RAW_GENERATION.ordinal());
            // FTF's compiler admits only the unmodified, chunk-local ScreeFeature.
            PredictionConfiguredFeaturePlacement.place(column.feature().feature().value(),
                    level, context.generatorContext(), random, origin);
        }
    }

    private void addFeatures(Set<PlacedFeature> active, Holder<Biome> biome) {
        if (possibleBiomes.contains(biome))
            biome.unwrapKey().ifPresent(key -> active.addAll(byBiome.getOrDefault(key, Set.of())));
    }

    private void findNeighborFeatures(ClientTerrainSampler context, ProtoChunk chunk, Set<PlacedFeature> active) {
        int startX = chunk.getPos().getMinBlockX() >> 2, startZ = chunk.getPos().getMinBlockZ() >> 2;
        int minY = chunk.getMinBuildHeight() >> 2, maxY = (chunk.getMinBuildHeight() + chunk.getHeight()) >> 2;
        for (int z = -4; z < 8; z++) for (int x = -4; x < 8; x++) {
            if (x >= 0 && x < 4 && z >= 0 && z < 4) continue;
            for (int y = minY; y < maxY; y++) {
                addFeatures(active, context.noiseBiome(startX + x, y, startZ + z));
                if (active.size() == columns.size()) return;
            }
        }
    }

    private static final class ColumnLevel extends FeatureStampLevel {
        private final ClientTerrainSampler context;
        private final ProtoChunk chunk;
        private final BiomeManager biomes;

        ColumnLevel(ClientTerrainSampler context, ProtoChunk chunk, BiomeManager biomes) {
            super(context.profile().seed(), context.decorationAccess(), null);
            this.context = context;
            this.chunk = chunk;
            this.biomes = biomes;
        }

        @Override public ClientTerrainSampler predictionContext() { return context; }
        @Override public boolean atWorldPositions() { return true; }
        @Override public BiomeManager getBiomeManager() { return biomes; }
        @Override public Holder<Biome> getUncachedNoiseBiome(int x, int y, int z) { return context.noiseBiome(x, y, z); }
        @Override public int getMinBuildHeight() { return chunk.getMinBuildHeight(); }
        @Override public int getHeight() { return chunk.getHeight(); }
        @Override public int getSeaLevel() { return context.generatorContext().getSeaLevel(); }
        @Override public boolean hasChunk(int x, int z) { return x == chunk.getPos().x && z == chunk.getPos().z; }
        @Override public ChunkAccess getChunk(int x, int z, ChunkStatus status, boolean create) {
            if (hasChunk(x, z)) return chunk;
            throw new UnsupportedOperationException("FTF surface column requested a neighboring chunk");
        }
        @Override public BlockState getBlockState(BlockPos pos) { return chunk.getBlockState(pos); }
        @Override public boolean setBlock(BlockPos pos, BlockState state, int flags, int recursion) {
            if (!hasChunk(pos.getX() >> 4, pos.getZ() >> 4) || isOutsideBuildHeight(pos)) return false;
            chunk.setBlockState(pos, state, false);
            return true;
        }
    }
}
