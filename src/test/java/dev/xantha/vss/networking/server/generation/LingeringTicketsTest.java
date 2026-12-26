package dev.xantha.vss.networking.server.generation;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import dev.xantha.vss.config.VSSServerConfig;
import dev.xantha.vss.networking.server.preload.ExistingColumnPreloader;
import dev.xantha.vss.networking.server.runtime.DiskTaskRuntime;
import dev.xantha.vss.networking.server.runtime.ServerLifecycleGuard;
import dev.xantha.vss.networking.server.runtime.ServerNetworkingLifecycle;
import dev.xantha.vss.networking.server.sending.GeneratedColumnFlusher;
import dev.xantha.vss.networking.server.sending.QueuedColumnSender;
import dev.xantha.vss.networking.server.state.PlayerRequestRegistry;
import dev.xantha.vss.networking.server.storage.ColumnLodCache;
import dev.xantha.vss.networking.server.storage.PersistentColumnLodStore;
import dev.xantha.vss.networking.server.storage.PersistentColumnWriter;
import dev.xantha.vss.testutil.MinecraftTestBootstrap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.neoforged.fml.loading.FMLPaths;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The real service on the game's own ticket manager. Every chunk that comes in or goes out is counted. */
class LingeringTicketsTest {
    private static final int SIDE = 23;
    private static final int AROUND = SIDE * SIDE;
    private static final int LIMIT = 1_058;

    @BeforeAll
    static void bootstrap() {
        MinecraftTestBootstrap.initialize();
        if (FMLPaths.GAMEDIR.get() == null) FMLPaths.loadAbsolutePaths(Path.of("build", "tmp", "generation-tests"));
    }

    @Test
    void aRowOfChunksReadsEachNeighbourOnce() {
        try (World world = new World()) {
            for (int x = 40; x < 52; x++) world.generate(world.id, x, 0);
            assertEquals(SIDE * (SIDE - 1 + 12), world.chunks.loads);
            assertEquals(0, world.chunks.unloads);
        }
    }

    @Test
    void aLongRowStaysUnderTheLimitAndStillReadsEachNeighbourOnce() {
        try (World world = new World()) {
            for (int x = 40; x < 100; x++) {
                world.generate(world.id, x, 0);
                assertEquals(Math.min(LIMIT, SIDE * (SIDE + x - 40)), world.chunks.held());
            }
            assertEquals(SIDE * (SIDE - 1 + 60), world.chunks.loads);
        }
    }

    @Test
    void separateChunksStayUnderTheLimit() {
        try (World world = new World()) {
            for (int i = 0; i < 6; i++) {
                world.generate(world.id, 40, -80 + 30 * i);
                assertEquals(Math.min(LIMIT, AROUND * (i + 1)), world.chunks.held());
            }
        }
    }

    @Test
    void ticketsGoAfterFiveSeconds() {
        try (World world = new World()) {
            world.generate(world.id, 40, 0);
            for (int i = 0; i < 99; i++) world.tick();
            assertEquals(AROUND, world.chunks.held());
            world.tick();
            assertNothingHeld(world);
        }
    }

    @Test
    void walkingKeepsThemAndATeleportReturnsThem() {
        returnedOnTheNextTick(world -> {
            world.playerChunkX = 8;
            world.tick();
            assertEquals(AROUND, world.chunks.held());
            world.playerChunkX = 9;
        });
    }

    @Test
    void anotherLevelReturnsThem() {
        ServerLevel nether = mock(ServerLevel.class);
        when(nether.dimension()).thenReturn(Level.NETHER);
        returnedOnTheNextTick(world -> when(world.player.serverLevel()).thenReturn(nether));
    }

    @Test
    void aLogoutReturnsThemWhileOthersPlayOn() {
        returnedOnTheNextTick(world -> when(world.players.getPlayer(world.id)).thenReturn(null));
    }

    @Test
    void aBusyServerReturnsThemAndKeepsNoMore() {
        returnedOnTheNextTick(world -> world.averageTickMillis = 50);
        try (World world = new World()) {
            world.averageTickMillis = 50;
            world.generate(world.id, 40, 0);
            assertNothingHeld(world);
        }
    }

    @Test
    void pausingGenerationForSlowTicksReturnsThem() {
        returnedOnTheNextTick(world -> {
            world.config.generationPauseAboveMspt = 20;
            world.tick();
            assertEquals(AROUND, world.chunks.held());
            world.averageTickMillis = 20;
        });
    }

