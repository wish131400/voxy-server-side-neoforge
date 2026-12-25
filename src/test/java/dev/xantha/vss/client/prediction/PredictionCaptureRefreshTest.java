package dev.xantha.vss.client.prediction;
import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
import net.minecraft.world.level.Level;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
class PredictionCaptureRefreshTest {
    @Test void interruptedWideGridWaitsForNeighboursButHasABoundedRetry() {
        var refresh = new PredictionCaptureRefresh();
        var key = new PredictionTileKey(Level.OVERWORLD, 1, 2, 3);
        refresh.changed(key, 1, true);
        assertTrue(refresh.defer(key, 50_000_001L));
        assertFalse(refresh.defer(key, 100_000_001L));
        for (long t = 60_000_001L; t < 500_000_001L; t += 60_000_000L) refresh.changed(key, t, true);
        assertFalse(refresh.defer(key, 500_000_001L));
        refresh.clear();
        refresh.changed(key, 510_000_001L, false);
        assertFalse(refresh.defer(key, 510_000_002L));
    }

    @org.junit.jupiter.api.BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }
    @Test void burstsWaitForQuietButContinuousTrafficCannotStarveRefresh() {
        var refresh = new PredictionCaptureRefresh();
        var key = new PredictionTileKey(Level.OVERWORLD, -1, -2, 0);
        refresh.changed(key, 1);
        assertFalse(refresh.defer(key, 2), "an isolated edit updates immediately");
        refresh.changed(key, 20_000_001L);
        assertTrue(refresh.defer(key, 30_000_001L));
        assertFalse(refresh.defer(key, 120_000_001L), "refresh after 100 ms quiet");
        for (long t = 40_000_001L; t < 500_000_001L; t += 20_000_000L) refresh.changed(key, t);
        assertFalse(refresh.defer(key, 500_000_001L), "continuous traffic has a 500 ms maximum delay");
        refresh.started(key);
        refresh.changed(key, 510_000_001L);
        assertFalse(refresh.defer(key, 510_000_002L), "a new burst starts independently");
        refresh.changed(key, 520_000_001L);
        refresh.retain(java.util.Set.of());
        assertFalse(refresh.defer(key, 520_000_002L));
    }

    @Test void newCapturesDuringQueueWaitAreCoalescedBeforeTheWorkerSamples() {
        var refresh = new PredictionCaptureRefresh();
        var key = new PredictionTileKey(Level.OVERWORLD, 0, 0, 0);
        refresh.changed(key, 1);
        refresh.started(key);
        refresh.changed(key, 20_000_001L);
        refresh.changed(key, 30_000_001L);
        assertTrue(refresh.defer(key, 50_000_001L));
        refresh.changed(key, 70_000_001L);
        assertTrue(refresh.defer(key, 150_000_001L));
        assertFalse(refresh.defer(key, 170_000_001L));
        refresh.started(key);
        refresh.changed(key, 190_000_001L);
        assertFalse(refresh.defer(key, 190_000_001L), "single edits stay immediate");
    }
}
