package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTile;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.lang.reflect.InvocationTargetException;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static dev.xantha.vss.client.prediction.PredictionPlanningTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

class PredictionWorkerWithdrawalTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    @Test void preloadReplacementStopsBeforeReuse() throws Exception { withdrawal("near-preload"); }
    @Test void offscreenUpgradeStopsBeforeReuse() throws Exception { withdrawal("offscreen"); }
    @Test void lostDemandDuringReuseStopsWithoutAnotherBackend() throws Exception { withdrawal("no-demand"); }

    @SuppressWarnings("unchecked")
    private void withdrawal(String reason) throws Exception {
        var profile = new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, "noise", "overworld", 1);
        var probe = new ClientTerrainSampler(42, profile) {
            int calls;
            Runnable onReuse = () -> {};
            @Override void reuseSurfaceGrid(int x, int z, int step, int size, ClientColumnSample[] grid,
                                            BooleanSupplier current) {
                calls++;
                onReuse.run();
            }
            @Override boolean basicInteriorTerrain() { return false; }
        };
        try (var manager = new PredictionTileManager(Level.OVERWORLD, probe,
                new PredictionMemoryBudget(512L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE,
                        System::nanoTime, 1), null, PredictionCpuBudget.fixed(1))) {
            var key = new PredictionTileKey(Level.OVERWORLD, 0, 0, 0);
            var desired = (Set<PredictionTileKey>) get(manager, "desiredKeys");
            var ready = (Map<PredictionTileKey, PredictionTile>) get(manager, "ready");
            desired.add(key);
            int axis = PredictionNearPreload.AXIS, step = manager.layout().tileBlocks(0) / axis;
            int[] heights = new int[(axis + 1) * (axis + 1)];
            Arrays.fill(heights, 64);
            var resident = new ClientColumnSample[heights.length];
            Arrays.fill(resident, PredictionVoxelFixtures.sample(64));
            var tile = new PredictionTile(key, heights, heights, resident, PredictionVoxelFixtures.flat(key, axis, step, 64),
                    new PredictionDepthBound(64, 64), 0, axis, axis, step);
            ready.put(key, tile);
            if (reason.equals("near-preload")) manager.setNearPreload(0, 0, 16);
            if (reason.equals("offscreen")) {
                set(manager, "workView", PredictionWorkView.of(0, 80, 0, 1, 0, 0, 70, 1.6));
                set(manager, "viewBands", Map.of(key, PredictionWorkView.BACKGROUND));
            }
            if (reason.equals("no-demand")) probe.onReuse = () -> desired.remove(key);
            var check = PredictionTileManager.class.getDeclaredMethod("buildCurrent", PredictionTileKey.class,
                    long.class, long.class, int.class, boolean.class, boolean.class, PredictionWorkView.class);
            check.setAccessible(true);
            long revision = ((AtomicLong) get(manager, "meshRevision")).get();
            BooleanSupplier current = () -> {
                try { return (boolean) check.invoke(manager, key, 0L, revision, 32, false, false, null); }
                catch (InvocationTargetException e) { throw (CancellationException) e.getCause(); }
                catch (ReflectiveOperationException e) { throw new AssertionError(e); }
            };
            var grid = PredictionTileManager.class.getDeclaredMethod("sampleGridFast", int.class, int.class,
                    int.class, int.class, ClientColumnSample[].class, boolean.class, boolean.class, boolean.class,
                    BooleanSupplier.class);
            grid.setAccessible(true);
            var points = new ClientColumnSample[16];
            points[0] = resident[0];
            var failure = assertThrows(InvocationTargetException.class,
                    () -> grid.invoke(manager, 0, 0, 2, 4, points, false, false, true, current));
            assertTrue(failure.getCause() instanceof CancellationException);
            assertEquals(reason, failure.getCause().getMessage());
            assertEquals(reason.equals("no-demand") ? 1 : 0, probe.calls);
            assertSame(tile, ready.get(key));
            assertSame(resident[0], points[0]);
            assertNull(points[1]);

            // A required repair can reuse the same raw grid even behind the camera or inside preload.
            desired.add(key);
            ((Set<PredictionTileKey>) get(manager, "dirtyTiles")).add(key);
            probe.onReuse = () -> {};
            int before = probe.calls;
            assertSame(points, grid.invoke(manager, 0, 0, 2, 4, points, false, false, true, current));
            assertEquals(before + 1, probe.calls);
            assertSame(resident[0], points[0]);
        }
    }
}
