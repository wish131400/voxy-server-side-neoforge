package dev.xantha.vss.compat;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class VoxyFaceDependenciesTest {
    @Test void onlyAcceptedUnreadDirectionsMaySkip() {
        var d = new VoxyFaceDependencies(7);
        assertFalse(d.canSkip(0));
        d.begin(7);
        d.commit(7, 1 | (1 << 4));
        for (int i = 0; i < 6; i++) assertEquals(i != 0 && i != 4, d.canSkip(i));
        d.begin(7);
        assertFalse(d.canSkip(1));
        d.commit(7, -1);
        assertFalse(d.canSkip(1));
        d.begin(7);
        d.commit(7, 0);
        assertTrue(d.canSkip(0));
        d.forget(7);
        assertFalse(d.canSkip(0));
    }

    @Test void concurrentBuildsAndLateCommitsAreConservative() {
        var d = new VoxyFaceDependencies(1);
        d.begin(1);
        d.begin(1);
        d.commit(1, 0);
        assertFalse(d.canSkip(3));
        d.set(Long.MIN_VALUE | 2);
        d.commit(1, 0);
        assertFalse(d.canSkip(3));
        d.set(2);
        d.begin(2);
        d.commit(2, 8);
        d.commit(1, 0);
        assertTrue(d.canSkip(4));
        assertFalse(d.canSkip(3));
        d.set(3);
        assertFalse(d.canSkip(4));
    }

    @Test void actualCenterAlwaysRevokesAndOnlyTheFacingPlaneMatters() {
        long pos = VoxySectionPosition.key(1, -1, 0, 1);
        var d = new VoxyFaceDependencies(11);
        d.begin(11);
        d.commit(11, 2 | 4);
        assertFalse(d.skipsBorder(pos, -1, 0, 64, 1, 1, 65));
        assertFalse(d.skipsBorder(pos, 0, 0, 64, 16, 1, 65));
        assertFalse(d.skipsBorder(pos, -1, -16, 64, 0, 0, 80));
        assertTrue(d.skipsBorder(pos, -80, 0, 64, -64, 1, 65));
        assertTrue(d.skipsBorder(pos, 0, -16, 64, 16, 0, 80));
        d.begin(11);
        assertFalse(d.skipsBorder(pos, 0, -16, 64, 16, 0, 80));
    }

    @Test void onlyResidentLodZeroWithAllSevenSectionsMaySkipPrediction() {
        var d = new VoxyFaceDependencies(12);
        long p = VoxySectionPosition.key(0, -3, -1, 7);
        VoxyPredictionBridge.RealColumn all = (x,z) -> true;
        assertFalse(d.skipsPrediction(p, all));
        d.begin(12);
        d.commit(12, 63, true);
        assertTrue(d.skipsPrediction(p, all));
        assertFalse(d.skipsPrediction(p, null));
        for (int lod = 1; lod <= 4; lod++)
            assertFalse(d.skipsPrediction(VoxySectionPosition.key(lod, -3, -1, 7), all));
        for (int[] offset : new int[][]{{0,0,0},{-1,0,0},{1,0,0},{0,-1,0},{0,1,0},{0,0,-1},{0,0,1}}) {
            var partial = new VoxyPredictionBridge.RealColumn() {
                public boolean contains(int x, int z) { return false; }
                public boolean containsSectionAtLod(int x, int y, int z, int lod) {
                    return x != -5 + offset[0]*2 || y != -1 + offset[1]*2 || z != 15 + offset[2]*2;
                }
            };
            assertFalse(d.skipsPrediction(p, partial));
        }
    }

    @Test void staleInFlightEmptyFallbackAndUnverifiedBuildsCannotFilter() {
        var d = new VoxyFaceDependencies(4);
        long p = VoxySectionPosition.key(0, 0, 0, 0);
        VoxyPredictionBridge.RealColumn all = (x,z) -> true;
        for (int mask : new int[]{-1,0,64}) {
            d.begin(4);
            d.commit(4, mask, true);
            assertFalse(d.skipsPrediction(p, all));
        }
        d.begin(4);
        d.commit(4, 1, false);
        assertFalse(d.hasCoveredMesh());
        d.begin(4);
        d.commit(4, 1, true);
        assertTrue(d.hasCoveredMesh());
        d.forget(4);
        assertFalse(d.hasCoveredMesh());
        d.begin(4);
        d.begin(4);
        d.commit(4, 1, true);
        assertFalse(d.hasCoveredMesh());
        d.set(5);
        d.begin(5);
        d.commit(5, 1, true);
        d.commit(4, 1, true);
        assertTrue(d.hasCoveredMesh());
        assertFalse(d.skipsPrediction(p, (x,z) -> { d.set(Long.MIN_VALUE | 6); return true; }));
        d.set(6);
        assertFalse(d.hasCoveredMesh());
        d.begin(6);
        d.commit(6, 1, true);
        assertFalse(d.skipsPrediction(p, (x,z) -> { d.begin(6); return true; }));
    }
}
