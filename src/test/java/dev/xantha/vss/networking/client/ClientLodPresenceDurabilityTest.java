package dev.xantha.vss.networking.client;

import static org.junit.jupiter.api.Assertions.*;
import dev.xantha.vss.common.PositionUtil;
import dev.xantha.vss.compat.ModCompat;
import dev.xantha.vss.compat.VoxyIngestTracker;
import dev.xantha.vss.compat.VoxyRealCoveragePersistence;
import dev.xantha.vss.compat.VoxyStorageRun;
import dev.xantha.vss.networking.payloads.SessionConfigS2CPayload;
import dev.xantha.vss.testutil.MinecraftTestBootstrap;
import java.lang.reflect.Field;
import java.nio.file.*;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

/** A received column may be remembered by the next game start only if Voxy wrote it to disk. */
class ClientLodPresenceDurabilityTest {
    private static final String SCOPE = "durability";
    private static final long FIRST = PositionUtil.packPosition(3, -5), SECOND = PositionUtil.packPosition(4, -5);
    @TempDir Path game;
    private Object previousMinecraft;

    @BeforeAll static void bootstrap() throws Exception {
        if (net.neoforged.fml.loading.FMLPaths.GAMEDIR.get() == null)
            net.neoforged.fml.loading.FMLPaths.loadAbsolutePaths(Files.createTempDirectory("vss-durability"));
        MinecraftTestBootstrap.initialize();
    }
    @BeforeEach void startGame() throws Exception {
        var unsafe = unsafe();
        Object minecraft = unsafe.allocateInstance(Minecraft.class);
        unsafe.putObject(minecraft, unsafe.objectFieldOffset(Minecraft.class.getDeclaredField("gameDirectory")), game.toFile());
        previousMinecraft = minecraft(minecraft);
        nextGameStart();
    }
    @AfterEach void restore() throws Exception { nextGameStart(); minecraft(previousMinecraft); }

    @Test void onlyColumnsOfASessionWhoseStorageClosedSurviveTheNextGameStart() throws Exception {
        Object storage = openStorage();
        receive(FIRST);
        ClientLodPresenceCache.flush();
        nextGameStart(); // The process was killed: Voxy never flushed what it held.
        assertFalse(known(FIRST));

        storage = openStorage();
        receive(FIRST);
        ClientLodPresenceCache.flush();
        VoxyStorageRun.flushed(storage);
        nextGameStart();
        assertTrue(known(FIRST));

        ClientLodPresenceCache.flush(); // The rewritten file no longer depends on the list of closed runs.
        assertFalse(Files.exists(game.resolve("vss-lod-presence.closed")));
        Object later = openStorage();
        receive(SECOND);
        ClientLodPresenceCache.flush();
        nextGameStart();
        assertTrue(known(FIRST));
        assertFalse(known(SECOND));
        VoxyStorageRun.flushed(later);
    }

