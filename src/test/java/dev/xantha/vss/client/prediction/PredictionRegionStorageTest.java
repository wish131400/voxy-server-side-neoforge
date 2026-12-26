package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import com.sun.nio.file.ExtendedOpenOption;
import java.io.*;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.zip.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class PredictionRegionStorageTest {
    @TempDir Path root;

    private static final long MIB = 1L << 20;

    @Test void compactionCatchesUpWritesAndDeletesDuringCopy() throws Exception {
        var updated = PredictionDiskCache.Key.terrain(0, 0, 0);
        var removed = PredictionDiskCache.Key.terrain(1, 0, 0);
        var unchanged = PredictionDiskCache.Key.terrain(2, 0, 0);
        var added = PredictionDiskCache.Key.terrain(3, 0, 0);
        byte[] initial = payload(11, 4096);
        byte[] latest = payload(12, 2048);
        byte[] other = payload(13, 1024);
        var worker = Executors.newSingleThreadExecutor();
        try (var store = new PredictionRegionStorage(root)) {
            write(store, updated, initial);
            write(store, removed, initial);
            write(store, unchanged, other);
            Path region = store.path(updated);
            queueCompaction(store, region);
            var copying = new CompletableFuture<Path>();
            var resume = new CountDownLatch(1);
            var publication = worker.submit(() -> store.compactOne(
                    () -> pauseCopy(region, copying, resume, true), false));
            try {
                copying.get(5, TimeUnit.SECONDS);
                write(store, updated, latest);
                store.delete(removed);
                write(store, added, other);
                assertEquals(0, store.compactionStats().regions());
            } finally {
                resume.countDown();
            }
            assertTrue(publication.get(5, TimeUnit.SECONDS));
            assertEquals(1, store.compactionStats().regions());
            assertArrayEquals(latest, store.read(updated).bytes());
            assertNull(store.read(removed));
            assertArrayEquals(other, store.read(unchanged).bytes());
            assertArrayEquals(other, store.read(added).bytes());
            Files.createDirectories(store.legacy(removed).getParent());
            Files.write(store.legacy(removed), initial);
        } finally {
            worker.shutdownNow();
        }
        try (var reopened = new PredictionRegionStorage(root)) {
            assertArrayEquals(latest, reopened.read(updated).bytes());
            assertNull(reopened.read(removed), "the copied tombstone still shadows legacy data");
        }
    }

    @Test void failedRegionBacksOffWithoutStarvingOtherCandidates() throws Exception {
        var bad = PredictionDiskCache.Key.terrain(0, 0, 0);
        var healthy = PredictionDiskCache.Key.terrain(32, 0, 0);
        byte[] bytes = payload(14, 4096);
        var now = new AtomicLong();
        try (var store = new PredictionRegionStorage(root, false, now::get)) {
            write(store, bad, bytes);
            write(store, healthy, bytes);
            Path badRegion = store.path(bad), healthyRegion = store.path(healthy);
            store.close();
            try (var damaged = new RandomAccessFile(badRegion.toFile(), "rw");
                 var good = new RandomAccessFile(healthyRegion.toFile(), "rw")) {
                damaged.setLength(damaged.length() + 9 * MIB);
                good.setLength(good.length() + 8 * MIB);
            }
            store.discoverMaintenance();
            long badSize = Files.size(badRegion);
            try (var file = new RandomAccessFile(badRegion.toFile(), "rw")) { file.writeInt(0); }

            var failures = new ArrayList<Exception>();
            assertTrue(store.compactOne(() -> true, true, failure -> {
                assertTrue(failures.isEmpty(), "the failed region must yield to the healthy one");
                failures.add(failure);
            }));
            assertEquals(1, failures.size());
            assertInstanceOf(IOException.class, failures.getFirst());
            assertEquals(1, store.compactionStats().regions());
            assertEquals(PredictionRegionStorage.DATA_START + bytes.length, Files.size(healthyRegion));
            assertArrayEquals(bytes, store.read(healthy).bytes());

            long retry = PredictionRegionStorage.MAINTENANCE_BACKOFF_NANOS;
            for (long before : List.of(0L, retry / 2, retry - 1)) {
                now.set(before);
                assertFalse(store.hasActiveMaintenance());
                assertTrue(store.compactOne(() -> true, true, failure -> fail("retried before the deadline", failure)));
            }
            now.set(retry);
            assertTrue(store.hasActiveMaintenance());
            assertTrue(store.compactOne(() -> true, true, failures::add));
            assertEquals(2, failures.size(), "retry when the deadline expires");
            assertEquals(1, store.compactionStats().regions());
            assertEquals(badSize, Files.size(badRegion));
            try (var file = new RandomAccessFile(badRegion.toFile(), "r")) {
                assertEquals(0, file.readInt(), "maintenance must not repair the corrupt source");
            }
        }
    }

    @Test @EnabledOnOs(OS.WINDOWS)
    void unreadableColdIndexBacksOffWithoutStarvingOtherCandidates() throws Exception {
        var locked = PredictionDiskCache.Key.terrain(0, 0, 0);
        var healthy = PredictionDiskCache.Key.terrain(32, 0, 0);
        byte[] bytes = payload(21, 4096);
        var now = new AtomicLong();
        var failures = new ArrayList<Exception>();
        try (var store = new PredictionRegionStorage(root, false, now::get)) {
            write(store, locked, bytes);
            write(store, healthy, bytes);
            Path lockedRegion = store.path(locked), healthyRegion = store.path(healthy);
            store.close();
            try (var busy = new RandomAccessFile(lockedRegion.toFile(), "rw");
                 var good = new RandomAccessFile(healthyRegion.toFile(), "rw")) {
                busy.setLength(busy.length() + 9 * MIB);
                good.setLength(good.length() + 8 * MIB);
            }
            long retry = PredictionRegionStorage.MAINTENANCE_BACKOFF_NANOS;
            try (var blocked = FileChannel.open(lockedRegion, StandardOpenOption.READ, ExtendedOpenOption.NOSHARE_READ)) {
                store.discoverMaintenance(() -> true, failures::add);
                assertEquals(1, failures.size());
                store.inspectColdMaintenance(() -> true, failures::add);
                assertEquals(1, failures.size(), "the index must respect the retry deadline");
                assertTrue(store.compactOne(() -> true, true, failures::add));
                assertEquals(1, store.compactionStats().regions());
                assertEquals(PredictionRegionStorage.DATA_START + bytes.length, Files.size(healthyRegion));
                now.set(retry);
                store.inspectColdMaintenance(() -> true, failures::add);
                assertEquals(2, failures.size());
            }
            now.set(3 * retry - 1);
            store.inspectColdMaintenance(() -> true, failures::add);
            assertFalse(store.hasActiveMaintenance());
            now.incrementAndGet();
            store.inspectColdMaintenance(() -> true, failures::add);
            assertTrue(store.hasActiveMaintenance());
            assertTrue(store.compactOne(() -> true, true, failures::add));
            assertEquals(2, store.compactionStats().regions());
            assertArrayEquals(bytes, store.read(locked).bytes());
            assertArrayEquals(bytes, store.read(healthy).bytes());
            assertEquals(2, failures.size());
        }
    }

    @Test void pinnedReaderDefersPublicationWithoutBlockingProbesOrWrites() throws Exception {
        var key = PredictionDiskCache.Key.terrain(0, 0, 0);
        var added = PredictionDiskCache.Key.terrain(1, 0, 0);
        byte[] bytes = payload(15, 4096), latest = payload(16, 2048);
        var now = new AtomicLong();
        var pauseRetry = new AtomicBoolean();
        var retryReached = new CountDownLatch(1);
        var resumeRetry = new CountDownLatch(1);
        var copying = new CompletableFuture<Path>();
        var resumeCopy = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(3);
        try (var store = new PredictionRegionStorage(root, false, () -> {
            if (pauseRetry.getAndSet(false)) {
                retryReached.countDown();
                try { resumeRetry.await(); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            }
            return now.get();
        })) {
            write(store, key, bytes);
            Path region = store.path(key);
            queueCompaction(store, region);
            byte[] header = store.header(key);
            var publication = workers.submit(() -> store.compactOne(
                    () -> pauseCopy(region, copying, resumeCopy, true), false));
            try {
                copying.get(5, TimeUnit.SECONDS);
                try (var pin = PinnedRegion.open(store, region)) {
                    pauseRetry.set(true);
                    resumeCopy.countDown();
                    try {
                        assertTrue(retryReached.await(5, TimeUnit.SECONDS), "publication encountered the pinned reader");
                        var finished = new CountDownLatch(2);
                        var probe = workers.submit(() -> {
                            try { return store.headers(List.of(key)).get(key); }
                            finally { finished.countDown(); }
                        });
                        var writer = workers.submit(() -> {
                            try { write(store, added, latest); return null; }
                            finally { finished.countDown(); }
                        });
                        assertTrue(finished.await(5, TimeUnit.SECONDS),
                                "the same-region probe and write must finish before the reader releases its pin");
                        assertArrayEquals(header, probe.get());
                        writer.get();
                        assertEquals(0, store.compactionStats().regions());
                        var copy = ByteBuffer.allocate(bytes.length);
                        while (copy.hasRemaining())
                            assertTrue(pin.channel().read(copy, PredictionRegionStorage.DATA_START + copy.position()) > 0);
                        assertArrayEquals(bytes, copy.array());
                    } finally { resumeRetry.countDown(); }
                    assertTrue(publication.get(5, TimeUnit.SECONDS));
                    assertNull(compactionStaging(region, false));
                    assertTrue(store.compactOne(() -> true, false));
                    assertEquals(0, store.compactionStats().regions());
                }
                now.set(PredictionRegionStorage.MAINTENANCE_BACKOFF_NANOS);
                assertTrue(store.compactOne(() -> true, false));
                assertEquals(1, store.compactionStats().regions());
                assertArrayEquals(bytes, store.read(key).bytes());
                assertArrayEquals(latest, store.read(added).bytes());
            } finally {
                resumeCopy.countDown();
                resumeRetry.countDown();
            }
        } finally {
            workers.shutdownNow();
        }
    }

    @Test void closeCancelsCopyAndReleasesTheRegion() throws Exception {
        var key = PredictionDiskCache.Key.terrain(0, 0, 0);
        byte[] bytes = payload(16, 2048);
        Path world = root.resolve("world");
        var workers = Executors.newFixedThreadPool(2);
        try (var store = new PredictionRegionStorage(world)) {
            write(store, key, bytes);
            Path region = store.path(key);
            queueCompaction(store, region);
            long size = Files.size(region);
            FileChannel channel;
            try (var pin = PinnedRegion.open(store, region)) {
                channel = pin.channel();
            }
            var lifecycle = (ReentrantReadWriteLock) field(PredictionRegionStorage.class, "lifecycle").get(store);
            var copying = new CompletableFuture<Path>();
            var resume = new CountDownLatch(1);
            var publication = workers.submit(() -> store.compactOne(
                    () -> pauseCopy(region, copying, resume, false), false));
            Future<?> closed;
            Path staging;
            try {
                staging = copying.get(5, TimeUnit.SECONDS);
                closed = workers.submit(() -> { store.close(); return null; });
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!lifecycle.hasQueuedThreads() && !closed.isDone() && System.nanoTime() < deadline)
                    Thread.yield();
                assertTrue(lifecycle.hasQueuedThreads(), "close must request the lifecycle lock during the copy");
            } finally {
                resume.countDown();
            }
            assertFalse(publication.get(5, TimeUnit.SECONDS));
            closed.get(5, TimeUnit.SECONDS);
            assertEquals(0, store.compactionStats().regions());
            assertFalse(Files.exists(staging));
            assertFalse(channel.isOpen());
            assertEquals(size, Files.size(region));
            Path moved = Files.move(world, root.resolve("closed"));
            try (var reopened = new PredictionRegionStorage(moved)) {
                assertArrayEquals(bytes, reopened.read(key).bytes());
            }
        } finally {
            workers.shutdownNow();
        }
    }

    @Test void discoveryRemovesOrphanedCompactionStaging() throws Exception {
        Path directory = Files.createDirectories(root.resolve("0-0"));
        Path orphan = Files.writeString(directory.resolve("region-compact-old.tmp"), "old");
        Path current = Files.writeString(directory.resolve("region-compact-current.tmp"), "current");
        Path unrelated = Files.writeString(directory.resolve("unrelated.tmp"), "unrelated");
        Files.setLastModifiedTime(orphan, FileTime.from(Instant.EPOCH));
        Files.setLastModifiedTime(current, FileTime.from(Instant.parse("2100-01-01T00:00:00Z")));
        Files.setLastModifiedTime(unrelated, FileTime.from(Instant.EPOCH));
        try (var store = new PredictionRegionStorage(root)) {
            store.discoverMaintenance();
            assertFalse(Files.exists(orphan));
            assertTrue(Files.exists(current));
            assertTrue(Files.exists(unrelated));
        }
    }

    @Test void compactionThresholdsUseWasteRelativeToLiveBytes() {
        assertFalse(new PredictionRegionStorage.Candidate(8 * MIB - 1, 4096).active());
        assertTrue(new PredictionRegionStorage.Candidate(8 * MIB, 4096).active());
        assertTrue(new PredictionRegionStorage.Candidate(8 * MIB, 8 * MIB).active());
        assertFalse(new PredictionRegionStorage.Candidate(8 * MIB, 8 * MIB + 1).active());
        assertFalse(new PredictionRegionStorage.Candidate(64 * MIB - 1, 200 * MIB).active());
        assertTrue(new PredictionRegionStorage.Candidate(64 * MIB, 200 * MIB).active());
        assertFalse(new PredictionRegionStorage.Candidate(4 * MIB - 1, 4096).idle());
        assertTrue(new PredictionRegionStorage.Candidate(4 * MIB, 16 * MIB).idle());
        assertFalse(new PredictionRegionStorage.Candidate(4 * MIB, 16 * MIB + 4).idle());
        var dense = new PredictionRegionStorage.Candidate(4 * MIB, 200 * MIB);
        assertFalse(dense.idle());
        assertFalse(dense.active());
    }

    @Test void compactionPreservesCompressedBytesAndTombstoneSlot() throws Exception {
        var live = PredictionDiskCache.Key.terrain(0, 0, 0);
        var removed = PredictionDiskCache.Key.terrain(1, 0, 0);
        byte[] bytes = payload(17, 4096);
        try (var store = new PredictionRegionStorage(root)) {
            write(store, removed, payload(18, 1024));
            write(store, live, bytes);
            store.delete(removed);
            Path region = store.path(live);
            queueCompaction(store, region);
            byte[] tombstone = indexSlot(region, 1);
            assertTrue(store.compactOne(() -> true, false));
            assertEquals(1, store.compactionStats().regions());
            assertEquals(PredictionRegionStorage.DATA_START + bytes.length, Files.size(region));
            assertArrayEquals(bytes, store.read(live).bytes());
            assertArrayEquals(tombstone, indexSlot(region, 1));
            assertNull(store.read(removed));
        }
    }

    private static void queueCompaction(PredictionRegionStorage store, Path region) throws IOException {
        store.close();
        try (var file = new RandomAccessFile(region.toFile(), "rw")) {
            file.setLength(file.length() + 4 * MIB);
        }
        store.discoverMaintenance();
        assertTrue(store.hasMaintenance());
    }

    private static byte[] indexSlot(Path region, int slot) throws IOException {
        byte[] bytes = new byte[PredictionRegionStorage.ENTRY_BYTES];
        try (var file = new RandomAccessFile(region.toFile(), "r")) {
            file.seek(PredictionRegionStorage.HEADER_BYTES + (long) slot * bytes.length);
            file.readFully(bytes);
        }
        return bytes;
    }

    private static Path compactionStaging(Path region, boolean hasPayload) throws IOException {
        try (var files = Files.newDirectoryStream(region.getParent(), "region-compact-*.tmp")) {
            for (Path path : files)
                if (!hasPayload || Files.size(path) > PredictionRegionStorage.DATA_START) return path;
        }
        return null;
    }

    private static boolean pauseCopy(Path region, CompletableFuture<Path> copying, CountDownLatch resume, boolean hasPayload) {
        if (copying.isDone()) return true;
        try {
            Path stage = compactionStaging(region, hasPayload);
            if (stage != null && copying.complete(stage)) assertTrue(resume.await(5, TimeUnit.SECONDS));
            return true;
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static Field field(Class<?> owner, String name) throws ReflectiveOperationException {
        var field = owner.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private record PinnedRegion(PredictionRegionStorage store, Object region) implements AutoCloseable {
        static PinnedRegion open(PredictionRegionStorage store, Path path) throws ReflectiveOperationException {
            var pin = PredictionRegionStorage.class.getDeclaredMethod("region", Path.class, boolean.class);
            pin.setAccessible(true);
            return new PinnedRegion(store, pin.invoke(store, path, false));
        }

        FileChannel channel() throws ReflectiveOperationException {
            return (FileChannel) field(region.getClass(), "file").get(region);
        }

        @Override public void close() throws ReflectiveOperationException {
            var release = PredictionRegionStorage.class.getDeclaredMethod("release", region.getClass());
            release.setAccessible(true);
            release.invoke(store, region);
        }
    }

    @Test void newForegroundDemandCancelsCompactionWithoutLosingData() throws Exception {
        var key = PredictionDiskCache.Key.terrain(0, 0, 0);
        byte[] bytes = payload(53, 600_000);
        try (var store = new PredictionRegionStorage(root)) {
            for (int i = 0; i < 10; i++) write(store, key, bytes);
            long before = Files.size(store.path(key));
            var checks = new java.util.concurrent.atomic.AtomicInteger();
            store.compactOne(() -> checks.incrementAndGet() < 4);
            assertEquals(before, Files.size(store.path(key)));
            assertArrayEquals(bytes, store.read(key).bytes());
            assertTrue(store.hasMaintenance(), "aborted work must remain eligible after the quiet period");
            try (var files = Files.list(store.path(key).getParent())) {
                assertTrue(files.noneMatch(p -> p.getFileName().toString().startsWith("region-compact-")));
            }
            store.compactOne();
            assertTrue(Files.size(store.path(key)) < before / 4);
            assertArrayEquals(bytes, store.read(key).bytes());
        }
    }

    @Test void activeMaintenanceReclaimsLargeOldRegionsAndKeepsTheirIndexedData() throws Exception {
        var key = PredictionDiskCache.Key.terrain(0, 0, 2);
        byte[] bytes = payload(54, 512_000);
        Path path;
        try (var store = new PredictionRegionStorage(root)) {
            write(store, key, bytes);
            path = store.path(key);
        }
        long liveSize = Files.size(path);
        try (var file = new RandomAccessFile(path.toFile(), "rw")) {
            file.setLength(liveSize + 70L * 1024 * 1024);
        }
        try (var store = new PredictionRegionStorage(root)) {
            store.discoverMaintenance();
            store.compactOne(() -> true, true);
            assertEquals(liveSize, Files.size(path));
            assertArrayEquals(bytes, store.read(key).bytes());
        }
    }

    @Test void pathReuseIsBoundedAndNeverCachesFilePresence() throws Exception {
        var key = PredictionDiskCache.Key.terrain(-1, -1, 0);
        byte[] bytes = payload(91, 128);
        try (var store = new PredictionRegionStorage(root)) {
            Path path = store.path(key);
            assertSame(path, store.path(PredictionDiskCache.Key.terrain(-32, -32, 0)));
            assertNull(store.read(key));
            Path legacy = store.legacy(key);
            Files.createDirectories(legacy.getParent());
            Files.write(legacy, bytes);
            assertArrayEquals(bytes, store.read(key).bytes());
            assertTrue(store.migrate(key));
            for (int i = 0; i < PredictionRegionStorage.MAX_PATHS * 2; i++)
                store.path(PredictionDiskCache.Key.surface(i * 32, i * 32, i));
            var field = PredictionRegionStorage.class.getDeclaredField("paths");
            field.setAccessible(true);
            assertTrue(((Map<?, ?>) field.get(store)).size() <= PredictionRegionStorage.MAX_PATHS);
            assertEquals(path, store.path(key));
            assertArrayEquals(bytes, store.read(key).bytes());
            store.close();
            assertTrue(((Map<?, ?>) field.get(store)).isEmpty());
            assertArrayEquals(bytes, store.read(key).bytes());
        }
    }

    private byte[] payload(int seed, int size) throws IOException {
        byte[] raw = new byte[size]; new Random(seed).nextBytes(raw);
        var out = new ByteArrayOutputStream();
        try (var zip = new DeflaterOutputStream(out)) { zip.write(raw); }
        return out.toByteArray();
    }
    private void write(PredictionRegionStorage store, PredictionDiskCache.Key key, byte[] data) throws IOException {
        Path temp = Files.createTempFile(root, "input", ".tmp");
        try { Files.write(temp, data); store.write(key, temp); }
        finally { Files.deleteIfExists(temp); }
    }

    @Test void regionRoundTripSeparatesNegativeCoordinatesKindsAndDetails() throws Exception {
        var keys = List.of(PredictionDiskCache.Key.terrain(-1,-1,0), PredictionDiskCache.Key.terrain(-32,-32,0),
                PredictionDiskCache.Key.terrain(0,0,0), PredictionDiskCache.Key.terrain(0,0,1),
                PredictionDiskCache.Key.surface(0,0,0));
        byte[] bytes = payload(1,2048);
        try (var store = new PredictionRegionStorage(root)) {
            for (var key : keys) write(store,key,bytes);
            assertEquals(store.path(keys.get(0)),store.path(keys.get(1)));
            assertNotEquals(store.path(keys.get(1)),store.path(keys.get(2)));
            assertFalse(Files.exists(store.legacy(keys.get(0))));
        }
        try (var store = new PredictionRegionStorage(root)) {
            for (var key : keys) {
                assertArrayEquals(bytes,store.read(key).bytes());
                assertFalse(store.read(key).legacy());
                assertArrayEquals(Arrays.copyOf(new InflaterInputStream(new ByteArrayInputStream(bytes)).readAllBytes(),36),store.header(key));
            }
        }
    }

    @Test void aStoppedBatchLeavesNoneOfItsLastRecords() throws Exception {
        var mip = new PredictionDiskCache.Key(3,0,0,1); var other = new PredictionDiskCache.Key(3,40,0,1);
        var leaf = new PredictionDiskCache.Key(3,1,0,0);
        byte[] old = payload(1,128), fresh = payload(2,256);
        var first = List.of(new PredictionRegionStorage.Payload(mip,fresh), new PredictionRegionStorage.Payload(other,fresh));
        var last = List.of(new PredictionRegionStorage.Payload(leaf,fresh));
        try (var store = new PredictionRegionStorage(root)) {
            write(store,mip,old);
            assertFalse(store.writeAll(first,last,() -> false));
            assertArrayEquals(old,store.read(mip).bytes());
            assertNull(store.read(other)); assertNull(store.read(leaf));
            var once = new AtomicBoolean(true);
            assertFalse(store.writeAll(first,last,() -> once.getAndSet(false)));
            assertArrayEquals(fresh,store.read(mip).bytes());
            assertArrayEquals(fresh,store.read(other).bytes());
            assertNull(store.read(leaf));
            assertTrue(store.writeAll(first,last,() -> true));
        }
        try (var store = new PredictionRegionStorage(root)) {
            for (var key : List.of(mip,other,leaf)) {
                assertArrayEquals(fresh,store.read(key).bytes());
                assertArrayEquals(Arrays.copyOf(new InflaterInputStream(new ByteArrayInputStream(fresh)).readAllBytes(),36),store.header(key));
            }
        }
    }

    @Test void legacyMigrationAndDeletionNeverResurrectOldFile() throws Exception {
        var key = PredictionDiskCache.Key.terrain(1,2,0);
        byte[] bytes = payload(2,1024);
        try (var store = new PredictionRegionStorage(root)) {
            Files.createDirectories(store.legacy(key).getParent()); Files.write(store.legacy(key),bytes);
            assertTrue(store.read(key).legacy());
            assertTrue(store.migrate(key)); assertFalse(store.migrate(key));
            assertFalse(Files.exists(store.legacy(key)));
            store.delete(key);
            Files.write(store.legacy(key),bytes); // Simulate a failed legacy deletion / external old copy.
        }
        try (var store = new PredictionRegionStorage(root)) {
            assertNull(store.read(key));
            assertFalse(store.migrate(key));
            write(store,key,bytes);
            assertArrayEquals(bytes,store.read(key).bytes());
        }
    }

    @Test void appendWithoutIndexPublicationIsIgnoredAndTornIndexIsAMiss() throws Exception {
        var key = PredictionDiskCache.Key.terrain(0,0,0);
        var neighbor = PredictionDiskCache.Key.terrain(1,0,0);
        byte[] old = payload(1,128), fresh = payload(2,256);
        Path path;
        try (var store = new PredictionRegionStorage(root)) {
            write(store,key,old); write(store,neighbor,fresh); path=store.path(key);
            Files.createDirectories(store.legacy(key).getParent()); Files.write(store.legacy(key),old);
        }
        Files.write(path,fresh,StandardOpenOption.APPEND);
        try (var store = new PredictionRegionStorage(root)) { assertArrayEquals(old,store.read(key).bytes()); }
        try (var file = new RandomAccessFile(path.toFile(),"rw")) {
            file.seek(PredictionRegionStorage.HEADER_BYTES+8); file.writeLong(Long.MAX_VALUE);
        }
        try (var store = new PredictionRegionStorage(root)) {
            assertNull(store.read(key));
            assertArrayEquals(fresh,store.read(neighbor).bytes());
            assertFalse(store.migrate(key));
            write(store,key,fresh); assertArrayEquals(fresh,store.read(key).bytes());
        }
    }

    @Test void compactionKeepsCurrentRecordsAndTombstones() throws Exception {
        var key = PredictionDiskCache.Key.terrain(0,0,0);
        var deleted = PredictionDiskCache.Key.terrain(1,0,0);
        byte[] bytes = payload(3,600_000);
        long before;
        try (var store = new PredictionRegionStorage(root)) {
            write(store,deleted,bytes); store.delete(deleted);
            for(int i=0;i<10;i++) write(store,key,bytes);
            assertTrue(store.hasMaintenance());
            before=Files.size(store.path(key));
            store.compactOne();
            assertTrue(Files.size(store.path(key))<before/4);
            assertArrayEquals(bytes,store.read(key).bytes());
            Files.createDirectories(store.legacy(deleted).getParent()); Files.write(store.legacy(deleted),bytes);
        }
        try (var store = new PredictionRegionStorage(root)) {
            assertArrayEquals(bytes,store.read(key).bytes());
            assertNull(store.read(deleted));
        }
    }

    @Test void largeMeshRegionIsDiscoveredAndCompactedAfterReopen() throws Exception {
        var key = PredictionDiskCache.Key.terrain(0, 0, 2);
        byte[] bytes = payload(31, 9 * 1024 * 1024);
        Path region;
        long before;
        try (var store = new PredictionRegionStorage(root)) {
            for (int i = 0; i < 3; i++) write(store, key, bytes);
            region = store.path(key);
            before = Files.size(region);
            assertTrue(store.hasMaintenance());
        }
        try (var store = new PredictionRegionStorage(root)) {
            store.discoverMaintenance();
            assertTrue(store.hasMaintenance());
            store.compactOne();
            assertTrue(Files.size(region) < before / 2);
            assertArrayEquals(bytes, store.read(key).bytes());
            assertFalse(store.hasMaintenance());
        }
    }

    @Test void compactionWaitsUntilWasteJustifiesRewritingLiveMeshRecords() throws Exception {
        var a = PredictionDiskCache.Key.terrain(0, 0, 2);
        var b = PredictionDiskCache.Key.terrain(1, 0, 2);
        var changed = PredictionDiskCache.Key.terrain(2, 0, 2);
        byte[] large = payload(41, 8 * 1024 * 1024);
        byte[] small = payload(42, 4 * 1024 * 1024);
        try (var store = new PredictionRegionStorage(root)) {
            write(store, a, large);
            write(store, b, large);
            write(store, changed, small);
            write(store, changed, small);
            assertFalse(store.hasMaintenance());
            write(store, changed, small);
            assertTrue(store.hasMaintenance());
            long before = Files.size(store.path(a));
            store.compactOne();
            assertEquals(before - 2L * small.length, Files.size(store.path(a)));
            assertArrayEquals(large, store.read(a).bytes());
            assertArrayEquals(large, store.read(b).bytes());
            assertArrayEquals(small, store.read(changed).bytes());
        }
    }

    @Test void concurrentReadersNeverObservePartialReplacement() throws Exception {
        var key = PredictionDiskCache.Key.surface(0,0,3);
        byte[] a=payload(7,4096), b=payload(8,4096);
        var pool=Executors.newFixedThreadPool(3);
        try(var store=new PredictionRegionStorage(root)) {
            write(store,key,a);
            var reads=pool.submit(()-> { for(int i=0;i<100;i++) {
                byte[] result=store.read(key).bytes(); assertTrue(Arrays.equals(a,result)||Arrays.equals(b,result));
            } return true; });
            var writes=pool.submit(()-> { for(int i=0;i<20;i++) write(store,key,i%2==0?a:b); return true; });
            assertTrue(reads.get(20,TimeUnit.SECONDS)); assertTrue(writes.get(20,TimeUnit.SECONDS));
        } finally { pool.shutdownNow(); }
    }

    @Test void truncatedRegionCanRegenerateWithoutRevivingLegacyNeighbors() throws Exception {
        var key=PredictionDiskCache.Key.terrain(0,0,0);
        var neighbor=PredictionDiskCache.Key.terrain(1,0,0);
        byte[] bytes=payload(11,128);
        Path path;
        try(var store=new PredictionRegionStorage(root)) {
            write(store,key,bytes); path=store.path(key);
            Files.createDirectories(store.legacy(neighbor).getParent()); Files.write(store.legacy(neighbor),bytes);
        }
        Files.write(path,new byte[]{1,2,3});
        try(var store=new PredictionRegionStorage(root)) {
            assertThrows(IOException.class,()->store.read(key));
            write(store,key,bytes);
            assertArrayEquals(bytes,store.read(key).bytes());
            assertNull(store.read(neighbor));
        }
    }

    @Test void handleEvictionAndMissingDeletesDoNotCreateRegions() throws Exception {
        byte[] bytes=payload(9,64);
        try(var store=new PredictionRegionStorage(root)) {
            for(int x=0;x<40;x++) write(store,PredictionDiskCache.Key.terrain(x*32,0,0),bytes);
            assertArrayEquals(bytes,store.read(PredictionDiskCache.Key.terrain(0,0,0)).bytes());
            var absent=PredictionDiskCache.Key.surface(9000,9000,99);
            store.delete(absent); assertFalse(Files.exists(store.path(absent)));
            assertNull(store.read(absent));
        }
    }

    @Test void missingReadsHeadersAndRepeatedDeletesAreNormalMisses() throws Exception {
        var key = PredictionDiskCache.Key.terrain(-1, -1, 2);
        try (var store = new PredictionRegionStorage(root)) {
            for (int i = 0; i < 100; i++) {
                assertNull(store.read(key));
                assertNull(store.header(key));
                store.delete(key);
            }
            assertFalse(Files.exists(store.path(key)));
            byte[] data = payload(51, 128);
            write(store, key, data);
            assertNotNull(store.header(key));
            store.delete(key);
            assertNull(store.read(key));
            assertNull(store.header(key));
        }
    }

    @Test void anUnopenedRegionNeverWaitsForAnUnrelatedRegionMutation() throws Exception {
        var a = PredictionDiskCache.Key.terrain(0, 0, 0);
        byte[] bytes = payload(72, 1024);
        try (var store = new PredictionRegionStorage(root)) {
            var method = PredictionRegionStorage.class.getDeclaredMethod("mutationLock", Path.class);
            method.setAccessible(true);
            Object locked = method.invoke(store, store.path(a));
            var b = a;
            for (int x = 1; x < 1024; x++) {
                b = PredictionDiskCache.Key.terrain(x * 32, 0, 0);
                if (method.invoke(store, store.path(b)) != locked) break;
            }
            assertNotSame(locked, method.invoke(store, store.path(b)));
            write(store, b, bytes);
            store.close(); // Force the second task to load its index again.
            var entered = new CountDownLatch(1);
            var pool = Executors.newFixedThreadPool(2);
            try {
                Future<?> slow;
                synchronized (locked) {
                    slow = pool.submit(() -> { entered.countDown(); return store.read(a); });
                    assertTrue(entered.await(5, TimeUnit.SECONDS));
                    var other = b;
                    assertArrayEquals(bytes, pool.submit(() -> store.read(other).bytes()).get(5, TimeUnit.SECONDS));
                    assertFalse(slow.isDone(), "the blocked region must still be in flight");
                }
                assertNull(slow.get(5, TimeUnit.SECONDS));
            } finally { pool.shutdownNow(); }
        }
    }

    @RepeatedTest(3) void closeAndReopenKeepConcurrentWritesDurable() throws Exception {
        byte[] bytes = payload(73, 256 * 1024);
        var pool = Executors.newFixedThreadPool(3);
        try (var store = new PredictionRegionStorage(root)) {
            var writes = pool.submit(() -> {
                for (int i = 0; i < 24; i++) write(store, PredictionDiskCache.Key.surface(i * 32, 0, 0), bytes);
                return true;
            });
            var closes = pool.submit(() -> { for (int i = 0; i < 30; i++) store.close(); return true; });
            assertTrue(writes.get(30, TimeUnit.SECONDS));
            assertTrue(closes.get(30, TimeUnit.SECONDS));
            for (int i = 0; i < 24; i++) assertArrayEquals(bytes,
                    store.read(PredictionDiskCache.Key.surface(i * 32, 0, 0)).bytes());
        } finally { pool.shutdownNow(); }
    }

    @RepeatedTest(6) void concurrentPositionalReadersSurviveHandleEvictionAndLargeReplacements() throws Exception {
        var key = PredictionDiskCache.Key.terrain(0, 0, 0);
        byte[] a = payload(61, 2 * 1024 * 1024), b = payload(62, 2 * 1024 * 1024);
        var pool = Executors.newFixedThreadPool(4);
        try (var store = new PredictionRegionStorage(root)) {
            write(store, key, a);
            var readers = new ArrayList<Future<?>>();
            for (int thread = 0; thread < 3; thread++) readers.add(pool.submit(() -> {
                for (int i = 0; i < 40; i++) {
                    var record = store.read(key);
                    assertNotNull(record);
                    assertTrue(Arrays.equals(a, record.bytes()) || Arrays.equals(b, record.bytes()));
                }
                return null;
            }));
            var writer = pool.submit(() -> {
                byte[] small = payload(63, 128);
                for (int i = 0; i < 42; i++) {
                    write(store, PredictionDiskCache.Key.terrain((i + 1) * 32, 0, 0), small);
                    if ((i & 7) == 0) { write(store, key, (i & 8) == 0 ? b : a); store.compactOne(); }
                }
                return null;
            });
            for (var reader : readers) reader.get(30, TimeUnit.SECONDS);
            writer.get(30, TimeUnit.SECONDS);
            assertNotNull(store.read(key));
        } finally { pool.shutdownNow(); }
    }
    @Test void absentVariantBatchUsesDirectoryInventoryAndNeverCreatesEmptyRegions() throws Exception {
        try (var store = new PredictionRegionStorage(root)) {
            Files.createDirectories(root.resolve("1-3"));
            var absent = new ArrayList<PredictionDiskCache.Key>();
            for (int settings = 0; settings < 128; settings++) for (int x = 0; x < 25; x++)
                absent.add(PredictionDiskCache.Key.surface(x, 0, settings));
            assertTrue(store.deleteAll(absent).isEmpty());
            assertTrue(counter(store, "deletionDirectoryScans") <= 2,
                    "missing settings and legacy files must not cause per-key filesystem calls");
            assertEquals(0, counter(store, "deletionForces"));
            try (var paths = Files.walk(root)) { assertEquals(0, paths.filter(Files::isRegularFile).count()); }
        }
    }

    @Test void batchPersistsOneRegionForceAndTombstonesSurviveLegacyReappearance() throws Exception {
        var stored = new ArrayList<PredictionDiskCache.Key>();
        byte[] bytes = payload(412, 128);
        try (var store = new PredictionRegionStorage(root)) {
            for (int x = 0; x < 12; x++) {
                var key = PredictionDiskCache.Key.surface(x, 0, 3);
                write(store, key, bytes);
                stored.add(key);
            }
            var legacy = PredictionDiskCache.Key.surface(20, 0, 3);
            Files.createDirectories(store.legacy(legacy).getParent());
            Files.write(store.legacy(legacy), bytes);
            stored.add(legacy);
            assertTrue(store.deleteAll(stored).isEmpty());
            assertEquals(1, counter(store, "deletionForces"));
            for (var key : stored) {
                assertNull(store.read(key));
                Files.createDirectories(store.legacy(key).getParent());
                Files.write(store.legacy(key), bytes);
            }
        }
        try (var reopened = new PredictionRegionStorage(root)) {
            for (var key : stored) assertNull(reopened.read(key));
            assertTrue(reopened.deleteAll(stored).isEmpty());
            assertEquals(0, counter(reopened, "deletionForces"), "existing tombstones do not need another index write");
            var fresh = PredictionDiskCache.Key.surface(1, 0, 3);
            write(reopened, fresh, bytes);
            assertArrayEquals(bytes, reopened.read(fresh).bytes(), "valid new writes must replace tombstones");
        }
    }

    @Test void aPreviouslyMissingDirectoryCanReceiveLegacyFilesBeforeTheNextBatch() throws Exception {
        var key = PredictionDiskCache.Key.surface(-1, -1, 100);
        byte[] bytes = payload(84, 128);
        try (var store = new PredictionRegionStorage(root)) {
            assertTrue(store.deleteAll(List.of(key)).isEmpty());
            Files.createDirectories(store.legacy(key).getParent());
            Files.write(store.legacy(key), bytes);
            assertTrue(store.deleteAll(List.of(key)).isEmpty());
            assertFalse(Files.exists(store.legacy(key)));
            assertNull(store.read(key));
        }
        try (var reopened = new PredictionRegionStorage(root)) { assertNull(reopened.read(key)); }
    }

    private static long counter(PredictionRegionStorage store, String name) throws Exception {
        var field = PredictionRegionStorage.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.getLong(store);
    }

    @Test void aRegionCreatedWhileDeletionWaitsCannotEscapeTheBatchInventory() throws Exception {
        var key = PredictionDiskCache.Key.surface(-1, -1, 100);
        byte[] bytes = payload(85, 128);
        var pool = Executors.newSingleThreadExecutor();
        try (var store = new PredictionRegionStorage(root)) {
            var method = PredictionRegionStorage.class.getDeclaredMethod("mutationLock", Path.class);
            method.setAccessible(true);
            Object locked = method.invoke(store, store.path(key));
            var worker = new java.util.concurrent.atomic.AtomicReference<Thread>();
            Future<Map<PredictionDiskCache.Key, IOException>> deletion;
            synchronized (locked) {
                deletion = pool.submit(() -> { worker.set(Thread.currentThread()); return store.deleteAll(List.of(key)); });
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!deletion.isDone() && (worker.get() == null || worker.get().getState() != Thread.State.BLOCKED)
                        && System.nanoTime() < deadline) Thread.sleep(1);
                assertFalse(deletion.isDone(), "even an absent region must wait for its writer's mutation lock");
                assertEquals(Thread.State.BLOCKED, worker.get().getState());
                write(store, key, bytes);
                // Evict the newly created handle so correctness also requires refreshing the directory inventory.
                for (int i = 1; i <= 40; i++) write(store, PredictionDiskCache.Key.surface(i * 32, 0, 100), bytes);
            }
            assertTrue(deletion.get(5, TimeUnit.SECONDS).isEmpty());
            assertNull(store.read(key));
        } finally { pool.shutdownNow(); }
        try (var reopened = new PredictionRegionStorage(root)) { assertNull(reopened.read(key)); }
    }
}
