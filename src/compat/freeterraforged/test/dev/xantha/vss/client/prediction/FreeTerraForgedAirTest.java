package dev.xantha.vss.client.prediction;

import java.util.HashSet;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class FreeTerraForgedAirTest {
    private static long key(int x, int z) {
        return (long) x << 32 | z & 0xffffffffL;
    }

    @Test void allAquiferCenterOffsetsAreCoveredOnBothSidesOfZero() {
        for (int origin : new int[]{-65536, -32, -16, 0, 16, 45008}) {
            int zOrigin = -origin;
            var visited = new HashSet<Long>();
            int limit = FreeTerraForgedAir.ceiling(origin, zOrigin, 62, (x, z) -> {
                assertTrue(visited.add(key(x,z)));
                return x == origin + 24 && z == zOrigin - 12 ? 407 : 10;
            });
            assertEquals(412, limit);
            assertEquals(81, visited.size());
            var horizontal = new HashSet<Integer>();
            for (int offset = 0; offset < 16; offset++)
                for (int side = 0; side <= 1; side++)
                    for (int jitter = 0; jitter < 10; jitter++) {
                        int center = (Math.floorDiv(origin + offset - 5, 16) + side) * 16 + jitter;
                        horizontal.add(Math.floorDiv(center, 4) * 4 - origin);
                    }
            assertEquals(9, horizontal.size());
            for (int x : horizontal) for (int z : horizontal)
                assertTrue(visited.contains(key(origin+x,zOrigin+z)));
        }
    }

    @Test void unequalLevelsNeedFiveBlocksOfClearanceToExcludeBarrierNoise() {
        int limit = FreeTerraForgedAir.ceiling(0, 0, 63, (x, z) -> 40);
        assertEquals(68, limit);
        for (int high : new int[]{-1024, -54, 63, 64, 400, 1024}) {
            for (int low : new int[]{-32512, -1025, high-1}) {
                double halfSpan = (high - low) * 0.5;
                double midpoint = (high + low) * 0.5;
                double atFour = (halfSpan - Math.abs(high + 4.5 - midpoint)) / 2.5;
                double atFive = (halfSpan - Math.abs(high + 5.5 - midpoint)) / 2.5;
                assertTrue(atFour >= -2.0);
                assertTrue(atFive < -2.0);
            }
        }
    }

    @Test void theCurrentCellIsReadAgainAfterEverySelect() {
        double[] values = {-1.0, -0.0, 0.0};
        var gate = new FreeTerraForgedAir.Gate(68, values);
        assertFalse(gate.air(67));
        assertTrue(gate.air(68));
        values[1] = Double.MIN_VALUE;
        assertFalse(gate.air(320));
        values[1] = Double.NaN;
        assertFalse(gate.air(320));
        values[1] = -1.0;
        assertTrue(gate.air(320));
    }

    @Test void cancellationDoesNotProbeNeighboringChunksOrClearTheInterrupt() {
        Thread.currentThread().interrupt();
        try {
            assertThrows(java.util.concurrent.CancellationException.class, () ->
                    FreeTerraForgedAir.ceiling(0, 0, 63, (x,z) -> fail("unexpected height probe")));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test void malformedLevelsAndUnknownHeightsDisableTheProof() {
        assertTrue(FreeTerraForgedAir.boundedPicker(63, -54, 128));
        assertFalse(FreeTerraForgedAir.boundedPicker(63, 64, 128));
        assertFalse(FreeTerraForgedAir.boundedPicker(63, -54, -1));
        assertFalse(FreeTerraForgedAir.boundedPicker(Integer.MAX_VALUE, -54, 100));
        for (int invalid : new int[]{Integer.MAX_VALUE, Integer.MIN_VALUE, 4097, -4097}) {
            assertEquals(Integer.MAX_VALUE, FreeTerraForgedAir.ceiling(0, 0, 63,
                    (x,z) -> x == -8 && z == 20 ? invalid : 64));
        }
    }
}
