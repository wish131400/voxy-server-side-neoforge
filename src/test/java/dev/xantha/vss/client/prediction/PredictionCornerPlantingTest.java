package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.serialization.Lifecycle;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.LongPredicate;
import java.util.stream.Collectors;
import net.minecraft.core.Holder;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.worldgen.features.TreeFeatures;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.WeightedPlacedFeature;
import net.minecraft.world.level.levelgen.feature.configurations.RandomFeatureConfiguration;
import net.minecraft.world.level.levelgen.placement.HeightmapPlacement;
import net.minecraft.world.level.levelgen.placement.InSquarePlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import net.minecraft.world.level.levelgen.placement.RarityFilter;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Without in_square every attempt of a feature stays at the first block of its chunk. The templates must not scatter it. */
class PredictionCornerPlantingTest {
    private static PlacementModifier onGround;

    @BeforeAll static void bootstrap() {
        TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
        onGround = HeightmapPlacement.onHeightmap(Heightmap.Types.MOTION_BLOCKING);
    }

    private static Holder<ConfiguredFeature<?, ?>> tree(ResourceKey<ConfiguredFeature<?, ?>> key) {
        return TerrainPredictionFixtures.access().registryOrThrow(Registries.CONFIGURED_FEATURE).getHolderOrThrow(key);
    }

    private static PlacedFeature oak(PlacementModifier... placement) { return new PlacedFeature(tree(TreeFeatures.OAK), List.of(placement)); }

