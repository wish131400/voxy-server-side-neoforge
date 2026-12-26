package dev.xantha.vss.compat;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import dev.xantha.vss.common.PositionUtil;
import dev.xantha.vss.networking.VSSNetworking;
import dev.xantha.vss.networking.client.LodRequestManager;
import dev.xantha.vss.networking.payloads.BatchChunkRequestC2SPayload;
import dev.xantha.vss.networking.payloads.SessionConfigS2CPayload;
import dev.xantha.vss.testutil.MinecraftTestBootstrap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.IntConsumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

/** What a client asks for after Voxy's full queue evicted sections of columns it had received. */
class EvictedColumnRefreshTest {
    private static final long STAMP = 1_000L;
    private static final int[] SECTIONS = {0};
    @TempDir Path game;
    private final Minecraft minecraft = mock(Minecraft.class);
    private final List<Request> sent = new ArrayList<>();
    private int looked;
    private MockedStatic<VSSNetworking> network;
    private Object previousMinecraft;
    private VoxyIngestBytecodeTest.Probe voxy;
    private LodRequestManager manager;

    private record Request(int id, long position, long timestamp, boolean generation, boolean probe) { }
    private interface Ingest { boolean run() throws Throwable; }

    @BeforeAll static void bootstrap() throws Exception {
        if (net.neoforged.fml.loading.FMLPaths.GAMEDIR.get() == null)
            net.neoforged.fml.loading.FMLPaths.loadAbsolutePaths(Files.createTempDirectory("vss-evicted"));
        MinecraftTestBootstrap.initialize();
    }

    @BeforeEach void join() throws Exception {
        minecraft.player = mock(LocalPlayer.class);
        enter(Level.OVERWORLD);
        field(Minecraft.class, "gameDirectory").set(minecraft, game.toFile());
        previousMinecraft = field(Minecraft.class, "instance").get(null);
        field(Minecraft.class, "instance").set(null, minecraft);
        network = mockStatic(VSSNetworking.class);
        network.when(() -> VSSNetworking.sendToServer(any())).thenAnswer(call -> {
            if (call.getArgument(0) instanceof BatchChunkRequestC2SPayload batch)
                for (int i = 0; i < batch.count(); i++) sent.add(new Request(batch.requestIds()[i], batch.packedPositions()[i],
                        batch.clientTimestamps()[i], batch.allowGeneration()[i], batch.cacheProbe()[i]));
            return null;
        });
        startWorld(64);
    }

    @AfterEach void leave() throws Exception {
        manager.disconnect();
        VoxyIngestTracker.resetWorld();
        VoxyIngestTracker.nanoClock = System::nanoTime;
        for (String handle : List.of("getVoxyConfig", "getEnabled")) field(VoxyCompat.class, handle).set(null, null);
        network.close();
        field(Minecraft.class, "instance").set(null, previousMinecraft);
        forgetPresence();
    }

    @Test void anEvictedColumnIsAskedForExactlyOnceAfterTheQueueIsEmpty() throws Throwable {
        for (int x = 0; x < 3; x++) receive(x, STAMP); // The third section evicts the first.
        voxy.process();
        ticks(20);
        assertEquals(List.of(), requestsFor(0), "Voxy still has sections to do");

        drain();
        ticks(1);
        assertEquals(1, requestsFor(0).size());
        Request again = requestsFor(0).get(0);
        assertTrue(again.timestamp > 0 && again.timestamp < STAMP, "the server only answers a client that has an older column");
        assertFalse(again.generation || again.probe);

        assertEquals(LodRequestManager.ColumnProcessingResult.APPLIED, answer(again, STAMP));
        ticks(40);
        drain();
        ticks(40);
        assertEquals(1, requestsFor(0).size());
        for (int x = 1; x < 3; x++) assertEquals(List.of(), requestsFor(x));
    }

