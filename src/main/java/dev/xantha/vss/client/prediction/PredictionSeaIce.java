package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.VSSLogger;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.configurations.SimpleBlockConfiguration;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementContext;

/**
 * The ice that the game's last decoration step leaves on open water, for a whole grid of samples. Sampling a column knows only
 * its own temperature. Which chunks run the freeze step, and which biomes cover their water with ice of their own whatever the
 * temperature, is decided here. Client only; any prediction worker may call it.
 */
final class PredictionSeaIce {
    /** This many blocks of a biome's water are enough for its features to ice the water that they reach. */
    private static final int MIN_SOURCE_BLOCKS = 3;
    /** Of one chunk of open sea. A feature that leaves more of it open makes floes, not a frozen sea. */
    private static final int MIN_ICED_PERCENT = 95;
    private static final int TOP_LAYER = GenerationStep.Decoration.TOP_LAYER_MODIFICATION.ordinal();
    private final ClientTerrainSampler context;
    private final BiomeManager exactBiomes, previewBiomes;
    /** The biomes that ice their water themselves. */
    private final Set<Biome> icing = Collections.newSetFromMap(new IdentityHashMap<>());
    /** How far, in blocks, that ice reaches along x and z from the water of the biome: towards lower and higher coordinates. */
    private final int lowerReach, higherReach;

    private record Reach(int lower, int higher) { }

    PredictionSeaIce(ClientTerrainSampler context) {
        this.context = context;
        exactBiomes = blockBiomes(context, false);
        previewBiomes = blockBiomes(context, true);
        var measured = new HashMap<PlacedFeature, Optional<Reach>>();
        int lower = 0, higher = 0;
        for (var biome : context.biomeSourceContext().possibleBiomes()) {
            var steps = context.generatorContext().getBiomeGenerationSettings(biome).features();
            if (steps.size() <= TOP_LAYER) continue;
            for (var feature : steps.get(TOP_LAYER)) {
                var reach = measured.computeIfAbsent(feature.value(), placed -> measure(placed, biome)).orElse(null);
                if (reach == null) continue;
                icing.add(biome.value());
                lower = Math.max(lower, reach.lower);
                higher = Math.max(higher, reach.higher);
            }
        }
        lowerReach = lower;
        higherReach = higher;
    }

    /** Biomes at block positions as the level sees them. Below and above the world a chunk answers with its lowest and highest. */
    static BiomeManager blockBiomes(ClientTerrainSampler context, boolean preview) {
        var profile = context.profile();
        int low = profile.minY() >> 2, high = (profile.minY() + profile.height() - 1) >> 2;
        return new BiomeManager((x, y, z) -> context.noiseBiomeForLod(x, Math.clamp(y, low, high), z, preview),
                BiomeManager.obfuscateSeed(profile.seed()));
    }

    /**
     * Whether the game runs the freeze step in a chunk at all. The step's biome filter asks the biome at the chunk's lowest
     * corner, a cave biome: over one that does not list the step the whole chunk keeps open water, however cold its surface.
     */
    static boolean freezeStep(ClientTerrainSampler context, BiomeManager biomes, int chunkX, int chunkZ) {
        var corner = biomes.getBiome(new BlockPos(chunkX << 4, context.profile().minY(), chunkZ << 4));
        var steps = context.generatorContext().getBiomeGenerationSettings(corner).features();
        for (int i = steps.size() - 1; i >= 0; i--) for (var feature : steps.get(i))
            if (feature.value().feature().value().feature() == Feature.FREEZE_TOP_LAYER) return true;
        return false;
    }

    /** Whether the column's water is predicted, so that its ice is still to be decided here. */
    static boolean predictedWater(ClientColumnSample s) {
        return s.fluid() == 1 && s.hasFluid() && !s.captured() && (s.flags() & ClientColumnSample.FLAG_CAPTURE_MIP) == 0;
    }

    /** Completes the ice of a grid whose first sample stands one step before baseX and baseZ. Repeating it changes nothing. */
    void apply(ClientColumnSample[] samples, int grid, int baseX, int baseZ, int step) {
        thaw(samples, grid, baseX, baseZ, step);
        if (!icing.isEmpty()) cover(samples, grid, baseX, baseZ, step);
    }

