package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.serialization.MapCodec;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.util.List;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.util.valueproviders.UniformInt;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.blockpredicates.BlockPredicate;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.configurations.DiskConfiguration;
import net.minecraft.world.level.levelgen.feature.stateproviders.RuleBasedBlockStateProvider;
import net.minecraft.world.level.levelgen.placement.*;
import net.minecraft.world.level.material.Fluids;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Predicted sea beds have the game's patches of sand and clay, the same ones in cells of every size. */
class PredictionBedPatchesTest {
    private static final int BED = 50, SEA = 63, STEP = GenerationStep.Decoration.UNDERGROUND_ORES.ordinal();
    private static final int WET = 0, SHORE = 1;

    @BeforeAll static void bootstrap() { PredictionNetherDecorationTest.bootstrap(); }
    @AfterAll static void restore() { PredictionNetherDecorationTest.restore(); }

    private static Holder<PlacedFeature> disk(Block block, int smallest, int widest, int halfHeight, int count, boolean onBed, Block... targets) {
        var disk = new DiskConfiguration(RuleBasedBlockStateProvider.simple(block), BlockPredicate.matchesBlocks(targets),
                UniformInt.of(smallest, widest), halfHeight);
        PlacementModifier height = onBed ? HeightmapPlacement.onHeightmap(Heightmap.Types.OCEAN_FLOOR_WG)
                : HeightRangePlacement.uniform(VerticalAnchor.absolute(BED), VerticalAnchor.absolute(BED));
        return Holder.direct(new PlacedFeature(Holder.direct(new ConfiguredFeature<>(Feature.DISK, disk)), List.of(CountPlacement.of(count),
                InSquarePlacement.spread(), height, BlockPredicateFilter.forPredicate(BlockPredicate.matchesFluids(Fluids.WATER)), BiomeFilter.biome())));
    }

    private static Holder<Biome> biome(List<Holder<PlacedFeature>> disks) {
        var features = new BiomeGenerationSettings.PlainBuilder();
        for (var disk : disks) features.addFeature(STEP, disk);
        return Holder.direct(new Biome.BiomeBuilder().hasPrecipitation(true).temperature(0.8f).downfall(0.4f)
                .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(features.build()).build());
    }

