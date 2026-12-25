package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;

class PredictionTileManagerTest {
    private static ClientColumnSample point() {
        return new ClientColumnSample(64, 64, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);
    }

    @Test
    void transitStopsAfterOneStripAndResumesWithoutReplayingIt() {
        var samples = new ClientColumnSample[100];
        var point = point();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        PredictionGridSampler.LodPatch fill = (x, z, width, height) -> {
            assertEquals(1, height);
            assertTrue(width <= 8);
            calls.incrementAndGet();
            for (int i = z * 10 + x; i < z * 10 + x + width; i++) {
                assertTrue(samples[i] == null);
                samples[i] = point;
            }
        };
        PredictionGridSampler.sampleMissingLodPatches(samples, 10, true, () -> calls.get() == 0, fill);
        assertEquals(1, calls.get());
        assertEquals(8, java.util.Arrays.stream(samples).filter(java.util.Objects::nonNull).count());
        PredictionGridSampler.sampleMissingLodPatches(samples, 10, true, () -> true, fill);
        assertEquals(20, calls.get());
        assertTrue(java.util.Arrays.stream(samples).allMatch(value -> value == point));
    }

    @Test
    void ordinaryLodSkipsCompletePatchesAndFindsLastHoleInClippedCorner() {
        var samples = new ClientColumnSample[100];
        java.util.Arrays.fill(samples, point());
        samples[99] = null;
        PredictionGridSampler.sampleMissingLodPatches(samples, 10, false, () -> false,
                (x, z, width, height) -> { throw new AssertionError("withdrawn"); });
        PredictionGridSampler.sampleMissingLodPatches(samples, 10, false, () -> true, (x, z, width, height) -> {
            assertEquals(8, x);
            assertEquals(8, z);
            assertEquals(2, width);
            assertEquals(2, height);
            samples[99] = samples[0];
        });
        assertTrue(samples[99] == samples[0]);
        PredictionGridSampler.sampleMissingLodPatches(samples, 10, false, () -> true,
                (x, z, width, height) -> { throw new AssertionError("already complete"); });
    }

    @Test
    void sampleCropUsesTheInteriorGrid() {
        int sourceGridSize = 66;
        int targetGridSize = 65;
        int[] source = new int[sourceGridSize * sourceGridSize];
        for (int z = 0; z < sourceGridSize; z++) {
            for (int x = 0; x < sourceGridSize; x++) {
                source[z * sourceGridSize + x] = z * sourceGridSize + x;
            }
        }

        int[] cropped = PredictionGridSampler.cropMargin(source, sourceGridSize, targetGridSize);

        assertEquals(source[1 * sourceGridSize + 1], cropped[0]);
        assertEquals(source[65 * sourceGridSize + 65], cropped[cropped.length - 1]);
    }

    @Test
    void fullPendingQueueDoesNotForgetAnExistingTask() {
        Set<String> pending = ConcurrentHashMap.newKeySet();

        assertTrue(PredictionTileManager.tryReservePending(pending, "first", 1));
        assertFalse(PredictionTileManager.tryReservePending(pending, "first", 1));
        assertTrue(pending.contains("first"));
        assertFalse(PredictionTileManager.tryReservePending(pending, "second", 1));
        assertTrue(pending.contains("first"));
        assertFalse(pending.contains("second"));
    }
}
