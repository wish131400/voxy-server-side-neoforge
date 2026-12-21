package dev.xantha.vss.compat;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class VoxyPublicationFeedbackTest {
    @Test void replacementsDoNotMoveTheFinalEditBehindLaterKeysOrAcceptOldCommits() {
        var feedback = new VoxyPublicationFeedback();
        var dirty = new VoxyPendingSections();
        long pos = VoxyPredictionBridge.position(0, 0, 0, 0);
        long other = VoxyPredictionBridge.position(0, 2, 0, 0);
        long deadline = VoxyPublicationFeedback.REMESH_TIMEOUT;
        feedback.remesh(pos, 0, 1);
        feedback.remesh(other, 1, 2);
        assertTrue(feedback.merge(other, 2));
        for (int version = 3; version <= 4096; version++) {
            assertTrue(feedback.merge(pos, version));
            feedback.remesh(pos, version, version);
        }
        feedback.committed(pos, 4095, (byte) 0);
        assertTrue(feedback.replacementPending(pos, 4096, deadline - 1));
        assertTrue(feedback.pending(0, 0, 1, 1));
        assertTrue(feedback.due(deadline));
        assertTrue(feedback.replacementPending(pos, 4096, deadline));
        feedback.expire(deadline, dirty);
        assertEquals(pos, dirty.poll());
        assertNull(dirty.poll());
        assertTrue(feedback.pending(4, 0, 5, 1));
        feedback.committed(other, 4097, (byte) 0);
        feedback.expire(deadline + 1, dirty);
        assertNull(dirty.poll());
        assertFalse(feedback.pending(4, 0, 5, 1));
    }

    @Test void realInvalidationBypassesPredictionAndOldExpiryCannotRequeueIt() {
        var feedback = new VoxyPublicationFeedback();
        var dirty = new VoxyPendingSections();
        long pos = VoxyPredictionBridge.position(4, -1, 0, 0);
        feedback.remesh(pos, 0, 10);
        assertTrue(feedback.merge(pos, 1));
        feedback.cancelRemesh(pos);
        dirty.add(pos);
        assertFalse(feedback.pending(-1, 0, -1, 0));
        assertFalse(feedback.merge(dirty.poll(), 2));
        feedback.remesh(pos, 3, 11);
        feedback.expire(VoxyPublicationFeedback.REMESH_TIMEOUT, dirty);
        assertTrue(feedback.replacementPending(pos, 11, VoxyPublicationFeedback.REMESH_TIMEOUT));
        assertTrue(dirty.isEmpty());
    }

    @Test void expiryKeepsAnAlreadyPromotedUpdateInPlace() {
        var feedback = new VoxyPublicationFeedback();
        var dirty = new VoxyPendingSections();
        long pos = VoxyPredictionBridge.position(0, 128, 0, 0);
        feedback.remesh(pos, 1, 1);
        assertTrue(feedback.merge(pos, 2));
        dirty.add(0L);
        dirty.add(pos);
        dirty.promote(pos);
        feedback.expire(1 + VoxyPublicationFeedback.REMESH_TIMEOUT, dirty);
        assertEquals(pos, dirty.poll());
        assertEquals(0L, dirty.poll());
        assertNull(dirty.poll());
        var flight = (java.util.Map<?, ?>) feedback.snapshot().get("inFlight");
        assertEquals(0L, flight.get("republished"));
        assertEquals(0, flight.get("deferred"));
    }

    @Test void occupancySamplesSeparateVersionsAndDoNotSurviveRetirementOrReset() {
        var feedback = new VoxyPublicationFeedback();
        long pos = VoxyPredictionBridge.position(2, -1, 0, 0);
        feedback.committed(pos, 0, (byte) 0);
        feedback.committed(pos, 0, (byte) 128);
        feedback.committed(pos, 1, (byte) 0);
        feedback.retire(pos);
        feedback.committed(pos, 1, (byte) 0);
        feedback.resetPending();
        feedback.committed(pos, 1, (byte) 0);
        feedback.committed(pos, -1, (byte) 0);
        feedback.committed(VoxyPredictionBridge.position(0, -1, 0, 0), 1, (byte) 0);
        var flight = (java.util.Map<?, ?>) feedback.snapshot().get("inFlight");
        var occupancy = (java.util.Map<?, ?>) flight.get("occupancy");
        assertEquals(5L, occupancy.get("parentMeshes"));
        assertEquals(4L, occupancy.get("emptyMasks"));
        assertEquals(1L, occupancy.get("sameVersionChangedMask"));
        assertEquals(0L, occupancy.get("sameVersionSameMask"));
    }

    @Test void repeatedEditsExpireOnceAtOriginalDeadlineAndLaterEditsStillPublish() {
        var feedback = new VoxyPublicationFeedback();
        var dirty = new VoxyPendingSections();
        long pos = VoxyPredictionBridge.position(0, -1, 0, 0);
        long deadline = 100 + VoxyPublicationFeedback.REMESH_TIMEOUT;
        feedback.remesh(pos, 100, 7);
        for (int i = 1; i <= 256; i++) assertTrue(feedback.merge(pos, deadline - 257 + i));
        assertTrue(feedback.pending(-1, 0, -1, 0));
        assertFalse(feedback.replacementPending(pos, 8, deadline - 1));
        feedback.expire(deadline - 1, dirty);
        assertTrue(dirty.isEmpty());
        feedback.expire(deadline, dirty);
        assertFalse(feedback.pending(-1, 0, -1, 0));
        assertEquals(pos, dirty.poll());
        feedback.expire(deadline + 1, dirty);
        assertTrue(dirty.isEmpty());
        feedback.remesh(pos, deadline + 2, 8);
        assertTrue(feedback.merge(pos, deadline + 3));
        feedback.expire(deadline + 2 + VoxyPublicationFeedback.REMESH_TIMEOUT, dirty);
        assertEquals(pos, dirty.poll());
    }

    @Test void retiringOrExhaustingOneRetryDoesNotHideAnotherSuccess() {
        var feedback = new VoxyPublicationFeedback();
        assertTrue(feedback.retry(1, 7, false));
        assertTrue(feedback.retry(2, 7, true));
        feedback.retire(1);
        assertTrue(feedback.retry(3, 7, false));
        assertTrue(feedback.retry(3, 7, false));
        assertFalse(feedback.retry(3, 7, false));
        feedback.succeeded(2, 7, true);
        assertTrue(feedback.retry(2, 7, true));
        assertTrue(feedback.retry(2, 7, true));
    }
}