    /** At its node limit the queue reports success and takes nothing. */
    @Test void aColumnTheQueueHadNoRoomForIsAskedForUntilItIsTaken() throws Throwable {
        for (int i = 0; i < 4; i++) voxy.offerNative(new Object(), 100);
        receive(0, STAMP);
        drain();
        Request again = nextRequest();
        assertEquals(STAMP - 1, again.timestamp);

        for (int i = 0; i < 4; i++) voxy.offerNative(new Object(), 100);
        assertEquals(LodRequestManager.ColumnProcessingResult.APPLIED, answer(again, STAMP));
        drain();
        assertEquals(LodRequestManager.ColumnProcessingResult.APPLIED, answer(nextRequest(), STAMP));
        drain();
        assertSettled(STAMP);
        ticks(40);
        assertEquals(2, requestsFor(0).size());
    }

    @Test void aColumnThatIsEvictedEveryTimeWaitsLongerEachTime() throws Throwable {
        receive(0, STAMP);
        evict();
        drain();
        long asked = System.nanoTime();
        ticks(1);
        assertEquals(1, requestsFor(0).size());
        for (long waitMillis = 1_000; waitMillis <= 2_000; waitMillis *= 2) {
            int before = requestsFor(0).size();
            answer(requestsFor(0).get(before - 1), STAMP);
            evict();
            drain();
            long tick;
            do {
                Thread.sleep(5);
                tick = System.nanoTime();
                assertTrue(tick - asked < 30_000_000_000L, "never asked for again");
                ticks(1);
            } while (requestsFor(0).size() == before);
            assertTrue(System.nanoTime() - asked >= waitMillis * 1_000_000, "asked again within " + waitMillis + " ms");
            assertEquals(before + 1, requestsFor(0).size());
            asked = tick;
        }
    }

    @Test void aLongListIsAskedForInPartsThatCannotFillTheQueueAgain() throws Throwable {
        for (int x = -40; x < 40; x++) {
            receive(x, STAMP);
            evict();
            drain();
        }
        ticks(40);
        var first = refreshes();
        assertEquals(64, first.size());
        for (Request request : first) deliver(request.id, request.position, STAMP, () -> true);
        ticks(40);
        assertEquals(80, refreshes().size());
        assertEquals(80, refreshes().stream().map(Request::position).distinct().count());
    }

    @Test void withoutAnEvictionEveryRequestStaysTheSame() throws Throwable {
        startAgain(6);
        List<Request> untouched = requestsWhile(false);
        startAgain(6);
        List<Request> busy = requestsWhile(true);
        assertTrue(untouched.size() > 170, "every column once and the changed ones again");
        assertEquals(untouched, busy);
    }

    /** Several rounds of changes, with Voxy replacing one section by a newer copy and finishing, or without any Voxy work. */
    private List<Request> requestsWhile(boolean voxyWorks) throws Throwable {
        sent.clear();
        long[] changing = {PositionUtil.packPosition(0, 0), PositionUtil.packPosition(1, 0)};
        int answered = 0;
        for (int round = 0; round < 6; round++) {
            long stamp = STAMP + round;
            if (round > 0) manager.onDirtyColumns(changing, new long[] {stamp, stamp});
            ticks(3);
            while (answered < sent.size()) {
                Request request = sent.get(answered++);
                int x = PositionUtil.unpackX(request.position);
                boolean ingest = voxyWorks && (request.position == changing[0] || request.position == changing[1]);
                deliver(request.id, request.position, stamp,
                        () -> !ingest || voxy.offer(new Object(), x) && voxy.offer(new Object(), x));
            }
            ticks(3);
            drain();
            ticks(3);
        }
        return List.copyOf(sent);
    }

    @Test void aNewerDeliveryMakesTheExtraRequestUnnecessary() throws Throwable {
        for (int x = 0; x < 3; x++) receive(x, STAMP);
        drain();
        receive(0, STAMP + 1);
        drain();
        ticks(40);
        assertEquals(List.of(), requestsFor(0));
    }

