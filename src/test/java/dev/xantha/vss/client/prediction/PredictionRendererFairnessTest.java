package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionTeleportSchedulingTest.*;
import static dev.xantha.vss.client.prediction.PredictionVoxyWorkPreparation.detail;
import static org.junit.jupiter.api.Assertions.*;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;

class PredictionRendererFairnessTest {
    @Test void sampledDetailsNeverPublishPartialCountsOrCarryOverAfterRestart() throws Exception {
        try (var manager = manager(null, new AtomicInteger())) {
            var targets = keys(manager, "voxyDetailTargets");
            for (int i = 0; i < 12000; i++) targets.add(key(i, 0));
            manager.sampleDetails(1);
            assertFalse(manager.demandSnapshot(true).containsKey("detailPipeline"));
            for (int i = 0; i < 800 && manager.detailSampler.latest() == null; i++) manager.sampleDetails(1);
            assertEquals(remaining(manager), manager.demandSnapshot(true).get("voxyDetailRemaining"));
            manager.sampleDetails(1);
            targets.clear();
            targets.add(key(1, 0));
            manager.sampleDetails(2);
            assertEquals(1, manager.demandSnapshot(true).get("voxyDetailRemaining"));
        }
    }

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    @Test @SuppressWarnings("unchecked")
    void fairTurnSelectsAnOldNativeRequestBetweenNearAndFarAcrossReplanning() throws Exception {
        try (var manager = manager(null, new AtomicInteger())) {
            set(manager, "unifiedVoxy", true);
            var near = key(1, 0);
            var stale = key(5, 2);
            var middle = key(6, 2);
            var far = key(9, 2);
            var demand = Set.of(near, stale, middle, far);
            long since = System.nanoTime() - 5_000_000_000L;
            var nativeDemand = Map.of(detail(near), since - 2, detail(stale), since - 1,
                    detail(middle), since, detail(far), since + 1);
            var input = new PredictionVoxyWorkPreparation.Input(manager.layout(), null, null,
                    0, 80, 0, 1000, -64, 384, 512, 0, 0, demand, Set.of(), Set.of(), Set.of(),
                    manager.renderSnapshot(), Map.of(), 0, true, nativeDemand);
            var work = PredictionVoxyWorkPreparation.build(input);
            assertEquals(List.of(stale, middle, far), work.rendererTurns().stream()
                    .map(PredictionVoxyWorkPreparation.RendererTurn::key).toList());
            keys(manager, "desiredKeys").addAll(demand);
            keys(manager, "voxyDetailTargets").addAll(demand);
            ((ArrayDeque<PredictionTileKey>)get(manager, "voxyDetailWork")).addAll(work.terrain());
            set(manager, "rendererTurns", work.rendererTurns());
            // Same key requested again after the sort must not inherit its old age.
            set(manager, "rendererDemand", Map.of(detail(stale), System.nanoTime(),
                    detail(middle), since, detail(far), since + 1));
            set(manager, "nearGenerationAdmissions", 3);
            set(manager, "fairGenerationLane", 1);
            assertEquals(true, invoke(manager, "serviceGenerationTurn", 0, 0, Long.MAX_VALUE));
            assertEquals(1L, get(manager, "agedRendererAdmissions"));
            awaitTile(manager, middle);
            assertFalse(residents(manager).containsKey(far));
        }
    }

    @Test @SuppressWarnings("unchecked")
    void visibleParentAdvancesFromEightToSixtyFourAfterNearReservation() throws Exception {
        try (var manager = manager(null, new AtomicInteger())) {
            set(manager, "unifiedVoxy", true);
            set(manager, "layout", new VssLodLayout(16384, 6, 64, true, true));
            var parent = new PredictionTileKey(key(0, 0).dimension(), 3, -10, 4);
            var near = key(1, 0);
            var demand = Set.of(parent, near);
            for (var key : demand) invoke(manager, "addVoxyTarget", key, new ArrayList<PredictionTileKey>());
            var ages = (Map<PredictionTileKey, Long>) get(manager, "parentSince");
            assertTrue(ages.containsKey(parent));
            ages.put(parent, System.nanoTime() - 5_000_000_000L);
            residents(manager).put(parent, tile(manager.layout(), parent, 8));
            var input = new PredictionVoxyWorkPreparation.Input(manager.layout(), null, null,
                    0, 80, 0, 1000, -64, 384, 512, 0, 0, demand, Set.of(), Set.of(), Set.of(),
                    manager.renderSnapshot(), Map.of(), 0, true, Map.of(), Map.copyOf(ages));
            var work = PredictionVoxyWorkPreparation.build(input);
            set(manager, "rendererTurns", work.rendererTurns());
            ((ArrayDeque<PredictionTileKey>)get(manager, "voxyDetailWork")).addAll(work.terrain());
            set(manager, "nearGenerationAdmissions", 3);
            set(manager, "admissionBatch", true);
            var waits = (PredictionDispatch.Waits<PredictionTileKey>) get(manager, "waits");
            waits.defer(parent, PredictionDispatch.Stage.TERRAIN, PredictionDispatch.Wait.DETAIL);
            assertEquals(true, invoke(manager, "serviceGenerationTurn", 0, 0, Long.MAX_VALUE));
            assertEquals(1L, get(manager, "agedParentAdmissions"));
            long deadline = System.nanoTime() + 5_000_000_000L;
            while (residents(manager).get(parent).cellAxis() < 64 && System.nanoTime() < deadline) Thread.sleep(2);
            assertEquals(64, residents(manager).get(parent).cellAxis(), manager.surfaceDiagnostics());
            invoke(manager, "removeVoxyTarget", parent);
            assertFalse(ages.containsKey(parent));
        }
    }

