package dev.xantha.vss.client.prediction;

import java.util.Arrays;
import org.junit.jupiter.api.Test;
import static dev.xantha.vss.client.prediction.ClientColumnSample.*;
import static org.junit.jupiter.api.Assertions.*;

class PredictionReliefTest {
    private static ClientColumnSample column(int y, int fluidY, int fluid, int flags, int structure) {
        return new ClientColumnSample(y, fluidY, 0, 1, structure, 0, 0, 0, fluid, flags,
                0, 2, 3, NO_SPAN, NO_SPAN, NO_SPAN, NO_SPAN);
    }

    private static ClientColumnSample ground(int y) {
        return column(y, y, 0, FLAG_SURFACE_ONLY, 0);
    }

    private static ClientColumnSample[] grid(ClientColumnSample sample) {
        var samples = new ClientColumnSample[17 * 17];
        Arrays.fill(samples, sample);
        return samples;
    }

    private static PredictionRelief relief(ClientColumnSample[] samples, int spacing) {
        int[] heights = new int[17 * 17];
        return PredictionRelief.of(new PredictionTileManager.PredictionTile(null, heights, heights,
                samples, null, null, 0, 1, 16, spacing));
    }

    @Test void uniformPendingIsVisualEvidenceNotCompletion() {
        var staged = column(64,64,0,FLAG_SURFACE_PENDING | FLAG_APPROXIMATE,0);
        var samples = grid(staged);
        assertTrue(relief(samples,4).visualSafe());
        assertTrue(staged.surfacePending());
        samples[1] = ground(64);
        assertTrue(relief(samples,4).visualSafe());
        samples[1] = column(64,64,0,FLAG_SURFACE_PENDING,0);
        assertTrue(relief(samples,4).visualSafe());
    }

    @Test void legacySummariesAndIncompleteGridsAreNotProof() {
        assertFalse(new PredictionRelief(0, false, 4).visualSafe());
        assertFalse(relief(null, 4).visualSafe());
        var samples = grid(ground(64));
        for (int n : new int[]{0, 16 * 16, 17 * 17 - 1, 18 * 18})
            assertFalse(relief(Arrays.copyOf(samples, n), 4).visualSafe());
        for (int step : new int[]{-1, 0, 256}) assertFalse(relief(samples, step).visualSafe());
    }

    @Test void surfaceOnlyFallbackMaterialStillCarriesHeightEvidence() {
        var flat = grid(new ClientColumnSample(64, 64, 0, NO_BLOCK, 0, 0, 0, 0, 0,
                FLAG_SURFACE_ONLY, 0, NO_BLOCK, NO_BLOCK, NO_SPAN, NO_SPAN, NO_SPAN, NO_SPAN));
        assertTrue(relief(flat, 32).visualSafe());
        flat[16] = ground(64);
        assertTrue(relief(flat, 32).visualSafe());
        flat[0] = new ClientColumnSample(64,64,3,4,0,0,0,0,0,FLAG_DISPLAY | FLAG_SURFACE_PENDING | FLAG_APPROXIMATE,
                0,2,3,NO_SPAN,NO_SPAN,NO_SPAN,NO_SPAN);
        assertTrue(relief(flat,32).visualSafe());
    }

    @Test void gentleGroundAndLevelWaterIncludeBothPositiveEdges() {
        var samples = grid(ground(64));
        for (int i = 0; i < samples.length; i++) samples[i] = ground(64 + i % 17 / 2);
        assertTrue(relief(samples, 4).visualSafe());
        var water = grid(column(60, 64, 1, FLAG_SURFACE_ONLY, 0));
        water[16] = column(59, 64, 1, FLAG_SURFACE_ONLY, 0);
        assertTrue(relief(water, 4).visualSafe());
        water[16 * 17] = column(60, 65, 1, FLAG_SURFACE_ONLY, 0);
        assertFalse(relief(water, 4).visualSafe());
        water[16 * 17] = ground(60);
        assertTrue(relief(water, 4).visualSafe());
        assertTrue(relief(water, 4).coast());
    }

    @Test void frozenSeaIsAsPlainAsOpenWater() {
        for (int ice : new int[]{0, FLAG_ICE}) {
            assertTrue(relief(grid(column(60, 64, 1, FLAG_CAPTURED | ice, 0)), 4).visualSafe());
            assertTrue(relief(grid(new ClientColumnSample(60, 64, 0, 1, 0, 0, 0, 0, 1, ice, 0, 2, 3,
                    NO_SPAN, NO_SPAN, NO_SPAN, NO_SPAN, new PredictionColumnVolume(new int[]{0, 60, 1, 0, 60, 64, 9, 1}))), 4).materialSafe());
        }
    }

    @Test void completedChunkAlongsidePendingPointsOnlyPermitsFullResolution() {
        var samples = grid(column(64,64,0,FLAG_SURFACE_PENDING,0));
        var volume = new PredictionColumnVolume(new int[]{40, 50, 1, 0, 60, 64, 1, 0});
        samples[3] = new ClientColumnSample(64,64,0,1,0,0,0,0,0,0,0,2,3,NO_SPAN,NO_SPAN,NO_SPAN,NO_SPAN,volume);
        var evidence = relief(samples,4);
        assertFalse(evidence.visualSafe());
        assertTrue(evidence.materialSafe());
        assertEquals(64,PredictionVisualQuality.displayAxis(evidence,.05,.05,VssLodLayout.of(4096,2,true,false),0,false,0));
        assertSame(volume,samples[3].volume());
        samples[4] = column(64,64,0,FLAG_CAPTURED,0);
        assertFalse(relief(samples,4).materialSafe());
    }

    @Test void unsafeEvidenceDoesNotTruncateLegacyScan() {
        var samples = grid(ground(64));
        samples[0] = null;
        samples[samples.length - 1] = column(160, 160, 0, 0, 1);
        var result = relief(samples, 4);
        assertFalse(result.visualSafe());
        assertTrue(result.structure());
        assertEquals(96, result.maxStep());
        assertTrue(result.needsRefinement());
    }

    @Test void rejectsUnreliableOrComplexColumnsEvenOnFlatTerrain() {
        var samples = grid(ground(64));
        for (var bad : new ClientColumnSample[]{null, ground(NO_SPAN),
                column(64, 64, 0, FLAG_NO_SURFACE, 0), column(64, 64, 0, FLAG_APPROXIMATE, 0),
                column(64, 64, 0, FLAG_TERRAIN_HINT, 0), column(64, 64, 0, 0, 1),
                new ClientColumnSample(64, 64, 0, 1, 0, 0, 0, 0, 0, 0, 0, 2, 3, 60, 50, 40, 32),
                new ClientColumnSample(64, 64, 0, 1, 0, 0, 0, 0, 0, 0, 0, 2, 3,
                        NO_SPAN, NO_SPAN, NO_SPAN, NO_SPAN, new PredictionColumnVolume(new int[]{40, 50, 1, 0, 60, 64, 1, 0}))}) {
            samples[samples.length - 1] = bad;
            assertFalse(relief(samples, 4).visualSafe());
        }
        assertFalse(relief(grid(column(64, 65, 2, 0, 0)), 4).visualSafe());
        assertFalse(relief(grid(column(64, 64, 1, 0, 0)), 4).visualSafe());
        assertFalse(relief(grid(ground(Integer.MAX_VALUE)), 4).visualSafe());
    }
}
