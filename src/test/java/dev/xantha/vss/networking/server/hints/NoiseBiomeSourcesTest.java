package dev.xantha.vss.networking.server.hints;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.serialization.MapCodec;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Path;
import java.util.function.Supplier;
import java.util.stream.Stream;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSourceParameterLists;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/** Terrain hints are predicted for a generator whose climate noise source a mod has put another source around, and for no other new one. */
class NoiseBiomeSourcesTest {
    @BeforeAll static void bootstrap() { TerrainPredictionFixtures.bootstrap(); }

    /** A mod's source: its own biome everywhere, and the source it stands around in a private field. */
    private static class Layer extends BiomeSource {
        private final BiomeSource around;

        Layer(BiomeSource around) { this.around = around; }

        @Override protected MapCodec<? extends BiomeSource> codec() { throw new UnsupportedOperationException(); }

        @Override protected Stream<Holder<Biome>> collectPossibleBiomes() { return Stream.of(biome(Biomes.CHERRY_GROVE)); }

        @Override public Holder<Biome> getNoiseBiome(int x, int y, int z, Climate.Sampler sampler) { return biome(Biomes.CHERRY_GROVE); }
    }

    private static final class InheritedLayer extends Layer {
        InheritedLayer(BiomeSource around) { super(around); }
    }

    /** Holds its inner source where it cannot be seen, and itself where it can. */
    private static final class HidingLayer extends Layer {
        final Supplier<BiomeSource> hidden;
        final BiomeSource self = this;

        HidingLayer(BiomeSource hidden) {
            super(null);
            this.hidden = () -> hidden;
        }
    }

    private static Holder<Biome> biome(ResourceKey<Biome> key) {
        return TerrainPredictionFixtures.access().registryOrThrow(Registries.BIOME).getHolderOrThrow(key);
    }

    private static BiomeSource climateNoise() {
        return MultiNoiseBiomeSource.createFromPreset(TerrainPredictionFixtures.access()
                .registryOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST).getHolderOrThrow(MultiNoiseBiomeSourceParameterLists.OVERWORLD));
    }

    private static NoiseBasedChunkGenerator generator(BiomeSource source, ResourceKey<NoiseGeneratorSettings> settings) {
        return new NoiseBasedChunkGenerator(source, TerrainPredictionFixtures.access()
                .registryOrThrow(Registries.NOISE_SETTINGS).getHolderOrThrow(settings));
    }

    private static void assertPredicted(BiomeSource source) {
        var generator = generator(source, NoiseGeneratorSettings.OVERWORLD);
        assertSame(generator, TerrainHintService.noiseGenerator(generator));
    }

    private static void assertNotPredicted(BiomeSource source) {
        assertNull(TerrainHintService.noiseGenerator(generator(source, NoiseGeneratorSettings.OVERWORLD)));
    }

    @Test void aSourceAroundClimateNoiseIsPredictedWithTheBiomesOfTheOuterOne() {
        assertPredicted(new Layer(climateNoise()));
        assertPredicted(new InheritedLayer(new Layer(climateNoise())));

        var generator = TerrainHintService.noiseGenerator(generator(new Layer(climateNoise()), NoiseGeneratorSettings.OVERWORLD));
        assertNotNull(generator);
        var random = RandomState.create(generator.generatorSettings().value(),
                TerrainPredictionFixtures.access().lookupOrThrow(Registries.NOISE), 42);
        var point = TerrainHintSampler.estimate(-320, 512, generator, random, LevelHeightAccessor.create(-64, 384)).getFirst();
        assertEquals(Biomes.CHERRY_GROVE.location(), point.biome());
    }

    @Test void climateNoiseItselfIsPredictedAsBefore() {
        assertPredicted(climateNoise());
    }

    @Test void anUnrecognizedSourceIsNotPredicted() {
        var fixed = new FixedBiomeSource(biome(Biomes.PLAINS));
        assertNotPredicted(fixed);
        assertNotPredicted(new Layer(fixed));
        assertNotPredicted(new Layer(null));
        assertNotPredicted(new HidingLayer(climateNoise()));
    }

    @Test void aWorldWithoutWaterStaysUnpredictedWithAWrappedSource() {
        assertNull(TerrainHintService.noiseGenerator(generator(new Layer(climateNoise()), NoiseGeneratorSettings.NETHER)));
    }

    @Test
    @EnabledIfSystemProperty(named = "vss.lithostitchedJar", matches = ".+")
    void lithostitchedsReleasedInjectorIsPredicted() throws Exception {
        try (var loader = new URLClassLoader(new URL[]{Path.of(System.getProperty("vss.lithostitchedJar")).toUri().toURL()},
                getClass().getClassLoader())) {
            var injector = loader.loadClass("dev.worldgen.lithostitched.impl.worldgen.biomeinjector.internal.InjectorBiomeSource")
                    .getConstructor(BiomeSource.class);
            assertPredicted((BiomeSource) injector.newInstance(climateNoise()));
        }
    }
}
