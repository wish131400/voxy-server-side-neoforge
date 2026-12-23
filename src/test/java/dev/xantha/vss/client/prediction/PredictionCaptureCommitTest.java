package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionEditedTerrainTest.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.api.VoxelColumnData;
import dev.xantha.vss.client.prediction.PredictionDeferredCacheWriteTest.DiskGate;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.common.PositionUtil;
import dev.xantha.vss.config.VSSClientConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** One commit stores the columns of a capture drain: each of them whole or not at all, and without a CPU seat. */
class PredictionCaptureCommitTest {
    @TempDir Path directory;
    private int distance;

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }
    @BeforeEach void configure() {
        distance = VSSClientConfig.CONFIG.predictionDistanceBlocks;
        VSSClientConfig.CONFIG.predictionDistanceBlocks = 4096;
    }
    @AfterEach void restore() throws Exception {
        VSSClientConfig.CONFIG.predictionDistanceBlocks = distance;
        PredictionCacheTestFiles.awaitBackgroundClose();
    }

    @Test void aColumnThatMissesAMipIsNotStoredAsComplete() throws Exception {
        try (var disk = new PredictionDiskCache(directory, 77)) {
            var store = new PredictionCapturedTerrain(disk);
            var blocked = block(disk, 0, 0, 7);
            assertThrows(IllegalStateException.class, () -> store.put(1, 1, ground(1, 1)));
            assertNull(store.exact(24, 24));
            assertNull(new PredictionCapturedTerrain(disk).exact(24, 24), "a stored leaf passes for a complete column");

            Files.delete(blocked);
            assertTrue(store.put(1, 1, ground(1, 1)), "the tiles have not heard of the column yet");
            assertStored(disk, expected(new int[]{1, 1}), new int[]{1, 1});
        }
    }

    @Test void theWaitForTheDiskHoldsNoCpuSeat() throws Exception {
        var cpu = new PredictionCpuBudget(() -> 1, System::nanoTime);
        try (var disk = new PredictionDiskCache(directory, 77); var manager = manager(disk, cpu)) {
            Set<Long> pending = field(manager, "pendingCaptures");
            try (var gate = new DiskGate()) {
                assertTrue(manager.captureExactColumn(1, 1, craterData()));
                awaitCommit();
                try (var seat = cpu.tryAcquire(true)) {
                    assertNotNull(seat, "a build can run while the capture waits for the disk");
                }
                assertEquals(Set.of(pack(1, 1)), pending, "the capture itself is not finished");
            }
            awaitCaptures(manager);
            PredictionCapturedTerrain real = field(manager, "capturedTerrain");
            assertEquals(56, real.exact(24, 24).surfaceY());
        }
    }

    @Test void theColumnsOfADrainWriteTheirSharedMipsOnce() throws Exception {
        int[][] columns = {{0, 0}, {1, 0}, {0, 1}, {1, 1}};
        try (var disk = new PredictionDiskCache(directory, 77); var manager = manager(disk, cpu())) {
            offerTogether(manager, columns);
            awaitCaptures(manager);
            LongAdder writes = field(disk, "writes");
            assertEquals(columns.length + PredictionCapturedTerrain.LEVELS, writes.sum());
        }
        try (var disk = new PredictionDiskCache(directory, 77)) { assertStored(disk, expected(columns), columns); }
    }

    @Test void groundOfASupersededCaptureStillReachesTheTiles() throws Exception {
        try (var disk = new PredictionDiskCache(directory, 77); var manager = manager(disk, cpu())) {
            var tile = new PredictionTileKey(Level.OVERWORLD, 0, 0, 0);
            Set<PredictionTileKey> pending = field(manager, "pending"); pending.add(tile);
            try (var gate = new DiskGate()) {
                assertTrue(manager.captureExactColumn(1, 1, craterData()));
                awaitCommit();
                assertTrue(manager.captureExactColumn(1, 1, craterData()), "the same ground is offered again");
            }
            awaitCaptures(manager);
            Map<PredictionTileKey, Long> epochs = field(manager, "captureEpochs");
            assertEquals(1L, epochs.get(tile), "the second capture finds its ground stored, but no tile knows it");
        }
    }

    @Test void closingBeforeTheTilesHearOfStoredGroundRevokesTheirRecords() throws Exception {
        var tile = PredictionDiskCache.Key.terrain(0, 0, 0);
        try (var disk = new PredictionDiskCache(directory, 77); var manager = manager(disk, cpu())) {
            try (var lease = disk.lease(tile)) { assertTrue(disk.writeTerrain(lease, new ClientColumnSample[]{sample(70)})); }
            try (var gate = new DiskGate()) {
                assertTrue(manager.captureExactColumn(1, 1, craterData()));
                awaitCommit();
                synchronized (manager) {
                    gate.release();
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (new PredictionCapturedTerrain(disk).exact(24, 24) == null && System.nanoTime() < deadline) Thread.sleep(2);
                    manager.close(); // The drain waits for this monitor to publish the column.
                }
            }
        }
        try (var disk = new PredictionDiskCache(directory, 77); var lease = disk.lease(tile)) {
            assertEquals(56, new PredictionCapturedTerrain(disk).exact(24, 24).surfaceY());
            assertNull(disk.readTerrain(lease, 1), "the stored tile was built without the stored ground");
        }
    }

    @Test void aColumnThatCannotBeStoredDoesNotHoldUpTheOthersOfItsDrain() throws Exception {
        try (var disk = new PredictionDiskCache(directory, 77); var manager = manager(disk, cpu())) {
            var blocked = block(disk, 40, 1, 0);
            offerTogether(manager, new int[]{1, 1}, new int[]{40, 1});
            Map<Long, VoxelColumnData> queued = field(manager, "latestCaptures");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (queued(manager, queued, 1, 1) && System.nanoTime() < deadline) { manager.serviceCaptures(); Thread.sleep(5); }
            assertFalse(queued(manager, queued, 1, 1));
            PredictionCapturedTerrain real = field(manager, "capturedTerrain");
            assertEquals(56, real.exact(24, 24).surfaceY());
            assertTrue(queued(manager, queued, 40, 1), "the failed column is kept for another try");
            assertNull(real.exact(40 * 16 + 8, 24));

            Files.delete(blocked);
            awaitCaptures(manager);
            assertEquals(56, real.exact(40 * 16 + 8, 24).surfaceY());
        }
    }

    @Test void closingBeforeTheCommitKeepsTheStoredMipsAsTheyWere() throws Exception {
        try (var disk = new PredictionDiskCache(directory, 77); var manager = manager(disk, cpu())) {
            assertTrue(manager.captureExactColumn(0, 0, craterData()));
            awaitCaptures(manager);
            try (var gate = new DiskGate()) {
                offerTogether(manager, new int[]{1, 0}, new int[]{1, 1});
                awaitCommit();
                manager.close();
            }
        }
        try (var disk = new PredictionDiskCache(directory, 77)) {
            assertStored(disk, expected(new int[]{0, 0}), new int[]{0, 0}, new int[]{1, 0}, new int[]{1, 1});
        }
    }

    /** A directory in place of a region file: this one region cannot be written. */
    private static Path block(PredictionDiskCache disk, int x, int z, int level) throws Exception {
        return Files.createDirectories(PredictionCacheTestFiles.storage(disk).path(new PredictionDiskCache.Key(3, x, z, level)));
    }

    /** Keeps the only worker busy until every column is queued, so that one drain finds them all. */
    private static void offerTogether(PredictionTileManager manager, int[]... columns) throws Exception {
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        ThreadPoolExecutor workers = field(manager, "executor");
        assertEquals(1, workers.getCorePoolSize());
        workers.execute(new PredictionTileManager.PredictionTask(null, Integer.MIN_VALUE, 0D, () -> {
            entered.countDown();
            try { release.await(10, TimeUnit.SECONDS); }
            catch (InterruptedException failure) { Thread.currentThread().interrupt(); }
        }));
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            for (int[] column : columns) assertTrue(manager.captureExactColumn(column[0], column[1], craterData()));
        } finally { release.countDown(); }
    }

    /** The disk gate runs; the next task in its queue is the commit of the drain. */
    private static void awaitCommit() throws Exception {
        var commits = PredictionDiskCache.class.getDeclaredField("COMMITS");
        commits.setAccessible(true);
        var queue = ((ThreadPoolExecutor) commits.get(null)).getQueue();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (queue.isEmpty() && System.nanoTime() < deadline) Thread.sleep(2);
        assertFalse(queue.isEmpty(), "the drain did not reach the disk");
    }

    private static boolean queued(PredictionTileManager manager, Map<Long, VoxelColumnData> queue, int x, int z) {
        synchronized (manager) { return queue.containsKey(pack(x, z)); }
    }

    private static ClientColumnSample[] ground(int x, int z) {
        return ClientCaptureExtractor.extractAll(x, z, craterData(), sampler(new AtomicInteger()));
    }

    /** The same ground without a disk, one column after the other. */
    private static PredictionCapturedTerrain expected(int[]... columns) {
        var terrain = new PredictionCapturedTerrain(null);
        for (int[] column : columns) terrain.put(column[0], column[1], ground(column[0], column[1]));
        return terrain;
    }

    /** Compares what a new session reads, from single columns up to the coarsest mip. */
    private static void assertStored(PredictionDiskCache disk, PredictionCapturedTerrain expected, int[]... columns) {
        var stored = new PredictionCapturedTerrain(disk);
        for (int[] column : columns) for (int step = 1; step <= 16 << PredictionCapturedTerrain.LEVELS; step <<= 1) {
            int x = Math.floorDiv(column[0] * 16 + 8, step) * step, z = Math.floorDiv(column[1] * 16 + 8, step) * step;
            assertEquals(expected.sample(x, z, step, sample(70)), stored.sample(x, z, step, sample(70)), "step " + step);
        }
    }

    private static long pack(int x, int z) { return PositionUtil.packPosition(x, z); }
    private static PredictionCpuBudget cpu() { return new PredictionCpuBudget(() -> 1, System::nanoTime); }
    private static PredictionTileManager manager(PredictionDiskCache disk, PredictionCpuBudget cpu) {
        return new PredictionTileManager(Level.OVERWORLD, sampler(new AtomicInteger()),
                new PredictionMemoryBudget(256L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1), disk, cpu);
    }
}
