package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class PredictionGridRequestTest {
    @Test void onlySparsePreviewsWithAKnownCameraAreEligible() {
        var origin = new PredictionGridRequest.Origin(-3000.5, 71);
        var valid = new AtomicBoolean(true);
        var request = new PredictionGridRequest(origin, valid::get);
        assertNull(PredictionGridRequest.sparseOrigin(false, 64, request));
        assertNull(PredictionGridRequest.sparseOrigin(true, 2, request));
        assertSame(origin, PredictionGridRequest.sparseOrigin(true, 4, request));
        assertSame(origin, PredictionGridRequest.sparseOrigin(true, 8, request));
        assertNull(PredictionGridRequest.sparseOrigin(true, 64, () -> true));
        assertNull(PredictionGridRequest.sparseOrigin(true, 64, new PredictionGridRequest(null, valid::get)));
        assertSame(origin, PredictionGridRequest.sparseOrigin(true, 16, request));
        assertTrue(request.getAsBoolean());
        valid.set(false);
        assertFalse(request.getAsBoolean());
    }

    @Test void distanceIsPerPointAndChangesWhenCameraMoves() {
        var start = new PredictionGridRequest.Origin(-1024, 20);
        assertTrue(start.distant(0, 20));
        assertFalse(start.distant(-16, 20));
        assertTrue(start.distant(-224, -780));
        assertFalse(new PredictionGridRequest.Origin(-1023.99, 20).distant(0, 20));
        assertFalse(new PredictionGridRequest.Origin(Double.NaN, 20).distant(5000, 20));
        assertFalse(new PredictionGridRequest.Origin(1, Double.POSITIVE_INFINITY).distant(5000, 20));
        assertTrue(new PredictionGridRequest.Origin(-29_999_999, 0).distant(29_999_999, 0));
    }

    @Test void sparsePointsMustPassTheGateAgainEvenDuringAnotherPreview() {
        var sample = new ClientColumnSample(70,70,0,0,0,0,0,0,0,
                ClientColumnSample.FLAG_APPROXIMATE | ClientColumnSample.FLAG_SPARSE_PREVIEW,
                0,0,0,0,0,0,0);
        var pending = PredictionSurfaceRefinement.basic(sample);
        assertTrue(pending.surfacePending());
        assertTrue(pending.sparsePreview());
        assertFalse(pending.reusableFor(true));
        assertFalse(pending.reusableFor(false));
        assertFalse(pending.reusableForDisplay());
        assertTrue(PredictionSurfaceRefinement.required(pending));
    }
}
