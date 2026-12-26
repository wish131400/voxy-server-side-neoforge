package dev.xantha.vss.client.prediction;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PredictionExteriorGridTest {
    private static ClientColumnSample solid() {
        return PredictionColumnVolume.ofRuns(new int[]{-64, 64, 1, 0}).asSample();
    }

    @Test void noHaloOrExtraChunksOnColdAndSlicedGrids() {
        var samples = new ClientColumnSample[66 * 66];
        for (boolean sliced : new boolean[]{false, true}) {
            assertTrue(PredictionExteriorGrid.prepare((x,z,n,s,start,stride,current) -> {
                assertEquals(-64, x);
                assertEquals(128, z);
                assertEquals(sliced ? 2 : 4, n);
                assertEquals(67, start);
                assertEquals(66, stride);
                return true;
            }, -64, 128, 66, samples, sliced, () -> true));
        }
    }

    @Test void finishedSlicesNeverGenerateAgainAndASingleHoleDoesNotStartARegion() {
        var samples = new ClientColumnSample[66 * 66];
        var ready = solid().forExterior();
        assertTrue(ready.exteriorOnly());
        assertFalse(PredictionSurfaceRefinement.required(ready));
        var calls = new AtomicInteger();
        PredictionExteriorGrid backend = (x,z,n,s,start,stride,current) -> {
            calls.incrementAndGet();
            for (int row = 0; row < 16 * n; row++) for (int k = 0; k < 16 * n; k++) {
                int i = start + row * stride + k;
                assertNull(s[i]);
                s[i] = ready;
            }
            return true;
        };
        for (int slice = 0; slice < 4; slice++)
            assertTrue(PredictionExteriorGrid.prepare(backend, 0, 0, 66, samples, true, () -> true));
        samples[67] = null;
        assertFalse(PredictionExteriorGrid.prepare(backend, 0, 0, 66, samples, false, () -> true));
        assertEquals(4, calls.get());
        assertNull(samples[0]);
        assertNull(samples[65 * 66 + 65]);
    }

    @Test void capturedColumnsAndUnsupportedGridsDeclineBeforeNativeWork() {
        var samples = new ClientColumnSample[66 * 66];
        PredictionExteriorGrid never = (x,z,n,s,start,stride,current) -> fail("unexpected region");
        assertFalse(PredictionExteriorGrid.prepare(never, 0, 0, 34, samples, false, () -> true));
        assertFalse(PredictionExteriorGrid.prepare(never, -1, 0, 66, samples, false, () -> true));
        samples[64 * 66 + 64] = new ClientColumnSample(1, 1, 0, 1, 0, 0, 0, 0, 0,
                ClientColumnSample.FLAG_CAPTURED, 0, 1, 1, 0, 0, 0, 0);
        assertFalse(PredictionExteriorGrid.prepare(never, 0, 0, 66, samples, true, () -> true));
    }
}
