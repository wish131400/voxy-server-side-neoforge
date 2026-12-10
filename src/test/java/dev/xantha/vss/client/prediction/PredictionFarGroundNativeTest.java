package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.*;

class PredictionFarGroundNativeTest {
    @BeforeAll static void bootstrap() throws Exception { PredictionFarDecorationNativeTest.bootstrap(); }

    @Test void secondaryCandidatesShareTheDisplayViewWithoutBuildingExactSurfaceChunks() throws Exception {
        try (var sampler = PredictionFarDecorationNativeTest.sampler()) {
            var generator = new com.google.gson.JsonObject();
            generator.addProperty("vss_surface_stage", true);
            sampler.configureRuntimeStages(generator, new com.google.gson.JsonObject());
            var ground = new PredictionFarGround(sampler);
            long root = ground.root(-1, 2);
            int x = ground.x(-1, root), z = ground.z(2, root);

            var primary = ground.at(-1, 2, () -> {});
            var candidate = ground.sample(x, z, () -> {});
            assertEquals(primary, candidate);
            assertTrue(PredictionSurfaceRefinement.required(candidate));
            assertSame(candidate, ground.sample(x, z, () -> {}));
            assertEquals(0L, sampler.runtimeSurfaceChunks());

            assertFalse(PredictionSurfaceRefinement.required(sampler.sampleInterior(x, z)));
            assertEquals(1L, sampler.runtimeSurfaceChunks());
        }
    }

    @Test void batchedAnchorsMatchEveryOriginalSinglePointQuery() throws Exception {
        try (var sampler = PredictionFarDecorationNativeTest.sampler();
             var original = PredictionFarDecorationNativeTest.sampler()) {
            var ground = new PredictionFarGround(sampler);
            for (int[] page : new int[][]{{-8, -8}, {0, 0}, {1640, -1640}}) {
                for (int i = 0; i < 64; i++) {
                    int gx = page[0] + i % 8, gz = page[1] + i / 8;
                    long root = ground.root(gx, gz);
                    var single = new ClientColumnSample[1];
                    original.sampleDisplayGridInPlace(ground.x(gx, root), ground.z(gz, root), 1, 1, 1, single, 0, 1);
                    assertEquals(single[0], ground.at(gx, gz, () -> {}), "anchor " + gx + "," + gz);
                }
            }
        }
    }
}