    /** The terrain add-on refuses a column whose section was dropped while it was being submitted. */
    @Test void aRefusedDeliveryIsRetriedOnceAndNotAskedForTwice() throws Throwable {
        ticks(1);
        for (int x = 0; x < 3; x++) answer(requestsFor(x).get(0), STAMP); // The third section evicts the first.
        Request refused = requestsFor(3).get(0);
        assertEquals(LodRequestManager.ColumnProcessingResult.FAILED, deliver(refused.id, refused.position, STAMP, () -> {
            assertTrue(voxy.offer(new Object(), 3));
            return VoxyIngestTracker.pendingColumn(3, 0);
        }));
        drain();
        long start = System.nanoTime();
        while (requestsFor(3).size() == 1) {
            assertTrue(System.nanoTime() - start < 30_000_000_000L, "never retried");
            Thread.sleep(5);
            ticks(1);
        }
        ticks(40);
        assertEquals(2, requestsFor(3).size());
        assertEquals(2, requestsFor(0).size());
    }

    @Test void anotherDimensionNeverAsksForWhatWasLostInTheLastOne() throws Throwable {
        for (int x = 0; x < 3; x++) receive(x, STAMP); // Evicts 0 before the change.
        voxy.process();
        ticks(1);
        sent.clear();
        enter(Level.NETHER);
        ticks(1);
        voxy.offerNative(new Object(), 50); // Evicts 1 after it.
        for (int x = 0; x < 3; x++) {
            Request ordinary = requestsFor(x).get(0);
            assertEquals(LodRequestManager.ColumnProcessingResult.APPLIED,
                    deliver(ordinary.id, ordinary.position, STAMP, () -> true));
        }
        sent.clear();
        drain();
        ticks(40);
        for (int x = 0; x < 3; x++) assertEquals(List.of(), requestsFor(x));
    }

    @Test void whatADimensionLostIsAskedForAfterComingBackAndNothingElse() throws Throwable {
        for (int x = 0; x < 3; x++) receive(x, STAMP); // Evicts 0 before the change.
        voxy.process(); // Removes the entry that 0 left in the queue.
        ticks(1);
        enter(Level.NETHER);
        ticks(1);
        voxy.offerNative(new Object(), 50); // Evicts 1 after it. 2 gets done.
        drain();
        ticks(1);
        forgetRequests();
        enter(Level.OVERWORLD);
        ticks(40);
        assertEquals(List.of(), requestsFor(2));
        for (int x = 0; x < 2; x++) {
            assertEquals(1, requestsFor(x).size(), "column " + x);
            Request ordinary = requestsFor(x).get(0);
            assertTrue(ordinary.timestamp <= 0);
            assertEquals(LodRequestManager.ColumnProcessingResult.APPLIED, answer(ordinary, STAMP));
        }

        assertEquals(Set.of(), field(VoxyIngestTracker.class, "LOST_ELSEWHERE").get(null));

        // The next one is evicted after the client is back.
        enter(Level.NETHER);
        ticks(1);
        enter(Level.OVERWORLD);
        ticks(1);
        forgetRequests();
        evict();
        drain();
        assertEquals(STAMP - 1, nextRequest().timestamp);
        ticks(40);
        assertEquals(1, requestsFor(0).size());
        assertEquals(List.of(), requestsFor(2));
    }