    @Test void leavingForgetsColumnsVoxyHadNotFinishedAndRefusesLaterOnes() throws Exception {
        Object storage = openStorage();
        var finished = VoxyIngestTracker.begin(new Object(), PositionUtil.unpackX(FIRST), PositionUtil.unpackZ(FIRST));
        VoxyIngestTracker.begin(new Object(), PositionUtil.unpackX(SECOND), PositionUtil.unpackZ(SECOND));
        receive(FIRST);
        receive(SECOND);
        VoxyIngestTracker.complete(finished);
        LodRequestManager manager = leave();
        AtomicBoolean processed = new AtomicBoolean();
        assertFalse(manager.processLocalPregenColumn(Level.OVERWORLD, 9, 9, 100L, new int[0], () -> { processed.set(true); return true; }));
        assertEquals(LodRequestManager.ColumnProcessingResult.STALE,
                manager.processColumnIfCurrent(-1, Level.OVERWORLD, 9, 9, 100L, new int[0], () -> { processed.set(true); return true; }));
        assertFalse(processed.get());
        VoxyStorageRun.flushed(storage);
        nextGameStart();
        assertTrue(known(FIRST));
        assertFalse(known(SECOND));
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aFailedSaveOnLeavingNeverConfirmsTheOlderFile(boolean voxyClosesFirst) throws Exception {
        Object storage = openStorage();
        VoxyIngestTracker.begin(new Object(), PositionUtil.unpackX(FIRST), PositionUtil.unpackZ(FIRST));
        receive(FIRST);
        ClientLodPresenceCache.flush();
        if (voxyClosesFirst) VoxyStorageRun.flushed(storage);
        Path blocked = Files.createDirectory(game.resolve("vss-lod-presence.dat.tmp"));
        Path occupant = Files.createFile(blocked.resolve("occupied"));
        leave();
        if (!voxyClosesFirst) VoxyStorageRun.flushed(storage);
        nextGameStart();
        assertFalse(known(FIRST));

        Files.delete(occupant);
        Files.delete(blocked);
        storage = openStorage();
        receive(SECOND);
        ClientLodPresenceCache.flush();
        VoxyStorageRun.flushed(storage);
        nextGameStart();
        assertTrue(known(SECOND));
    }

    @Test void restartingVoxyWithUnfinishedColumnsDoesNotConfirmTheSessionBeforeLeaving() throws Exception {
        Object storage = openStorage();
        VoxyIngestTracker.begin(new Object(), PositionUtil.unpackX(FIRST), PositionUtil.unpackZ(FIRST));
        receive(FIRST);
        receive(SECOND);
        ClientLodPresenceCache.flush();
        VoxyIngestTracker.reset();
        assertTrue(VoxyIngestTracker.hasEvictedColumns());
        VoxyStorageRun.flushed(storage); // Voxy dropped its queue, but VSS stays in the world.
        assertFalse(VoxyStorageRun.current().closed());
        Object restarted = openStorage();
        receive(SECOND);
        ClientLodPresenceCache.flush();
        nextGameStart(); // killed
        assertFalse(known(FIRST));

        storage = openStorage();
        VoxyIngestTracker.begin(new Object(), PositionUtil.unpackX(FIRST), PositionUtil.unpackZ(FIRST));
        receive(FIRST);
        receive(SECOND);
        VoxyStorageRun.flushed(storage);
        restarted = openStorage();
        leave();
        VoxyStorageRun.flushed(restarted);
        nextGameStart();
        assertFalse(known(FIRST));
        assertTrue(known(SECOND));
    }

    @Test void switchingDimensionsCannotConfirmAFileThatStillListsALostColumn() throws Exception {
        Object storage = openStorage();
        VoxyIngestTracker.enterDimension(Level.OVERWORLD);
        VoxyIngestTracker.begin(new Object(), PositionUtil.unpackX(FIRST), PositionUtil.unpackZ(FIRST));
        receive(FIRST);
        ClientLodPresenceCache.flush();
        VoxyIngestTracker.reset();
        VoxyIngestTracker.enterDimension(Level.NETHER);
        assertFalse(VoxyIngestTracker.hasEvictedColumns());
        VoxyStorageRun.flushed(storage);
        assertFalse(VoxyStorageRun.current().closed(), "the other dimension still has a lost column");
        Object restarted = openStorage();
        VoxyIngestTracker.takeColumnsLostElsewhere((dimension, packed) -> {
            assertEquals(Level.OVERWORLD, dimension);
            ClientLodPresenceCache.removeColumn(SCOPE, dimension, packed);
        });
        assertFalse(known(FIRST));
        VoxyStorageRun.flushed(restarted);
        assertTrue(VoxyStorageRun.current().closed());
        nextGameStart(); // Killed before the next presence save.
        assertFalse(known(FIRST));
    }

    @Test void leavingEndsASessionWhoseVoxyWasAlreadyClosed() throws Exception {
        Object storage = openStorage();
        VoxyIngestTracker.begin(new Object(), PositionUtil.unpackX(FIRST), PositionUtil.unpackZ(FIRST));
        receive(FIRST);
        receive(SECOND);
        VoxyStorageRun.flushed(storage);
        leave();
        nextGameStart();
        assertFalse(known(FIRST));
        assertTrue(known(SECOND));
    }

    @Test void aFailedSectionSaveKeepsTheSessionUnconfirmed() throws Exception {
        Object storage = openStorage();
        receive(FIRST);
        VoxyRealCoveragePersistence.completeBatch(new Object(), false);
        ClientLodPresenceCache.flush();
        VoxyStorageRun.flushed(storage);
        nextGameStart();
        assertFalse(known(FIRST));
    }

    @Test void closingStorageNeverWaitsForThePresenceCache() throws Exception {
        Object storage = openStorage();
        receive(FIRST);
        // The cache asks Voxy for its world under this lock, and Voxy's cleaner closes storages under its world lock.
        synchronized (ClientLodPresenceCache.class) {
            Thread cleaner = new Thread(() -> VoxyStorageRun.flushed(storage));
            cleaner.setDaemon(true);
            cleaner.start();
            assertTrue(cleaner.join(Duration.ofSeconds(10)));
        }
        assertEquals(Long.BYTES, Files.size(game.resolve("vss-lod-presence.closed")));
    }

    private static LodRequestManager leave() throws Exception {
        LodRequestManager manager = new LodRequestManager(SCOPE);
        manager.onSessionConfig(new SessionConfigS2CPayload(1, true, 128, 0, 0, 0, 0, 0, 128, true, 0L, 1L));
        manager.lastDimension = Level.OVERWORLD;
        Field current = field(VSSClientNetworking.class, "requestManager");
        Object previous = current.get(null);
        Field voxy = field(ModCompat.class, "voxyLoaded");
        boolean loaded = voxy.getBoolean(null);
        current.set(null, manager);
        voxy.setBoolean(null, true);
        try { VSSClientNetworking.stopClientSessionForWorldShutdown(); }
        finally { voxy.setBoolean(null, loaded); current.set(null, previous); }
        return manager;
    }
    private static void receive(long packed) {
        ClientLodPresenceCache.recordColumn(SCOPE, Level.OVERWORLD, packed, 100L, new int[] {-4, 0});
    }
    private static boolean known(long packed) {
        return ClientLodPresenceCache.sectionManifest(SCOPE, Level.OVERWORLD, packed) != null;
    }
    /** Drops what a process holds in memory, whether it was killed or ended. */
    private static void nextGameStart() throws Exception {
        ((Set<?>) field(VoxyStorageRun.class, "OPEN").get(null)).clear();
        field(VoxyStorageRun.class, "current").set(null, field(VoxyStorageRun.class, "NONE").get(null));
        var reset = VoxyIngestTracker.class.getDeclaredMethod("resetWorld");
        reset.setAccessible(true);
        reset.invoke(null);
        ((Map<?, ?>) field(ClientLodPresenceCache.class, "scopes").get(null)).clear();
        field(ClientLodPresenceCache.class, "loaded").setBoolean(null, false);
        field(ClientLodPresenceCache.class, "dirty").setBoolean(null, false);
        field(ClientLodPresenceCache.class, "saveFailed").setBoolean(null, false);
        field(ClientLodPresenceCache.class, "obsoleteClosedRuns").set(null, Set.of());
    }

    /** A storage created by a Voxy whose engine carries VSS's close hook. */
    private static Object openStorage() throws Exception {
        String engine = "me.cortex.voxy.common.world.WorldEngine", storage = "test.voxy.Storage";
        ClassLoader voxy = new ClassLoader(ClientLodPresenceDurabilityTest.class.getClassLoader()) {
            @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                Class<?> loaded = findLoadedClass(name);
                if (loaded != null) return loaded;
                if (!name.equals(engine) && !name.equals(storage)) return super.loadClass(name, resolve);
                byte[] bytes = type(name, name.equals(engine));
                return defineClass(name, bytes, 0, bytes.length);
            }
        };
        Object instance = voxy.loadClass(storage).getConstructor().newInstance();
        VoxyRealCoveragePersistence.register(instance, new Object(), new Object());
        return instance;
    }
    private static byte[] type(String name, boolean hooked) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", null);
        var constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN); constructor.visitMaxs(0, 0); constructor.visitEnd();
        if (hooked) {
            var marker = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "vss$storageCloseReady", "()Z", null, null);
            marker.visitCode(); marker.visitInsn(Opcodes.ICONST_1); marker.visitInsn(Opcodes.IRETURN);
            marker.visitMaxs(0, 0); marker.visitEnd();
        }
        writer.visitEnd();
        return writer.toByteArray();
    }
    private static Object minecraft(Object replacement) throws Exception {
        var unsafe = unsafe();
        Field instance = Minecraft.class.getDeclaredField("instance");
        Object base = unsafe.staticFieldBase(instance), previous = unsafe.getObject(base, unsafe.staticFieldOffset(instance));
        unsafe.putObject(base, unsafe.staticFieldOffset(instance), replacement);
        return previous;
    }
    private static sun.misc.Unsafe unsafe() throws Exception {
        return (sun.misc.Unsafe) field(sun.misc.Unsafe.class, "theUnsafe").get(null);
    }
    private static Field field(Class<?> type, String name) throws Exception {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
