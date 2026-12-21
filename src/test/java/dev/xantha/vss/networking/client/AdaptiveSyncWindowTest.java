package dev.xantha.vss.networking.client;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class AdaptiveSyncWindowTest {
    @Test
    void onlyFullWindowsGrowAndBatchedRejectionsHalveOnce() {
        var w = new AdaptiveSyncWindow();
        for (int i = 0; i < 500; i++) w.feedback(1, true, 0);
        assertEquals(64, w.limit());
        for (int i = 64; i > 0; i--) w.feedback(i, true, 0);
        assertEquals(80, w.limit());
        for (int i = 0; i < 80; i++) w.feedback(80 - i, false, i);
        assertEquals(40, w.limit());
        assertEquals(0, w.available(60));
        for (int i = 0; i < 100; i++) w.feedback(40, true, 499_999_999L);
        assertEquals(40, w.limit());
        for (int i = 0; i < 5000; i++) w.feedback(w.limit(), true, 500_000_000L);
        assertEquals(256, w.limit());
        for (int i = 1; i <= 10; i++) w.feedback(1, false, i * 1_000_000_000L);
        assertEquals(8, w.limit());
        w.reset();
        assertEquals(64, w.available(0));
    }

    @Test
    void farReadsCanSpendAllOrdinarySlotsWithoutTouchingOtherWork() {
        RequestWindow w = RequestWindow.shared(64, 1, 2, 3, 4);
        assertEquals(73, w.remaining());
        assertTrue(w.hasSyncCapacity(32));
        assertFalse(w.hasSyncCapacity(33));
        assertFalse(w.hasSyncCapacity(64));
        assertTrue(w.hasSyncCapacity(65));
        for (int i = 0; i < 64; i++) {
            assertTrue(w.canSend(false, false, 150));
            w.record(false, false, 150);
        }
        assertFalse(w.hasAnySyncCapacity());
        assertFalse(w.hasNearSyncCapacity());
        assertEquals(9, w.remaining());
        assertTrue(w.canSend(true, false, 33));
        assertTrue(w.canSend(false, true, 1));
        assertTrue(w.canSend(false, false, true, 1));
    }

    @Test
    void promotionAndRemovalDoNotDoubleCountMixedRequestFlags() {
        var tracker = new ClientRequestTracker(ignored -> {});
        int read = tracker.track(1, false, false, 10, 0);
        int probe = tracker.track(2, false, true, false, 10, 0);
        tracker.track(3, false, true, 10, 0);
        tracker.markGenerationQueued(probe, 10, 0);
        assertEquals(1, tracker.syncSize());
        tracker.markGenerationQueued(read, 10, 0);
        tracker.markGenerationQueued(read, 10, 0);
        assertEquals(0, tracker.syncSize());
        tracker.track(4, false, false, 10, 0);
        tracker.drainTimedOut(11);
        assertEquals(0, tracker.syncSize());
    }
}
