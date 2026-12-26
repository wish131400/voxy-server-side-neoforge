package dev.xantha.vss.client.prediction;

import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;
import static dev.xantha.vss.client.prediction.PredictionColumnAdmission.State.*;
import static org.junit.jupiter.api.Assertions.*;

class PredictionColumnAdmissionTest {
    private static ClientColumnSample full(int block) {
        return PredictionColumnVolume.ofRuns(new int[]{-16, 15, block, 0, 15, 88, 7, 0}).asSample().withBiomeIndex(3);
    }
    private static ClientColumnSample pending(int flags) {
        int n = ClientColumnSample.NO_SPAN;
        return new ClientColumnSample(88, 88, 3, 4, 0, 0, 0, 0, 0,
                flags | ClientColumnSample.FLAG_SURFACE_PENDING, 0, 4, 4, n, n, n, n);
    }
    private static PredictionColumnAdmission admitted() {
        var a = new PredictionColumnAdmission();
        var reference = full(1);
        for (int i = 0; i < 64; i++) a.observe(-4 * i, 0, 4, reference, full(1), false);
        assertEquals(MATCHED, a.state(3, 4));
        return a;
    }

    @Test void repeatsAndSmallAreasDoNotQualify() {
        var a = new PredictionColumnAdmission();
        var point = full(1);
        for (int i = 0; i < 128; i++) a.observe(i % 16, i / 16, 4, point, point, false);
        for (int i = 0; i < 128; i++) a.observe(0, 0, 4, point, point, false);
        assertEquals(COLLECTING, a.state(3, 4));
        assertEquals(UNAVAILABLE, a.observe(1, 2, 4, pending(0), point, false));
        assertEquals(UNAVAILABLE, a.observe(1, 2, 2, point, point, false));
    }

    @Test void recheckRequiresFreshPointsAcrossChunks() {
        var a = new PredictionColumnAdmission();
        var point = full(1);
        for (int i = 0; i < 31; i++) a.observe(i * 8, -8, 8, point, point, true);
        assertEquals(COLLECTING, a.state(3, 8));
        assertEquals(MATCHED, a.observe(248, -8, 8, point, point, true));
        assertEquals(COLLECTING, a.state(3, 4));
        assertEquals(COLLECTING, a.state(5, 8));
    }

    @Test void buriedDifferenceRevokesOnlyThisGroupAfterAdmission() {
        var a = admitted();
        for (int i = 1; i < 32; i++) assertFalse(a.check(3, 4));
        assertTrue(a.check(3, 4));
        assertEquals(REJECTED, a.observe(0, 0, 4, full(1), full(2), false));
        assertFalse(a.check(3, 4));
        assertTrue(a.check(3, 8));
        assertTrue(a.check(4, 4));
        assertEquals(REJECTED, a.observe(1, 0, 4, full(1), full(1), true));
        var prior = pending(0);
        assertSame(prior, a.paint(prior, full(1), 4, 63));
    }

    @Test void paintKeepsPendingProvenanceAndCannotFinishAChunk() {
        var a = admitted();
        var prior = pending(ClientColumnSample.FLAG_DISPLAY | ClientColumnSample.FLAG_APPROXIMATE);
        var painted = a.paint(prior, full(1), 4, 63);
        assertEquals(7, painted.topBlockIndex());
        assertEquals(prior.flags(), painted.flags());
        assertTrue(painted.surfacePending());
        assertTrue(PredictionSurfaceRefinement.required(painted));
        assertFalse(painted.reusableFor(false));
        assertNull(painted.volume());
        assertSame(prior, a.paint(prior, full(1).withBiomeIndex(2), 4, 63));
        assertSame(prior, a.paint(prior, full(1), 4, 78));
    }

