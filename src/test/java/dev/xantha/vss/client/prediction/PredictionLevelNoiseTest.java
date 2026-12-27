package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.google.gson.JsonParser;
import dev.xantha.vss.client.prediction.feature.FeatureStampLevel;
import dev.xantha.vss.client.prediction.feature.PredictionLevelNoise;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Which levels answer third-party noise lookups with a predicted generator's random state instead of a server's. */
class PredictionLevelNoiseTest {
    private static final long SEED = 20261216L;
    private static ClientTerrainSampler sampler, terrain;

    @BeforeAll
    static void samplers() {
        TerrainPredictionFixtures.bootstrap();
        sampler = sampler(SEED);
        terrain = sampler(SEED + 1);
    }

    private static ClientTerrainSampler sampler(long seed) {
        var access = TerrainPredictionFixtures.access();
        var generator = TerrainPredictionFixtures.noise();
        var settings = generator.generatorSettings().value();
        var random = RandomState.create(settings, access.lookupOrThrow(Registries.NOISE), seed);
        var profile = new DimensionProfile(Level.OVERWORLD.location(), seed, -64, 384, "noise", "minecraft:overworld", 1);
        return new ClientTerrainSampler(seed, profile, generator, random, LevelHeightAccessor.create(-64, 384),
                settings.seaLevel(), null, access);
    }

    @Test
    void decorationLevelsAnswerWithTheirGeneratorsRandomState() {
        // The display terrain may come from another source; noise belongs to the generator context.
        var level = new PredictionDecorationLevel(terrain, sampler, TerrainPredictionFixtures.access(), 3, -7);
        assertNotNull(sampler.randomStateContext());
        assertNotSame(terrain.randomStateContext(), sampler.randomStateContext());
        assertSame(sampler.randomStateContext(), PredictionLevelNoise.randomState(level));
    }

    @Test
    void templateLevelsAnswerWithTheirGeneratorsRandomState() {
        var level = new PredictionTemplateStampLevel(SEED, sampler, Blocks.GRASS_BLOCK.defaultBlockState(), false);
        assertSame(sampler.randomStateContext(), PredictionLevelNoise.randomState(level));
    }

    @Test
    void otherLevelsHaveNoPredictedRandomState() {
        assertNull(PredictionLevelNoise.randomState(
                new FeatureStampLevel(SEED, TerrainPredictionFixtures.access(), Blocks.GRASS_BLOCK.defaultBlockState())));
        var real = mock(WorldGenLevel.class);
        assertNull(PredictionLevelNoise.randomState(real));
        verifyNoInteractions(real);
        assertNull(PredictionLevelNoise.randomState(null));
    }

    @Test
    void aFailingGeneratorContextKeepsThePlacementsOwnPath() {
        var level = new FeatureStampLevel(SEED, TerrainPredictionFixtures.access(), Blocks.GRASS_BLOCK.defaultBlockState()) {
            @Override public RandomState predictionRandomState() { throw new IllegalStateException("no generator context"); }
        };
        assertNull(PredictionLevelNoise.randomState(level));
    }

    @Test
    void lithostitchedNoiseHooksAreRegisteredForClients() throws Exception {
        try (var stream = getClass().getResourceAsStream("/vss.compat.mixins.json")) {
            assertNotNull(stream);
            var config = JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8)).getAsJsonObject();
            var client = new ArrayList<String>();
            config.getAsJsonArray("client").forEach(entry -> client.add(entry.getAsString()));
            assertTrue(client.contains("client.LithostitchedNoiseSlopePredictionMixin"), client.toString());
            assertTrue(client.contains("client.LithostitchedPlacementConditionPredictionMixin"), client.toString());
            var common = config.getAsJsonArray("mixins").toString();
            assertFalse(common.contains("LithostitchedNoiseSlopePredictionMixin")
                    || common.contains("LithostitchedPlacementConditionPredictionMixin"), "prediction hooks are client-only");
        }
    }
}