    /** A staged chunk has asked for the freeze step. Every other sample takes all water that is cold enough for frozen. */
    private void thaw(ClientColumnSample[] samples, int grid, int baseX, int baseZ, int step) {
        Long2BooleanOpenHashMap chunks = null;
        for (int i = 0; i < samples.length; i++) {
            var sample = samples[i];
            if (!sample.ice() || !predictedWater(sample)) continue;
            boolean preview = sample.approximate() || sample.surfacePending();
            if (!preview && sample.volume() != null) continue;
            int x = baseX + (i % grid - VssLodLayout.SAMPLE_MARGIN) * step, z = baseZ + (i / grid - VssLodLayout.SAMPLE_MARGIN) * step;
            if (chunks == null) chunks = new Long2BooleanOpenHashMap();
            long chunk = ((long) (x >> 4) << 32 | (z >> 4) & 0xffffffffL) ^ (preview ? Long.MIN_VALUE : 0);
            boolean freezes;
            if (chunks.containsKey(chunk)) freezes = chunks.get(chunk);
            else {
                if (Thread.currentThread().isInterrupted()) throw new CancellationException();
                chunks.put(chunk, freezes = freezeStep(context, preview ? previewBiomes : exactBiomes, x >> 4, z >> 4));
            }
            if (!freezes) samples[i] = sample.withFlags(sample.flags() & ~(ClientColumnSample.FLAG_ICE | ClientColumnSample.FLAG_SNOW));
        }
    }

    /** Ices all water within reach of enough water of the same height in a biome that ices its own. */
    private void cover(ClientColumnSample[] samples, int grid, int baseX, int baseZ, int step) {
        int before = higherReach / step, after = lowerReach / step;
        // The margin is no part of the tile. From the tile's own first and last samples the ice reaches this much past the grid.
        int lead = Math.max(0, before - VssLodLayout.SAMPLE_MARGIN), trail = Math.max(0, after - VssLodLayout.SAMPLE_MARGIN);
        int width = lead + grid + trail + 1;
        // Per water level, how many samples of such water lie before each corner of the widened grid along x and z.
        Int2ObjectOpenHashMap<int[]> levels = null;
        IntOpenHashSet edges = null;
        for (int i = 0; i < samples.length; i++) {
            var sample = samples[i];
            if (sample.fluid() != 1 || !sample.hasFluid()) continue;
            int x = i % grid, z = i / grid;
            var biome = context.cacheBiomeHolder(sample.biomeIndex());
            if (biome != null && icing.contains(biome.value())) {
                if (levels == null) levels = new Int2ObjectOpenHashMap<>();
                levels.computeIfAbsent(sample.fluidY(), level -> new int[width * width])[(lead + z + 1) * width + lead + x + 1] = 1;
            } else if (!sample.ice() && predictedWater(sample)
                    && (Math.min(x, z) < before && lead > 0 || Math.max(x, z) >= grid - after && trail > 0)) {
                if (edges == null) edges = new IntOpenHashSet();
                edges.add(sample.fluidY());
            }
        }
        if (edges != null) for (int level : edges) {
            var known = new Long2BooleanOpenHashMap();
            for (int z = -lead; z < grid + trail; z++) for (int x = -lead; x < grid + trail; x++) {
                if (x >= 0 && z >= 0 && x < grid && z < grid) {
                    x = grid - 1;
                    continue;
                }
                int quartX = baseX + (x - VssLodLayout.SAMPLE_MARGIN) * step >> 2, quartZ = baseZ + (z - VssLodLayout.SAMPLE_MARGIN) * step >> 2;
                if (!known.computeIfAbsent((long) quartX << 32 | quartZ & 0xffffffffL, quart -> source(quartX, quartZ, level))) continue;
                if (levels == null) levels = new Int2ObjectOpenHashMap<>();
                levels.computeIfAbsent(level, y -> new int[width * width])[(lead + z + 1) * width + lead + x + 1] = 1;
            }
        }
        if (levels == null) return;
        for (var sums : levels.values()) for (int z = 1; z < width; z++) for (int x = 1; x < width; x++)
            sums[z * width + x] += sums[z * width + x - 1] + sums[(z - 1) * width + x] - sums[(z - 1) * width + x - 1];
        for (int i = 0; i < samples.length; i++) {
            var sample = samples[i];
            if (sample.ice() || !predictedWater(sample)) continue;
            var sums = levels.get(sample.fluidY());
            if (sums == null) continue;
            int x = lead + i % grid, z = lead + i / grid;
            int x0 = Math.max(0, x - before), x1 = Math.min(width - 1, x + after + 1);
            int z0 = Math.max(0, z - before) * width, z1 = Math.min(width - 1, z + after + 1) * width;
            long count = sums[z1 + x1] - sums[z0 + x1] - sums[z1 + x0] + sums[z0 + x0];
            if (count * step * step >= MIN_SOURCE_BLOCKS) samples[i] = sample.withFlags(sample.flags() | ClientColumnSample.FLAG_ICE);
        }
    }

