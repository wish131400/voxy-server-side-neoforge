package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTile;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PredictionDenseAdmissionTest {
    @BeforeAll static void setup() { ClientTerrainSamplerTest.bootstrapMinecraft(); }
    private final PredictionTileKey key = new PredictionTileKey(Level.OVERWORLD, -2, 0, 0);
    private final PredictionDenseAdmission gate = new PredictionDenseAdmission();

    private PredictionTile resident(int axis, boolean scope) {
        return new PredictionTile(key, new int[0], new int[0], new ClientColumnSample[0],
                PredictionVoxelFixtures.flat(key, axis, 64 / axis, 64), new PredictionDepthBound(64,64),
                0, 1, axis, 64 / axis, scope);
    }

    @Test void holesRepairsAndScopeAreNotOptionalUpgrades() {
        assertFalse(PredictionDenseAdmission.upgrade(null,64,64,false));
        assertFalse(PredictionDenseAdmission.upgrade(resident(8,false),64,64,false));
        assertFalse(PredictionDenseAdmission.upgrade(resident(16,true),64,64,false));
        var coarse = resident(16,false);
        assertFalse(PredictionDenseAdmission.upgrade(coarse,64,64,true));
        assertFalse(PredictionDenseAdmission.upgrade(coarse,16,64,false));
        assertFalse(PredictionDenseAdmission.upgrade(coarse,64,256,false));
        assertTrue(PredictionDenseAdmission.upgrade(coarse,64,64,false));
        assertTrue(PredictionDenseAdmission.upgrade(coarse,32,64,false));
    }

    @Test void onlyRealIngressInTheOverlappingPlayerColumnsCounts() {
        var ring = new PredictionNearPreload(0, 0, 5);
        assertFalse(ring.takingOver(key, 4, (x,z) -> x == -6));
        assertTrue(ring.takingOver(key, 4, (x,z) -> x == -5 && z == 3));
        assertFalse(ring.takingOver(key, 4, (x,z) -> false));
        var transit = PredictionNearPreload.OFF.withTransit(new PredictionNearPreload.Transit(-128,0,0,0));
        assertFalse(transit.takingOver(key, 4, (x,z) -> true));
    }

    @Test void ingressCannotRenewGraceAndAnEvictedGridGetsAnUnboundedTurn() {
        long start = Long.MAX_VALUE - 20;
        assertTrue(gate.defer(key, start));
        assertTrue(gate.defer(key, start + PredictionDenseAdmission.GRACE - 1));
        assertFalse(gate.defer(key, start + PredictionDenseAdmission.GRACE));
        assertFalse(gate.defer(key, start + 3 * PredictionDenseAdmission.GRACE));
        assertTrue(gate.slice(key, false));
        assertFalse(gate.slice(key, false));
        gate.release(key);
        for (int i = 0; i < 6; i++) assertTrue(gate.slice(key, i != 0));
        assertFalse(gate.slice(key, true));
        assertEquals(1L, gate.snapshot().get("nearWaits"));
    }

    @Test void firstInvalidationSplitsWorkerCpuOnlyOnceAndMissingCountersAreExplicit() {
        var run = gate.begin(key, 9, 100);
        gate.invalidate(key, id -> { assertEquals(9, id); return 175; });
        gate.invalidate(key, id -> fail("duplicate split"));
        gate.finish(key, run, 190);
        run = gate.begin(key, 10, 200);
        gate.invalidate(key, id -> -1);
        gate.finish(key, run, 300);
        var stats = gate.snapshot();
        assertEquals(2L, stats.get("invalidated"));
        assertEquals(75L, stats.get("beforeInvalidationCpuNanos"));
        assertEquals(15L, stats.get("afterInvalidationCpuNanos"));
        assertEquals(1L, stats.get("cpuUnavailable"));
    }

    @Test void demandLossIsSeparateAndCannotBeReclassifiedByLaterCapture() {
        var run = gate.begin(key, 42, 100);
        gate.lostDemand(key, id -> 140);
        gate.invalidate(key, id -> fail("first loss must win"));
        gate.finish(key, run, 160);
        assertEquals(0L, gate.snapshot().get("invalidated"));
        assertEquals(1L, gate.demandSnapshot().get("invalidated"));
        assertEquals(40L, gate.demandSnapshot().get("beforeInvalidationCpuNanos"));
        assertEquals(20L, gate.demandSnapshot().get("afterInvalidationCpuNanos"));
    }
}
