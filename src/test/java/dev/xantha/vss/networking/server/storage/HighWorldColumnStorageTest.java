package dev.xantha.vss.networking.server.storage;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import dev.xantha.vss.config.VSSServerConfig;
import dev.xantha.vss.testutil.HighWorldColumnFixtures;
import java.nio.file.Path;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HighWorldColumnStorageTest {
    @org.junit.jupiter.api.BeforeAll static void bootstrap() { dev.xantha.vss.testutil.ColumnFilterFixtures.biomes(); }
    @TempDir Path world;

    @Test void delayedWriteChecksInvalidationUnderTheColumnLock() throws Exception {
        var column = HighWorldColumnFixtures.column(65);
        var server = mock(MinecraftServer.class);
        when(server.getWorldPath(LevelResource.ROOT)).thenReturn(world);
        when(server.registryAccess()).thenReturn(dev.xantha.vss.testutil.ColumnFilterFixtures.registries());
        var config = new VSSServerConfig();
        config.enablePersistentColumnCache = true;
        var store = new PersistentColumnLodStore(config);
        var lockMethod = PersistentColumnLodStore.class.getDeclaredMethod("columnLock",
                net.minecraft.resources.ResourceKey.class, int.class, int.class);
        lockMethod.setAccessible(true);
        Object lock = lockMethod.invoke(store, Level.OVERWORLD, column.chunkX(), column.chunkZ());
        var fresh = new java.util.concurrent.atomic.AtomicBoolean(true);
        var result = new java.util.concurrent.CompletableFuture<Boolean>();
        Thread worker = new Thread(() -> {
            try {
                result.complete(store.writeConfirmed(server, Level.OVERWORLD, column, () -> {
                    assertTrue(Thread.holdsLock(lock));
                    return fresh.get();
                }));
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
        });
        synchronized (lock) {
            worker.start();
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (worker.getState() != Thread.State.BLOCKED && !result.isDone() && System.nanoTime() < deadline)
                Thread.sleep(1);
            fresh.set(false);
            store.invalidateOlderThan(server, Level.OVERWORLD, column.chunkX(), column.chunkZ(), column.columnStamp() + 1);
        }
        assertFalse(result.get(5, java.util.concurrent.TimeUnit.SECONDS));
        assertNull(store.read(server, Level.OVERWORLD, column.chunkX(), column.chunkZ(), 0L));
        assertTrue(store.writeConfirmed(server, Level.OVERWORLD, column.withColumnStamp(column.columnStamp() + 1)));
    }

    @Test void tallColumnsSurviveStoreReopenAndRegionIndexReload() throws Exception {
        for (int count : new int[] {65, 80, 256}) {
            var column = HighWorldColumnFixtures.column(count);
            var server = mock(MinecraftServer.class);
            when(server.getWorldPath(LevelResource.ROOT)).thenReturn(world.resolve("height-" + count));
            when(server.registryAccess()).thenReturn(dev.xantha.vss.testutil.ColumnFilterFixtures.registries());
            var config = new VSSServerConfig(); config.enablePersistentColumnCache = true;
            var store = new PersistentColumnLodStore(config);
            assertTrue(store.writeConfirmed(server, Level.OVERWORLD, column));
            store.flushDirtyIndexesBlocking(server);
            var reopened = new PersistentColumnLodStore(config);
            assertEquals(1, reopened.findExistingColumnsInRegion(server, Level.OVERWORLD, 0, 0, 0, 7, 0, 32, 32).size());
            var restored = reopened.read(server, Level.OVERWORLD, 0, 7, 0L);
            assertNotNull(restored);
            assertArrayEquals(column.sectionYs(), restored.columnData().sectionYs());
            assertArrayEquals(column.encodedBytes(), restored.columnData().encodedBytes());
        }
    }
}
