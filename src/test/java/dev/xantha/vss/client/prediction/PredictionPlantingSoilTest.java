package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.serialization.Lifecycle;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiConsumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.worldgen.features.TreeFeatures;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelSimulatedReader;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.configurations.TreeConfiguration;
import net.minecraft.world.level.levelgen.feature.foliageplacers.FoliagePlacer;
import net.minecraft.world.level.levelgen.feature.trunkplacers.StraightTrunkPlacer;
import net.minecraft.world.level.levelgen.placement.HeightmapPlacement;
import net.minecraft.world.level.levelgen.placement.InSquarePlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** A tree puts dirt under its trunk where there is none yet. Templates leave that block out, so it says nothing about where the tree can stand. */
class PredictionPlantingSoilTest {
    @BeforeAll static void bootstrap() {
        TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
    }

    private static Holder<ConfiguredFeature<?, ?>> vanilla(ResourceKey<ConfiguredFeature<?, ?>> key) {
        return TerrainPredictionFixtures.access().registryOrThrow(Registries.CONFIGURED_FEATURE).getHolderOrThrow(key);
    }

    private static PredictionFarDecoration catalog(Holder<ConfiguredFeature<?, ?>> tree) {
        var feature = new PlacedFeature(tree, List.of(InSquarePlacement.spread(), HeightmapPlacement.onHeightmap(Heightmap.Types.OCEAN_FLOOR)));
        var registry = new MappedRegistry<PlacedFeature>(Registries.PLACED_FEATURE, Lifecycle.stable());
        Registry.register(registry, ResourceLocation.parse("test:tree"), feature);
        var access = new RegistryAccess.ImmutableRegistryAccess(List.of(registry.freeze()));
        var settings = new BiomeGenerationSettings.PlainBuilder().addFeature(GenerationStep.Decoration.VEGETAL_DECORATION, Holder.direct(feature));
        var biome = Holder.direct(new Biome.BiomeBuilder().hasPrecipitation(true).temperature(.25f).downfall(.8f)
                .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(settings.build()).build());
        var generator = new NoiseBasedChunkGenerator(new FixedBiomeSource(biome), TerrainPredictionFixtures.noise().generatorSettings());
        var catalog = new PredictionFarDecoration(new ClientTerrainSampler(42,
                new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, "noise", "overworld", 1)) {
            @Override NoiseBasedChunkGenerator generatorContext() { return generator; }
            @Override RegistryAccess decorationAccess() { return access; }
            @Override List<String> cacheBiomes() { return List.of("test:taiga"); }
            @Override Holder<Biome> cacheBiomeHolder(int index) { return biome; }
        }, true, 8);
        catalog.initialize(() -> true);
        assertTrue(catalog.replaced.contains(feature));
        return catalog;
    }

    /** Where the trees stand on 256 x 256 blocks of this ground. */
    private static List<String> planted(PredictionFarDecoration catalog, Block ground) {
        var columns = new PredictionVoxySource.Column[64 * 64];
        Arrays.fill(columns, new PredictionVoxySource.Column(List.of(new PredictionVoxySource.Run(-64, 64, ground.defaultBlockState())), "test:taiga"));
        var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, 0, 0, 2);
        var tile = new PredictionVoxySource.Tile(key, 0, 0, 256, 64, 4, columns, List.of(), 1024, false, 0);
        var session = catalog.session();
        try (var scope = session.enter(() -> true, chunk -> false, tile)) {
            session.usePreviewGround();
            return session.generate(0, 0, 256, 4, true).anchors().stream().map(site -> site.x() + "," + site.z()).toList();
        }
    }

    /** The old growth taigas of the game have podzol and coarse dirt under their trees. */
    @Test void vanillaTreesStandOnEveryKindOfDirt() {
        for (var tree : List.of(TreeFeatures.SPRUCE, TreeFeatures.MEGA_SPRUCE, TreeFeatures.OAK)) {
            var catalog = catalog(vanilla(tree));
            var onGrass = planted(catalog, Blocks.GRASS_BLOCK);
            assertTrue(onGrass.size() > 150, "about one in each of 256 chunks: " + onGrass.size());
            for (var soil : List.of(Blocks.DIRT, Blocks.COARSE_DIRT, Blocks.PODZOL, Blocks.ROOTED_DIRT, Blocks.MOSS_BLOCK))
                assertEquals(onGrass, planted(catalog, soil), tree.location() + " on " + soil);
            assertEquals(List.of(), planted(catalog, Blocks.SAND), tree.location() + " on sand");
            assertEquals(List.of(), planted(catalog, Blocks.STONE), tree.location() + " on bare rock");
        }
    }

    /** What a tree asks about its ground before it touches it still counts. */
    @Test void aTreeThatRefusesAGroundIsNotPlantedThere() {
        var trunk = new StraightTrunkPlacer(5, 2, 1) {
            @Override public List<FoliagePlacer.FoliageAttachment> placeTrunk(LevelSimulatedReader level, BiConsumer<BlockPos, BlockState> write,
                                                                              RandomSource random, int height, BlockPos origin, TreeConfiguration config) {
                if (level.isStateAtPosition(origin.below(), state -> state.is(Blocks.PODZOL))) return List.of();
                return super.placeTrunk(level, (pos, state) -> {
                    // Mods look at the ground here too, to put their own dirt under the trunk.
                    if (pos.equals(origin.below()) && level.isStateAtPosition(pos, old -> old.is(Blocks.MOSS_BLOCK))) state = Blocks.MUD.defaultBlockState();
                    write.accept(pos, state);
                }, random, height, origin, config);
            }
        };
        var spruce = (TreeConfiguration) vanilla(TreeFeatures.SPRUCE).value().config();
        var catalog = catalog(Holder.direct(new ConfiguredFeature<>(Feature.TREE, new TreeConfiguration.TreeConfigurationBuilder(
                spruce.trunkProvider, trunk, spruce.foliageProvider, spruce.foliagePlacer, spruce.minimumSize).build())));
        var onGrass = planted(catalog, Blocks.GRASS_BLOCK);
        assertFalse(onGrass.isEmpty());
        assertEquals(onGrass, planted(catalog, Blocks.DIRT));
        assertEquals(onGrass, planted(catalog, Blocks.MOSS_BLOCK));
        assertEquals(List.of(), planted(catalog, Blocks.PODZOL));
    }
}
