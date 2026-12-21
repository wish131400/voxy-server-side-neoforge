package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import java.util.*;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PredictionNearPreloadTest {
    @org.junit.jupiter.api.BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    private final VssLodLayout layout = VssLodLayout.of(4096, 6, true, false);
    private final PredictionNearPreload ring = new PredictionNearPreload(0, 0, 32);
    private final PredictionTileKey key = new PredictionTileKey(Level.OVERWORLD, -8, 0, 0);

    @Test void onlyWholeTilesInsideThePlayerWindowAreCapped() {
        assertTrue(ring.covers(key, layout));
        assertFalse(new PredictionNearPreload(1, 0, 32).covers(key, layout));
        assertFalse(PredictionNearPreload.OFF.covers(key, layout));
        assertFalse(ring.covers(new PredictionTileKey(Level.OVERWORLD, 8, 0, 0), layout));
        assertFalse(ring.covers(new PredictionTileKey(Level.OVERWORLD, 0, 0, 4), layout));
    }

    private PredictionSchedulePreparation.Input schedule(PredictionNearPreload window, boolean present, boolean pending) {
        var samples = new ClientColumnSample[]{PredictionVoxelFixtures.sample(64)};
        if (pending) samples[0] = PredictionSurfaceRefinement.basic(samples[0]);
        var tile = new PredictionTile(key, new int[0], new int[0], samples, PredictionVoxelFixtures.flat(key,16,4,64),
                new PredictionDepthBound(64,64),0,1,16,4);
        return new PredictionSchedulePreparation.Input(window, layout,null,null,0,80,0,1000,-64,320,0,List.of(key),
                new RenderSnapshot(Level.OVERWORLD,layout,present ? Map.of(key,tile) : Map.of(),Map.of()),
                Set.of(key),Set.of(key),Set.of(),Set.of(),Set.of(),Set.of(),Set.of(),Map.of(key,64),Map.of(key,64),
                Map.of(),Map.of(),PredictionMediumCoverage.EMPTY,false,false,false,false,Map.of(),Set.of(),Set.of(),
                Collections.nCopies(layout.levelCount(),16),null,Map.of(),Map.of(),Map.of(),System.nanoTime(),false);
    }

    @Test void fillHolesOnceAndResumeDetailAfterLeavingTheWindow() {
        var empty = schedule(ring, false, false);
        assertEquals(16, empty.target(key));
        assertEquals(1, PredictionSchedulePreparation.build(empty).work().size());
        for (boolean pending : List.of(true, false)) {
            var input = schedule(ring, true, pending);
            assertTrue(PredictionSchedulePreparation.build(input).work().isEmpty());
            var nativeWork = PredictionVoxyWorkPreparation.build(new PredictionVoxyWorkPreparation.Input(
                    layout,null,null,0,80,0,1000,-64,320,512,0,0,Set.of(key),Set.of(key),Set.of(),Set.of(),
                    input.residents(),Map.of(),0,true,Map.of(),Map.of(),Set.of(),null,Set.of(),ring));
            assertTrue(nativeWork.terrain().isEmpty());
            assertTrue(nativeWork.surfaces().isEmpty());
            var loading = PredictionLoadingPreparation.build(new PredictionLoadingPreparation.Input(input,
                    List.of(key),Set.of(key),Set.of(),Map.of(),Map.of(),512,PredictionVisibilityFeedback.Snapshot.EMPTY,0,0));
            assertFalse(loading.foreground());
            assertFalse(loading.preview());
            var outside = schedule(new PredictionNearPreload(1, 0, 32), true, pending);
            assertEquals(64, outside.target(key));
            assertFalse(PredictionSchedulePreparation.build(outside).work().isEmpty());
        }
    }

    @Test void transitSkipsOnlyLocalRefinementAndResumesAfterStopping() {
        var flight = new PredictionFlightCoverage();
        long t = 1_000_000_000L;
        flight.move(0, 0, t);
        flight.move(-32, 0, t += 50_000_000L);
        assertNull(flight.transit(-32, 0, t));
        flight.move(-32, 0, t += 50_000_000L);
        var window = PredictionNearPreload.OFF.withTransit(flight.transit(-64, 0, t));
        assertEquals(0, window.radius());
        assertTrue(window.covers(key, layout));
        assertFalse(window.covers(new PredictionTileKey(Level.OVERWORLD, -8, 6, 0), layout));
        assertFalse(window.covers(new PredictionTileKey(Level.OVERWORLD, -2, 0, 2), layout));
        assertFalse(window.covers(new PredictionTileKey(Level.OVERWORLD, 9, 0, 0), layout));
        assertEquals(1, PredictionSchedulePreparation.build(schedule(window, false, false)).work().size());
        assertTrue(PredictionSchedulePreparation.build(schedule(window, true, true)).work().isEmpty());
        flight.move(0, 0, t += 50_000_000L);
        assertEquals(window.transit(), flight.transit(-64, 0, t));
        flight.move(0, 0, t += 150_000_000L);
        var stopped = window.withTransit(flight.transit(-64, 0, t));
        assertNull(stopped.transit());
        assertFalse(PredictionSchedulePreparation.build(schedule(stopped, true, true)).work().isEmpty());
    }

    @Test void repeatedCameraReadsBridgeOnlyAnEstablishedStraightCruise() {
        var flight = new PredictionFlightCoverage();
        long t = 1_000_000_000L;
        flight.move(0, 0, t);
        flight.move(32, 0, t += 50_000_000L);
        flight.move(32, 0, t += 50_000_000L);
        assertNotNull(flight.transit(64, 0, t));
        flight.move(0, 0, t += 50_000_000L);
        assertFalse(flight.flying());
        flight.move(32, 0, t += 50_000_000L);
        assertNotNull(flight.transit(96, 0, t));
        flight.move(0, 0, t += 50_000_000L);
        flight.move(-32, 0, t += 50_000_000L);
        assertNull(flight.transit(64, 0, t));
        flight.reset();
        flight.move(0, 0, t += 50_000_000L);
        flight.move(32, 0, t += 50_000_000L);
        assertNull(flight.transit(96, 0, t));
    }

    @Test void turnTeleportAndDecelerationCancelTransitImmediately() {
        for (int delta : new int[]{32, -500, -6}) {
            var flight = new PredictionFlightCoverage();
            long t = 1_000_000_000L;
            flight.move(0, 0, t);
            flight.move(-32, 0, t += 50_000_000L);
            flight.move(-32, 0, t += 50_000_000L);
            assertNotNull(flight.transit(-64, 0, t));
            flight.move(delta, 0, t += 50_000_000L);
            assertNull(flight.transit(-64 + delta, 0, t));
        }
    }
}