    /** A plain of grass in one biome with these features. */
    private static PredictionFarDecoration catalog(PlacedFeature... features) { return make(true, features); }
    private static PredictionFarDecoration make(boolean register, PlacedFeature... features) {
        var registry = new MappedRegistry<PlacedFeature>(Registries.PLACED_FEATURE, Lifecycle.stable());
        var settings = new BiomeGenerationSettings.PlainBuilder();
        for (int i = 0; i < features.length; i++) {
            if (register) Registry.register(registry, ResourceLocation.parse("test:tree" + i), features[i]);
            settings.addFeature(GenerationStep.Decoration.VEGETAL_DECORATION, Holder.direct(features[i]));
        }
        var access = new RegistryAccess.ImmutableRegistryAccess(List.of(registry.freeze()));
        var biome = Holder.direct(new Biome.BiomeBuilder().hasPrecipitation(true).temperature(.5f).downfall(.5f)
                .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(settings.build()).build());
        var generator = new NoiseBasedChunkGenerator(new FixedBiomeSource(biome), TerrainPredictionFixtures.noise().generatorSettings());
        var profile = new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, "noise", "overworld", 1);
        var catalog = new PredictionFarDecoration(new ClientTerrainSampler(42, profile) {
            @Override NoiseBasedChunkGenerator generatorContext() { return generator; }
            @Override RegistryAccess decorationAccess() { return access; }
            @Override List<String> cacheBiomes() { return List.of("test:plain"); }
            @Override Holder<Biome> cacheBiomeHolder(int index) { return biome; }
            @Override ClientColumnSample sampleDisplay(int x, int z) { return PredictionVoxelFixtures.sample(64); }
        }, true, 8);
        catalog.initialize(() -> true);
        assertEquals(Set.of(features), catalog.replaced);
        return catalog;
    }

    private static PredictionVoxySource.Tile ground(int step) {
        var columns = new PredictionVoxySource.Column[(256 / step) * (256 / step)];
        Arrays.fill(columns, new PredictionVoxySource.Column(List.of(new PredictionVoxySource.Run(-64, 64, Blocks.GRASS_BLOCK.defaultBlockState())), "test:plain"));
        var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, 0, 0, 2);
        return new PredictionVoxySource.Tile(key, 0, 0, 256, 256 / step, step, columns, List.of(), 1024, false, 0);
    }

    /** Where trees stand in the first 16 x 16 chunks. */
    private static Set<String> planted(PredictionFarDecoration catalog, int step, boolean preview, LongPredicate captured) {
        var session = catalog.session();
        try (var scope = session.enter(() -> true, captured, ground(step))) {
            if (preview) session.usePreviewGround();
            return session.generate(0, 0, 256, step, step > 1).anchors().stream()
                    .filter(site -> site.x() >= 0 && site.z() >= 0 && site.x() < 256 && site.z() < 256)
                    .map(site -> site.x() + "," + site.z()).collect(Collectors.toCollection(TreeSet::new));
        }
    }

    private static Set<String> corners(LongPredicate captured) {
        var result = new TreeSet<String>();
        for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++)
            if (!captured.test((long) x << 32 | z)) result.add(x * 16 + "," + z * 16);
        return result;
    }

    @Test void aTreeForEveryChunkStandsAtTheCornerOfEachOne() {
        LongPredicate none = chunk -> false, everySecond = chunk -> ((chunk >> 32) + (int) chunk & 1) == 0;
        var catalog = catalog(oak(onGround));
        for (boolean preview : new boolean[] {false, true}) for (int step : new int[] {1, 4, 16}) {
            assertEquals(corners(none), planted(catalog, step, preview, none));
            // The anchor of a cell on the border can lie in the chunk next door, which is already known.
            assertEquals(corners(everySecond), planted(catalog, step, preview, everySecond));
        }
    }

    @Test void rareTreesUseSomeOfTheCorners() {
        var found = planted(catalog(oak(onGround, RarityFilter.onAverageOnceEvery(4))), 1, false, chunk -> false);
        assertTrue(corners(chunk -> false).containsAll(found));
        assertTrue(found.size() > 32 && found.size() < 96, "about 64 of 256 chunks: " + found.size());
    }

    @Test void otherTreesStayScattered() {
        var catalog = catalog(oak(InSquarePlacement.spread(), onGround));
        var scattered = planted(catalog, 1, false, chunk -> false);
        assertTrue(scattered.size() > 150, "about one in each chunk: " + scattered.size());
        assertTrue(scattered.stream().filter(corners(chunk -> false)::contains).count() < 16);

        var both = catalog(oak(InSquarePlacement.spread(), onGround), oak(onGround));
        var expected = new TreeSet<>(scattered);
        expected.addAll(corners(chunk -> false));
        assertEquals(expected, planted(both, 1, false, chunk -> false), "a corner tree does not move the others");
    }

    /** The square can also belong to the tree that a selector picks. */
    @Test void aSelectorScattersOnlyTheTreesWithASquare() {
        var birch = Holder.direct(new PlacedFeature(tree(TreeFeatures.BIRCH), List.of(InSquarePlacement.spread())));
        var selector = new ConfiguredFeature<>(Feature.RANDOM_SELECTOR, new RandomFeatureConfiguration(
                List.of(new WeightedPlacedFeature(birch, .5f)), Holder.direct(oak())));
        var found = planted(catalog(new PlacedFeature(Holder.direct(selector), List.of(onGround))), 1, false, chunk -> false);
        var atCorners = new TreeSet<>(found);
        atCorners.retainAll(corners(chunk -> false));
        assertTrue(atCorners.size() > 90 && atCorners.size() < 166, "about half of 256 chunks: " + atCorners.size());
        assertTrue(found.size() - atCorners.size() > 60, "the birches: " + found.size());
    }

    @Test void repeatedTreeSelectorAttemptsShareOneRootAfterScattering() {
        var choice = new ConfiguredFeature<>(Feature.SIMPLE_RANDOM_SELECTOR,
                new net.minecraft.world.level.levelgen.feature.configurations.SimpleRandomFeatureConfiguration(
                        net.minecraft.core.HolderSet.direct(Holder.direct(oak()),
                                Holder.direct(new PlacedFeature(tree(TreeFeatures.BIRCH),List.of())))));
        var repeated = new PlacedFeature(Holder.direct(choice),
                List.of(net.minecraft.world.level.levelgen.placement.CountPlacement.of(64)));
        var outer = new ConfiguredFeature<>(Feature.RANDOM_SELECTOR, new RandomFeatureConfiguration(
                List.of(new WeightedPlacedFeature(Holder.direct(repeated),.75f)),Holder.direct(oak())));
        var layer = new PlacedFeature(Holder.direct(outer),List.of(InSquarePlacement.spread(),onGround));
        var catalog = catalog(layer);
        assertEquals(1.0,catalog.parsed.get(layer).stream().mapToDouble(PredictionFarDecoration.Choice::weight).sum(),1e-6);
        var found = planted(catalog,4,true,c -> false);
        assertTrue(found.size() > 150 && found.size() < 350);
        assertTrue(planted(catalog,4,true,c -> true).isEmpty());
    }

    @Test void opposingNoiseGatesMustAcceptTheSameSite() {
        var positive = net.minecraft.world.level.levelgen.placement.NoiseBasedCountPlacement.of(1,80,0);
        var negative = net.minecraft.world.level.levelgen.placement.NoiseBasedCountPlacement.of(-1,80,0);
        var layer = oak(InSquarePlacement.spread(),positive,negative,onGround);
        assertTrue(planted(catalog(layer),4,true,c -> false).isEmpty());
    }

    @Test void inlineRulesMustNotCancelEachOther() {
        for(boolean registered : new boolean[]{true,false}) {
            var rare = oak(onGround, RarityFilter.onAverageOnceEvery(4));
            var always = new PlacedFeature(tree(TreeFeatures.BIRCH),List.of(onGround));
            var plain=planted(make(registered,always),1,false,c -> false);
            var together=planted(make(registered,rare,always),1,false,c -> false);
            assertEquals(256,plain.size());
            assertEquals(256,together.size(),"A guaranteed feature after a rare feature must still fill all corners");
        }
    }
}
