package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class PredictionExteriorNativeTest {
    @BeforeAll static void setup() throws Exception { PredictionFarDecorationNativeTest.bootstrap(); }

    @Test void stagedRegionMatchesFullSurfaceAndKeepsTheHaloPrivate() throws Exception {
        try (var sampler = PredictionFarDecorationNativeTest.sampler()) {
            var input = new JsonObject();
            input.addProperty("vss_surface_stage", true);
            sampler.configureRuntimeStages(input, new JsonObject());
            assertTrue(sampler.preferChunkSurfaceGrid(1));
            assertFalse(sampler.preferChunkSurfaceGrid(2));
            int x = -64, z = 128, grid = 66;
            var samples = new ClientColumnSample[grid * grid];
            assertThrows(CancellationException.class, () ->
                    PredictionExteriorGrid.prepare(sampler, x, z, grid, samples, false, () -> false));
            for (var sample : samples) assertNull(sample);
            assertTrue(PredictionExteriorGrid.prepare(sampler, x, z, grid, samples, false, () -> true),
                    () -> sampler.samplingPerformance().toString());
            assertEquals(1L, sampler.samplingPerformance().get("exteriorRegions"));
            assertTrue(((Number) sampler.samplingPerformance().get("exteriorSkippedCells")).longValue() > 0);
            for (int dz = -1; dz <= 64; dz++) for (int dx = -1; dx <= 64; dx++) {
                var fast = samples[(dz + 1) * grid + dx + 1];
                if (dx < 0 || dz < 0 || dx >= 64 || dz >= 64) {
                    assertNull(fast);
                    continue;
                }
                assertTrue(fast.exteriorOnly());
                assertFalse(PredictionSurfaceRefinement.required(fast));
                var full = sampler.sampleInterior(x + dx, z + dz);
                assertFalse(full.exteriorOnly());
                assertEquals(full.surfaceY(), fast.surfaceY());
                assertEquals(full.topBlockIndex(), fast.topBlockIndex());
                assertEquals(full.fluidY(), fast.fluidY());
                assertEquals(full.fluid(), fast.fluid());
                assertEquals(full.biomeIndex(), fast.biomeIndex());
            }
        }
    }
}
