package dev.xantha.vss.networking.server.storage;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.mojang.serialization.Lifecycle;
import dev.xantha.vss.common.processing.EncodedColumnData;
import dev.xantha.vss.config.VSSServerConfig;
import dev.xantha.vss.testutil.ColumnFilterFixtures;
import dev.xantha.vss.testutil.HighWorldColumnFixtures;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.storage.LevelResource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A world is opened again after its mods, and with them its numeric ids, have changed. */
class PersistentColumnRegistryTest {
    @TempDir Path world;
    @BeforeAll static void bootstrap() { ColumnFilterFixtures.biomes(); }

    @Test void columnsWrittenWithOtherIdsAreNeitherReadNorListed() throws Exception {
        var column = HighWorldColumnFixtures.column(24);
        var before = server(ColumnFilterFixtures.biomes());
        var store = store();
        assertTrue(store.writeConfirmed(before, Level.OVERWORLD, column));
        store.flushDirtyIndexesBlocking(before);

        var same = server(ColumnFilterFixtures.biomes());
        assertEquals(1, listed(store(), same));
        assertArrayEquals(column.encodedBytes(), read(store(), same, column).columnData().encodedBytes());

        var after = server(reordered());
        var reopened = store();
        assertNull(read(reopened, after, column));
        assertEquals(0, listed(reopened, after));
        reopened.flushDirtyIndexesBlocking(after);
        assertEquals(0, listed(store(), after));
    }

    @Test void aColumnWhoseOwnIdsDidNotMoveIsStillReadWhenOthersDid() throws Exception {
        var column = HighWorldColumnFixtures.column(24);
        var before = server(ColumnFilterFixtures.biomes());
        var store = store();
        assertTrue(store.writeConfirmed(before, Level.OVERWORLD, column));
        store.flushDirtyIndexesBlocking(before);

        var entries = inIdOrder();
        entries.removeIf(entry -> entry.getKey().equals(Biomes.PLAINS));
        Collections.reverse(entries);
        int plains = ColumnFilterFixtures.biomes().getId(Biomes.PLAINS);
        entries.add(plains, Map.entry(Biomes.PLAINS, ColumnFilterFixtures.biomes().getOrThrow(Biomes.PLAINS)));
        var after = server(registry(entries));
        assertNotEquals(ColumnRegistryIdentity.of(before.registryAccess()), ColumnRegistryIdentity.of(after.registryAccess()));
        assertEquals(1, listed(store(), after));
        assertArrayEquals(column.encodedBytes(), read(store(), after, column).columnData().encodedBytes());
    }

    @Test void aColumnReadAgainReplacesOneWithOtherIdsEvenIfThatOneIsNewer() throws Exception {
        var column = HighWorldColumnFixtures.column(24);
        assertTrue(store().writeConfirmed(server(ColumnFilterFixtures.biomes()), Level.OVERWORLD,
                column.withColumnStamp(column.columnStamp() + 1000)));
        var after = server(reordered());
        var store = store();
        assertTrue(store.writeConfirmed(after, Level.OVERWORLD, column));
        store.flushDirtyIndexesBlocking(after);
        assertEquals(column.columnStamp(), read(store(), after, column).timestamp());
        assertNull(read(store(), server(ColumnFilterFixtures.biomes()), column));
    }

    private static PersistentColumnLodStore store() {
        var config = new VSSServerConfig();
        config.enablePersistentColumnCache = true;
        return new PersistentColumnLodStore(config);
    }

    private static PersistentColumnLodStore.Entry read(PersistentColumnLodStore store, MinecraftServer server,
            EncodedColumnData column) {
        return store.read(server, Level.OVERWORLD, column.chunkX(), column.chunkZ(), 0L);
    }

    private static int listed(PersistentColumnLodStore store, MinecraftServer server) {
        return store.findExistingColumnsInRegion(server, Level.OVERWORLD, 0, 0, 0, 7, 0, 32, 32).size();
    }

    private MinecraftServer server(Registry<Biome> biomes) {
        var server = mock(MinecraftServer.class);
        when(server.getWorldPath(LevelResource.ROOT)).thenReturn(world);
        when(server.registryAccess()).thenReturn(
                new RegistryAccess.ImmutableRegistryAccess(List.of(biomes)).freeze());
        return server;
    }

    /** The biome of every column here is plains, which gets another id. */
    private static Registry<Biome> reordered() {
        var entries = inIdOrder();
        Collections.reverse(entries);
        var registry = registry(entries);
        assertNotEquals(ColumnFilterFixtures.biomes().getId(Biomes.PLAINS), registry.getId(Biomes.PLAINS));
        return registry;
    }

    /** entrySet() follows the identity hashes of the keys, so its order differs between launches. */
    private static ArrayList<Map.Entry<ResourceKey<Biome>, Biome>> inIdOrder() {
        var entries = new ArrayList<>(ColumnFilterFixtures.biomes().entrySet());
        entries.sort(Comparator.comparingInt(entry -> ColumnFilterFixtures.biomes().getId(entry.getValue())));
        return entries;
    }

    private static Registry<Biome> registry(List<Map.Entry<ResourceKey<Biome>, Biome>> entries) {
        var registry = new MappedRegistry<Biome>(Registries.BIOME, Lifecycle.stable());
        for (var entry : entries) registry.register(entry.getKey(), entry.getValue(), RegistrationInfo.BUILT_IN);
        return registry.freeze();
    }
}
