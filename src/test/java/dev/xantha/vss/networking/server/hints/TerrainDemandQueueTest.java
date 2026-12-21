package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.common.processing.EncodedColumnData;
import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload.Point;
import dev.xantha.vss.networking.server.hints.TerrainDemandQueue.Grid;
import dev.xantha.vss.testutil.ColumnFilterFixtures;
import java.util.List;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TerrainDemandQueueTest {
    @BeforeAll static void bootstrap() { ColumnFilterFixtures.biomes(); }

    @Test void fourBlockAlignmentAndHighBitSurvivePartialCompletion() {
        var q = new TerrainDemandQueue(0, 0);
        var g = new Grid(-12, 4, 64);
        assertTrue(q.offer(g, Long.MIN_VALUE, 1));
        var r = q.next(1);
        assertEquals(436, g.blockX(63));
        assertEquals(452, g.blockZ(63));
        assertEquals(5, g.local(63));
        assertTrue(q.offer(g, Long.MIN_VALUE | 1, 1));
        q.finish(r, Long.MIN_VALUE, 0, 2);
        assertEquals(1, q.next(2).mask);
        q.finish(r, 1, 0, 2);
        assertNull(q.next(2));
        assertFalse(q.offer(g, 0, 3));
        assertFalse(new Grid(Integer.MIN_VALUE, 0, 4).valid());
        assertFalse(new Grid(29999996, 0, 4).valid());
        assertFalse(new Grid(2, 0, 4).valid());
        assertFalse(new Grid(0, 0, 12).valid());
    }

    @Test void boundedRateDepthLifetimeAndMotion() {
        var q = new TerrainDemandQueue(-1, 2);
        for (int i = 0; i < 12; i++) {
            assertTrue(q.offer(new Grid(4*i, 0, 4), -1L, i/4));
            if (i == 3) assertFalse(q.offer(new Grid(200, 0, 4), 1, 0));
        }
        assertFalse(q.offer(new Grid(200, 0, 4), 1, 4));
        assertTrue(q.current(0, 1));
        assertFalse(q.current(4, 2));
        assertFalse(q.current(Integer.MAX_VALUE, 2));
        assertTrue(q.prune(62));
        assertNull(q.next(62));
    }

    @Test void unknownRetriesAreFiniteAndNeverSupplyAir() {
        var q = new TerrainDemandQueue(0, 0);
        q.offer(new Grid(0, 0, 8), 1, 0);
        for (int now : new int[]{0, 5, 10}) {
            var r = q.next(now);
            assertNotNull(r);
            q.finish(r, 0, 1, now);
            assertNull(q.next(now+1));
        }
        assertNull(q.next(20));
    }

    @Test void liveReadsBlockOnlyUncachedDiskTargets() throws Exception {
        var key = new TerrainHintIndex.Key(Level.OVERWORLD, 90, 7);
        var disk = new TerrainHintIndex.Entry(key, 21, 1, false, null);
        assertFalse(disk.canSampleWithoutRead(15));
        disk.sampled = 1 << 15;
        assertTrue(disk.canSampleWithoutRead(15));
        assertFalse(disk.canSampleWithoutRead(0));
        assertTrue(new TerrainHintIndex.Entry(key, 0, 2, true, null).canSampleWithoutRead(0));
        var data = EncodedColumnData.encode(ColumnFilterFixtures.source(90), 21);
        assertTrue(new TerrainHintIndex.Entry(key, 21, 3, false, data).canSampleWithoutRead(0));
    }

    @Test void blockedPublicationKeepsOnlyUnsentPointsUntilOriginalDeadline() {
        var q = new TerrainDemandQueue(0, 0);
        var grid = new Grid(320, 0, 4);
        var key = new TerrainHintIndex.Key(Level.OVERWORLD, 21, 1);
        var entry = new TerrainHintIndex.Entry(key, 0, 1, true, null);
        var target = new TerrainBatchSampler.Target(63, entry);
        var result = new TerrainBatchSampler.Result(Long.MIN_VALUE | 1, List.of(target), null);
        assertTrue(q.offer(grid, Long.MIN_VALUE | 1, 0));
        var request = q.next(0);
        assertTrue(q.offer(grid, 2, 1));
        q.finish(request, result.retired(false), 0, 1);
        assertEquals(Long.MIN_VALUE | 2, q.next(2).mask);
        q.finish(request, result.retired(true), 0, 3);
        assertEquals(2, q.next(4).mask);
        assertTrue(q.prune(TerrainDemandQueue.TTL));
    }

    @Test void generatedRemappingSharedCompressionAndDirtyFence() throws Exception {
        var index = new TerrainHintIndex();
        var key = new TerrainHintIndex.Key(Level.OVERWORLD, 90, 7);
        index.observe(key, 21, false, EncodedColumnData.encode(ColumnFilterFixtures.source(90), 21));
        var g = new Grid(90*16-28, 7*16-28, 4);
        var sampler = new TerrainBatchSampler();
        var targets = List.of(new TerrainBatchSampler.Target(63, index.get(key)));
        var q = new TerrainDemandQueue(0, 0);
        var a = sampler.sample(index, q, g, targets, null, ColumnFilterFixtures.biomes(), null, null, null);
        assertEquals(Long.MIN_VALUE, a.processed());
        var p = a.payload().unpack().getFirst();
        assertEquals(63, p.slot());
        assertEquals(17, p.floor());
        var b = sampler.sample(index, q, g, targets, null, null, null, null, null);
        assertSame(a.payload(), b.payload());
        assertNotSame(a.payload(), sampler.pack(g, List.of(new Point(63, 18, 18, 0, p.block(), p.biome()))));
        index.remove(key);
        assertNull(sampler.sample(index, q, g, targets, null, null, null, null, null).payload());
        q.cancelled = true;
        assertEquals(0, sampler.sample(index, q, g, targets, null, null, null, null, null).processed());
    }

    @Test void globalQuarterBudgetRespectsPressureAndPause() {
        assertEquals(1, TerrainHintService.workerLimit(2));
        assertEquals(2, TerrainHintService.workerLimit(8));
        assertEquals(4, TerrainHintService.workerLimit(19));
        assertEquals(4, TerrainHintService.budget(4, 3_000_000, 0, 0.25));
        assertEquals(2, TerrainHintService.budget(4, 20_000_000, 0, 0.25));
        assertEquals(1, TerrainHintService.budget(4, 30_000_000, 0, 0.25));
        assertEquals(0, TerrainHintService.budget(4, 40_000_000, 0, 0.25));
        assertEquals(0, TerrainHintService.budget(4, 10_000_000, 10, 0.25));
        assertEquals(0, TerrainHintService.budget(4, 3_000_000, 0, 0.96));
    }

    @Test void inFlightGridCannotBeScheduledTwiceOrLoseLaterDemand() {
        var queue = new TerrainDemandQueue(0, 0);
        var grid = new Grid(512, 512, 4);
        queue.offer(grid, 1, 0);
        var r = queue.next(0);
        r.running = true;
        queue.offer(grid, 2, 1);
        assertNull(queue.next(1));
        queue.finish(r, 1, 0, 2);
        assertEquals(2, queue.next(2).mask);
    }

    @Test void concurrentRealWarmupSharesOneDecodeAcrossGridsAndRejectsDirtyData() throws Exception {
        var index = new TerrainHintIndex();
        var sampler = new TerrainBatchSampler();
        var key = new TerrainHintIndex.Key(Level.OVERWORLD, 90, 7);
        var biomes = ColumnFilterFixtures.biomes();
        index.observe(key, 21, false, EncodedColumnData.encode(ColumnFilterFixtures.source(90), 21));
        var entry = index.pollWarm();
        assertNotNull(entry);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(4)) {
            var tasks = java.util.stream.IntStream.range(0, 16).mapToObj(i ->
                    pool.submit(() -> sampler.warm(index, entry, biomes))).toList();
            for (var task : tasks) task.get(10, java.util.concurrent.TimeUnit.SECONDS);
        }
        assertEquals(1, sampler.generated.sum());
        assertNull(entry.source);
        assertEquals(0xffff, entry.sampled);
        for (int i = 0; i < 5000; i++) index.observe(new TerrainHintIndex.Key(Level.OVERWORLD, -i, -1), 0, true, null);
        assertSame(entry, index.get(key));
        var target = List.of(new TerrainBatchSampler.Target(0, entry));
        for (int step : new int[]{4,8,16,32,64}) {
            var result = sampler.sample(index, new TerrainDemandQueue(0,0), new Grid(1440,112,step), target,
                    null, null, null, null, null);
            assertEquals(17, result.payload().unpack().getFirst().floor());
        }
        assertEquals(5, sampler.reused.sum());
        index.remove(key);
        assertNull(sampler.sample(index, new TerrainDemandQueue(0,0), new Grid(1440,112,4), target,
                null, null, null, null, null).payload());
    }
}
