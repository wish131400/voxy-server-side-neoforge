package dev.xantha.vss.networking.server.request;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.xantha.vss.common.VSSConstants;
import org.junit.jupiter.api.Test;

class ColumnStorageReadPipelineTest {

    @Test
    void untrustedChunkCoordinatesCannotWrapIntoTheReadWindow() {
        assertTrue(ColumnRequestBatchHandler.withinDistance(-10, 3, 150, -157, 160));
        assertFalse(ColumnRequestBatchHandler.withinDistance(0, 0, Integer.MIN_VALUE, 0, 160));
        assertFalse(ColumnRequestBatchHandler.withinDistance(0, -1, 0, Integer.MAX_VALUE, 160));
    }

    @Test
    void explicitNbtSyncAlwaysReadsExistingChunkNbt() {
        assertTrue(ColumnStorageReadPipeline.shouldReadExistingChunkNbt(true, true, true));
        assertTrue(ColumnStorageReadPipeline.shouldReadExistingChunkNbt(true, false, true));
    }

    @Test
    void unavailableGenerationReadsExistingChunkNbt() {
        assertTrue(ColumnStorageReadPipeline.shouldReadExistingChunkNbt(false, true, false));
    }

    @Test
    void disallowedGenerationReadsExistingChunkNbt() {
        assertTrue(ColumnStorageReadPipeline.shouldReadExistingChunkNbt(false, false, true));
    }

    @Test
    void generationPathSkipsExistingChunkNbtWhenNbtSyncIsDisabled() {
        assertFalse(ColumnStorageReadPipeline.shouldReadExistingChunkNbt(false, true, true));
    }

    @Test
    void cacheProbeAlwaysSkipsExistingChunkNbt() {
        assertFalse(ColumnStorageReadPipeline.shouldReadExistingChunkNbt(true, true, true, true));
        assertFalse(ColumnStorageReadPipeline.shouldReadExistingChunkNbt(false, false, false, true));
    }

    @Test
    void dedicatedGenerationUsesInclusiveChebyshevRadiusWithoutIntegerOverflow() {
        LiveColumnMode mode = LiveColumnMode.request(true, false);
        assertEquals(LiveColumnMode.GENERATE, mode.limit(true, -20, 10, -4, -6));
        assertEquals(LiveColumnMode.RADIUS_LIMITED, mode.limit(true, -20, 10, -37, 10));
        assertEquals(LiveColumnMode.RADIUS_LIMITED, mode.limit(true, -20, 10, -20, 27));
        assertEquals(LiveColumnMode.RADIUS_LIMITED, mode.limit(true, 0, 0, Integer.MIN_VALUE, 0));
        assertEquals(LiveColumnMode.GENERATE, mode.limit(false, 0, 0, 100, 100));
    }

    @Test
    void movingAwayDuringReadDowngradesButReturningDoesNotUpgrade() {
        LiveColumnMode initial = LiveColumnMode.request(true, false).limit(true, 0, 0, 16, 0);
        LiveColumnMode moved = initial.limit(true, -1, 0, 16, 0);
        assertEquals(LiveColumnMode.RADIUS_LIMITED, moved);
        assertEquals(moved, moved.limit(true, 0, 0, 16, 0));
        assertTrue(ColumnStorageReadPipeline.shouldReadExistingChunkNbt(
                false, moved == LiveColumnMode.GENERATE, true, moved == LiveColumnMode.PROBE));
        assertEquals(VSSConstants.RESPONSE_RATE_LIMITED, moved.missResponse(true));
        assertEquals(VSSConstants.RESPONSE_NOT_GENERATED, moved.missResponse(false));
    }

    @Test
    void remoteSyncAndProbeKeepTheirOriginalMissSemantics() {
        LiveColumnMode sync = LiveColumnMode.request(false, false).limit(true, 0, 0, 17, 0);
        LiveColumnMode probe = LiveColumnMode.request(true, true).limit(true, 0, 0, 17, 0);
        assertEquals(LiveColumnMode.READ_ONLY, sync);
        assertEquals(LiveColumnMode.PROBE, probe);
        assertEquals(VSSConstants.RESPONSE_NOT_GENERATED, sync.missResponse(true));
        assertEquals(VSSConstants.RESPONSE_NOT_GENERATED, probe.missResponse(true));
    }
}
