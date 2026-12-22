package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.networking.payloads.TerrainDemandC2SPayload;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.MinecraftTestBootstrap;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class PredictionPreviewDemandTest {
    @AfterEach void reset() { PredictionTerrainHints.clear(); }

    @Test @SuppressWarnings("unchecked")
    void disabledSkipsPlanningAndEnabledSubmitsBeforeSamplingWithHalo() throws Exception {
        MinecraftTestBootstrap.initialize();
        PredictionTerrainHints.clear();
        var calls = new AtomicInteger();
        var dimension = Level.OVERWORLD;
        var sampler = new ClientTerrainSampler(42, new DimensionProfile(dimension.location(), -64, 384, "noise", "overworld", 1)) {
            @Override int initialTerrainCellAxis(int lod) { calls.incrementAndGet(); return 16; }
            @Override public ClientColumnSample samplePreview(int x, int z, int step) { throw new AssertionError(); }
        };
        try (var manager = new PredictionTileManager(dimension, sampler,
                new PredictionMemoryBudget(512L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1),
                null, PredictionCpuBudget.fixed(1))) {
            var key = new PredictionTileKey(dimension, -8, 8, 0);
            var plan = PredictionTileManager.class.getDeclaredField("scheduledPlan");
            plan.setAccessible(true);
            plan.set(manager, List.of(key));
            var desired = PredictionTileManager.class.getDeclaredField("desiredKeys");
            desired.setAccessible(true);
            ((Set<PredictionTileKey>) desired.get(manager)).add(key);
            var anticipate = PredictionTileManager.class.getDeclaredMethod("anticipatePreviews", long.class);
            anticipate.setAccessible(true);
            calls.set(0);
            anticipate.invoke(manager, System.nanoTime());
            assertEquals(0, calls.get());
            var sent = new ArrayList<TerrainDemandC2SPayload>();
            PredictionTerrainHints.tick(dimension.location(), 0, 0, 512, System.nanoTime(), sent::add);
            anticipate.invoke(manager, System.nanoTime());
            PredictionClientPreparation.WORKER.submit(() -> {}).get(5, TimeUnit.SECONDS);
            assertTrue(sent.isEmpty());
            PredictionTerrainHints.tick(dimension.location(), 0, 0, 512, System.nanoTime(), sent::add);
            assertEquals(4, sent.size(), "one grid may use all four inbox slots");
            assertEquals(-516, sent.getFirst().x());
            assertEquals(1, PredictionTerrainHints.Gate.LOOKAHEAD.count.sum());
            assertEquals(508, sent.getFirst().z());
            assertEquals(4, sent.getFirst().step());
        }
    }

    @Test void hintsExcludeInteriorFloatingAndCustomLodBackends() {
        var sampler = org.mockito.Mockito.mock(ClientTerrainSampler.class);
        assertTrue(PredictionTileManager.hintBackend(sampler));
        org.mockito.Mockito.when(sampler.interiorTerrain()).thenReturn(true);
        assertFalse(PredictionTileManager.hintBackend(sampler));
        org.mockito.Mockito.when(sampler.stagedSurface()).thenReturn(true);
        assertTrue(PredictionTileManager.hintBackend(sampler));
        org.mockito.Mockito.when(sampler.basicInteriorTerrain()).thenReturn(true);
        assertFalse(PredictionTileManager.hintBackend(sampler));
        org.mockito.Mockito.when(sampler.basicInteriorTerrain()).thenReturn(false);
        org.mockito.Mockito.when(sampler.floatingTerrain()).thenReturn(true);
        assertFalse(PredictionTileManager.hintBackend(sampler));
        org.mockito.Mockito.when(sampler.floatingTerrain()).thenReturn(false);
        org.mockito.Mockito.when(sampler.supportsLodGrid()).thenReturn(true);
        assertFalse(PredictionTileManager.hintBackend(sampler));
    }

    @Test void fourBlockExteriorProfilesAreNotServerHints() {
        MinecraftTestBootstrap.initialize();
        var sample = PredictionExteriorColumns.withProfile(PredictionVoxelFixtures.sample(64), null, 12, 4);
        assertFalse(sample.terrainHint());
        assertEquals(4, PredictionExteriorColumns.spacing(sample));
    }

    @Test @SuppressWarnings("unchecked")
    void rendererQueueCanRequestWithoutOrdinaryPlanDespitePendingAndClippedEntries() throws Exception {
        MinecraftTestBootstrap.initialize();
        var dimension = Level.OVERWORLD;
        var sampler = new ClientTerrainSampler(42, new DimensionProfile(dimension.location(), -64, 384, "noise", "overworld", 1)) {
            @Override int initialTerrainCellAxis(int lod) { return 16; }
        };
        try (var manager = new PredictionTileManager(dimension, sampler,
                new PredictionMemoryBudget(512L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1),
                null, PredictionCpuBudget.fixed(1))) {
            var key = new PredictionTileKey(dimension, 9, -8, 0);
            var keys = List.of(new PredictionTileKey(dimension, 0, 0, 0),
                    new PredictionTileKey(dimension, 80, 0, 0), key, new PredictionTileKey(dimension, 12, -8, 0));
            for (String field : List.of("desiredKeys", "voxyDetailWork", "pending")) {
                var f = PredictionTileManager.class.getDeclaredField(field);
                f.setAccessible(true);
                ((java.util.Collection<PredictionTileKey>) f.get(manager)).addAll(field.equals("pending") ? List.of(key) : keys);
            }
            var sent = new ArrayList<TerrainDemandC2SPayload>();
            PredictionTerrainHints.tick(dimension.location(), 0, 0, 160, System.nanoTime(), sent::add);
            var method = PredictionTileManager.class.getDeclaredMethod("anticipatePreviews", long.class);
            method.setAccessible(true);
            long now = System.nanoTime();
            method.invoke(manager, now);
            PredictionClientPreparation.WORKER.submit(() -> {}).get(5, TimeUnit.SECONDS);
            PredictionTerrainHints.tick(dimension.location(), 0, 0, 160, System.nanoTime(), sent::add);
            assertEquals(4, sent.size(), "one grid may use all four inbox slots");
            assertEquals(572, sent.getFirst().x());
            assertEquals(-516, sent.getFirst().z());
            assertTrue(PredictionTerrainHints.Gate.OUTSIDE.count.sum() >= 2);
            for (int i = 0; i < 4; i++) PredictionTerrainHints.tick(dimension.location(), 0, 0, 160, System.nanoTime(), sent::add);
            // Complete the first 9-page grid before reserving another 9 slots in the 12-page inbox.
            assertEquals(9, sent.size());
            for (var page : sent) {
                var points = java.util.stream.IntStream.range(0, 64).filter(i -> (page.mask() & (1L << i)) != 0)
                        .mapToObj(i -> new dev.xantha.vss.networking.payloads.TerrainHintS2CPayload.Point(
                                i, 64, 64, 0, null, dimension.location()))
                        .toList();
                PredictionTerrainHints.accept(dimension.location(), page.x(), page.z(), page.step(), points, System.nanoTime());
            }
            method.invoke(manager, now + 60_000_000L);
            PredictionClientPreparation.WORKER.submit(() -> {}).get(5, TimeUnit.SECONDS);
            for (int i = 0; i < 2; i++)
                PredictionTerrainHints.tick(dimension.location(), 0, 0, 160, System.nanoTime(), sent::add);
            assertTrue(sent.stream().anyMatch(packet -> packet.x() == 764));
        }
    }

    @Test @SuppressWarnings("unchecked")
    void rendererLookaheadYieldsOnlyWhileOtherWorkCanRun() throws Exception {
        MinecraftTestBootstrap.initialize();
        var dimension = Level.OVERWORLD;
        var sampler = new ClientTerrainSampler(42, new DimensionProfile(dimension.location(), -64, 384, "noise", "overworld", 1)) {
            @Override int initialTerrainCellAxis(int lod) { return 16; }
        };
        try (var manager = new PredictionTileManager(dimension, sampler,
                new PredictionMemoryBudget(512L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1),
                null, PredictionCpuBudget.fixed(1))) {
            var type = PredictionTileManager.class;
            var unified = type.getDeclaredField("unifiedVoxy");
            unified.setAccessible(true);
            unified.set(manager, true);
            var view = type.getDeclaredField("workView");
            view.setAccessible(true);
            view.set(manager, PredictionWorkView.of(0, 64, 0, 0, 0, 1, 60, 1));
            var field = type.getDeclaredField("voxyDetailWork");
            field.setAccessible(true);
            var queue = (java.util.Deque<PredictionTileKey>)field.get(manager);
            for (int i = 0; i < 5; i++) queue.add(new PredictionTileKey(dimension, i, -24, 0));
            var leased = queue.getLast();
            var other = queue.getFirst();
            var targets = type.getDeclaredField("voxyDetailTargets");
            targets.setAccessible(true);
            ((Set<PredictionTileKey>)targets.get(manager)).addAll(queue);
            var anticipate = type.getDeclaredMethod("anticipatePreviews", long.class);
            anticipate.setAccessible(true);
            var turn = type.getDeclaredMethod("serviceGenerationTurn", int.class, int.class, long.class);
            turn.setAccessible(true);
            var sent = new ArrayList<TerrainDemandC2SPayload>();
            PredictionTerrainHints.tick(dimension.location(), 0, 0, 128, System.nanoTime(), sent::add);
            long now = System.nanoTime();
            anticipate.invoke(manager, now);
            PredictionClientPreparation.WORKER.submit(() -> {}).get(5, TimeUnit.SECONDS);
            PredictionTerrainHints.tick(dimension.location(), 0, 0, 128, System.nanoTime(), sent::add);
            anticipate.invoke(manager, now + 1);
            assertEquals(1, PredictionTerrainHints.Gate.RENDERER_LOOKAHEAD.count.sum());
            assertEquals(leased.tileX() * 64 - 4, sent.getFirst().x());
            queue.clear();
            queue.add(leased);
            queue.add(other);
            turn.invoke(manager, 0, 0, Long.MAX_VALUE);
            assertTrue(PredictionTerrainHints.Gate.LEASE_YIELD.count.sum() > 0);
            assertEquals(0, PredictionTerrainHints.Gate.LEASE_IDLE.count.sum());
            assertTrue(queue.contains(leased));
            queue.clear();
            queue.add(leased);
            turn.invoke(manager, 0, 0, Long.MAX_VALUE);
            assertEquals(1, PredictionTerrainHints.Gate.LEASE_IDLE.count.sum());
        }
    }
}