    @Test void lostColumnCannotSurviveDisconnectAsPresent() throws Throwable {
        var cache = Class.forName("dev.xantha.vss.networking.client.ClientLodPresenceCache");
        var manifest = cache.getDeclaredMethod("sectionManifest", String.class, ResourceKey.class, long.class);
        manifest.setAccessible(true);
        for(int x=0;x<3;x++) receive(x, STAMP);
        drain();
        long packed=PositionUtil.packPosition(0,0);
        assertTrue(VoxyIngestTracker.lastEviction(packed) != 0);
        assertNotNull(manifest.invoke(null,"evicted",Level.OVERWORLD,packed));
        manager.disconnect();
        VoxyIngestTracker.resetWorld();
        ((Map<?, ?>)field(cache,"scopes").get(null)).clear();
        field(cache,"loaded").setBoolean(null,false);
        assertNotNull(manifest.invoke(null,"evicted",Level.OVERWORLD,PositionUtil.packPosition(1,0)), "control column not persisted");
        assertNull(manifest.invoke(null,"evicted",Level.OVERWORLD,packed), "lost column remained marked present after disk reload");
    }

    @Test void pendingLocalPregenBeforeFirstTickIsForgottenOnDisconnect() throws Exception {
        assertTrue(pregen(STAMP, () -> voxy.offer(new Object(), 0)));
        var cache = Class.forName("dev.xantha.vss.networking.client.ClientLodPresenceCache");
        var manifest = cache.getDeclaredMethod("sectionManifest", String.class, ResourceKey.class, long.class);
        manifest.setAccessible(true);
        long packed = PositionUtil.packPosition(0, 0);
        assertNotNull(manifest.invoke(null, "evicted", Level.OVERWORLD, packed));
        assertTrue(VoxyIngestTracker.pendingColumn(0, 0));
        Field current = field(dev.xantha.vss.networking.client.VSSClientNetworking.class, "requestManager");
        Object previous = current.get(null);
        try {
            current.set(null, manager);
            dev.xantha.vss.networking.client.VSSClientNetworking.stopClientSessionForWorldShutdown();
        } finally { current.set(null, previous); }
        assertNull(manifest.invoke(null, "evicted", Level.OVERWORLD, packed));
    }

    @Test void leavingTheWorldKeepsNothing() throws Throwable {
        for (int x = 0; x < 3; x++) receive(x, STAMP);
        drain();
        startAgain(64);
        for (int x = 0; x < 3; x++) push(x, STAMP, () -> true);
        ticks(40);
        for (int x = 0; x < 3; x++) assertEquals(List.of(), requestsFor(x));
    }

    /** The server may be unable to read the column now, or too busy. None of these replies fills the hole. */
    @Test void aColumnIsAskedForAgainAfterEveryReplyWithoutItAndNotOnceItIsWhole() throws Throwable {
        Request again = askedAfterEviction();
        List<IntConsumer> repliesWithoutTheColumn = List.of(manager::onColumnNotGenerated, manager::onRateLimited,
                manager::onBackpressured, manager::onColumnUpToDate, manager::onColumnNotGenerated);
        for (IntConsumer reply : repliesWithoutTheColumn) {
            reply.accept(again.id);
            again = nextRequest();
            assertEquals(STAMP, version(), "the version that was received stays known");
            assertTrue(again.timestamp > 0 && again.timestamp < STAMP);
            assertFalse(again.generation || again.probe);
        }

        assertEquals(LodRequestManager.ColumnProcessingResult.APPLIED, answer(again, STAMP));
        drain();
        assertSettled(STAMP);
        int asked = requestsFor(0).size();
        ticks(40);
        assertEquals(asked, requestsFor(0).size());
    }

    @Test void columnsTheServerCannotReadDoNotKeepTheOthersWaiting() throws Throwable {
        for (int x = -40; x < 40; x++) {
            receive(x, STAMP);
            evict();
            drain();
        }
        ticks(40);
        var first = refreshes();
        assertEquals(64, first.size());
        for (Request request : first) manager.onColumnNotGenerated(request.id);
        ticks(40);
        assertEquals(80, refreshes().stream().map(Request::position).distinct().count());
    }

