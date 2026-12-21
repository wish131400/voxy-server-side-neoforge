package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import dev.xantha.vss.client.prediction.PredictionFarProjection.FineCell;
import java.util.Random;
import org.junit.jupiter.api.Test;

class PredictionFarProjectionTest {
    @Test void copyingStencilKeepsSecondaryMasksIndependent() {
        var source = new FineCell();
        source.merge(5, 1L);
        source.merge(0, 2L);
        var target = new FineCell();
        target.overlay(source);
        target.merge(0, Long.MIN_VALUE | 3L);
        assertEquals(2L, source.otherMasks.get(0));
        assertEquals(Long.MIN_VALUE | 2L, target.otherMasks.get(0));
        assertEquals(1L, target.firstMask);
        assertEquals(0, target.winner(3L));
    }

    @Test void hiddenNonLeafStillAffectsVisibility() {
        var target = new FineCell();
        target.add(1, true, 0, 0, 0, 2);
        var source = new FineCell();
        source.add(2, false, 0, 0, 0, 1);
        source.add(3, true, 0, 0, 1, 2);
        target.overlay(source);
        assertTrue(target.nonLeaves);
        assertEquals(3L, target.firstMask);
        assertNull(target.otherMasks);
    }

    @Test void overlappingStencilsMatchFirstOwnerPerVoxel() {
        var random = new Random(421);
        var target = new FineCell();
        long[] expected = new long[9];
        long taken = 0;
        for (int round = 0; round < 32; round++) {
            var source = new FineCell();
            for (int i = 0; i < 12; i++) {
                int state = random.nextInt(expected.length);
                long bit = 1L << random.nextInt(64);
                source.merge(state, bit);
                if ((taken & bit) == 0) expected[state] |= bit;
                taken |= bit;
            }
            target.overlay(source);
            assertEquals(taken, target.occupied);
            for (int state = 0; state < expected.length; state++) {
                long actual = state == target.firstState ? target.firstMask
                        : target.otherMasks == null ? 0L : target.otherMasks.get(state);
                assertEquals(expected[state], actual);
            }
        }
    }
}