    @Test
    void turningGenerationOffReturnsThem() {
        try (World world = new World()) {
            world.generate(world.id, 40, 0);
            assertEquals(AROUND, world.chunks.held());
            world.config.enableChunkGeneration = false;
            world.service.applyRuntimeConfig();
            assertNothingHeld(world);
        }
    }

    @Test
    void theLastLogoutReturnsThem() {
        try (World world = new World()) {
            world.generate(world.id, 40, 0);
            assertEquals(AROUND, world.chunks.held());
            ServerNetworkingLifecycle lifecycle = world.lifecycle();
            lifecycle.markSessionActive();
            lifecycle.onPlayerLogout(world.player);
            assertNothingHeld(world);
        }
    }

    @Test
    void stoppingTheServerReturnsThemTogetherWithThoseStillGenerating() {
        try (World world = new World()) {
            world.generate(world.id, 40, 0);
            world.submit(world.id, 80, 0);
            assertEquals(2 * AROUND, world.chunks.held());
            world.lifecycle().onServerStopping(world.server);
            assertNothingHeld(world);
        }
    }

    @Test
    void aKeptChunkAskedForAgainHasOneTicket() {
        try (World world = new World()) {
            world.generate(world.id, 40, 0);
            world.finishPacking(40, 0);
            world.generate(world.id, 40, 0);
            assertEquals(AROUND, world.chunks.loads);
            world.finishPacking(40, 0);
            int request = world.submit(world.id, 40, 0);
            world.service.cancelRequest(world.id, request);
            assertNothingHeld(world);
        }
    }

    @Test
    void aKeptTicketLoadsNothingAndLetsNothingTick() {
        try (World world = new World()) {
            world.submit(world.id, 40, 0);
            Map<Long, Integer> generating = world.chunks.levels();
            for (int i = 0; i < 20; i++) world.tick();
            assertEquals(generating, world.chunks.levels());
            assertEquals(AROUND, world.chunks.loads);
            for (long pos : generating.keySet()) {
                assertFalse(world.chunks.inBlockTickingRange(pos));
                assertFalse(world.chunks.inEntityTickingRange(pos));
            }
            world.chunks.addRegionTicket(TicketType.PORTAL, new ChunkPos(40, 0), 2, BlockPos.ZERO);
            assertTrue(world.chunks.held() > AROUND);
            assertTrue(world.chunks.inEntityTickingRange(ChunkPos.asLong(40, 0)));
        }
    }

    @Test
    void anExplicitJobKeepsNone() {
        try (World world = new World()) {
            UUID job = UUID.randomUUID();
            world.service.registerBackgroundOwner(job);
            world.generate(job, 40, 0);
            assertNothingHeld(world);
        }
    }

    private static void returnedOnTheNextTick(Consumer<World> change) {
        try (World world = new World()) {
            world.generate(world.id, 40, 0);
            world.tick();
            assertEquals(AROUND, world.chunks.held());
            change.accept(world);
            world.tick();
            assertNothingHeld(world);
        }
    }

    private static void assertNothingHeld(World world) {
        assertEquals(0, world.chunks.held());
        assertFalse(world.chunks.hasTickets());
    }

    /** One player at chunk 0, 0 who asks for chunks one at a time. */
    private static final class World implements AutoCloseable {
        final VSSServerConfig config = new VSSServerConfig();
        final MinecraftServer server = mock(MinecraftServer.class);
        final PlayerList players = mock(PlayerList.class);
        final ServerPlayer player = mock(ServerPlayer.class);
        final UUID id = UUID.randomUUID();
        final ChunkGenerationService service = new ChunkGenerationService(config);
        final Chunks chunks = new Chunks(server);
        int playerChunkX;
        long averageTickMillis = 10;
        private int tick;
        private int requests;

        World() {
            config.enableChunkGeneration = true;
            when(server.isSameThread()).thenReturn(true);
            when(server.getTickCount()).thenAnswer(call -> tick);
            when(server.getAverageTickTimeNanos()).thenAnswer(call -> averageTickMillis * 1_000_000L);
            when(server.getPlayerList()).thenReturn(players);
            when(players.getPlayer(id)).thenReturn(player);
            when(player.getUUID()).thenReturn(id);
            when(player.serverLevel()).thenReturn(chunks.level);
            when(player.getBlockX()).thenAnswer(call -> playerChunkX << 4);
        }

        int submit(UUID requester, int x, int z) {
            assertTrue(service.submitGeneration(requester, null, ++requests, chunks.level, x, z, 0L));
            assertTrue(chunks.isFull(x, z));
            return requests;
        }

