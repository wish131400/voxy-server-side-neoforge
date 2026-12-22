package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.PositionUtil;
import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload;
import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload.Point;
import dev.xantha.vss.networking.payloads.TerrainRegionC2SPayload;
import dev.xantha.vss.networking.payloads.TerrainRegionS2CPayload;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.MinecraftTestBootstrap;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PredictionRegionReuseTest {
    private static final ResourceLocation DIM = ResourceLocation.parse("minecraft:overworld");
    private static final ResourceLocation PLAINS = ResourceLocation.parse("minecraft:plains");
    private static final ResourceLocation STONE = ResourceLocation.parse("minecraft:stone");
    private static final int X = -1024, Z = 512;
    private long now;

    @BeforeAll static void bootstrap() { MinecraftTestBootstrap.initialize(); }
    @BeforeEach void enable() {
        PredictionTerrainHints.clear();
        now = System.nanoTime();
        PredictionTerrainHints.tick(DIM, 0, 0, 4096, now, p -> fail());
        PredictionTerrainHints.tickRegions(true, now, p -> fail());
    }
    @AfterEach void clear() { PredictionTerrainHints.clear(); }

    private ClientTerrainSampler sampler(Runnable duringConversion) {
        return new ClientTerrainSampler(0, new DimensionProfile(DIM, -64, 384, "noise", "overworld", 1)) {
            @Override List<String> cacheBiomes() {
                duringConversion.run();
                return List.of(PLAINS.toString());
            }
        };
    }

    private long request(int x, int z, int step, int axis) {
        var sent = new ArrayList<TerrainRegionC2SPayload>();
        assertNotNull(PredictionTerrainHints.anticipateGrid(DIM, x, z, step, axis, now));
        PredictionTerrainHints.tickRegions(true, now, sent::add);
        assertEquals(1, sent.size());
        return sent.get(0).id();
    }
    private void complete(long id, int axis, int base, boolean real) {
        int width = axis + 2;
        var points = IntStream.range(0, width*width).mapToObj(i -> {
            int y = base + i % width + 2*(i / width);
            return new Point(0, y, y, 0, real ? STONE : null, PLAINS);
        }).toList();
        PredictionTerrainHints.acceptRegion(TerrainRegionS2CPayload.pack(id, points), now);
    }
    private Point at(int x, int z) { return PredictionTerrainHints.regionPoint(DIM, x, z, now); }
    private void dirty(int x, int z) { PredictionTerrainHints.invalidate(PositionUtil.packPosition(x >> 4, z >> 4)); }

    @Test void fourFineTilesSupplyCoarseGridIncludingItsNegativeHalo() {
        complete(request(X, Z, 8, 16), 16, 60, false);
        var partial = new ClientColumnSample[100];
        assertFalse(PredictionTerrainHints.seedGrid(sampler(() -> {}), X-16, Z-16, 16, 10, partial, false));
        assertNull(partial[0]);
        assertEquals(63, partial[11].surfaceY());
        complete(request(X-128, Z, 8, 16), 16, 80, false);
        complete(request(X, Z-128, 8, 16), 16, 100, false);
        complete(request(X-128, Z-128, 8, 16), 16, 120, false);
        assertNull(PredictionTerrainHints.regionPoints(DIM, X-16, Z-16, 16, 10, now));
        assertNull(PredictionTerrainHints.anticipateGrid(DIM, X, Z, 16, 8, now));
        var grid = new ClientColumnSample[100];
        assertTrue(PredictionTerrainHints.seedGrid(sampler(() -> {}), X-16, Z-16, 16, 10, grid, true));
        assertEquals(165, grid[0].surfaceY());
        assertEquals(60 + 3*17, grid[99].surfaceY());
        for (var sample : grid) {
            assertTrue(sample.terrainHint());
            assertTrue(sample.surfacePending());
            assertFalse(sample.captured());
        }
        assertNull(PredictionTerrainHints.lookup(DIM, X, Z, now));
    }

    @Test void coarseSamplesNeverInterpolateOrAliasAndExpireWithTheirOwner() {
        complete(request(X, Z, 32, 8), 8, 70, false);
        dirty(X+16, Z);
        assertNotNull(PredictionTerrainHints.regionPoints(DIM, X-32, Z-32, 32, 10, now));
        var grid = new ClientColumnSample[25];
        assertFalse(PredictionTerrainHints.seedGrid(sampler(() -> {}), X, Z, 8, 5, grid, false));
        for (int i = 0; i < grid.length; i++) assertEquals(i % 5 % 4 == 0 && i / 5 % 4 == 0, grid[i] != null);
        assertNull(PredictionTerrainHints.regionPoint(PLAINS, X, Z, now));
        assertNull(PredictionTerrainHints.regionPoint(DIM, X, Z, now + 60_000_000_000L));
        PredictionTerrainHints.tickRegions(false, now, p -> fail());
        assertNull(at(X, Z));
    }

    @Test void sharedDirtyChunkLosesAllOwnersButNotTheirOtherPoints() {
        complete(request(X, Z, 8, 8), 8, 60, false);
        complete(request(X+64, Z, 8, 8), 8, 80, false);
        dirty(X+56, Z);
        assertNull(PredictionTerrainHints.regionPoints(DIM, X-8, Z-8, 8, 10, now));
        assertNull(PredictionTerrainHints.regionPoints(DIM, X+56, Z-8, 8, 10, now));
        for (int x : new int[]{48, 56}) for (int z : new int[]{0, 8}) assertNull(at(X+x, Z+z));
        assertNotNull(at(X+40, Z));
        assertNotNull(at(X+64, Z));
        var grid = new ClientColumnSample[100];
        assertFalse(PredictionTerrainHints.seedGrid(sampler(() -> {}), X-8, Z-8, 8, 10, grid, false));
        assertEquals(96, java.util.Arrays.stream(grid).filter(java.util.Objects::nonNull).count());
    }

    @Test void drainUsesOriginalClaimTimeNotTickTime() {
        var owners = new PredictionRegionOwnership();
        var key = new PredictionTileManager.PredictionTileKey(net.minecraft.world.level.Level.OVERWORLD,
                X / 64, Z / 64, 0);
        long start = System.nanoTime();
        assertTrue(owners.claim(key, 8, 8, start));
        dirty(X-8, Z);
        long drain = System.nanoTime() + 1;
        PredictionTerrainHints.tickRegions(true, drain, p -> fail("stale mailbox claim was sent"));
        assertEquals(key, owners.next(drain));
        owners.admitted(key);
        assertTrue(owners.claim(key, 8, 8, drain));
        var sent = new ArrayList<TerrainRegionC2SPayload>();
        PredictionTerrainHints.tickRegions(true, drain, sent::add);
        assertEquals(1, sent.size());
        assertFalse(sent.get(0).cancel());
    }

    @Test void mailboxRejectsClaimsPredatingDirtyHaloButAllowsFreshClaimsAndUnsampledChunks() {
        dirty(X-32, Z);
        assertNull(PredictionTerrainHints.anticipateGrid(DIM, X, Z, 32, 8, System.nanoTime(), now));
        long fresh = System.nanoTime() + 1;
        dirty(X+16, Z);
        assertNotNull(PredictionTerrainHints.anticipateGrid(DIM, X, Z, 32, 8, System.nanoTime(), fresh));
    }

    @Test void outstandingDirtyHaloRejectsLateRepliesEvenBeforeCancelTick() {
        long id = request(X, Z, 32, 8);
        dirty(X+16, Z);
        PredictionTerrainHints.acceptRegion(TerrainRegionS2CPayload.ack(id, true), now);
        dirty(X-32, Z);
        complete(id, 8, 60, false);
        assertNull(at(X-32, Z));
        var sent = new ArrayList<TerrainRegionC2SPayload>();
        PredictionTerrainHints.tickRegions(true, now, sent::add);
        assertTrue(sent.get(0).cancel());
        complete(id, 8, 60, false);
        assertNull(at(X-32, Z));
        id = request(X, Z, 32, 8);
        dirty(X+16, Z);
        complete(id, 8, 60, false);
        assertNotNull(at(X, Z));
    }

    @Test void samplerDoesNotWaitForTransportMonitor() throws Exception {
        complete(request(X, Z, 8, 8), 8, 60, false);
        var sampler = sampler(() -> {});
        var pool = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            synchronized (PredictionTerrainHints.class) {
                var result = pool.submit(() -> PredictionTerrainHints.seedGrid(sampler, X, Z, 8, 2,
                        new ClientColumnSample[4], false));
                assertTrue(result.get(3, java.util.concurrent.TimeUnit.SECONDS));
            }
        } finally { pool.shutdownNow(); }
    }

    @Test void invalidationDuringConversionDoesNotPublishStaleSnapshot() {
        complete(request(X, Z, 8, 8), 8, 60, false);
        var grid = new ClientColumnSample[9];
        assertFalse(PredictionTerrainHints.seedGrid(sampler(() -> dirty(X, Z)), X, Z, 8, 3, grid, false));
        assertNull(grid[0]);
        assertNull(grid[4]);
        assertNotNull(grid[2]);
        assertNotNull(grid[8]);
    }

    @Test void measuredPointsBeatNoiseAndExistingSamplesRemainUntouched() {
        complete(request(X, Z, 8, 8), 8, 60, true);
        complete(request(X+64, Z, 8, 8), 8, 90, false);
        assertEquals(STONE, at(X+64, Z).block());
        PredictionTerrainHints.accept(TerrainHintS2CPayload.pack(DIM, (X+64)>>4, Z>>4, List.of(
                new Point(0, 51, 51, 0, null, PLAINS), new Point(2, 52, 52, 0, STONE, PLAINS))));
        var grid = new ClientColumnSample[4];
        var sampler = sampler(() -> {});
        var existing = PredictionTerrainHints.preview(sampler, X+72, Z);
        grid[3] = existing;
        assertTrue(PredictionTerrainHints.seedGrid(sampler, X+64, Z, 8, 2, grid, false));
        assertEquals(71, grid[0].surfaceY());
        assertEquals(52, grid[1].surfaceY());
        assertSame(existing, grid[3]);
    }

    @Test void partiallyInvalidatedResultsShareTheEvictionBudget() {
        complete(request(X, Z, 8, 8), 8, 60, false);
        dirty(X, Z);
        assertNotNull(at(X+32, Z));
        for (int i = 1; i <= 128; i++) complete(request(X-64*i, Z, 8, 8), 8, 60, false);
        assertNull(at(X+32, Z));
        assertNotNull(at(X-64*128, Z));
    }
}
