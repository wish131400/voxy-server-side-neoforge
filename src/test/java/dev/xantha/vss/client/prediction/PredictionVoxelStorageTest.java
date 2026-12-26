package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PredictionVoxelStorageTest {
    @TempDir Path directory;

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    @Test void unavailableNativeStorageKeepsFallbackValidUntilTheNextProcessStartsOver() throws Exception {
        var key = PredictionDiskCache.Key.voxels(1, 2, 0);
        var bytes = new ByteArrayOutputStream();
        try (var out = new DeflaterOutputStream(bytes)) { out.write(new byte[64]); }
        Path fixture = Files.write(directory.resolve("fixture.zlib"), bytes.toByteArray());
        // A region entry may be older than its SQLite shadow.
        try (var legacy = new PredictionRegionStorage(directory)) {
            legacy.write(key, fixture);
        }
        Path database = Files.createFile(directory.resolve(PredictionVoxelStorage.FILE_NAME));
        try (var nativeBackend = org.mockito.Mockito.mockStatic(RustWorldgenBackend.class);
             var cache = new PredictionDiskCache(directory, 77)) {
            nativeBackend.when(RustWorldgenBackend::available).thenReturn(false);
            assertNull(cache.readRecord(key));
            var tileKey = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, key.x(), key.z(), key.detail());
            try (var lease = cache.lease(key)) {
                assertTrue(cache.writeVoxelsLater(lease, PredictionVoxelCacheTest.tile(tileKey, 16, true), 3, new byte[32])
                        .get(5, TimeUnit.SECONDS));
                assertNotNull(cache.readRecord(key));
            }
            cache.invalidate(List.of(PredictionDiskCache.Key.terrain(key.x(), key.z(), key.detail())));
            cache.flush();
            assertNull(cache.readRecord(key));
        } finally { PredictionCacheTestFiles.awaitBackgroundClose(); }
        // A fresh process must not see a record from before the edit, in the database or in the shared regions.
        try (var nativeBackend = org.mockito.Mockito.mockStatic(RustWorldgenBackend.class)) {
            nativeBackend.when(RustWorldgenBackend::available).thenReturn(true);
            try (var store = new PredictionVoxelStorage(directory);
                 var regions = new PredictionRegionStorage(directory, store.regionOnly())) {
                assertTrue(store.canWrite());
                assertNull(store.payload(key));
                assertNull(regions.read(key));
                assertEquals("4-0", regions.path(key).getParent().getFileName().toString());
            }
        }
        assertFalse(Files.exists(database));
        assertFalse(Files.exists(directory.resolve("voxels.region-only")));
    }

    @Test void aFailureThatPassesKeepsTheDatabase() throws Exception {
        try (var cache = new PredictionDiskCache(directory, 77)) { assertTrue(save(cache, 0, 8)); }
        finally { PredictionCacheTestFiles.awaitBackgroundClose(); }
        // SQLite cannot open its log here, like a file that another program holds.
        Path log = Files.createDirectory(directory.resolve(PredictionVoxelStorage.FILE_NAME + "-wal"));
        try (var cache = new PredictionDiskCache(directory, 77)) {
            assertFalse(save(cache, 1, 16));
            assertEquals(1L, cache.voxelStorageStats().get("sqliteWriteErrors"));
            assertEquals("sqlite", cache.voxelStorageStats().get("backend"));
            assertFalse(Files.exists(directory.resolve("voxels.region-only")));
            Files.delete(log);
            assertTrue(save(cache, 1, 16));
            assertEquals(8, axis(cache, 0));
            assertEquals(16, axis(cache, 1));
        } finally { PredictionCacheTestFiles.awaitBackgroundClose(); }
    }

    @Test void aDamagedDatabaseIsReplacedByTheNextProcess() throws Exception {
        try (var cache = new PredictionDiskCache(directory, 77)) { assertTrue(save(cache, 0, 8)); }
        finally { PredictionCacheTestFiles.awaitBackgroundClose(); }
        Path database = directory.resolve(PredictionVoxelStorage.FILE_NAME);
        byte[] damaged = Files.readAllBytes(database);
        java.util.Arrays.fill(damaged, 4096, damaged.length, (byte) 0x5a); // The header and the schema stay readable.
        Files.write(database, damaged);
        try (var cache = new PredictionDiskCache(directory, 77)) {
            assertTrue(save(cache, 1, 16));
            assertEquals("isolated-region", cache.voxelStorageStats().get("backend"));
            assertEquals(16, axis(cache, 1));
        } finally { PredictionCacheTestFiles.awaitBackgroundClose(); }
        try (var store = new PredictionVoxelStorage(directory);
             var regions = new PredictionRegionStorage(directory, store.regionOnly())) {
            for (int x = 0; x < 2; x++) {
                assertNull(store.payload(PredictionDiskCache.Key.voxels(x, 0, 1)));
                assertNull(regions.read(PredictionDiskCache.Key.voxels(x, 0, 1)));
            }
            var bytes = new ByteArrayOutputStream();
            try (var out = new DeflaterOutputStream(bytes)) { out.write(new byte[64]); }
            store.write(PredictionDiskCache.Key.voxels(0, 0, 1), bytes.toByteArray());
            assertArrayEquals(bytes.toByteArray(), store.payload(PredictionDiskCache.Key.voxels(0, 0, 1)));
        }
        assertFalse(Files.exists(directory.resolve("voxels.region-only")));
        assertFalse(Files.exists(directory.resolve("4-fallback-1")));
    }

    @Test void aCacheThatCannotBeClearedKeepsItsIsolatedRecords() throws Exception {
        Path held = Files.createDirectories(directory.resolve(PredictionVoxelStorage.FILE_NAME).resolve("held"));
        try (var cache = new PredictionDiskCache(directory, 77)) { assertTrue(save(cache, 1, 16)); }
        finally { PredictionCacheTestFiles.awaitBackgroundClose(); }
        var key = PredictionDiskCache.Key.voxels(1, 0, 1);
        try (var store = new PredictionVoxelStorage(directory);
             var regions = new PredictionRegionStorage(directory, store.regionOnly())) {
            assertFalse(store.canWrite());
            assertNotNull(regions.read(key));
        }
        Files.delete(held);
        try (var store = new PredictionVoxelStorage(directory);
             var regions = new PredictionRegionStorage(directory, store.regionOnly())) {
            assertTrue(store.canWrite());
            assertNull(regions.read(key));
        }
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

    @Test void longPathEmptyDatabaseSurvivesReopenAndHeaderProbe() throws Exception {
        Path root = directory.resolve("整合包");
        while (root.resolve(PredictionVoxelStorage.FILE_NAME).toAbsolutePath().toString().length() < 270)
            root = root.resolve("prediction-long-path");
        Files.createDirectories(root);
        Path db = Files.createFile(root.resolve(PredictionVoxelStorage.FILE_NAME));
        var key = PredictionDiskCache.Key.voxels(-17, 33, 2);
        var bytes = new ByteArrayOutputStream();
        try (var out = new DeflaterOutputStream(bytes)) { out.write(new byte[64]); }
        try (var store = new PredictionVoxelStorage(root)) {
            assertNull(store.payload(key));
            store.write(key, bytes.toByteArray());
            assertArrayEquals(bytes.toByteArray(), store.payload(key));
        }
        assertTrue(Files.size(db) > 0);
        try (var store = new PredictionVoxelStorage(root)) {
            assertArrayEquals(new byte[36], store.headers(List.of(key))[0]);
            assertArrayEquals(bytes.toByteArray(), store.payload(key));
        }
    }

    @Test void failedDatabaseWriteIsRetriedInDurableIsolatedNamespace() throws Exception {
        var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, -3, 7, 1);
        var voxels = PredictionDiskCache.Key.voxels(-3, 7, 1);
        var old = PredictionDiskCache.Key.voxels(-4, 7, 1);
        try (var cache = new PredictionDiskCache(directory, 77); var lease = cache.lease(voxels)) {
            var legacy = PredictionCacheTestFiles.storage(cache);
            var bytes = new ByteArrayOutputStream();
            try (var out = new DeflaterOutputStream(bytes)) { out.write(new byte[64]); }
            legacy.write(old, writeFixture(bytes.toByteArray()));
            assertNotNull(cache.readRecord(old));
            Files.createDirectory(directory.resolve(PredictionVoxelStorage.FILE_NAME));
            assertTrue(cache.writeVoxelsLater(lease, PredictionVoxelCacheTest.tile(key, 16, true), 3, new byte[32])
                    .get(10, TimeUnit.SECONDS));
            assertEquals("isolated-region", cache.voxelStorageStats().get("backend"));
            assertEquals(1L, cache.voxelStorageStats().get("sqliteWriteErrors"));
            assertEquals(1L, cache.voxelStorageStats().get("commits"));
            assertNull(cache.readRecord(old));
        } finally { PredictionCacheTestFiles.awaitBackgroundClose(); }
        try (var cache = new PredictionDiskCache(directory, 77); var lease = cache.lease(voxels)) {
            assertEquals(16, cache.readVoxels(lease, key, 3, new byte[32]).voxels().axis());
            assertNull(cache.readRecord(old));
            assertEquals(1L, cache.voxelStorageStats().get("readHits"));
        } finally { PredictionCacheTestFiles.awaitBackgroundClose(); }
    }

    @Test void repeatedUpdatesReusePagesAcrossReopen() throws Exception {
        var key = PredictionDiskCache.Key.voxels(-2, 1, 0);
        var missing = PredictionDiskCache.Key.voxels(2, -1, 0);
        var rng = new Random(42);
        byte[] last = null;
        Path database = directory.resolve(PredictionVoxelStorage.FILE_NAME);
        Path wal = directory.resolve(PredictionVoxelStorage.FILE_NAME + "-wal");
        try (var store = new PredictionVoxelStorage(directory)) {
            assertNull(store.payload(key));
            assertFalse(Files.exists(database), "a cold miss must not create files");
            for (int count = 0; count < 128; count++) {
                byte[] raw = new byte[96 * 1024 + count % 5];
                rng.nextBytes(raw);
                var bytes = new ByteArrayOutputStream();
                try (var out = new DeflaterOutputStream(bytes)) { out.write(raw); }
                last = bytes.toByteArray();
                store.write(key, last);
            }
            assertTrue(Files.size(database) < 512 * 1024);
            assertTrue(Files.size(wal) < 6 * 1024 * 1024);
            assertArrayEquals(last, store.payload(key));
        }
        try (var store = new PredictionVoxelStorage(directory)) {
            assertArrayEquals(last, store.payload(key));
            try (var input = new InflaterInputStream(new java.io.ByteArrayInputStream(last))) {
                byte[] header = input.readNBytes(36);
                var anotherLod = PredictionDiskCache.Key.voxels(key.x(), key.z(), 1);
                var requested = new java.util.ArrayList<>(java.util.Collections.nCopies(
                        PredictionVoxelStorage.HEADER_BATCH_SIZE, missing));
                requested.set(5, anotherLod);
                requested.set(requested.size() - 1, key);
                byte[][] found = store.headers(requested);
                for (int i = 0; i < found.length - 1; i++) assertNull(found[i]);
                assertArrayEquals(header, found[found.length - 1]);
                assertNull(store.headers(List.of(missing))[0]);
                assertArrayEquals(header, store.headers(List.of(key))[0]);
            }
        }
    }

    @Test void incrementalMaintenanceReturnsDeletedPagesWithoutDroppingLiveRows() throws Exception {
        var rng = new Random(7);
        byte[] raw = new byte[160 * 1024];
        rng.nextBytes(raw);
        var compressed = new ByteArrayOutputStream();
        try (var out = new DeflaterOutputStream(compressed)) { out.write(raw); }
        var payload = compressed.toByteArray();
        var live = PredictionDiskCache.Key.voxels(0, 0, 0);
        var removed = new java.util.ArrayList<PredictionDiskCache.Key>();
        for (int i = 1; i <= 40; i++) removed.add(PredictionDiskCache.Key.voxels(i, 0, 0));
        Path database = directory.resolve(PredictionVoxelStorage.FILE_NAME);
        try (var store = new PredictionVoxelStorage(directory)) {
            store.write(live, payload);
            for (var key : removed) store.write(key, payload);
        }
        long before = Files.size(database);
        try (var store = new PredictionVoxelStorage(directory)) {
            store.deleteAll(removed);
            store.maintain();
            assertArrayEquals(payload, store.payload(live));
            assertNull(store.payload(removed.get(0)));
        }
        assertTrue(before - Files.size(database) >= 512 * 1024, "one maintenance turn should reclaim a bounded batch");
    }

    @Test void regionFallbackIsReadableAndEditRemovesBothCopiesAcrossReentry() throws Exception {
        var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, -2, 1, 1);
        var voxels = PredictionDiskCache.Key.voxels(key.tileX(), key.tileZ(), key.lod());
        var terrain = PredictionDiskCache.Key.terrain(key.tileX(), key.tileZ(), key.lod());
        var identity = new byte[32];
        var legacyTile = PredictionVoxelCacheTest.tile(key, 8, false);
        try (var cache = new PredictionDiskCache(directory, 77)) {
            var bytes = new ByteArrayOutputStream();
            try (var out = new DataOutputStream(new DeflaterOutputStream(bytes))) {
                out.writeInt(0x56535044);
                out.writeInt(PredictionVoxelCache.VERSION);
                out.writeLong(77);
                out.writeInt(4);
                out.writeInt(key.tileX());
                out.writeInt(key.tileZ());
                out.writeInt(key.lod());
                PredictionVoxelCache.write(out, PredictionVoxelCache.Data.snapshot(legacyTile), 3, identity, null, cache);
            }
            PredictionCacheTestFiles.storage(cache).write(voxels, writeFixture(bytes.toByteArray()));
            cache.probeTerrain(List.of(terrain));
            cache.flush();
            assertEquals(8, cache.cachedTerrainAxis(terrain));
            try (var lease = cache.lease(voxels)) {
                assertEquals(8, cache.readVoxels(lease, key, 3, identity).voxels().axis());
                assertTrue(cache.writeVoxelsLater(lease, PredictionVoxelCacheTest.tile(key, 16, true), 3, identity)
                        .get(5, TimeUnit.SECONDS));
                assertEquals(16, cache.readVoxels(lease, key, 3, identity).voxels().axis());
            }
            cache.invalidate(List.of(terrain));
            cache.flush();
        } finally { PredictionCacheTestFiles.awaitBackgroundClose(); }
        try (var cache = new PredictionDiskCache(directory, 77); var lease = cache.lease(voxels)) {
            assertNull(cache.readVoxels(lease, key, 3, identity));
            cache.probeTerrain(List.of(terrain));
            cache.flush();
            assertEquals(0, cache.cachedTerrainAxis(terrain));
        } finally { PredictionCacheTestFiles.awaitBackgroundClose(); }
    }

    private Path writeFixture(byte[] bytes) throws Exception {
        return Files.write(directory.resolve("record.zlib"), bytes);
    }
}
