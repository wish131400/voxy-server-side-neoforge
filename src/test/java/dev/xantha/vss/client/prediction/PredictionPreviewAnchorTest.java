package dev.xantha.vss.client.prediction;

import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PredictionPreviewAnchorTest {
    @Test void previewGridReusesOnlyAlignedNativeRows() {
        var calls = new AtomicInteger();
        var anchors = new PredictionPreviewAnchor(() -> {}, (x, z) -> calls.incrementAndGet());
        anchors.rememberPreview(-16, 0, -64);
        for (int x = -15; x < -8; x++) {
            anchors.rememberPreview(x, 0, 92);
            var row = new PredictionPreviewHeight(() -> {}, anchors, true, x, 0, 92);
            assertEquals(92, row.surfaceY(x, 0));
            assertEquals(-64, row.surfaceY(-16, 0));
        }
        assertEquals(0, calls.get());
        assertEquals(1, anchors.surfaceY(-16, 16));
        assertEquals(2, anchors.surfaceY(0, 16));
    }

    @Test void displayRowsUseLazyPreviewProbesEvenAtTheAnchor() {
        var calls = new AtomicInteger();
        var anchors = new PredictionPreviewAnchor(() -> {}, (x, z) -> calls.incrementAndGet());
        for (int i = 0; i < 4; i++) {
            var row = new PredictionPreviewHeight(() -> {}, anchors, false, i, 0, 99);
            assertEquals(1, row.surfaceY(0, 0));
            assertEquals(i + 1, row.surfaceY(i, 0));
            assertEquals(1, row.surfaceY(0, 0));
        }
        assertEquals(4, calls.get());
    }

    @Test void failedMissIsRetriedAndHitsCheckCancellation() {
        var calls = new AtomicInteger();
        var anchors = new PredictionPreviewAnchor(() -> { throw new CancellationException(); }, (x, z) -> {
            if (calls.incrementAndGet() == 1) throw new IllegalStateException();
            return 0;
        });
        assertThrows(IllegalStateException.class, () -> anchors.surfaceY(0, 0));
        assertEquals(0, anchors.surfaceY(0, 0));
        assertThrows(CancellationException.class, () -> anchors.surfaceY(0, 0));
        assertEquals(2, calls.get());
    }
}
