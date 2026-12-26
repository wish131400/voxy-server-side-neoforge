package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.serialization.Lifecycle;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.Holder;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.configurations.FeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.NoneFeatureConfiguration;
import net.minecraft.world.level.levelgen.placement.HeightmapPlacement;
import net.minecraft.world.level.levelgen.placement.InSquarePlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.junit.jupiter.api.Test;

class PredictionTemplateCaptureTest {
    /** A biome source of a mod can be unready for a moment. The feature that asked it must not lose its templates for the whole session. */
    @Test void aFailedBiomeLookupIsRetried() {
        TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
        var pole = new Feature<>(NoneFeatureConfiguration.CODEC) {
            @Override public boolean place(FeaturePlaceContext<NoneFeatureConfiguration> placement) {
                if (placement.level().getBiome(placement.origin()).value().hasPrecipitation())
                    for (int y = 0; y < 5; y++) placement.level().setBlock(placement.origin().above(y), Blocks.OAK_LOG.defaultBlockState(), 2);
                return true;
            }
        };
        var feature = new PlacedFeature(Holder.direct(new ConfiguredFeature<>(pole, FeatureConfiguration.NONE)),
                List.of(InSquarePlacement.spread(), HeightmapPlacement.onHeightmap(Heightmap.Types.MOTION_BLOCKING)));
        var registry = new MappedRegistry<PlacedFeature>(Registries.PLACED_FEATURE, Lifecycle.stable());
        Registry.register(registry, ResourceLocation.parse("test:pole"), feature);
        var access = new RegistryAccess.ImmutableRegistryAccess(List.of(registry.freeze()));
        var settings = new BiomeGenerationSettings.PlainBuilder().addFeature(GenerationStep.Decoration.VEGETAL_DECORATION, Holder.direct(feature));
        var biome = Holder.direct(new Biome.BiomeBuilder().hasPrecipitation(true).temperature(.5f).downfall(.5f)
                .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(settings.build()).build());
        var lookups = new AtomicInteger();
        var source = new FixedBiomeSource(biome) {
            @Override public Holder<Biome> getNoiseBiome(int x, int y, int z, Climate.Sampler climate) {
                if (lookups.getAndIncrement() == 0) throw new IllegalStateException("no seed set yet");
                return biome;
            }
        };
        var generator = new NoiseBasedChunkGenerator(source, TerrainPredictionFixtures.noise().generatorSettings());
        var catalog = new PredictionFarDecoration(new ClientTerrainSampler(42,
                new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, "noise", "overworld", 1)) {
            @Override NoiseBasedChunkGenerator generatorContext() { return generator; }
            @Override RegistryAccess decorationAccess() { return access; }
            @Override List<String> cacheBiomes() { return List.of("test:plain"); }
            @Override Holder<Biome> cacheBiomeHolder(int index) { return biome; }
            @Override Holder<Biome> noiseBiome(int x, int y, int z) { return PredictionBiomeCache.sample(source, null, x, y, z); }
        }, true, 8);

        assertThrows(PredictionBiomeCache.LookupFailure.class, () -> catalog.initialize(() -> true));
        assertTrue(catalog.biomeRules.isEmpty(), "the biome is not finished without its feature");
        catalog.initialize(() -> true);
        assertTrue(catalog.replaced.contains(feature));
        assertEquals(3, catalog.templates.get(feature.feature().value()).size());
    }
}
