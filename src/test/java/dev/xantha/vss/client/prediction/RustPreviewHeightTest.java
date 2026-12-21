package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class RustPreviewHeightTest {
    @Test void previewReusesCurrentRowAndProbesFourCornersOnlyOnce() {
        var calls = new AtomicInteger();
        var heights = new PredictionPreviewHeight(() -> {}, (x, z) -> {
            assertEquals(-16, x);
            assertEquals(0, z);
            calls.incrementAndGet();
            return -64;
        }, true, -1, 7, 0);
        for (int corner = 0; corner < 4; corner++) {
            assertEquals(0, heights.surfaceY(-1, 7));
            assertEquals(-64, heights.surfaceY(-16, 0));
        }
        assertEquals(1, calls.get());
    }

    @Test void displayNeverSeedsPreviewAndSeparateEvaluationsDoNotShareProbes() {
        var calls = new AtomicInteger();
        for (int i = 0; i < 2; i++) {
            var heights = new PredictionPreviewHeight(() -> {}, (x, z) -> calls.incrementAndGet(),
                    false, 0, 0, 219);
            assertEquals(i * 3 + 1, heights.surfaceY(0, 0));
            assertEquals(i * 3 + 1, heights.surfaceY(0, 0));
            assertEquals(i * 3 + 2, heights.surfaceY(0, -1));
            assertEquals(i * 3 + 3, heights.surfaceY(-1, -1));
        }
        assertEquals(6, calls.get());
    }

    @Test void failedProbeIsRetriedAndBothHitPathsHonorCancellation() {
        var calls = new AtomicInteger();
        var heights = new PredictionPreviewHeight(() -> { throw new CancellationException(); }, (x, z) -> {
            if (calls.incrementAndGet() == 1) throw new IllegalStateException();
            return 77;
        }, true, 5, 6, 219);
        assertThrows(IllegalStateException.class, () -> heights.surfaceY(0, 0));
        assertEquals(77, heights.surfaceY(0, 0));
        assertThrows(CancellationException.class, () -> heights.surfaceY(0, 0));
        assertThrows(CancellationException.class, () -> heights.surfaceY(5, 6));
        assertEquals(2, calls.get());
    }
}