    @Test void aDeliveryThatFailsLeavesTheHoleNoted() throws Throwable {
        receive(0, STAMP);
        evict();
        long column = PositionUtil.packPosition(0, 0);
        assertEquals(LodRequestManager.ColumnProcessingResult.FAILED, deliver(-1, column, STAMP + 1, () -> false));
        assertThrows(IllegalStateException.class,
                () -> deliver(-1, column, STAMP + 1, () -> { throw new IllegalStateException("consumer"); }));
        assertFalse(pregen(STAMP + 1, () -> false));
        assertEquals(STAMP, version());
        drain();
        assertEquals(LodRequestManager.ColumnProcessingResult.FAILED,
                deliver(nextRequest().id, column, STAMP, () -> false));
        manager.onColumnNotGenerated(nextRequest().id);
        assertEquals(LodRequestManager.ColumnProcessingResult.APPLIED, answer(nextRequest(), STAMP));
        drain();
        assertSettled(STAMP);
    }

    @Test void aReplacementThatLosesSectionsWhileItArrivesIsAskedForAgain() throws Throwable {
        Request again = askedAfterEviction();
        assertEquals(LodRequestManager.ColumnProcessingResult.APPLIED, deliver(again.id, again.position, STAMP, () -> {
            assertTrue(voxy.offer(new Object(), 0));
            evict();
            return true;
        }));
        drain();
        assertEquals(LodRequestManager.ColumnProcessingResult.APPLIED, answer(nextRequest(), STAMP));
        drain();
        assertSettled(STAMP);
    }

    /** From local pregeneration, or a reply that comes after its request was given up. */
    @Test void theVersionTheClientHasFillsTheHoleOnce() throws Throwable {
        int[] ingested = {0};
        Ingest ingest = () -> { ingested[0]++; return voxy.offer(new Object(), 0); };
        long column = PositionUtil.packPosition(0, 0);
        receive(0, STAMP);
        evict();
        drain(); // In the full queue it would be evicted itself.
        assertEquals(LodRequestManager.ColumnProcessingResult.APPLIED, deliver(-1, column, STAMP, ingest));
        assertEquals(LodRequestManager.ColumnProcessingResult.STALE, deliver(-1, column, STAMP, ingest));
        drain();
        assertSettled(STAMP);

        startAgain(64);
        receive(0, STAMP);
        evict();
        drain();
        assertTrue(pregen(STAMP, ingest));
        assertTrue(pregen(STAMP, ingest));
        drain();
        assertSettled(STAMP);
        assertEquals(2, ingested[0]);
        ticks(40);
        assertEquals(List.of(), requestsFor(0));
    }

    @Test void aBlockChangeInBetweenIsFetchedAndNeverReplacedByTheOlderVersion() throws Throwable {
        manager.onColumnNotGenerated(askedAfterEviction().id);
        long[] column = {PositionUtil.packPosition(0, 0)};
        long changed = STAMP + 5;
        assertEquals(0, manager.onDirtyColumns(column, new long[] {STAMP}).length, "the client has this version");
        assertEquals(1, manager.onDirtyColumns(column, new long[] {changed}).length);
        Request change = nextRequest();
        assertEquals(STAMP, change.timestamp);
        assertEquals(LodRequestManager.ColumnProcessingResult.STALE, answer(change, STAMP));
        assertEquals(STAMP, version());
        assertEquals(LodRequestManager.ColumnProcessingResult.APPLIED, answer(nextRequest(), changed));

        evict();
        assertTrue(VoxyIngestTracker.hasEvictedColumns());
        Ingest older = () -> fail("an older version reached Voxy");
        assertEquals(LodRequestManager.ColumnProcessingResult.STALE, deliver(-1, column[0], STAMP, older));
        assertTrue(pregen(STAMP, older));
        drain();
        Request again = nextRequest();
        assertEquals(changed - 1, again.timestamp);
        assertEquals(LodRequestManager.ColumnProcessingResult.APPLIED, answer(again, changed));
        drain();
        assertSettled(changed);
    }

