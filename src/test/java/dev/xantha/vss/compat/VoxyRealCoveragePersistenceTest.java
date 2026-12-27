package dev.xantha.vss.compat;

import static org.junit.jupiter.api.Assertions.*;
import dev.xantha.vss.testutil.ObservedVoxyStorage;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class VoxyRealCoveragePersistenceTest {
    @TempDir Path directory;
    @BeforeEach void reset() throws Exception { VoxyRealCoveragePersistence.reset(); VoxySectionPosition.bind(LegacyKeys.class); }
    @AfterEach void resetKeys() throws Exception { VoxySectionPosition.bind(LegacyKeys.class); }
    public static final class LegacyKeys {
        public static long getWorldSectionId(int lod, int x, int y, int z) {
            return ((long) lod << 60) | ((long) (y & 255) << 52) | ((long) (z & 0xffffff) << 28) | ((long) (x & 0xffffff) << 4);
        }
    }
    public static final class ExtendedKeys {
        public static long getWorldSectionId(int lod, int x, int y, int z) {
            if (y >= -128 && y <= 127) return LegacyKeys.getWorldSectionId(lod, x, y, z);
            return ((long) lod << 60) | ((long) (y & 4095) << 48) | ((long) (z & 0xffffff) << 24) | ((long) (x & 0x7fffff) << 1) | 1;
        }
    }

    public static final class Tracker { public final Object engine; Tracker(Object engine) { this.engine = engine; } }
    public static final class Section {
        public final long key; public final Tracker tracker;
        Section(Object engine, int lod, int x, int y, int z) {
            key = VoxySectionPosition.key(lod, x >> (lod + 1), y >> (lod + 1), z >> (lod + 1));
            tracker = new Tracker(engine);
        }
    }
    record Session(Object storage, Object engine) { }
    Session session(String identity) {
        Session session = new Session(new Object(), new Object());
        VoxyRealCoveragePersistence.register(session.storage, directory, identity);
        assertTrue(VoxyRealCoveragePersistence.bind(session.engine, session.storage));
        return session;
    }
    void image(Session s, int lod, int x, int y, int z, byte[] bytes, boolean saving, boolean success) {
        Object token = VoxyRealCoveragePersistence.begin(s.storage, new Section(s.engine, lod, x, y, z), saving);
        assertNotNull(token);
        if (bytes != null) VoxyRealCoveragePersistence.capture(ByteBuffer.wrap(bytes));
        VoxyRealCoveragePersistence.finish(token, success);
    }
    /** Its proofs reach the files later, at the latest when Voxy closes the storage. */
    Session observedSession(String identity) throws Exception {
        Session session = new Session(ObservedVoxyStorage.create(), new Object());
        VoxyRealCoveragePersistence.register(session.storage, directory, identity);
        assertTrue(VoxyRealCoveragePersistence.bind(session.engine, session.storage));
        return session;
    }
    /** In a region of its own per eight chunks of x. */
    void save(Session s, int x, byte[] bytes) {
        VoxyRealCoveragePersistence.committed(s.engine, x, 0, 0);
        image(s, 0, x, 0, 0, bytes, true, true);
    }
    boolean restores(Session s, int x, byte[] bytes) {
        image(s, 0, x, 0, 0, bytes, false, true);
        return VoxyRealCoveragePersistence.contains(s.engine, x, 0, 0, 0);
    }
    Path journal() throws Exception {
        try (var files = Files.walk(directory)) { return files.filter(p -> p.toString().endsWith(".bin")).findFirst().orElseThrow(); }
    }
    byte[] image(int variant) { byte[] data = new byte[128]; Arrays.fill(data, (byte) variant); return data; }

    void stage(Object batch, Session session, byte[] bytes) {
        var section = new Section(session.engine, 0, 0, 0, 0);
        Object token = VoxyRealCoveragePersistence.beginBatch(batch, section);
        assertNotNull(token);
        VoxyRealCoveragePersistence.captureCodec(ByteBuffer.wrap(bytes), section, true);
        VoxyRealCoveragePersistence.stageBatch(batch, token, true);
    }

    @Test void batchedCoveragePublishesOnlyAfterSuccessfulNativeCommitAndClearsFailedImages() throws Exception {
        Session source = session("batched");
        VoxyRealCoveragePersistence.committed(source.engine, 0, 0, 0);
        Object batch = new Object();
        assertSame(batch, VoxyRealCoveragePersistence.trackBatch(batch, source.storage));
        stage(batch, source, image(1));
        Session reader = session("batched");
        image(reader, 0, 0, 0, 0, image(1), false, true);
        assertFalse(VoxyRealCoveragePersistence.contains(reader.engine, 0, 0, 0, 0));
        VoxyRealCoveragePersistence.completeBatch(batch, false);
        VoxyRealCoveragePersistence.completeBatch(batch, true); // failed data cannot leak into a later commit
        image(reader, 0, 0, 0, 0, image(1), false, true);
        assertFalse(VoxyRealCoveragePersistence.contains(reader.engine, 0, 0, 0, 0));
        stage(batch, source, image(2));
        stage(batch, source, image(3)); // one native batch keeps its last staged image for this key
        VoxyRealCoveragePersistence.completeBatch(batch, true);
        Session reopened = session("batched");
        image(reopened, 0, 0, 0, 0, image(2), false, true);
        assertFalse(VoxyRealCoveragePersistence.contains(reopened.engine, 0, 0, 0, 0));
        image(reopened, 0, 0, 0, 0, image(3), false, true);
        assertTrue(VoxyRealCoveragePersistence.contains(reopened.engine, 0, 0, 0, 0));
    }

    @Test void savesAndLoadsNeverWaitForTheFilesAndClosingWritesEveryProof() throws Exception {
        Session source = observedSession("writer");
        var writer = VoxyRealCoveragePersistence.class.getDeclaredField("WRITER");
        writer.setAccessible(true);
        CountDownLatch busy = new CountDownLatch(1), release = new CountDownLatch(1);
        Thread closing = new Thread(() -> VoxyStorageRun.flushed(source.storage));
        closing.setDaemon(true);
        int regions = 40; // more than stay in memory once they are written
        try {
            ((Executor) writer.get(null)).execute(() -> {
                busy.countDown();
                try { release.await(); } catch (InterruptedException stop) { Thread.currentThread().interrupt(); }
            });
            assertTrue(busy.await(5, TimeUnit.SECONDS));
            for (int region = 0; region < regions; region++) save(source, region * 8, image(1));
            save(source, 1, image(2)); // the same section as x = 0
            Session sameStorage = new Session(source.storage, new Object());
            for (int region = 1; region < regions; region++) assertTrue(restores(sameStorage, region * 8, image(1)));
            assertFalse(restores(sameStorage, 0, image(1)));
            assertTrue(restores(sameStorage, 0, image(2)));
            assertEquals(0, directory.toFile().list().length);
            closing.start();
            assertFalse(closing.join(Duration.ofMillis(100)), "closing must wait for the last proofs");
        } finally { release.countDown(); }
        assertTrue(closing.join(Duration.ofSeconds(10)));

        Path folder = journal().getParent();
        Path moved = Files.move(folder, directory.resolve("moved")); // Windows refuses this while a file inside is open
        Files.move(moved, folder);
        Session reopened = session("writer");
        for (int region = 1; region < regions; region++) assertTrue(restores(reopened, region * 8, image(1)));
        assertFalse(restores(reopened, 0, image(1)));
        assertTrue(restores(reopened, 0, image(2)));
        assertTrue(restores(reopened, 1, image(2)));
    }

    @Test void aGroupOfRecordsCutOffHalfwayKeepsTheCompleteOnes() throws Exception {
        Session source = observedSession("cut-group");
        List<Integer> sections = List.of(0, 2, 4); // one region
        for (int x : sections) save(source, x, image(x));
        VoxyStorageRun.flushed(source.storage);
        Path file = journal();
        byte[] whole = Files.readAllBytes(file);
        Files.write(file, Arrays.copyOf(whole, whole.length - 3));
        Session reopened = session("cut-group");
        List<Integer> lost = sections.stream().filter(x -> !restores(reopened, x, image(x))).toList();
        assertEquals(1, lost.size());
        save(reopened, lost.getFirst(), image(lost.getFirst()));
        Session repaired = session("cut-group");
        for (int x : sections) assertTrue(restores(repaired, x, image(x)));
    }

    /** Regions are written in the order in which they were last used. */
    void awaitWriting(Path file) throws Exception {
        for (long end = System.nanoTime() + 10_000_000_000L; !Files.exists(file) && System.nanoTime() < end;) Thread.sleep(5);
        assertTrue(Files.exists(file));
    }

    @Test void aProofThatCouldNotBeWrittenIsWrittenAlongWithTheNextOnes() throws Exception {
        Session source = observedSession("blocked");
        save(source, 8, image(1));
        for (long end = System.nanoTime() + 10_000_000_000L; directory.toFile().list().length == 0 && System.nanoTime() < end;) Thread.sleep(5);
        Path folder; try (var folders = Files.list(directory)) { folder = folders.findFirst().orElseThrow(); }
        Path blocked = Files.createDirectory(folder.resolve("0_0_0_0.bin"));
        save(source, 0, image(1));
        save(source, 16, image(1));
        awaitWriting(folder.resolve("0_2_0_0.bin"));
        Files.delete(blocked);
        save(source, 24, image(1));
        awaitWriting(folder.resolve("0_3_0_0.bin"));
        assertTrue(restores(session("blocked"), 0, image(1)));
        VoxyStorageRun.flushed(source.storage);
        Session reopened = session("blocked");
        for (int x : List.of(0, 8, 16, 24)) assertTrue(restores(reopened, x, image(1)));
    }

    @Test void aRunIsNotRecordedAsClosedWhileProofsCannotBeWritten() throws Exception {
        Session source = observedSession("unwritten");
        VoxyStorageRun.opened(source.storage);
        VoxyStorageRun run = VoxyStorageRun.current();
        assertNotEquals(0L, run.id());
        save(source, 8, image(1));
        VoxyRealCoveragePersistence.finishWriting(source.storage);
        Path blocked = Files.createDirectory(journal().resolveSibling("0_0_0_0.bin"));
        save(source, 0, image(1));
        VoxyStorageRun.flushed(source.storage);
        assertFalse(run.closed(), "the next game start has to ask for these columns again");
        Files.delete(blocked);
        Session reopened = session("unwritten");
        assertTrue(restores(reopened, 8, image(1)));
        assertFalse(restores(reopened, 0, image(1)));
    }

    @Test void aFileWithADamagedHeaderStartsOver() throws Exception {
        Session source = session("power-cut");
        save(source, 0, image(1));
        save(source, 2, image(2)); // in the same file
        Path file = journal();
        byte[] damaged = Files.readAllBytes(file);
        Arrays.fill(damaged, 0, 40, (byte) 0);
        Files.write(file, damaged);
        Session reopened = session("power-cut");
        assertFalse(restores(reopened, 0, image(1)));
        save(reopened, 0, image(1));
        Session repaired = session("power-cut");
        assertTrue(restores(repaired, 0, image(1)));
        assertFalse(restores(repaired, 2, image(2)));
    }

    @Test void firstSavedProofRemovesOnlyThisWorldsLossyFolder() throws Exception {
        Path world = directory.resolve("world"), lossy = world.resolve("vss-real-coverage-v1");
        Path similar = world.resolve("vss-real-coverage-v10/a.bin"), other = directory.resolve("other/vss-real-coverage-v1/a.bin");
        for (Path file : List.of(lossy.resolve("nested/id/0_0_0_0.bin"), lossy.resolve("id/0_0_0_0.bin"), similar, other)) {
            Files.createDirectories(file.getParent()); Files.write(file, new byte[]{1});
        }
        Session source = new Session(new Object(), new Object());
        VoxyRealCoveragePersistence.register(source.storage, world.resolve("vss-real-coverage-v2"), "world");
        assertTrue(VoxyRealCoveragePersistence.bind(source.engine, source.storage));
        VoxyRealCoveragePersistence.committed(source.engine, 0, 0, 0);
        image(source, 0, 0, 0, 0, image(1), true, false);
        assertTrue(Files.exists(lossy), "a failed native save must not count as the new folder");
        image(source, 0, 0, 0, 0, image(1), true, true);
        for (long end = System.nanoTime() + 10_000_000_000L; Files.exists(lossy) && System.nanoTime() < end;) Thread.sleep(5);
        assertFalse(Files.exists(lossy));
        assertTrue(Files.exists(world.resolve("vss-real-coverage-v2")));
        assertTrue(Files.exists(similar)); assertTrue(Files.exists(other));
    }

    @Test void lossyFolderThatIsOrContainsALinkIsLeftUntouched() throws Exception {
        Path target = Files.createDirectories(directory.resolve("target")), kept = Files.write(target.resolve("kept"), new byte[]{1});
        Path folder = Files.createDirectories(directory.resolve("folder")), file = Files.write(folder.resolve("a.bin"), new byte[]{1});
        for (Path link : List.of(directory.resolve("vss-real-coverage-v1"), folder.resolve("z"))) {
            link(link, target);
            try {
                assertThrows(java.io.IOException.class, () -> VoxyObsoleteCoverage.remove(link.startsWith(folder) ? folder : link));
                assertTrue(Files.exists(link)); assertTrue(Files.exists(kept)); assertTrue(Files.exists(file));
            } finally { Files.deleteIfExists(link); }
        }
    }
    /** A junction needs no privilege on Windows, and Java reports it as a directory. */
    private static void link(Path link, Path target) throws Exception {
        if (!System.getProperty("os.name").startsWith("Windows")) { Files.createSymbolicLink(link, target); return; }
        assertEquals(0, new ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start().waitFor());
    }

    @Test void stagedBatchesReleaseStripeLocksBeforeCollectingAnotherSection() throws Exception {
        Session source = session("unlocked-batch");
        VoxyRealCoveragePersistence.committed(source.engine, 0, 0, 0);
        Object batch = VoxyRealCoveragePersistence.trackBatch(new Object(), source.storage);
        stage(batch, source, image(1));
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try { worker.submit(() -> stage(batch, source, image(2))).get(3, TimeUnit.SECONDS); }
        finally { worker.shutdownNow(); }
        VoxyRealCoveragePersistence.completeBatch(batch, true);
        Session reader = session("unlocked-batch");
        image(reader, 0, 0, 0, 0, image(2), false, true);
        assertTrue(VoxyRealCoveragePersistence.contains(reader.engine, 0, 0, 0, 0));
    }

    @Test void codecObserversIgnoreOtherSectionsAndTheWrongIoDirection() {
        Session source = session("codec-scope");
        VoxyRealCoveragePersistence.committed(source.engine, 0, 0, 0);
        var section = new Section(source.engine, 0, 0, 0, 0);
        Object token = VoxyRealCoveragePersistence.begin(source.storage, section, true);
        VoxyRealCoveragePersistence.captureCodec(ByteBuffer.wrap(image(1)), new Section(source.engine, 0, 0, 0, 0), true);
        VoxyRealCoveragePersistence.captureCodec(ByteBuffer.wrap(image(2)), section, false);
        VoxyRealCoveragePersistence.finish(token, true);
        Session reader = session("codec-scope");
        for (int variant : new int[]{1, 2}) {
            image(reader, 0, 0, 0, 0, image(variant), false, true);
            assertFalse(VoxyRealCoveragePersistence.contains(reader.engine, 0, 0, 0, 0));
        }
    }

    @Test void groupedRuntimeCoverageMatchesIndividualCellsAcrossSignedBoundaries() {
        var engine=new Object();var coverage=VoxyRealCoverage.of(engine);
        for(int y=-40;y<40;y++)if(Math.floorMod(y,5)!=1)coverage.mark(-3,y,5);
        for(int start=-42;start<=42;start++)for(int count=0;count<=32;count++) {
            int expected=0;
            for(int i=0;i<count;i++)if(coverage.containsSection(-3,start+i,5))expected|=1<<i;
            assertEquals(expected,coverage.coverageMask(-3,start,5,count,0));
            assertEquals(0,coverage.coverageMask(-2,start,5,count,0));
        }
    }
    @Test void groupedSavedCoverageMatchesIndividualCellsAcrossAllLods() {
        Session original=session("grouped-masks");
        for(int y=-36;y<36;y++)if(Math.floorMod(y,5)!=1)VoxyRealCoveragePersistence.committed(original.engine,-3,y,5);
        for(int lod=0;lod<=4;lod++)for(int y=-36;y<36;y+=1<<(lod+1))
            image(original,lod,-3,y,5,image(lod),true,true);
        VoxyRealCoveragePersistence.reset();Session restored=session("grouped-masks");
        for(int lod=0;lod<=4;lod++)for(int y=-36;y<36;y+=1<<(lod+1))
            image(restored,lod,-3,y,5,image(lod),false,true);
        for(int lod=0;lod<=4;lod++)for(int start=-42;start<=42;start++)for(int count=0;count<=32;count++) {
            int expected=0;
            for(int i=0;i<count;i++)if(VoxyRealCoveragePersistence.contains(restored.engine,-3,start+i,5,lod))expected|=1<<i;
            assertEquals(expected,VoxyRealCoveragePersistence.coverageMask(restored.engine,-3,start,5,count,lod));
        }
    }

    @Test void reopeningRestoresOnlyTheIndividuallyVerifiedLodAndCovered16Cube() {
        Session a = session("world-overworld");
        assertEquals(31, VoxyRealCoveragePersistence.committed(a.engine, -3, 2, 5));
        assertEquals(0, VoxyRealCoveragePersistence.committed(a.engine, -3, 2, 5));
        for (int lod = 0; lod <= 4; lod++) image(a, lod, -3, 2, 5, image(lod), true, true);
        VoxyRealCoveragePersistence.reset();
        Session b = session("world-overworld");
        for (int lod = 0; lod <= 4; lod++) {
            assertFalse(VoxyRealCoveragePersistence.contains(b.engine, -3, 2, 5, lod));
            image(b, lod, -3, 2, 5, image(lod), false, true);
            assertTrue(VoxyRealCoveragePersistence.contains(b.engine, -3, 2, 5, lod));
            int shift = lod + 1;
            assertTrue(VoxyRealCoveragePersistence.binding(b.engine).hasRestoredNode(-3>>shift,2>>shift,5>>shift,lod));
            assertFalse(VoxyRealCoveragePersistence.contains(b.engine, -3, 3, 5, lod));
            assertFalse(VoxyRealCoveragePersistence.contains(b.engine, -2, 2, 5, lod));
            assertEquals(1 << 3, VoxyRealCoveragePersistence.coverageMask(b.engine, -3, -1, 5, 8, lod));
            if (lod < 4) assertFalse(VoxyRealCoveragePersistence.contains(b.engine, -3, 2, 5, lod + 1));
        }
    }

    @Test void aBorrowedCoverageReaderSeesRestoredProofAndExpiresOnDisconnect() {
        Session original = session("borrowed-coverage");
        VoxyRealCoveragePersistence.committed(original.engine, -3, 2, 5);
        image(original, 4, -3, 2, 5, image(4), true, true);
        VoxyRealCoveragePersistence.reset();
        Session restored = session("borrowed-coverage");
        var reader = VoxyRealCoveragePersistence.binding(restored.engine);
        assertNotNull(reader);
        assertFalse(reader.contains(-3, 2, 5, 4));
        image(restored, 4, -3, 2, 5, image(4), false, true);
        assertTrue(reader.contains(-3, 2, 5, 4));
        assertEquals(1 << 3, reader.coverageMask(-3, -1, 5, 8, 4));
        VoxyRealCoveragePersistence.reset();
        assertFalse(reader.contains(-3, 2, 5, 4));
        assertEquals(0, reader.coverageMask(-3, -1, 5, 8, 4));
    }

    @Test void airNeedsASavedImageAndOldNativeImagesNeverGainNewCoverage() {
        Session a = session("air");
        VoxyRealCoveragePersistence.committed(a.engine, 0, 0, 0);
        image(a, 0, 0, 0, 0, image(0), true, true);
        VoxyRealCoveragePersistence.committed(a.engine, 1, 0, 0); // new authority after the saved snapshot
        VoxyRealCoveragePersistence.reset();
        Session b = session("air");
        image(b, 0, 0, 0, 0, image(0), false, true);
        assertTrue(VoxyRealCoveragePersistence.contains(b.engine, 0, 0, 0, 0));
        assertFalse(VoxyRealCoveragePersistence.contains(b.engine, 1, 0, 0, 0));
        image(b, 1, 0, 0, 0, null, false, false);
        assertFalse(VoxyRealCoveragePersistence.contains(b.engine, 0, 0, 0, 1));
    }

    @Test void nativeWriteFailureMissingCorruptAndDifferentImagesDoNotRestore() {
        Session a = session("fail");
        VoxyRealCoveragePersistence.committed(a.engine, 3, 4, 5);
        image(a, 0, 3, 4, 5, image(1), true, false);
        Session b = session("fail");
        image(b, 0, 3, 4, 5, image(1), false, true);
        assertFalse(VoxyRealCoveragePersistence.contains(b.engine, 3, 4, 5, 0));
        image(a, 0, 3, 4, 5, image(1), true, true);
        Session c = session("fail");
        image(c, 0, 3, 4, 5, image(2), false, true);
        assertFalse(VoxyRealCoveragePersistence.contains(c.engine, 3, 4, 5, 0));
        image(c, 0, 3, 4, 5, image(1), false, false);
        assertFalse(VoxyRealCoveragePersistence.contains(c.engine, 3, 4, 5, 0));
        image(c, 0, 3, 4, 5, image(1), false, true);
        assertTrue(VoxyRealCoveragePersistence.contains(c.engine, 3, 4, 5, 0));
        image(c, 0, 3, 4, 5, null, false, false);
        assertFalse(VoxyRealCoveragePersistence.contains(c.engine, 3, 4, 5, 0));
    }

    @Test void snapshotTakenBeforeSerializationExcludesLaterCommittedCoverage() {
        Session a = session("snapshot");
        VoxyRealCoveragePersistence.committed(a.engine, 0, 0, 0);
        Object token = VoxyRealCoveragePersistence.begin(a.storage, new Section(a.engine, 0, 0, 0, 0), true);
        VoxyRealCoveragePersistence.capture(ByteBuffer.wrap(image(4)));
        VoxyRealCoveragePersistence.committed(a.engine, 1, 0, 0);
        VoxyRealCoveragePersistence.finish(token, true);
        Session b = session("snapshot");
        image(b, 0, 0, 0, 0, image(4), false, true);
        assertTrue(VoxyRealCoveragePersistence.contains(b.engine, 0, 0, 0, 0));
        assertFalse(VoxyRealCoveragePersistence.contains(b.engine, 1, 0, 0, 0));
    }

    @Test void disconnectRevokesQueriesAndLateLoadsButPreservesNativeShutdownSaves() {
        Session a = session("epochs");
        VoxyRealCoveragePersistence.committed(a.engine, 0, 0, 0);
        VoxyRealCoveragePersistence.reset();
        image(a, 0, 0, 0, 0, image(0), true, true); // native shutdown AFTER disconnect
        Session b = session("epochs");
        Object token = VoxyRealCoveragePersistence.begin(b.storage, new Section(b.engine, 0, 0, 0, 0), false);
        VoxyRealCoveragePersistence.capture(ByteBuffer.wrap(image(0)));
        VoxyRealCoveragePersistence.reset();
        VoxyRealCoveragePersistence.finish(token, true);
        assertFalse(VoxyRealCoveragePersistence.contains(b.engine, 0, 0, 0, 0));
        Session c = session("epochs");
        image(c, 0, 0, 0, 0, image(0), false, true);
        assertTrue(VoxyRealCoveragePersistence.contains(c.engine, 0, 0, 0, 0));
    }

    @Test void reusedStorageAndDifferentWorldsKeepSeparateEngineCoverage() {
        Session a = session("world-a");
        VoxyRealCoveragePersistence.committed(a.engine, 0, 0, 0);
        image(a, 0, 0, 0, 0, image(0), true, true);
        Object recreated = new Object();
        assertTrue(VoxyRealCoveragePersistence.bind(recreated, a.storage));
        assertFalse(VoxyRealCoveragePersistence.contains(recreated, 0, 0, 0, 0));
        image(new Session(a.storage, recreated), 0, 0, 0, 0, image(0), false, true);
        assertTrue(VoxyRealCoveragePersistence.contains(recreated, 0, 0, 0, 0));
        Session other = session("world-b");
        image(other, 0, 0, 0, 0, image(0), false, true);
        assertFalse(VoxyRealCoveragePersistence.contains(other.engine, 0, 0, 0, 0));
    }

    @Test void truncatedTailIsIgnoredAndRepairedOnTheNextSave() throws Exception {
        Session a = session("truncated");
        VoxyRealCoveragePersistence.committed(a.engine, 0, 0, 0);
        image(a, 0, 0, 0, 0, image(0), true, true);
        Path file;
        try (var files = Files.walk(directory)) { file = files.filter(p -> p.toString().endsWith(".bin")).findFirst().orElseThrow(); }
        Files.write(file, new byte[]{0, 0, 0, 100, 1, 2, 3}, StandardOpenOption.APPEND);
        Session b = session("truncated");
        image(b, 0, 0, 0, 0, image(0), false, true);
        assertTrue(VoxyRealCoveragePersistence.contains(b.engine, 0, 0, 0, 0));
        VoxyRealCoveragePersistence.committed(b.engine, 1, 0, 0);
        image(b, 0, 0, 0, 0, image(1), true, true);
        Session c = session("truncated");
        image(c, 0, 0, 0, 0, image(1), false, true);
        assertTrue(VoxyRealCoveragePersistence.contains(c.engine, 1, 0, 0, 0));
    }

    @Test void byteBufferPositionIsPreservedAndReusedBuffersAreNotRetained() {
        Session a = session("buffer");
        VoxyRealCoveragePersistence.committed(a.engine, 0, 0, 0);
        Object token = VoxyRealCoveragePersistence.begin(a.storage, new Section(a.engine, 0, 0, 0, 0), true);
        ByteBuffer data = ByteBuffer.wrap(image(7)); data.position(16); data.limit(112);
        VoxyRealCoveragePersistence.capture(data);
        assertEquals(16, data.position()); assertEquals(112, data.limit());
        Arrays.fill(data.array(), (byte) 8);
        VoxyRealCoveragePersistence.finish(token, true);
        Session b = session("buffer");
        byte[] original = new byte[96]; Arrays.fill(original, (byte) 7);
        image(b, 0, 0, 0, 0, original, false, true);
        assertTrue(VoxyRealCoveragePersistence.contains(b.engine, 0, 0, 0, 0));
    }

    @Test void coverageQueriesNeverCreateFilesOrGrantHistoricalNativeAir() {
        Session a = session("historic");
        for (int i = 0; i < 10000; i++) {
            assertFalse(VoxyRealCoveragePersistence.contains(a.engine, i, -4, i, 4));
            assertEquals(0, VoxyRealCoveragePersistence.coverageMask(a.engine, i, -4, i, 32, 4));
        }
        assertEquals(0, directory.toFile().list().length);
    }

    @Test void extendedHeightKeysDoNotAliasTheLegacyVerticalPeriod() throws Exception {
        VoxySectionPosition.bind(ExtendedKeys.class);
        Session a = session("extended");
        VoxyRealCoveragePersistence.committed(a.engine, -17, 600, 100);
        for (int lod = 0; lod <= 4; lod++) image(a, lod, -17, 600, 100, image(lod), true, true);
        Session b = session("extended");
        for (int lod = 0; lod <= 4; lod++) {
            image(b, lod, -17, 600, 100, image(lod), false, true);
            assertTrue(VoxyRealCoveragePersistence.contains(b.engine, -17, 600, 100, lod));
            assertFalse(VoxyRealCoveragePersistence.contains(b.engine, -17, 88, 100, lod));
        }
    }

    @Test void compactionRetainsLatestImageAndCorruptRecordsCannotGrantCoverage() throws Exception {
        Session a = session("compact");
        VoxyRealCoveragePersistence.committed(a.engine, 1, 0, 0);
        for (int i = 0; i < 140; i++) image(a, 0, 1, 0, 0, image(i), true, true);
        Path file;
        try (var files = Files.walk(directory)) { file = files.filter(p -> p.toString().endsWith(".bin")).findFirst().orElseThrow(); }
        assertTrue(Files.size(file) < 8192, "Repeated active saves are compacted");
        Session b = session("compact");
        image(b, 0, 1, 0, 0, image(139), false, true);
        assertTrue(VoxyRealCoveragePersistence.contains(b.engine, 1, 0, 0, 0));
        byte[] bytes = Files.readAllBytes(file); bytes[50] ^= 1; Files.write(file, bytes);
        Session c = session("compact");
        image(c, 0, 1, 0, 0, image(139), false, true);
        assertFalse(VoxyRealCoveragePersistence.contains(c.engine, 1, 0, 0, 0));
        VoxyRealCoveragePersistence.committed(c.engine, 0, 0, 0);
        image(c, 0, 0, 0, 0, image(3), true, true);
        Session d = session("compact");
        image(d, 0, 0, 0, 0, image(3), false, true);
        assertTrue(VoxyRealCoveragePersistence.contains(d.engine, 0, 0, 0, 0));
        assertFalse(VoxyRealCoveragePersistence.contains(d.engine, 1, 0, 0, 0));
    }

    @Test void concurrentSavesKeepProofAndActualImageInTheSameOrder() throws Exception {
        Session a = session("concurrent");
        VoxyRealCoveragePersistence.committed(a.engine, 0, 0, 0);
        CountDownLatch firstEntered = new CountDownLatch(1), releaseFirst = new CountDownLatch(1), secondEntered = new CountDownLatch(1);
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            Future<?> first = workers.submit(() -> {
                Object token = VoxyRealCoveragePersistence.begin(a.storage, new Section(a.engine, 0, 0, 0, 0), true);
                try {
                    VoxyRealCoveragePersistence.capture(ByteBuffer.wrap(image(1))); firstEntered.countDown();
                    if (!releaseFirst.await(5, TimeUnit.SECONDS)) throw new AssertionError("save barrier timed out");
                    VoxyRealCoveragePersistence.finish(token, true);
                } catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
            });
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS));
            VoxyRealCoveragePersistence.committed(a.engine, 1, 0, 0);
            Future<?> second = workers.submit(() -> {
                Object token = VoxyRealCoveragePersistence.begin(a.storage, new Section(a.engine, 0, 0, 0, 0), true);
                secondEntered.countDown();
                VoxyRealCoveragePersistence.capture(ByteBuffer.wrap(image(2)));
                VoxyRealCoveragePersistence.finish(token, true);
            });
            assertFalse(secondEntered.await(50, TimeUnit.MILLISECONDS));
            releaseFirst.countDown(); first.get(5, TimeUnit.SECONDS); second.get(5, TimeUnit.SECONDS);
        } finally { releaseFirst.countDown(); workers.shutdownNow(); }
        Session b = session("concurrent");
        image(b, 0, 0, 0, 0, image(2), false, true);
        assertTrue(VoxyRealCoveragePersistence.contains(b.engine, 0, 0, 0, 0));
        assertTrue(VoxyRealCoveragePersistence.contains(b.engine, 1, 0, 0, 0));
    }

    @Test void concurrentJournalChurnBeyondLruCapacityPreservesProofs() throws Exception {
        Session source = session("many-regions");
        var pool = Executors.newFixedThreadPool(6);
        try {
            var jobs = new ArrayList<Future<?>>();
            for (int i = -24; i < 24; i++) {
                int x = i * 8;
                VoxyRealCoveragePersistence.committed(source.engine, x, 0, 0);
                jobs.add(pool.submit(() -> image(source, 0, x, 0, 0, image(x), true, true)));
            }
            for (var job : jobs) job.get(15, TimeUnit.SECONDS);
        } finally { pool.shutdownNow(); }
        var reader = session("many-regions");
        for (int x = -192; x < 192; x += 8) {
            image(reader, 0, x, 0, 0, image(x), false, true);
            assertTrue(VoxyRealCoveragePersistence.contains(reader.engine, x, 0, 0, 0), "column " + x);
        }
    }
}
