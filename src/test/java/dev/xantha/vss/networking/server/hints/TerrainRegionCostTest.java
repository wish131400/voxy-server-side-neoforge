package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload.Point;
import dev.xantha.vss.networking.payloads.TerrainRegionS2CPayload;
import dev.xantha.vss.networking.server.hints.TerrainRegionJobs.Handle;
import dev.xantha.vss.networking.server.hints.TerrainRegionJobs.Job;
import dev.xantha.vss.networking.server.hints.TerrainRegionJobs.Key;
import java.util.HashSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TerrainRegionCostTest {
    private static final ResourceLocation BIOME = ResourceLocation.parse("minecraft:plains");
    private final Object world = new Object(), random = new Object(), generator = new Object();
    private final TerrainRegionJobs jobs = new TerrainRegionJobs();
    private final UUID a = UUID.randomUUID(), b = UUID.randomUUID();
    private final Handle first = new Handle(a, 1);
    private Key key(int x) { return new Key(world, x, 0, 8, 8); }
    private static Point point(int x, int z) {
        int y = (x * 37 + z) & 2047;
        return new Point(0, y, y, 0, null, BIOME);
    }
    private static long deadline() { return System.nanoTime() + 5_000_000_000L; }
    private void admit(int slots) { jobs.start(slots, s -> fail("premature submission")); }
    private boolean ack() { return jobs.flush((s,p) -> p.status() == TerrainRegionS2CPayload.ACCEPTED); }

    @Test void earlyCancellationWorkloadNeverEntersPool() {
        // Synthetic timing, not a reconstruction of the JFR cancellation timestamps.
        var starts = new AtomicInteger();
        for (int i = 0; i < 262; i++) {
            var handle = new Handle(a, i);
            jobs.offer(handle, null, key(i * 64), i, 0);
            admit(1);
            assertTrue(ack());
            if (i < 237) jobs.cancel(handle, null);
            jobs.start(1, s -> {
                starts.incrementAndGet();
                return CompletableFuture.completedFuture(null);
            });
            jobs.harvest();
            jobs.flush((s,p) -> true);
        }
        assertEquals(25, starts.get());
        assertEquals(237, jobs.skipped);
    }

    @Test void blockedAckAndOverloadRejectWithoutWorker() {
        jobs.offer(first, null, key(0), 1, 0);
        admit(1);
        assertFalse(jobs.flush((s,p) -> false));
        admit(1);
        jobs.expireWaiting(150_000_000L, false);
        assertTrue(jobs.flush(true, (s,p) -> p.status() == TerrainRegionS2CPayload.REJECTED));
        jobs.offer(first, null, key(0), 2, 0);
        jobs.expireWaiting(1, true);
        assertTrue(jobs.flush(true, (s,p) -> p.status() == TerrainRegionS2CPayload.REJECTED));
        assertEquals(0, jobs.active());
    }

    @Test void rejectedExecutorDoesNotChargeSlotOrPoisonRetry() {
        jobs.offer(first, null, key(0), 1, 0);
        admit(1);
        assertTrue(ack());
        jobs.start(1, s -> { throw new RejectedExecutionException(); });
        assertEquals(0, jobs.active());
        jobs.offer(new Handle(b, 2), null, key(0), 2, 1);
        assertTrue(jobs.flush(true, (s,p) -> p.id() == 1));
        admit(1);
        assertTrue(ack());
    }

    @Test void fairAdmissionAndBoundedOverrunReplies() {
        assertEquals(0, TerrainHintService.regionShare(1, true, true));
        assertEquals(1, TerrainHintService.regionShare(1, true, false));
        assertEquals(2, TerrainHintService.regionShare(4, true, false));
        assertEquals(4, TerrainHintService.regionShare(4, false, false));
        for (int i = 1; i <= 10; i++) jobs.offer(new Handle(a, i), null, key(64*i), 1, 0);
        jobs.offer(new Handle(b, 11), null, key(0), 1, 0);
        admit(2);
        assertTrue(jobs.flush(true, (s,p) -> p.id() == 3));
        assertTrue(jobs.flush(true, (s,p) -> p.id() == 4));
        assertFalse(jobs.flush(true, (s,p) -> true));
        assertTrue(ack()); assertTrue(ack()); assertFalse(ack());
        var owners = new HashSet<UUID>();
        jobs.start(2, s -> { owners.add(s.handle.player()); return new CompletableFuture<>(); });
        assertEquals(2, owners.size());
        assertEquals(2, jobs.active());
    }

    @Test void adjacentHaloAndPartialCancellationKeepExactRowOrder() throws Exception {
        jobs.bind(world, 1, random, generator);
        var noise = jobs.noise();
        var work = new Job(key(-64));
        var calls = new AtomicInteger();
        assertNull(noise.compute(work, deadline(), (x,z) -> {
            if (calls.incrementAndGet() == 35) work.cancelled = true;
            return point(x,z);
        }));
        assertEquals(35, calls.get());
        assertNotNull(noise.compute(new Job(key(-64)), deadline(), TerrainRegionCostTest::point));
        assertTrue(noise.reused.sum() >= 30);
        long before = noise.reused.sum();
        var grid = noise.compute(new Job(key(0)), deadline(), TerrainRegionCostTest::point).unpack();
        assertTrue(noise.reused.sum() - before >= 18);
        for (int i = 0; i < 100; i++) assertEquals(point((i%10-1)*8, (i/10-1)*8), grid.get(i));
        assertNull(noise.compute(new Job(key(0)), System.nanoTime(), (x,z) -> fail()));
    }

    @Test void oneWorkerRotatesAndCancelledWorkerKeepsItsSlot() {
        jobs.offer(first, null, key(0), 1, 0);
        jobs.offer(new Handle(a, 2), null, key(64), 1, 0);
        jobs.offer(new Handle(b, 3), null, key(128), 1, 0);
        admit(1); assertTrue(ack());
        var running = new CompletableFuture<TerrainRegionS2CPayload>();
        jobs.start(1, s -> running);
        jobs.cancel(first, null);
        admit(1);
        assertFalse(ack());
        running.complete(null);
        jobs.harvest();
        admit(1);
        assertTrue(jobs.flush((s,p) -> s.handle.player().equals(b) && p.status() == TerrainRegionS2CPayload.ACCEPTED));
    }

    @Test void largeGridReusesSmallGridAndChecksLastSampleCancellation() throws Exception {
        jobs.bind(world, 1, random, generator);
        var noise = jobs.noise();
        assertNotNull(noise.compute(new Job(key(0)), deadline(), TerrainRegionCostTest::point));
        var large = new Job(new Key(world, 0, 0, 4, 16));
        var points = noise.compute(large, deadline(), TerrainRegionCostTest::point).unpack();
        assertTrue(noise.reused.sum() >= 75);
        assertEquals(324, points.size());
        for (int i = 0; i < 324; i++) assertEquals(point((i%18-1)*4, (i/18-1)*4), points.get(i));
        var last = new Job(key(-512));
        assertNull(noise.compute(last, deadline(), (x,z) -> {
            if (x == -448 && z == 64) last.cancelled = true;
            return point(x,z);
        }));
        assertTrue(last.cancelled);
    }

    @Test void seedWorldGeneratorAndRandomRotateTogetherEvenWithLateWriter() {
        jobs.bind(world, 1, random, generator);
        var old = jobs.noise();
        jobs.offer(first, null, key(0), 1, 0);
        admit(1); assertTrue(ack());
        jobs.start(1, s -> CompletableFuture.completedFuture(old.compute(s.job, deadline(), TerrainRegionCostTest::point)));
        jobs.harvest();
        jobs.bind(world, 1, random, generator);
        assertSame(old, jobs.noise());
        jobs.bind(world, 2, random, generator);
        assertNotSame(old, jobs.noise());
        jobs.offer(first, null, key(0), 2, 0);
        assertEquals(0, jobs.hits);
        old.compute(new Job(key(0)), deadline(), TerrainRegionCostTest::point);
        assertNull(jobs.noise().compute(new Job(key(0)), deadline(), (x,z) -> null));
        assertEquals(0, jobs.noise().reused.sum());
        assertFalse(jobs.matches(new Object(), 2, random, generator));
        assertFalse(jobs.matches(world, 2, new Object(), generator));
        assertFalse(jobs.matches(world, 2, random, new Object()));
        jobs.reset();
        assertNull(jobs.noise());
    }

    @Test void batchesCanPrimeRegionsAndRetainAnAlignedParentGrid() {
        assertNull(jobs.batchNoise(world, 10L, random, null));
        var epoch = jobs.batchNoise(world, 10L, random, generator);
        var batch = epoch.share(TerrainRegionCostTest::point);
        for (int z = -48; z < 48; z++) for (int x = -48; x < 48; x++)
            batch.at(x * 8, z * 8);
        jobs.bind(world, 10L, random, generator);
        assertSame(epoch, jobs.noise());
        for (int z = -48; z < 48; z++) for (int x = -48; x < 48; x++)
            assertEquals(point(x * 8, z * 8), batch.at(x * 8, z * 8));
        assertTrue(epoch.reused.sum() > 9000);
        assertNotSame(epoch, jobs.batchNoise(world, 11L, random, generator));
        assertNull(jobs.noise().share((x,z) -> null).at(0, 0));
    }

    @Test void sharedNoiseRetainsExactCoordinatesAndRetriesMissingValues() {
        var epoch = new TerrainRegionNoise(world, 10L, random, generator);
        assertFalse(epoch.matches(world, 11L, random, generator));
        assertFalse(epoch.matches(new Object(), 10L, random, generator));
        assertFalse(epoch.matches(world, 10L, random, new Object()));
        assertNull(epoch.share((x,z) -> null).at(-32, 64));
        var firstPoint = epoch.share(TerrainRegionCostTest::point).at(-32, 64);
        assertSame(firstPoint, epoch.share((x,z) -> fail()).at(-32, 64));
        var other = new TerrainRegionNoise(world, 11L, random, generator);
        assertNull(other.share((x,z) -> null).at(-32, 64));
        var reused = epoch.share(TerrainRegionCostTest::point);
        for (int i = -10000; i <= 10000; i++) assertEquals(point(i, i * 32), reused.at(i, i * 32));
    }
}