    @Test void walkingAwayForgetsTheColumnAndComingBackAsksForItNormally() throws Throwable {
        manager.onColumnNotGenerated(askedAfterEviction().id);
        assertTrue(VoxyIngestTracker.hasEvictedColumns());
        walk(0, 120);
        assertSettled(-1L);
        Object backoff = field(LodRequestManager.class, "evictionBackoff").get(manager);
        assertEquals(Map.of(), field(backoff.getClass(), "retryAttempts").get(backoff));

        forgetRequests();
        walk(120, 0);
        Request ordinary = nextRequest();
        assertTrue(ordinary.timestamp <= 0);
        assertEquals(LodRequestManager.ColumnProcessingResult.APPLIED, answer(ordinary, STAMP));
        drain();
        assertSettled(STAMP);
    }

    /** Voxy lost every section, which the presence check finds while the column is being asked for. */
    @Test void aColumnVoxyHasNothingOfIsAskedForAsMissingAndLeavesNoRecord() throws Throwable {
        manager.onBackpressured(askedAfterEviction().id);
        var reconcile = LodRequestManager.class.getDeclaredMethod("reconcileMissingColumn", long.class);
        reconcile.setAccessible(true);
        assertEquals(true, reconcile.invoke(manager, PositionUtil.packPosition(0, 0)));
        assertTrue(nextRequest().timestamp <= 0);
        walk(0, 120);
        assertSettled(-1L);

        forgetRequests();
        walk(120, 0);
        assertEquals(LodRequestManager.ColumnProcessingResult.APPLIED, answer(nextRequest(), STAMP));
        drain();
        assertSettled(STAMP);
    }

    @Test void aTeleportAndAResyncAskForTheColumnLikeAnyOther() throws Throwable {
        manager.onColumnNotGenerated(askedAfterEviction().id);
        moveTo(1_000);
        ticks(1);
        assertSettled(-1L);
        moveTo(0);
        askedNormallyOnce();

        startAgain(64);
        forgetRequests();
        askedAfterEviction();
        manager.forceResync();
        askedNormallyOnce();
    }

    /** /voxy reload: the queue closes with jobs in it, and a new one takes its place. */
    @Test void onlyTheColumnsStillWaitingWhenVoxyRestartsAreAskedForAgain() throws Throwable {
        for (int x = 1; x >= 0; x--) receive(x, STAMP);
        voxy.process(); // 1 gets done.
        VoxyIngestTracker.nanoClock = () -> System.nanoTime() + 31_000_000_000L;
        ticks(40);
        assertEquals(List.of(), refreshes(), "a slow queue loses nothing");

        voxy.shutdown();
        voxy = VoxyIngestBytecodeTest.fixture();
        Request again = nextRequest();
        assertEquals(STAMP - 1, again.timestamp);
        assertEquals(LodRequestManager.ColumnProcessingResult.APPLIED, answer(again, STAMP));
        drain();
        assertSettled(STAMP);
        ticks(40);
        assertEquals(1, refreshes().size());
    }

    /** Column 0 is being asked for and 1 still waits in the queue when the player turns Voxy off. */
    @Test void nothingIsAskedForWhileVoxyIsSwitchedOffAndEverythingOnceItIsOnAgain() throws Throwable {
        boolean[] enabled = {true};
        field(VoxyCompat.class, "getEnabled").set(null, MethodHandles.insertArguments(
                MethodHandles.arrayElementGetter(boolean[].class), 1, 0).asType(MethodType.methodType(boolean.class, Object.class)));
        field(VoxyCompat.class, "getVoxyConfig").set(null, MethodHandles.constant(Object.class, enabled));
        ticks(1);
        Request first = requestsFor(0).get(0), second = requestsFor(1).get(0);
        forgetRequests();
        answer(first, STAMP);
        evict();
        drain();
        Request asked = nextRequest();
        answer(second, STAMP);

        enabled[0] = false;
        voxy.shutdown();
        voxy = VoxyIngestBytecodeTest.fixture();
        assertEquals(LodRequestManager.ColumnProcessingResult.FAILED, deliver(asked.id, asked.position, STAMP, () -> false));
        forgetRequests();
        for (long start = System.nanoTime(); System.nanoTime() - start < 1_500_000_000L; Thread.sleep(5)) ticks(1);
        assertEquals(List.of(), refreshes());

        enabled[0] = true;
        Request again = nextRequest();
        assertEquals(STAMP - 1, again.timestamp);
        assertEquals(2, refreshes().size());
        for (int x = 0; x < 2; x++)
            assertEquals(LodRequestManager.ColumnProcessingResult.APPLIED, answer(requestsFor(x).get(0), STAMP));
        drain();
        assertSettled(STAMP);
        ticks(40);
        assertEquals(2, refreshes().size());
    }

