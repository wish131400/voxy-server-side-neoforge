package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionTeleportSchedulingTest.key;
import static dev.xantha.vss.client.prediction.PredictionTeleportSchedulingTest.tile;
import static dev.xantha.vss.client.prediction.PredictionVoxyWorkPreparation.detail;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionTileManager.RenderSnapshot;
import java.util.*;
import java.util.function.ToDoubleFunction;
import org.junit.jupiter.api.Test;

class PredictionVoxyWorkPreparationTest {
    private static final class Demand extends HashMap<PredictionVoxySource.Detail, Long> {
        int probes;
        @Override public Long get(Object key) { probes++; return super.get(key); }
        @Override public boolean containsKey(Object key) { probes++; return super.containsKey(key); }
        @Override public Long getOrDefault(Object key, Long fallback) {
            probes++;
            return super.getOrDefault(key, fallback);
        }
    }

    @Test void stableQueuesWithAtMostOneDemandProbePerCandidate() {
        ClientTerrainSamplerTest.bootstrapMinecraft();
        var layout = new VssLodLayout(16384, 6, 64, true, true);
        var demand = new Demand();
        var targets = new LinkedHashSet<PredictionTileKey>();
        var parents = new HashMap<PredictionTileKey, Long>();
        // Mirror around the camera to exercise equal distances, rings and request ages.
        for (int x = 31; x >= 0; x--) for (int lod = 0; lod <= 4; lod++) {
            for (var k : List.of(key(x, lod), key(-x - 1, lod))) {
                targets.add(k);
                if (Math.floorMod(k.tileX(), 3) != 0) demand.put(detail(k), (long) (k.tileX() & 3));
                parents.put(k, 2L);
            }
        }
        var full = key(0, 0);
        var preview = key(-1, 0);
        var snapshot = new RenderSnapshot(full.dimension(), layout,
                Map.of(full, tile(layout, full, 64), preview, tile(layout, preview, 16)), Map.of());
        var input = new PredictionVoxyWorkPreparation.Input(layout, null, null, 0, 80, 0, 1000,
                -64, 384, 512, 0, 0, targets, targets, Set.of(), Set.of(full, preview), snapshot,
                Map.of(), 0, true, demand, parents, targets, null, Set.of(), new PredictionNearPreload(0, 0, 16));
        var work = PredictionVoxyWorkPreparation.build(input);
        int probes = demand.probes;
        ToDoubleFunction<PredictionTileKey> distance = k -> PredictionWorkOrder.distanceSquared(k, layout, 0, 0);
        var terrain = work.terrain();
        assertEquals(targets.size(), terrain.size());
        assertEquals(targets, new HashSet<>(terrain));
        demand.probes = 0;
        var nearby = terrain.stream().filter(k -> k.lod() <= 3)
                .sorted(Comparator.comparingInt((PredictionTileKey k) -> (int) (Math.sqrt(distance.applyAsDouble(k)) / 128))
                        .thenComparingInt(PredictionTileKey::lod).thenComparing(k -> !demand.containsKey(detail(k)))
                        .thenComparingDouble(distance).thenComparingLong(k -> demand.getOrDefault(detail(k), Long.MAX_VALUE)))
                .toList();
        assertEquals(nearby, work.nearbyRendererTerrain());
        assertEquals(nearby.stream().filter(k -> !k.equals(full)).sorted(Comparator.comparingInt(PredictionTileKey::lod))
                .toList(), work.nearbyRendererGrids());
        var turns = terrain.stream().filter(k -> !PredictionWorkOrder.nearbyVisibleDetail(k, layout,
                        distance.applyAsDouble(k), PredictionWorkView.VISIBLE))
                .filter(k -> demand.containsKey(detail(k)) || k.lod() >= 4 || distance.applyAsDouble(k) <= 2048.0 * 2048)
                .map(k -> new PredictionVoxyWorkPreparation.RendererTurn(k, demand.getOrDefault(detail(k), parents.get(k))))
                .sorted(Comparator.comparingLong(PredictionVoxyWorkPreparation.RendererTurn::since)).toList();
        assertEquals(turns, work.rendererTurns());
        assertTrue(probes <= targets.size(), "build probes: " + probes);
        assertTrue(demand.probes > probes, "reference probes: " + demand.probes);
    }

    @Test void coveredPeripheralGuessesKeepOrdinaryWorkWithoutCrowdingOutRepairs() {
        ClientTerrainSamplerTest.bootstrapMinecraft();
        var layout = VssLodLayout.of(8192, 6, false, false);
        var view = PredictionWorkView.rendered(new org.joml.Matrix4f().perspective((float)Math.toRadians(90), 1, .1f, 1024),
                new org.joml.Matrix4f(), new net.minecraft.world.phys.Vec3(0, 80, 0),
                new net.minecraft.world.phys.Vec3(0, 0, -1), 1000);
        var dimension = key(0, 0).dimension();
        var covered = new PredictionTileKey(dimension, 21, -32, 0);
        var nativeKey = new PredictionTileKey(dimension, 22, -32, 0);
        var dirty = new PredictionTileKey(dimension, 23, -32, 0);
        var missing = new PredictionTileKey(dimension, 24, -32, 0);
        var center = new PredictionTileKey(dimension, 0, -32, 0);
        var undersampled = new PredictionTileKey(dimension, 8, -12, 0);
        var targets = Set.of(covered, nativeKey, dirty, missing, center, undersampled);
        var residents = new HashMap<PredictionTileKey, PredictionTileManager.PredictionTile>();
        for (var k : targets) if (!k.equals(missing)) residents.put(k, tile(layout, k, k.equals(undersampled) ? 8 : 16));
        for (boolean established : new boolean[]{false, true}) {
            var input = new PredictionVoxyWorkPreparation.Input(layout, null, view, 0, 80, 0, 1000,
                    -64, 320, 512, 0, 0, targets, Set.of(), Set.of(), Set.of(dirty),
                    new RenderSnapshot(dimension, layout, residents, Map.of()), Map.of(), 0, established,
                    Map.of(detail(nativeKey), 42L), Map.of(covered, 1L));
            var work = PredictionVoxyWorkPreparation.build(input);
            assertEquals(targets, new HashSet<>(work.terrain()));
            var priority = new HashSet<>(targets);
            if (established) priority.remove(covered);
            assertEquals(priority, new HashSet<>(work.nearbyRendererTerrain()));
            assertEquals(priority, new HashSet<>(work.nearbyRendererGrids()));
            assertEquals(List.of(new PredictionVoxyWorkPreparation.RendererTurn(nativeKey, 42L)), work.rendererTurns());
        }
    }
}