    private static ClientTerrainSampler world() {
        var bare = biome(List.of());
        // Emeralds stand for the disks that lie in caves.
        var sea = biome(List.of(disk(Blocks.SAND, 2, 6, 2, 3, true, Blocks.DIRT, Blocks.GRASS_BLOCK),
                disk(Blocks.CLAY, 2, 3, 1, 1, true, Blocks.DIRT, Blocks.CLAY), disk(Blocks.EMERALD_BLOCK, 4, 4, 2, 8, false, Blocks.DIRT)));
        var source = new BiomeSource() {
            @Override protected MapCodec<? extends BiomeSource> codec() { throw new UnsupportedOperationException(); }
            @Override protected Stream<Holder<Biome>> collectPossibleBiomes() { return Stream.of(sea, bare); }
            @Override public Holder<Biome> getNoiseBiome(int x, int y, int z, Climate.Sampler climate) { return sea; }
        };
        var settings = PredictionNetherDecorationTest.lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.NETHER);
        return new ClientTerrainSampler(42, new DimensionProfile(Level.OVERWORLD.location(), 42, 0, 256, "noise", "minecraft:overworld", 1),
                new NoiseBasedChunkGenerator(source, settings), RandomState.create(settings.value(),
                PredictionNetherDecorationTest.lookup.lookupOrThrow(Registries.NOISE), 42), LevelHeightAccessor.create(0, 256), SEA, null,
                PredictionNetherDecorationTest.access);
    }

    private static int id(Block block) { return BuiltInRegistries.BLOCK.getId(block); }

    private static ClientColumnSample column(int biome, boolean withVolume, int flags) {
        var volume = withVolume ? new PredictionColumnVolume(new int[]{0, BED - 6, id(Blocks.STONE), 0, BED - 6, BED, id(Blocks.DIRT), 0,
                BED, SEA, id(Blocks.WATER), 1}) : null;
        return new ClientColumnSample(BED, SEA, biome, id(Blocks.DIRT), 0, 0, 0, 0, 1, flags, 0, id(Blocks.DIRT), id(Blocks.STONE),
                ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN, volume);
    }

    /** A grid over 128 blocks each way, from -64 on. */
    private static ClientColumnSample[] grid(ClientTerrainSampler context, int step, boolean withVolume) {
        int grid = 128 / step + 2, sea = biome(context, WET);
        var samples = new ClientColumnSample[grid * grid];
        for (int i = 0; i < samples.length; i++) samples[i] = column(sea, withVolume, withVolume ? 0 : ClientColumnSample.FLAG_APPROXIMATE);
        return samples;
    }

    private static int biome(ClientTerrainSampler context, int which) {
        for (int i = 0; ; i++) if (context.cacheBiomeHolder(i).value().getGenerationSettings().features().isEmpty() == (which == SHORE)) return i;
    }

    /** What the game's own features leave on a flat bed of dirt. */
    private static PredictionTemplateStampLevel game(ClientTerrainSampler context) {
        var chunk = new ProtoChunk(new ChunkPos(0, 0), UpgradeData.EMPTY, LevelHeightAccessor.create(-64, 384),
                PredictionNetherDecorationTest.biomes, null);
        var sea = context.cacheBiomeHolder(biome(context, WET));
        var level = new PredictionTemplateStampLevel(42, context, Blocks.DIRT.defaultBlockState(), false) {
            @Override public BlockState getBlockState(BlockPos pos) {
                var changed = placed().get(pos);
                return changed != null ? changed : (pos.getY() < BED - 6 ? Blocks.STONE : pos.getY() < BED ? Blocks.DIRT
                        : pos.getY() < SEA ? Blocks.WATER : Blocks.AIR).defaultBlockState();
            }
            @Override public int getHeight(Heightmap.Types type, int x, int z) { return type == Heightmap.Types.OCEAN_FLOOR_WG ? BED : SEA; }
            @Override public Holder<Biome> getBiome(BlockPos pos) { return sea; }
            @Override public ChunkAccess getChunk(int x, int z, ChunkStatus status, boolean create) { return chunk; }
        };
        var random = new WorldgenRandom(new XoroshiroRandomSource(0));
        var features = dev.xantha.vss.common.worldgen.WorldgenFeatureSteps.of(context.generatorContext()).get(STEP).features();
        for (int z = -6; z < 6; z++) for (int x = -6; x < 6; x++) {
            long seed = random.setDecorationSeed(42, x << 4, z << 4);
            for (int number = 0; number < features.size(); number++) {
                if (features.get(number).feature().value().config() instanceof DiskConfiguration disk
                        && disk.stateProvider().fallback().getState(random, BlockPos.ZERO).is(Blocks.EMERALD_BLOCK)) continue;
                random.setFeatureSeed(seed, number, STEP);
                features.get(number).placeWithBiomeCheck(level, context.generatorContext(), random, new BlockPos(x << 4, 0, z << 4));
            }
        }
        return level;
    }

    @Test void unmodifiedDisksLieWhereTheGameLaysThem() {
        try (var context = world()) {
            var level = game(context);
            var patches = new PredictionBedPatches(context, true);
            for (boolean withVolume : new boolean[]{true, false}) for (int step : new int[]{1, 4, 8}) {
                var samples = grid(context, step, withVolume);
                patches.apply(samples, 128 / step + 2, -64, -64, step);
                int changed = 0;
                for (int i = 0; i < samples.length; i++) {
                    int grid = 128 / step + 2, x = -64 + (i % grid - 1) * step, z = -64 + (i / grid - 1) * step;
                    var sample = samples[i];
                    for (int y = BED - (withVolume ? 8 : 1); y < BED; y++) {
                        int block = withVolume ? sample.volume().blockAt(y) : sample.topBlockIndex();
                        assertEquals(id(level.getBlockState(new BlockPos(x, y, z)).getBlock()), block, "step " + step + " at " + x + ", " + y + ", " + z);
                    }
                    if (withVolume) assertEquals(sample.volume().blockAt(BED - 1), sample.topBlockIndex());
                    if (sample.topBlockIndex() != id(Blocks.DIRT)) changed++;
                    assertEquals(BED, sample.surfaceY());
                    assertEquals(SEA, sample.fluidY());
                }
                assertTrue(changed > 0, "step " + step);
            }
        }
    }

    /** The way in from a tile, with shapes that stand for the real ones. */
    @Test void smallCellsOfEverySizeShowTheSamePatches() {
        try (var context = world()) {
            var fine = grid(context, 1, true);
            context.finishWater(fine, 130, -64, -64, 1);
            var level = game(context);
            int sand = 0, clay = 0, realSand = 0, realClay = 0;
            for (int i = 0; i < fine.length; i++) {
                int block = fine[i].topBlockIndex();
                var real = level.getBlockState(new BlockPos(-65 + i % 130, BED - 1, -65 + i / 130));
                if (block == id(Blocks.SAND)) sand++;
                else if (block == id(Blocks.CLAY)) clay++;
                else assertEquals(id(Blocks.DIRT), block);
                if (real.is(Blocks.SAND)) realSand++;
                if (real.is(Blocks.CLAY)) realClay++;
            }
            assertEquals(realSand, sand, realSand * 0.15, "columns of sand");
            assertEquals(realClay, clay, realClay * 0.3, "columns of clay");
            for (int step : new int[]{2, 4, 8}) {
                var coarse = grid(context, step, false);
                int grid = 128 / step + 2;
                context.finishWater(coarse, grid, -64, -64, step);
                for (int z = 1; z < grid - 1; z++) for (int x = 1; x < grid - 1; x++)
                    assertEquals(fine[((z - 1) * step + 1) * 130 + (x - 1) * step + 1].topBlockIndex(), coarse[z * grid + x].topBlockIndex(),
                            "step " + step + " at " + x + ", " + z);
            }
            var again = fine.clone();
            context.finishWater(again, 130, -64, -64, 1);
            assertArrayEquals(fine, again);
        }
    }

    @Test void cellsWiderThanPatchesKeepTheGround() {
        try (var context = world()) {
            for (int step : new int[]{16, 32}) for (boolean withVolume : new boolean[]{true, false}) {
                var samples = grid(context, step, withVolume);
                var before = samples.clone();
                context.finishWater(samples, 128 / step + 2, -64, -64, step);
                for (int i = 0; i < samples.length; i++) assertSame(before[i], samples[i]);
            }
            // Reduced from cells that have patches.
            for (boolean withVolume : new boolean[]{true, false}) {
                var fine = grid(context, 8, withVolume);
                var ground = fine[0];
                context.finishWater(fine, 18, -64, -64, 8);
                int patched = 0;
                for (var sample : fine) {
                    assertSame(sample, context.reducedWater(sample, 8));
                    assertEquals(ground, context.reducedWater(sample, 16));
                    if (sample.topBlockIndex() == ground.topBlockIndex()) continue;
                    patched++;
                    var captured = sample.withFlags(sample.flags() | ClientColumnSample.FLAG_CAPTURED);
                    assertSame(captured, context.reducedWater(captured, 16));
                }
                assertTrue(patched > 0);
            }
            // A bed of sand on stone is no patch: the disks replace dirt.
            var sandy = new ClientColumnSample(BED, SEA, biome(context, WET), id(Blocks.SAND), 0, 0, 0, 0, 1, 0, 0, id(Blocks.SAND), id(Blocks.STONE),
                    ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN);
            assertSame(sandy, context.reducedWater(sandy, 16));
        }
    }

    @Test void sandOverDirtSurvivesTwoReductionsUnlessWePaintedIt() {
        try (var context = world()) {
            for (int flags : new int[]{ClientColumnSample.FLAG_CAPTURED, 0}) {
                var sample = new ClientColumnSample(BED, SEA, biome(context, WET), id(Blocks.SAND), 0, 0, 0, 0, 1, flags,
                        0, id(Blocks.DIRT), id(Blocks.STONE), ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN,
                        ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN);
                for (int lod = 1; lod <= 2; lod++) {
                    var parent = new PredictionTileKey(Level.OVERWORLD, 0, 0, lod);
                    var children = PredictionParentLodTest.children(parent);
                    for (var child : children.values()) java.util.Arrays.fill(child.samples(), sample);
                    var input = PredictionParentLod.capture(parent, 8, PredictionParentLodTest.LAYOUT, children,
                            java.util.Set.of(), java.util.Map.of());
                    sample = PredictionParentLod.reduce(input, context).samples()[11];
                    assertFalse(sample.captured());
                    assertEquals(id(Blocks.SAND), sample.topBlockIndex(), "LOD " + lod);
                }
            }
        }
    }

    @Test void wideTilesMadeFromFinerOnesHaveNoPatches() {
        try (var context = world()) {
            var parent = new PredictionTileKey(Level.OVERWORLD, 0, 0, 1);
            var children = PredictionParentLodTest.children(parent);
            var fine = grid(context, 8, true);
            context.finishWater(fine, 18, -64, -64, 8);
            for (var child : children.values()) for (int z = 0; z < 9; z++)
                System.arraycopy(fine, (child.key().tileZ() * 8 + z + 1) * 18 + child.key().tileX() * 8 + 1,
                        child.samples(), z * 9, 9);
            var input = PredictionParentLod.capture(parent, 8, PredictionParentLodTest.LAYOUT, children, java.util.Set.of(), java.util.Map.of());
            int dirt = id(Blocks.DIRT);
            assertTrue(Stream.of(PredictionParentLod.reduce(input).samples()).anyMatch(sample -> sample.topBlockIndex() != dirt));
            for (var sample : PredictionParentLod.reduce(input, context).samples()) {
                assertEquals(dirt, sample.topBlockIndex());
                assertEquals(dirt, sample.volume().blockAt(BED - 1));
                assertEquals(SEA, sample.fluidY());
            }
        }
    }

    @Test void onlyThePredictedBedOfWaterChanges() {
        try (var context = world()) {
            var samples = grid(context, 1, true);
            int sea = biome(context, WET);
            var land = new ClientColumnSample(BED, BED, sea, id(Blocks.DIRT), 0, 0, 0, 0, 0, 0, 0, id(Blocks.DIRT), id(Blocks.STONE),
                    ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN);
            var bare = column(biome(context, SHORE), true, 0);
            var captured = column(sea, true, ClientColumnSample.FLAG_CAPTURED);
            for (int i = 0; i < samples.length; i++) switch (i / 130 / 16) {
                case 0 -> samples[i] = land;
                case 2 -> samples[i] = captured;
                case 4, 5, 6 -> samples[i] = bare;
                default -> { }
            }
            var before = samples.clone();
            context.finishWater(samples, 130, -64, -64, 1);
            int changed = 0;
            for (int i = 0; i < samples.length; i++) {
                int row = i / 130 / 16;
                // No disk begins in a biome without disks, but those of its neighbours reach a little way in.
                if (row == 0 || row == 2 || row == 5) assertSame(before[i], samples[i], "row " + i / 130);
                else if (samples[i] != before[i]) changed++;
            }
            assertTrue(changed > 0);
        }
    }

    @Test void exchangedBlocksKeepAColumnCanonical() {
        int none = ClientColumnSample.NO_BLOCK, sand = id(Blocks.SAND), dirt = id(Blocks.DIRT), stone = id(Blocks.STONE), water = id(Blocks.WATER);
        var column = new PredictionColumnVolume(new int[]{0, 40, stone, 0, 44, 50, dirt, 0, 50, 63, water, 1});
        assertEquals(new PredictionColumnVolume(new int[]{0, 40, stone, 0, 44, 47, dirt, 0, 47, 48, sand, 0, 48, 49, dirt, 0, 49, 50, sand, 0,
                50, 63, water, 1}), column.withBlocks(46, new int[]{none, sand, none, sand, sand, sand}));
        assertEquals(column, column.withBlocks(38, new int[]{none, stone, sand, sand, sand, sand, dirt, none}));
        assertEquals(new PredictionColumnVolume(new int[]{0, 40, stone, 0, 44, 50, stone, 0, 50, 63, water, 1}),
                column.withBlocks(44, new int[]{stone, stone, stone, stone, stone, stone}));
    }
}