    /** Whether four by four blocks beside the grid are water of this level in a biome that ices its own. */
    private boolean source(int quartX, int quartZ, int level) {
        var biome = context.noiseBiomeForLod(quartX, level - 1 >> 2, quartZ, true);
        if (biome == null || !icing.contains(biome.value())) return false;
        var column = context.samplePreview((quartX << 2) + 2, (quartZ << 2) + 2);
        return column.fluid() == 1 && column.hasFluid() && column.fluidY() == level;
    }

    private static boolean laysIce(PlacedFeature feature) {
        return feature.getFeatures().anyMatch(part -> part.config() instanceof SimpleBlockConfiguration block
                && block.toPlace().getState(RandomSource.create(0), BlockPos.ZERO).is(Blocks.ICE));
    }

    /** Empty for a feature that lays no ice, or that fails. */
    private Optional<Reach> measure(PlacedFeature feature, Holder<Biome> biome) {
        try {
            return laysIce(feature) ? reach(feature, biome) : Optional.empty();
        } catch (CancellationException | PredictionWorkDeferred | PredictionBiomeCache.LookupFailure passed) {
            throw passed;
        } catch (RuntimeException | LinkageError failure) {
            VSSLogger.warn("VSS leaves distant water open where " + name(context, feature) + " would ice it, because its placement fails", failure);
            return Optional.empty();
        }
    }

    /** For a warning, so it may not fail itself: null for a feature or a registry that the client was not sent. */
    static ResourceLocation name(ClientTerrainSampler context, PlacedFeature feature) {
        var access = context.decorationAccess();
        return access == null ? null : access.registry(Registries.PLACED_FEATURE).map(features -> features.getKey(feature)).orElse(null);
    }

    /** Places a feature of ice for one chunk of an endless flat sea of its biome. Empty where it leaves too much of that chunk open. */
    private Optional<Reach> reach(PlacedFeature feature, Holder<Biome> biome) {
        var sea = new Sea(context, biome);
        var random = new WorldgenRandom(new XoroshiroRandomSource(0));
        PredictionPlacementExecutor.visit(feature, new PlacementContext(sea, context.generatorContext(), Optional.of(feature)), random,
                new BlockPos(0, sea.getMinBuildHeight(), 0), pos -> PredictionConfiguredFeaturePlacement.place(
                        feature.feature().value(), sea, context.generatorContext(), random, pos));
        int iced = 0, lower = 0, higher = 0;
        for (var cell : sea.placed().entrySet()) {
            var pos = cell.getKey();
            if (!cell.getValue().is(Blocks.ICE) || pos.getY() != Sea.GROUND_Y - 1) continue;
            if (((pos.getX() | pos.getZ()) & ~15) == 0) iced++;
            lower = Math.max(lower, -Math.min(pos.getX(), pos.getZ()));
            higher = Math.max(higher, Math.max(pos.getX(), pos.getZ()) - 15);
        }
        return iced * 100 >= 256 * MIN_ICED_PERCENT ? Optional.of(new Reach(lower, higher)) : Optional.empty();
    }

    private static final class Sea extends PredictionTemplateStampLevel {
        private final Holder<Biome> biome;

        Sea(ClientTerrainSampler context, Holder<Biome> biome) {
            super(context.profile().seed(), context, Blocks.WATER.defaultBlockState(), false);
            this.biome = biome;
        }

        @Override public Holder<Biome> getBiome(BlockPos pos) { return biome; }
        @Override public int getHeight(Heightmap.Types type, int x, int z) { return GROUND_Y; }
    }
}
