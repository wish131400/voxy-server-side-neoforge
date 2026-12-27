package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.serialization.Lifecycle;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.minecraft.core.Holder;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.worldgen.features.TreeFeatures;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.configurations.FeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.NoneFeatureConfiguration;
import net.minecraft.world.level.levelgen.placement.CountPlacement;
import net.minecraft.world.level.levelgen.placement.HeightmapPlacement;
import net.minecraft.world.level.levelgen.placement.InSquarePlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/** The released Lithostitched selector with vanilla trees. Its weights are those of Regions Unexplored's autumnal maple forest. */
@EnabledIfSystemProperty(named = "vss.lithostitchedJar", matches = ".+")
class LithostitchedWeightedSelectorTest {
    private static ClassLoader mod;

    @BeforeAll static void bootstrap() throws Exception {
        TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
        mod = new URLClassLoader(new java.net.URL[] {Path.of(System.getProperty("vss.lithostitchedJar")).toUri().toURL()},
                LithostitchedWeightedSelectorTest.class.getClassLoader());
    }

    private static Holder<ConfiguredFeature<?, ?>> tree(ResourceKey<ConfiguredFeature<?, ?>> key) {
        return TerrainPredictionFixtures.access().registryOrThrow(Registries.CONFIGURED_FEATURE).getHolderOrThrow(key);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ConfiguredFeature<?, ?> selector(List<Holder<ConfiguredFeature<?, ?>>> trees, int... weights) throws Exception {
        String root = "dev.worldgen.lithostitched.";
        var entries = new ArrayList<Object>();
        for (int i = 0; i < weights.length; i++)
            entries.add(mod.loadClass(root + "api.util.Weighted").getConstructor(Object.class, int.class)
                    .newInstance(Holder.direct(new PlacedFeature(trees.get(i), List.of())), weights[i]));
        var list = mod.loadClass(root + "api.util.WeightedList");
        var config = mod.loadClass(root + "worldgen.feature.config.WeightedSelectorConfig").getConstructor(list)
                .newInstance(list.getMethod("of", List.class).invoke(null, entries));
        var feature = (Feature) mod.loadClass(root + "worldgen.feature.WeightedSelectorFeature").getField("FEATURE").get(null);
        return new ConfiguredFeature<>(feature, (FeatureConfiguration) config);
    }

    /** How many trees of each kind of log stand on 256 x 256 blocks of grass. */
    private static Map<Block, Integer> planted(ConfiguredFeature<?, ?> group) {
        var result = new TreeMap<Block, Integer>(java.util.Comparator.comparing(Block::getDescriptionId));
        for (var site : sites(group, CountPlacement.of(8), InSquarePlacement.spread(), HeightmapPlacement.onHeightmap(Heightmap.Types.OCEAN_FLOOR)))
            result.merge(site.model().spans().stream().filter(span -> span.state().is(BlockTags.LOGS)).findFirst().orElseThrow().state().getBlock(), 1, Integer::sum);
        return result;
    }

    private static List<PredictionFarDecoration.Anchor> sites(ConfiguredFeature<?, ?> group, PlacementModifier... placement) {
        var feature = new PlacedFeature(Holder.direct(group), List.of(placement));
        var registry = new MappedRegistry<PlacedFeature>(Registries.PLACED_FEATURE, Lifecycle.stable());
        Registry.register(registry, ResourceLocation.parse("test:group"), feature);
        var access = new RegistryAccess.ImmutableRegistryAccess(List.of(registry.freeze()));
        var settings = new BiomeGenerationSettings.PlainBuilder().addFeature(GenerationStep.Decoration.VEGETAL_DECORATION, Holder.direct(feature));
        var biome = Holder.direct(new Biome.BiomeBuilder().hasPrecipitation(true).temperature(.5f).downfall(.5f)
                .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(settings.build()).build());
        var generator = new NoiseBasedChunkGenerator(new FixedBiomeSource(biome), TerrainPredictionFixtures.noise().generatorSettings());
        var catalog = new PredictionFarDecoration(new ClientTerrainSampler(42,
                new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, "noise", "overworld", 1)) {
            @Override NoiseBasedChunkGenerator generatorContext() { return generator; }
            @Override RegistryAccess decorationAccess() { return access; }
            @Override List<String> cacheBiomes() { return List.of("test:forest"); }
            @Override Holder<Biome> cacheBiomeHolder(int index) { return biome; }
        }, true, 8);
        catalog.initialize(() -> true);
        assertTrue(catalog.replaced.contains(feature));

        var columns = new PredictionVoxySource.Column[64 * 64];
        Arrays.fill(columns, new PredictionVoxySource.Column(List.of(new PredictionVoxySource.Run(-64, 64, Blocks.GRASS_BLOCK.defaultBlockState())), "test:forest"));
        var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, 0, 0, 2);
        var tile = new PredictionVoxySource.Tile(key, 0, 0, 256, 64, 4, columns, List.of(), 1024, false, 0);
        var session = catalog.session();
        try (var scope = session.enter(() -> true, chunk -> false, tile)) {
            session.usePreviewGround();
            return session.generate(0, 0, 256, 4, true).anchors();
        }
    }

    @Test void everyTreeOfAGroupIsPlantedByItsWeight() throws Exception {
        var trees = List.of(TreeFeatures.OAK, TreeFeatures.BIRCH, TreeFeatures.SPRUCE, TreeFeatures.ACACIA, TreeFeatures.CHERRY, TreeFeatures.JUNGLE_TREE_NO_VINE);
        var logs = List.of(Blocks.OAK_LOG, Blocks.BIRCH_LOG, Blocks.SPRUCE_LOG, Blocks.ACACIA_LOG, Blocks.CHERRY_LOG, Blocks.JUNGLE_LOG);
        int[] weights = {2, 2, 2, 2, 1, 1};
        var found = planted(selector(trees.stream().map(LithostitchedWeightedSelectorTest::tree).toList(), weights));
        int all = found.values().stream().mapToInt(Integer::intValue).sum();
        assertTrue(all > 1500, "about eight in each of 256 chunks: " + all);
        for (int i = 0; i < weights.length; i++)
            assertEquals(weights[i] / 10.0, found.getOrDefault(logs.get(i), 0) / (double) all, .03, logs.get(i) + " in " + found);
    }

    /** Nothing moves this group off the first block of its chunk. */
    @Test void aGroupWithoutASquareStaysInTheChunkCorner() throws Exception {
        var group = selector(List.of(tree(TreeFeatures.OAK), tree(TreeFeatures.BIRCH)), 1, 1);
        var sites = sites(group, HeightmapPlacement.onHeightmap(Heightmap.Types.OCEAN_FLOOR));
        assertFalse(sites.isEmpty());
        for (var site : sites) assertTrue((site.x() & 15) == 0 && (site.z() & 15) == 0, site.x() + "," + site.z());
    }

    /** One tree that no template can be taken of must not cost the group the others. */
    @Test void aGroupWithATreeThatCannotBeCapturedKeepsItsSamples() throws Exception {
        var broken = new Feature<>(NoneFeatureConfiguration.CODEC) {
            @Override public boolean place(FeaturePlaceContext<NoneFeatureConfiguration> placement) { throw new UnsupportedOperationException("needs a server"); }
        };
        var found = planted(selector(List.of(tree(TreeFeatures.OAK), tree(TreeFeatures.BIRCH),
                Holder.direct(new ConfiguredFeature<>(broken, FeatureConfiguration.NONE))), 5, 4, 1));
        assertFalse(found.isEmpty());
    }
}
