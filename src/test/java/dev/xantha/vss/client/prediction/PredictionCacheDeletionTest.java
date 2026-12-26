package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.nio.file.ExtendedOpenOption;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/** Records from before an edit stay unreadable when they could not be deleted, also for the next process. */
class PredictionCacheDeletionTest {
    @TempDir Path directory;
    private Path root;
    private int processes;

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    @BeforeEach void saved() throws Exception {
        root = directory.resolve("process-0");
        try (var cache = new PredictionDiskCache(root, 77)) {
            assertTrue(save(cache, 0, 8));
            assertTrue(save(cache, 1, 8));
        } finally { PredictionCacheTestFiles.awaitBackgroundClose(); }
    }

    @AfterEach void close() throws Exception { PredictionCacheTestFiles.awaitBackgroundClose(); }

    @Test void theNextProcessDoesNotReadWhatCouldNotBeDeleted() throws Exception {
        Path log = Files.createDirectory(root.resolve(PredictionVoxelStorage.FILE_NAME + "-wal")); // SQLite cannot write.
        try (var cache = new PredictionDiskCache(root, 77)) {
            edit(cache, 0);
            assertEquals(0, axis(cache, 0));
        } finally { PredictionCacheTestFiles.awaitBackgroundClose(); }
        Files.delete(log);
        try (var store = new PredictionVoxelStorage(nextProcess())) {
            assertNotNull(store.payload(PredictionDiskCache.Key.voxels(0, 0, 1)), "the deletion must have failed");
        }
        try (var cache = new PredictionDiskCache(nextProcess(), 77)) {
            assertEquals(0, axis(cache, 0));
            assertEquals(8, axis(cache, 1), "other records stay in use");
            cache.flush();
            assertTrue(save(cache, 0, 16), "the old record is gone now");
        } finally { PredictionCacheTestFiles.awaitBackgroundClose(); }
        try (var cache = new PredictionDiskCache(nextProcess(), 77)) {
            assertEquals(16, axis(cache, 0), "a finished deletion must not take the new record as well");
        }
    }

