package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTile;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.Test;

class PredictionVisualAuditTest {
    private static final PredictionTileKey KEY = new PredictionTileKey(Level.OVERWORLD, -2, 3, 1);

    private static ClientColumnSample column(int y, int material, int fluid, int depth) {
        return new ClientColumnSample(y, y + depth, 0, material, 0, 0, 0, 0, fluid, 0, 0, 0, 0, 0, 0, 0, 0);
    }

    private static PredictionTile plane(int axis, int step) {
        int[] heights = new int[(axis + 1) * (axis + 1)];
        var samples = new ClientColumnSample[heights.length];
        for (int i = 0; i < heights.length; i++) {
            int x = i % (axis + 1) * step, z = i / (axis + 1) * step;
            heights[i] = 64 + 2 * x - z;
            samples[i] = column(heights[i], x + z, 0, 0);
        }
        return new PredictionTile(KEY, heights, heights, samples, null, null, 0, 0, axis, step);
    }

    @Test
    void separatesSharedVerticesFromBilinearErrorIncludingEdges() {
        var old = plane(1, 2);
        var fine = plane(2, 1);
        fine.heights()[8] += 2;
        fine.samples()[8] = column(fine.heights()[8], 99, 1, 3);
        fine.heights()[4] -= 3;
        fine.samples()[4] = column(fine.heights()[4], 99, 2, 1);
        var audit = new PredictionVisualAudit();
        audit.compare(old, fine, 0.5);
        var stats = audit.snapshot();
        assertEquals(4L, stats.get("heightPoints"));
        assertEquals(2000L, stats.get("heightAbsMilliBlocks"));
        assertEquals(1L, stats.get("heightAtLeastOnePixel"));
        assertEquals(1L, stats.get("fluidChanges"));
        assertEquals(1L, stats.get("materialChanges"));
        assertEquals(5L, stats.get("interpolationPoints"));
        assertEquals(3000L, stats.get("interpolationAbsMilliBlocks"));
        assertEquals(1500L, stats.get("interpolationMaxMilliPixels"));
    }

    @Test
    void handlesNonNestedSpacingWithoutRoundingToNearestColumn() {
        var audit = new PredictionVisualAudit();
        audit.compare(plane(4, 3), plane(6, 2), 1);
        var stats = audit.snapshot();
        assertEquals(9L, stats.get("heightPoints"));
        assertEquals(40L, stats.get("interpolationPoints"));
        assertEquals(0L, stats.get("interpolationAbsMilliBlocks"));
        assertEquals(0L, stats.get("materialChanges"));
    }

    @Test
    void distinguishesFluidTypeLevelAndUnavailableMaterial() {
        var old = plane(1, 1);
        var fine = plane(1, 1);
        old.samples()[0] = column(64, 0, 1, 1);
        fine.samples()[0] = column(64, 0, 1, 3);
        old.samples()[1] = column(66, 1, 1, 2);
        fine.samples()[1] = column(66, ClientColumnSample.NO_BLOCK, 2, 2);
        var audit = new PredictionVisualAudit();
        audit.compare(old, fine, Double.NaN);
        var stats = audit.snapshot();
        assertEquals(1L, stats.get("fluidChanges"));
        assertEquals(1L, stats.get("fluidLevelPoints"));
        assertEquals(2L, stats.get("fluidLevelAbsBlocks"));
        assertEquals(1L, stats.get("materialUnavailable"));
        assertEquals(0L, stats.get("materialChanges"));
        assertEquals(1L, stats.get("projectionUnavailable"));
        assertEquals(0L, stats.get("heightProjectedPoints"));
        assertEquals(0L, stats.get("interpolationPoints"));
    }

    @Test
    void rejectsUnrelatedMalformedAndMissingDataWithoutInventingZeroError() {
        var audit = new PredictionVisualAudit();
        var old = plane(1, 2);
        var fine = plane(2, 1);
        var other = new PredictionTileKey(Level.OVERWORLD, -1, 3, 1);
        audit.compare(null, fine, 1);
        audit.compare(old, plane(2, 2), 1);
        audit.compare(fine, old, 1);
        audit.compare(old, new PredictionTile(other, fine.heights(), fine.heights(), fine.samples(), null, null, 0, 0, 2, 1), 1);
        audit.compare(old, new PredictionTile(KEY, new int[1], null, fine.samples(), null, null, 0, 0, 2, 1), 1);
        java.util.Arrays.fill(old.samples(), null);
        audit.compare(old, fine, 1);
        var stats = audit.snapshot();
        assertEquals(6L, stats.get("incomparablePairs"));
        assertEquals(9L, stats.get("incomparablePoints"));
        assertEquals(0L, stats.get("comparedPairs"));
        assertEquals(0L, stats.get("heightPoints"));
        assertEquals(0L, stats.get("interpolationPoints"));
    }

    @Test
    void boundsBothSamplesAndKeepsSnapshotsIndependent() {
        var audit = new PredictionVisualAudit();
        var old = plane(60, 2);
        var fine = plane(120, 1);
        audit.compare(old, fine, 1);
        var first = audit.snapshot();
        for (String key : new String[]{"heightPoints", "interpolationPoints"}) {
            assertTrue(first.get(key) > 0 && first.get(key) <= 256);
        }
        audit.compare(old, fine, 1);
        assertEquals(1L, first.get("comparedPairs"));
        assertEquals(2L, audit.snapshot().get("comparedPairs"));
        assertThrows(UnsupportedOperationException.class, first::clear);
    }
}