    /** A queue can take a job just after it has dropped the others, and never tells what becomes of it. */
    @Test void jobsThatVoxyNeverReportsDoNotStopTheRecovery() throws Throwable {
        receive(0, STAMP);
        evict(); // Leaves two sections of Voxy's own in the old queue.
        voxy = VoxyIngestBytecodeTest.fixture();
        ticks(20);
        assertEquals(List.of(), requestsFor(0));

        VoxyIngestTracker.nanoClock = () -> System.nanoTime() + 31_000_000_000L;
        voxy.offerNative(new Object(), 100);
        ticks(20);
        assertEquals(List.of(), requestsFor(0), "the new queue has work");
        drain();
        assertEquals(LodRequestManager.ColumnProcessingResult.APPLIED, answer(nextRequest(), STAMP));
        drain();
        assertSettled(STAMP);
    }

    private void askedNormallyOnce() throws Throwable {
        forgetRequests();
        Request ordinary = nextRequest();
        assertTrue(ordinary.timestamp <= 0);
        assertEquals(LodRequestManager.ColumnProcessingResult.APPLIED, answer(ordinary, STAMP));
        drain();
        assertSettled(STAMP);
        ticks(40);
        assertEquals(1, requestsFor(0).size());
    }

    /** The first request for column 0 after Voxy dropped its section. */
    private Request askedAfterEviction() throws Throwable {
        receive(0, STAMP);
        evict();
        drain();
        return nextRequest();
    }

    /** Ticks until column 0 is asked for once more. */
    private Request nextRequest() throws Exception {
        long start = System.nanoTime();
        while (true) {
            while (looked < sent.size()) {
                Request request = sent.get(looked++);
                if (request.position == PositionUtil.packPosition(0, 0)) return request;
            }
            assertTrue(System.nanoTime() - start < 10_000_000_000L, "never asked for");
            ticks(1);
            Thread.sleep(5);
        }
    }

    private void forgetRequests() {
        sent.clear();
        looked = 0;
    }

    /** Column 0 has this version and nothing is left that would ask for it. */
    private void assertSettled(long version) throws Exception {
        assertEquals(version, version());
        assertFalse(VoxyIngestTracker.hasEvictedColumns());
        for (String records : List.of("dirtyColumns", "dirtyColumnTimestamps", "deferredColumns", "requestTracker"))
            assertFalse(holdsColumn(records), records);
    }

    private long version() throws Exception {
        return ((Long2LongOpenHashMap) field(LodRequestManager.class, "columnTimestamps").get(manager))
                .get(PositionUtil.packPosition(0, 0));
    }

    private boolean holdsColumn(String records) throws Exception {
        Object owner = field(LodRequestManager.class, records).get(manager);
        var contains = owner.getClass().getDeclaredMethod(owner instanceof Long2LongOpenHashMap ? "containsKey" : "contains", long.class);
        contains.setAccessible(true);
        return (boolean) contains.invoke(owner, PositionUtil.packPosition(0, 0));
    }