    @Test @SuppressWarnings("unchecked")
    void visibleMiddleWithoutNativeRequestAgesAcrossReplansAndGetsTheFairTurn() throws Exception {
        try (var manager = manager(null, new AtomicInteger())) {
            set(manager, "unifiedVoxy", true);
            var middle = key(6, 2);
            var demand = Set.of(key(1, 0), middle, key(9, 2));
            for (var k : demand) invoke(manager, "addVoxyTarget", k, new ArrayList<PredictionTileKey>());
            var ages = (Map<PredictionTileKey, Long>) get(manager, "parentSince");
            assertTrue(ages.containsKey(middle));
            long old = System.nanoTime() - 5_000_000_000L;
            ages.put(middle, old);
            invoke(manager, "addVoxyTarget", middle, new ArrayList<PredictionTileKey>());
            var input = new PredictionVoxyWorkPreparation.Input(manager.layout(), null, null,
                    0, 80, 0, 1000, -64, 384, 512, 0, 0, demand, Set.of(), Set.of(), Set.of(),
                    manager.renderSnapshot(), Map.of(), 0, true, Map.of(), Map.copyOf(ages));
            var work = PredictionVoxyWorkPreparation.build(input);
            assertEquals(new PredictionVoxyWorkPreparation.RendererTurn(middle, old), work.rendererTurns().get(0));
            set(manager, "rendererTurns", work.rendererTurns());
            ((ArrayDeque<PredictionTileKey>)get(manager, "voxyDetailWork")).addAll(work.terrain());
            set(manager, "nearGenerationAdmissions", 3);
            set(manager, "fairGenerationLane", 1);
            assertEquals(true, invoke(manager, "serviceGenerationTurn", 0, 0, Long.MAX_VALUE));
            awaitTile(manager, middle);
            assertEquals(1L, get(manager, "agedRendererAdmissions"));
            invoke(manager, "removeVoxyTarget", middle);
            assertFalse(ages.containsKey(middle));
        }
    }

    @Test void childrenCoverSpeculationButDoNotDischargeNativeOrOrdinaryParents() throws Exception {
        try (var manager = manager(null, new AtomicInteger())) {
            set(manager, "unifiedVoxy", true);
            var parent = key(-1, 1);
            keys(manager, "voxyDetailTargets").add(parent);
            for (int i = 0; i < 4; i++) {
                var child = new PredictionTileKey(parent.dimension(), -2 + (i & 1), i >> 1, 0);
                residents(manager).put(child, tile(manager.layout(), child, 64));
            }
            assertEquals(0, remaining(manager));
            assertEquals(false, invoke(manager, "terrainBuildNeeded", parent));
            var child = key(-2, 0);
            residents(manager).get(child).data().hintedTerrain = true;
            assertEquals(true, invoke(manager, "terrainBuildNeeded", parent));
            residents(manager).get(child).data().hintedTerrain = false;
            keys(manager, "dirtyTiles").add(child);
            assertEquals(true, invoke(manager, "terrainBuildNeeded", parent));
            assertEquals(1, remaining(manager));
            keys(manager, "dirtyTiles").remove(child);
            residents(manager).put(child, tile(manager.layout(), child, 16));
            assertEquals(1, remaining(manager));
            residents(manager).put(child, tile(manager.layout(), child, 64));
            set(manager, "rendererDemand", Map.of(detail(parent), System.nanoTime()));
            assertEquals(true, invoke(manager, "terrainBuildNeeded", parent));
            assertEquals(1, remaining(manager));
            set(manager, "rendererDemand", Map.of());
            set(manager, "ordinaryTargets", Map.of(parent, 64));
            assertEquals(true, invoke(manager, "terrainBuildNeeded", parent));
            assertEquals(1, remaining(manager));
        }
    }

    private static Object remaining(PredictionTileManager manager) throws Exception {
        return ((Map<?, ?>)invoke(manager, "detailPipelineSnapshot")).get("remaining");
    }
}