    @Test void aProcessKilledBeforeTheDeletionLeavesNoOldRecord() throws Exception {
        try (var cache = new PredictionDiskCache(root, 77)) {
            var field = PredictionRegionStorage.class.getDeclaredField("lifecycle");
            field.setAccessible(true);
            var lock = (ReentrantReadWriteLock) field.get(PredictionCacheTestFiles.storage(cache));
            Path killed;
            lock.writeLock().lock();
            try {
                cache.invalidate(List.of(PredictionDiskCache.Key.terrain(0, 0, 1)));
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!lock.hasQueuedThreads() && System.nanoTime() < until) Thread.sleep(1);
                assertTrue(lock.hasQueuedThreads(), "the deletion must be under way");
                killed = nextProcess();
            } finally { lock.writeLock().unlock(); }
            try (var next = new PredictionDiskCache(killed, 77)) {
                assertEquals(0, axis(next, 0));
                assertEquals(8, axis(next, 1));
            }
        }
    }

    @Test void aRegionFileThatCouldNotBeChangedIsNotReadEither() throws Exception {
        var plants = PredictionDiskCache.Key.surface(0, 0, 3);
        Path region;
        try (var cache = new PredictionDiskCache(root, 77); var lease = cache.lease(plants)) {
            assertTrue(cache.writeSurface(lease, Map.of()));
            region = PredictionCacheTestFiles.storage(cache).path(plants);
        } finally { PredictionCacheTestFiles.awaitBackgroundClose(); }
        assertTrue(region.toFile().setReadOnly());
        try (var cache = new PredictionDiskCache(root, 77)) {
            cache.invalidateChunk(0, 0);
            cache.flush();
        } finally {
            PredictionCacheTestFiles.awaitBackgroundClose();
            assertTrue(region.toFile().setWritable(true));
        }
        try (var cache = new PredictionDiskCache(nextProcess(), 77)) {
            try (var lease = cache.lease(plants)) { assertNull(cache.readSurface(lease)); }
            cache.flush();
            try (var lease = cache.lease(plants)) { assertTrue(cache.writeSurface(lease, Map.of())); }
        }
    }

    @Test void whatCanNeitherBeDeletedNorNotedGivesUpTheDatabase() throws Exception {
        Path journal = Files.createDirectory(root.resolve(PredictionDeletionJournal.FILE_NAME));
        Path log = Files.createDirectory(root.resolve(PredictionVoxelStorage.FILE_NAME + "-wal"));
        try (var cache = new PredictionDiskCache(root, 77)) {
            edit(cache, 0);
        } finally { PredictionCacheTestFiles.awaitBackgroundClose(); }
        Files.delete(journal);
        Files.delete(log);
        try (var cache = new PredictionDiskCache(nextProcess(), 77)) {
            assertEquals(0, axis(cache, 0));
            assertTrue(save(cache, 0, 16));
            assertEquals(16, axis(cache, 0));
        }
    }

    @Test @EnabledOnOs(OS.WINDOWS) // Elsewhere no program can keep others from reading.
    void aJournalThatIsHeldForAMomentDoesNotDisableTheCacheForTheSession() throws Exception {
        Path log = Files.createDirectory(root.resolve(PredictionVoxelStorage.FILE_NAME + "-wal"));
        try (var cache = new PredictionDiskCache(root, 77)) { edit(cache, 0); }
        finally { PredictionCacheTestFiles.awaitBackgroundClose(); }
        Files.delete(log);
        Path next = nextProcess();
        var held = FileChannel.open(next.resolve(PredictionDeletionJournal.FILE_NAME), StandardOpenOption.READ,
                ExtendedOpenOption.NOSHARE_READ, ExtendedOpenOption.NOSHARE_WRITE);
        try (held; var cache = new PredictionDiskCache(next, 77)) {
            cache.flush();
            assertEquals(0, axis(cache, 0));
            assertEquals(0, axis(cache, 1), "without the list no record is known to be good");
            held.close();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (axis(cache, 1) == 0 && System.nanoTime() < until) Thread.sleep(50);
            assertEquals(8, axis(cache, 1), "no new edit is needed for that");
            assertEquals(0, axis(cache, 0), "the list counts once it can be read");
        }
    }

    @Test void aDamagedJournalIsReportedAndAnUnusedOneIsNot() throws Exception {
        Path file = root.resolve(PredictionDeletionJournal.FILE_NAME);
        try (var logger = org.mockito.Mockito.mockStatic(dev.xantha.vss.common.VSSLogger.class)) {
            for (int size : new int[]{0, 100, 2 * 1024 * 1024}) {
                Files.write(file, new byte[size]);
                try (var journal = new PredictionDeletionJournal(root)) { assertEquals(List.of(), journal.load()); }
            }
            logger.verifyNoInteractions();
            Files.delete(file);
            try (var journal = new PredictionDeletionJournal(root)) {
                journal.load();
                journal.store(List.of(PredictionDiskCache.Key.voxels(1, 2, 0)), true);
                journal.store(List.of(PredictionDiskCache.Key.voxels(1, 2, 1)), true);
            }
            byte[] damaged = Files.readAllBytes(file);
            for (int half : new int[]{0, damaged.length / 2}) damaged[half + 30] ^= 0x5a;
            Files.write(file, damaged);
            try (var journal = new PredictionDeletionJournal(root)) { assertEquals(List.of(), journal.load()); }
            logger.verify(() -> dev.xantha.vss.common.VSSLogger.warn(org.mockito.ArgumentMatchers.contains("damaged")));
        }
    }

    @Test void theJournalIsOverwrittenInPlaceAndSurvivesAnInterruptedStore() throws Exception {
        var first = List.of(PredictionDiskCache.Key.voxels(-3, 7, 1));
        var second = List.of(PredictionDiskCache.Key.voxels(-3, 7, 1), PredictionDiskCache.Key.surface(2, -5, 3));
        Path file = root.resolve(PredictionDeletionJournal.FILE_NAME);
        Files.deleteIfExists(file);
        try (var journal = new PredictionDeletionJournal(root)) {
            assertEquals(List.of(), journal.load());
            journal.store(List.of(), false);
            assertFalse(Files.exists(file), "nothing to note, nothing to create");
            journal.store(first, true);
            long size = Files.size(file);
            journal.store(second, false);
            assertEquals(size, Files.size(file), "a full disk has room for every later store");
            assertThrows(java.io.IOException.class, () -> journal.store(java.util.stream.IntStream.rangeClosed(0,
                    PredictionDeletionJournal.MAX_KEYS).mapToObj(x -> PredictionDiskCache.Key.voxels(x, 0, 0)).toList(), false));
        }
        try (var journal = new PredictionDeletionJournal(root)) { assertEquals(second, journal.load()); }
        // The second store went to the other half of the file.
        try (var bytes = new java.io.RandomAccessFile(file.toFile(), "rw")) {
            for (long half : new long[]{0, bytes.length() / 2}) {
                bytes.seek(half + 4);
                if (bytes.readInt() != second.size()) continue;
                bytes.seek(half + 30);
                bytes.write(0x5a);
            }
        }
        try (var journal = new PredictionDeletionJournal(root)) { assertEquals(first, journal.load()); }
    }

    /** The folder as a process started now would find it. */
    private Path nextProcess() throws Exception {
        Path next = directory.resolve("process-" + ++processes);
        try (var files = Files.walk(root)) {
            for (Path file : files.toList()) {
                // SQLite rebuilds its shared memory from the log.
                if (!file.toString().endsWith("-shm")) Files.copy(file, next.resolve(root.relativize(file).toString()));
            }
        }
        return root = next;
    }

    private static void edit(PredictionDiskCache cache, int x) {
        cache.invalidate(List.of(PredictionDiskCache.Key.terrain(x, 0, 1)));
        cache.flush();
    }

    private static boolean save(PredictionDiskCache cache, int x, int axis) throws Exception {
        var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, x, 0, 1);
        try (var lease = cache.lease(PredictionDiskCache.Key.voxels(x, 0, 1))) {
            return cache.writeVoxelsLater(lease, PredictionVoxelCacheTest.tile(key, axis, true), 3, new byte[32])
                    .get(10, TimeUnit.SECONDS);
        }
    }

    private static int axis(PredictionDiskCache cache, int x) {
        var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, x, 0, 1);
        try (var lease = cache.lease(PredictionDiskCache.Key.voxels(x, 0, 1))) {
            var restored = cache.readVoxels(lease, key, 3, new byte[32]);
            return restored == null ? 0 : restored.voxels().axis();
        }
    }
}