    /** Column 0 from local pregeneration. */
    private boolean pregen(long timestamp, Ingest ingest) throws Exception {
        var process = LodRequestManager.class.getDeclaredMethod("processLocalPregenColumn", ResourceKey.class, int.class,
                int.class, long.class, int[].class, BooleanSupplier.class);
        process.setAccessible(true);
        return (boolean) process.invoke(manager, minecraft.level.dimension(), 0, 0, timestamp, SECTIONS, unchecked(ingest));
    }

    private void moveTo(int x) { when(minecraft.player.getBlockX()).thenReturn(x * 16); }

    /** In steps too short to count as a teleport. */
    private void walk(int from, int to) {
        for (int x = from; x != to; ) {
            x += Integer.signum(to - from) * 20;
            moveTo(x);
            ticks(1);
        }
    }

    private void startAgain(int distance) throws Exception {
        manager.disconnect();
        VoxyIngestTracker.resetWorld();
        startWorld(distance);
    }

    private void startWorld(int distance) throws Exception {
        forgetPresence();
        voxy = VoxyIngestBytecodeTest.fixture();
        manager = new LodRequestManager("evicted");
        manager.onSessionConfig(new SessionConfigS2CPayload(1, true, distance, 0, 0, 0, 0, 0, 0, false, 0L, 1L));
    }

    private void enter(ResourceKey<Level> dimension) {
        var level = mock(ClientLevel.class);
        when(level.dimension()).thenReturn(dimension);
        minecraft.level = level;
    }

    private void receive(int x, long timestamp) { push(x, timestamp, () -> voxy.offer(new Object(), x)); }

    /** A column the server sends by itself, as long as the client has not asked for it yet. */
    private void push(int x, long timestamp, Ingest ingest) {
        assertEquals(LodRequestManager.ColumnProcessingResult.APPLIED, deliver(-1, PositionUtil.packPosition(x, 0), timestamp, ingest));
    }

    private LodRequestManager.ColumnProcessingResult answer(Request request, long timestamp) {
        return deliver(request.id, request.position, timestamp,
                () -> voxy.offer(new Object(), PositionUtil.unpackX(request.position)));
    }

    private LodRequestManager.ColumnProcessingResult deliver(int id, long position, long timestamp, Ingest ingest) {
        return manager.processColumnIfCurrent(id, minecraft.level.dimension(), PositionUtil.unpackX(position),
                PositionUtil.unpackZ(position), timestamp, SECTIONS, unchecked(ingest));
    }

    private static BooleanSupplier unchecked(Ingest ingest) {
        return () -> {
            try { return ingest.run(); }
            catch (RuntimeException failure) { throw failure; }
            catch (Throwable failure) { throw new AssertionError(failure); }
        };
    }

    /** Two sections of Voxy's own push the only waiting one out. */
    private void evict() throws Throwable {
        voxy.offerNative(new Object(), 100);
        voxy.offerNative(new Object(), 101);
    }

    private void drain() throws Throwable { while (voxy.queued().get() > 0) voxy.process(); }

    private void ticks(int count) { for (int i = 0; i < count; i++) manager.tick(); }

    private List<Request> requestsFor(int x) {
        return sent.stream().filter(request -> request.position == PositionUtil.packPosition(x, 0)).toList();
    }

    /** Requests for columns the client has already. */
    private List<Request> refreshes() { return sent.stream().filter(request -> request.timestamp > 0).toList(); }

    private static void forgetPresence() throws Exception {
        Class<?> cache = Class.forName("dev.xantha.vss.networking.client.ClientLodPresenceCache");
        ((Map<?, ?>) field(cache, "scopes").get(null)).clear();
        field(cache, "loaded").setBoolean(null, true); // Nothing is read from the game directory.
        field(cache, "updatesSinceSave").setInt(null, 0);
        field(cache, "lastSaveNanos").setLong(null, System.nanoTime());
    }

    private static Field field(Class<?> type, String name) throws Exception {
        Field field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