        void generate(UUID requester, int x, int z) {
            submit(requester, x, z);
            tick();
            assertTrue(service.diagnostics().contains("ticketWaiting=0"), service.diagnostics());
        }

        void tick() {
            tick++;
            service.tick(server);
            chunks.update();
        }

        void finishPacking(int x, int z) {
            long deadline = System.nanoTime() + 10_000_000_000L;
            while (service.isGenerating(Level.OVERWORLD, x, z)) {
                assertTrue(System.nanoTime() < deadline, "packing did not finish");
                Thread.onSpinWait();
                service.tick(server);
            }
        }

        ServerNetworkingLifecycle lifecycle() {
            DiskTaskRuntime disk = mock(DiskTaskRuntime.class);
            when(disk.awaitWrites(anyLong())).thenReturn(true);
            return new ServerNetworkingLifecycle(new PlayerRequestRegistry(), service, mock(ColumnLodCache.class),
                    mock(PersistentColumnLodStore.class), mock(PersistentColumnWriter.class), new ServerLifecycleGuard(), disk,
                    mock(GeneratedColumnFlusher.class), mock(ExistingColumnPreloader.class), mock(QueuedColumnSender.class),
                    mock(ChunkyGenerationService.class));
        }

        @Override
        public void close() { service.shutdown(); }
    }

    /** The tickets of one level and the chunks they load. */
    private static final class Chunks extends DistanceManager {
        final ServerLevel level = mock(ServerLevel.class);
        int loads;
        int unloads;
        private final Long2ObjectOpenHashMap<ChunkHolder> holders = new Long2ObjectOpenHashMap<>();

        Chunks(MinecraftServer server) {
            super(Runnable::run, Runnable::run);
            ServerChunkCache cache = mock(ServerChunkCache.class);
            RegistryAccess registries = mock(RegistryAccess.class);
            LevelChunk chunk = mock(LevelChunk.class);
            when(level.getServer()).thenReturn(server);
            when(level.dimension()).thenReturn(Level.OVERWORLD);
            when(level.dimensionType()).thenReturn(mock(DimensionType.class));
            when(level.getLightEngine()).thenReturn(mock(LevelLightEngine.class));
            when(level.registryAccess()).thenReturn(registries);
            when(registries.registryOrThrow(Registries.BIOME)).thenReturn(mock(Registry.class));
            when(level.getChunkSource()).thenReturn(cache);
            when(chunk.getSections()).thenReturn(new LevelChunkSection[0]);
            when(cache.getChunkNow(anyInt(), anyInt())).thenAnswer(call ->
                    isFull(call.getArgument(0), call.getArgument(1)) ? chunk : null);
            doAnswer(call -> {
                addRegionTicket(call.<TicketType<Object>>getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3));
                return null;
            }).when(cache).addRegionTicket(any(), any(), anyInt(), any());
            doAnswer(call -> {
                removeRegionTicket(call.<TicketType<Object>>getArgument(0), call.getArgument(1), call.getArgument(2), call.getArgument(3));
                return null;
            }).when(cache).removeRegionTicket(any(), any(), anyInt(), any());
        }

        int held() {
            update();
            return holders.size();
        }

        boolean isFull(int x, int z) {
            update();
            ChunkHolder holder = holders.get(ChunkPos.asLong(x, z));
            return holder != null && ChunkLevel.fullStatus(holder.getTicketLevel()).isOrAfter(FullChunkStatus.FULL);
        }

        Map<Long, Integer> levels() {
            update();
            Map<Long, Integer> levels = new HashMap<>();
            holders.forEach((pos, holder) -> levels.put(pos, holder.getTicketLevel()));
            return levels;
        }

        /** A level that rises passes through "unloaded" while it is worked out, so only what ends there is unloaded, as in the game. */
        void update() {
            runAllUpdates(null);
            int before = holders.size();
            holders.values().removeIf(holder -> !ChunkLevel.isLoaded(holder.getTicketLevel()));
            unloads += before - holders.size();
        }

        @Override
        protected boolean isChunkToRemove(long pos) { return false; }

        @Override
        protected ChunkHolder getChunk(long pos) { return holders.get(pos); }

        @Override
        protected ChunkHolder updateChunkScheduling(long pos, int ticketLevel, ChunkHolder holder, int oldTicketLevel) {
            if (holder != null) {
                holder.setTicketLevel(ticketLevel);
            } else if (ChunkLevel.isLoaded(ticketLevel)) {
                holders.put(pos, new ChunkHolder(new ChunkPos(pos), ticketLevel, LevelHeightAccessor.create(0, 16), null, null, null));
                loads++;
            }
            return null;
        }
    }
}
