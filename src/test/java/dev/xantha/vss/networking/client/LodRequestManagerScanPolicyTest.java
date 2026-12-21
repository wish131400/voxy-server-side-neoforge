package dev.xantha.vss.networking.client;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class LodRequestManagerScanPolicyTest {
    @Test
    void walkingQueuesOnlyNewColumnsIncludingDiagonalCornersOnce() {
        for (int dx = -2; dx <= 2; dx++) for (int dz = -2; dz <= 2; dz++) {
            var expected = new java.util.HashSet<Long>();
            int x = -37 + dx, z = 9 + dz;
            for (int cx = x - 32; cx <= x + 32; cx++) for (int cz = z - 32; cz <= z + 32; cz++)
                if (Math.abs(cx + 37) > 32 || Math.abs(cz - 9) > 32)
                    expected.add(dev.xantha.vss.common.PositionUtil.packPosition(cx, cz));
            var actual = new java.util.ArrayList<Long>();
            LodRequestManager.visitEnteringColumns(-37, 9, x, z, 32, actual::add);
            assertEquals(expected.size(), actual.size());
            assertEquals(expected, new java.util.HashSet<>(actual));
        }
    }

    @Test
    void firstScanDoesNotTrustClientRenderDistanceAsServerCoverage() {
        assertEquals(0, LodRequestManager.getVanillaProtectedSyncDistance());
    }

    @Test
    void outerScanWaitsForNearScanToComplete() {
        assertEquals(false, LodRequestManager.shouldRunOuterScan(false));
        assertEquals(true, LodRequestManager.shouldRunOuterScan(true));
    }
}