    @Test void coastAndForeignDataStayOutsideTrial() {
        assertFalse(PredictionColumnAdmission.inland(61, 63));
        assertFalse(PredictionColumnAdmission.inland(53, 63));
        assertFalse(PredictionColumnAdmission.inland(73, 63));
        assertTrue(PredictionColumnAdmission.inland(74, 63));
        for (int flags : new int[]{ClientColumnSample.FLAG_CAPTURED, ClientColumnSample.FLAG_PARENT_LOD,
                ClientColumnSample.FLAG_CAPTURE_MIP, ClientColumnSample.FLAG_CITY_GROUND,
                ClientColumnSample.FLAG_SPARSE_PREVIEW, ClientColumnSample.FLAG_TERRAIN_HINT})
            assertFalse(PredictionColumnAdmission.eligible(pending(flags), 63));
    }

    @Test void boundedPreviewOnlyTouchesMissingGridSlots() {
        var c = new PredictionStagedColumns(63, (x,z) -> full(1));
        for (int i = 0; i < 64; i++) c.compare(i * 4, 0, 4, full(1));
        var grid = new ClientColumnSample[20];
        java.util.Arrays.fill(grid, pending(0));
        c.preview(0, 0, 4, 3, new int[]{0, 4, 5}, 3, grid, 2, 6);
        assertEquals(2, c.painted.sum());
        for (int i = 0; i < grid.length; i++) assertEquals(i == 2 || i == 9 ? 7 : 4, grid[i].topBlockIndex());
    }

    @Test void optionalFailuresStopSpeculationButDoNotSwallowWorkerControl() {
        var c = new PredictionStagedColumns(63, (x,z) -> { throw new LinkageError(); });
        c.compare(0, 0, 4, full(1));
        c.compare(1, 0, 4, full(1));
        assertEquals(1, c.errors.sum());
        assertEquals(0, c.matches.sum());
        for (var failure : new RuntimeException[]{new CancellationException(), new PredictionWorkDeferred()}) {
            var control = new PredictionStagedColumns(63, (x,z) -> { throw failure; });
            assertSame(failure, assertThrows(RuntimeException.class, () -> control.compare(0, 0, 4, full(1))));
        }
    }

    @Test void historyOnlyContributesAfterReopeningAndNeverSurvivesCorruption(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var file = dir.resolve("hints.bin");
        var id = PredictionColumnHistory.fingerprint("save", "overworld", "seed", "mods", "packs", "algorithm");
        var biome = "example:forest";
        var history = PredictionColumnHistory.load(file, id);
        history.record(biome, 4, true);
        assertTrue(history.save());
        assertEquals(PredictionColumnHistory.Hint.UNKNOWN, history.hint(biome, 4));
        var warm = PredictionColumnHistory.load(file, id);
        assertEquals(PredictionColumnHistory.Hint.RECHECK, warm.hint(biome, 4));
        assertEquals(PredictionColumnHistory.Hint.UNKNOWN, warm.hint(biome, 8));
        assertEquals(PredictionColumnHistory.Hint.UNKNOWN, PredictionColumnHistory.load(file, "0".repeat(64)).hint(biome, 4));
        warm.record(biome, 4, false);
        warm.record(biome, 4, true);
        assertTrue(warm.save());
        assertEquals(PredictionColumnHistory.Hint.REJECT, PredictionColumnHistory.load(file, id).hint(biome, 4));
        var bytes = java.nio.file.Files.readAllBytes(file);
        bytes[bytes.length - 5] ^= 1;
        java.nio.file.Files.write(file, bytes);
        assertEquals(PredictionColumnHistory.Hint.UNKNOWN, PredictionColumnHistory.load(file, id).hint(biome, 4));
        java.nio.file.Files.write(file, new byte[2]);
        assertEquals(PredictionColumnHistory.Hint.UNKNOWN, PredictionColumnHistory.load(file, id).hint(biome, 4));
    }

    @Test void incompleteOrChangedIdentityDiscardsHistory() {
        String[] parts = {"world", "dimension", "settings", "mods", "packs", "revision"};
        var seen = new java.util.HashSet<String>();
        for (int i = 0; i < parts.length; i++) {
            String[] p = parts.clone();
            p[i] += "-changed";
            assertTrue(seen.add(PredictionColumnHistory.fingerprint(p[0], p[1], p[2], p[3], p[4], p[5])));
            p[i] = null;
            assertNull(PredictionColumnHistory.fingerprint(p[0], p[1], p[2], p[3], p[4], p[5]));
        }
    }
}
