package dev.xantha.vss.networking.client;

import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.common.ChebyshevRingOffsets;
import dev.xantha.vss.common.PositionUtil;
import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.networking.payloads.LodAnchorS2CPayload;
import dev.xantha.vss.networking.payloads.SessionConfigS2CPayload;
import net.minecraft.resources.ResourceLocation;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeAll;

/** Exercises the actual drain, including queue mutations and outgoing request flags. */
class LodRequestManagerDeferredProgressTest {
    @BeforeAll
    static void initializeConfigDirectory() throws Exception {
        if (net.neoforged.fml.loading.FMLPaths.GAMEDIR.get() == null) {
            net.neoforged.fml.loading.FMLPaths.loadAbsolutePaths(
                    java.nio.file.Files.createTempDirectory("vss-deferred-test"));
        }
    }

    @Test
    void exhaustedProbeBudgetDoesNotBlockDistantGeneration() throws Exception {
        Fixture f = new Fixture();
        long probe = f.defer(2, false);
        long generation = f.defer(40, true);
        assertEquals(1, f.drain(window(2, 0), 96));
        assertEquals(generation, f.positions[0]);
        assertTrue(f.allowGeneration[0]);
        assertFalse(f.probes[0]);
        assertTrue(f.queue.contains(probe));
        assertFalse(f.queue.contains(generation));
    }

    @Test
    void coolingNearestCandidateDoesNotBlockReadyGeneration() throws Exception {
        Fixture f = new Fixture();
        long cooling = f.defer(2, true);
        long ready = f.defer(40, true);
        RetryBackoff backoff = (RetryBackoff) field("retryBackoff").get(f.manager);
        backoff.markBackoff(cooling, false, true);
        // A fixed time before the backoff deadline keeps this test independent of machine speed.
        f.now = 0L;
        assertEquals(1, f.drain(window(2, 0), 96));
        assertEquals(ready, f.positions[0]);
        assertTrue(f.queue.contains(cooling));
    }

    @Test
    void successfulNearProbeDoesNotPinGenerationToItsRing() throws Exception {
        Fixture f = new Fixture();
        long probe = f.defer(2, false);
        long generation = f.defer(40, true);
        assertEquals(2, f.drain(window(2, 1), 96));
        assertArrayEquals(new long[] {probe, generation}, java.util.Arrays.copyOf(f.positions, 2));
        assertTrue(f.probes[0]);
        assertFalse(f.allowGeneration[0]);
        assertTrue(f.allowGeneration[1]);
    }

    @Test
    void readyGenerationUsesNearestFirstOrderAndRespectsConcurrency() throws Exception {
        Fixture f = new Fixture();
        long far = f.defer(60, true);
        long near = f.defer(3, true);
        long middle = f.defer(30, true);
        RequestWindow window = window(2, 0);
        assertEquals(2, f.drain(window, 96));
        assertArrayEquals(new long[] {near, middle}, java.util.Arrays.copyOf(f.positions, 2));
        assertEquals(0, window.generationRemaining());
        assertEquals(2, f.tracker.generationSize());
        assertTrue(f.queue.contains(far));
    }

    @Test
    void batchLimitLeavesRemainingCandidatesQueuedForNextDrain() throws Exception {
        Fixture f = new Fixture();
        long first = f.defer(3, true);
        long second = f.defer(30, true);
        assertEquals(1, f.drain(window(2, 0), 1));
        assertEquals(first, f.positions[0]);
        assertTrue(f.queue.contains(second));
        assertEquals(1, f.drain(window(1, 0), 1));
        assertEquals(second, f.positions[0]);
        assertEquals(0, f.queue.queuedEntries());
    }

    @Test
    void distantDeferredGenerationIsNotBlockedByOldPredictionFrontier() throws Exception {
        Fixture f = new Fixture();
        f.manager.scan.softFrontierRadius = 16;
        long far = f.defer(40, true);
        assertEquals(1, f.drain(window(2, 0), 96));
        assertEquals(far, f.positions[0]);
        assertTrue(f.allowGeneration[0]);
        assertFalse(f.queue.contains(far));
        assertEquals(1, f.tracker.size());
    }

    @Test
    void xaeroReplayNeverDisablesGenerationPermission() throws Exception {
        Fixture f = new Fixture();
        f.defer(40, true);
        ((CacheOnlyReloadTracker) field("cacheOnlyReload").get(f.manager))
                .begin(List.of("minecraft:overworld"), "minecraft:overworld");
        assertEquals(1, f.drain(window(2, 1), 96));
        assertTrue(f.allowGeneration[0]);
        assertFalse(f.probes[0]);
        assertEquals(1, f.tracker.generationSize());
    }

    @Test
    void disabledGenerationStillSendsDirtyRefreshWithoutGenerationOrSyncSlots() throws Exception {
        Fixture f = new Fixture();
        field("sessionConfig").set(f.manager, config(false));
        long packed = PositionUtil.packPosition(2, 0);
        f.manager.onDirtyColumns(new long[] {packed}, new long[] {10_000L});
        RequestWindow window = new RequestWindow(0, 0, 0, 0, 0, 0, 1);

        assertEquals(1, f.drain(window, 96));
        assertEquals(packed, f.positions[0]);
        assertFalse(f.allowGeneration[0]);
        assertFalse(f.probes[0]);
        assertEquals(1, f.tracker.dirtyRefreshSize());
        assertEquals(0, f.tracker.generationSize());
        assertEquals(9_999L, f.manager.requestTimestampFor(packed));
    }

    @Test
    void disabledGenerationNeverGrantsGenerationPermission() throws Exception {
        Fixture f = new Fixture();
        field("sessionConfig").set(f.manager, config(false));
        f.defer(40, true);
        assertEquals(1, f.drain(new RequestWindow(0, 1, 0, 0, 0, 0, 0), 96));
        assertFalse(f.allowGeneration[0]);
        assertFalse(f.probes[0]);
    }

    @Test
    void newReadOnlyColumnUsesSyncQuotaWithoutASeparateCacheProbe() throws Exception {
        Fixture f = new Fixture();
        field("sessionConfig").set(f.manager, config(false));
        f.manager.scan.orderedOffsetCount = ChebyshevRingOffsets.count(128);
        assertEquals(0, f.collect(window(0, 2)));
        assertEquals(1, f.collect(new RequestWindow(1, 0, 0, 0, 0, 0, 0)));
        assertFalse(f.probes[0]);
        assertFalse(f.allowGeneration[0]);
    }

    @Test
    void readOnlyFallbackUsesSyncQuotaAndDoesNotRepeatCacheProbe() throws Exception {
        Fixture f = new Fixture();
        field("sessionConfig").set(f.manager, config(false));
        long near = PositionUtil.packPosition(2, 0);
        long far = PositionUtil.packPosition(40, 0);
        for (long packed : new long[] {far, near}) {
            int id = f.tracker.track(packed, false, true, false, 1_000_000_000L, f.now);
            f.manager.onColumnNotGenerated(id);
        }
        assertEquals(0, f.drain(window(0, 2), 96), "probe slots cannot pay for NBT fallback");
        assertEquals(2, f.queue.queuedEntries());
        assertEquals(1, f.drain(new RequestWindow(1, 0, 0, 0, 0, 0, 0), 96));
        assertEquals(near, f.positions[0]);
        assertFalse(f.probes[0]);
        assertFalse(f.allowGeneration[0]);
        assertTrue(f.queue.contains(far));

        int id = f.tracker.requestIdFor(near);
        f.manager.onColumnNotGenerated(id);
        assertEquals(0L, f.manager.requestTimestampFor(near), "only a full read miss settles the column");
        assertFalse(f.queue.contains(near));
        assertEquals(1, f.drain(new RequestWindow(0, 1, 0, 0, 0, 0, 0), 96));
        assertEquals(far, f.positions[0]);
        assertFalse(f.probes[0]);
        assertFalse(f.allowGeneration[0]);
        assertEquals(0, f.tracker.generationSize());
    }

    @Test
    void disablingGenerationPreservesCandidatesAsReadOnlyRequests() throws Exception {
        Fixture f = new Fixture();
        long deferred = f.defer(3, true);
        long active = PositionUtil.packPosition(40, 0);
        int old = f.tracker.track(active, true, false, false, 1_000_000_000L, f.now);
        assertFalse(f.manager.onSessionConfig(config(false)));
        assertFalse(f.tracker.matches(old, active));
        assertTrue(f.queue.contains(active));
        assertTrue(f.queue.contains(deferred));
        assertEquals(2, f.drain(new RequestWindow(1, 1, 0, 0, 0, 0, 0), 96));
        assertArrayEquals(new long[] {deferred, active}, java.util.Arrays.copyOf(f.positions, 2));
        for (int i = 0; i < 2; i++) {
            assertFalse(f.allowGeneration[i]);
            assertFalse(f.probes[i]);
        }
    }

    @Test
    void confirmedGenerationRunsBeforeInitialNearSweepFinishes() throws Exception {
        Fixture f = new Fixture();
        long ready = f.defer(3, true);
        f.manager.scan.orderedOffsetDistance = 128;
        f.manager.scan.orderedOffsetCount = 257 * 257;
        assertFalse(f.manager.scan.nearScanCompletedForCurrentOffsets);
        assertEquals(1, f.collect(window(1, 0)));
        assertEquals(ready, f.positions[0]);
        assertTrue(f.allowGeneration[0]);
    }

    @Test
    void walkingPreservesOuterAndIncompleteNearProgressAndAcceptedWork() throws Exception {
        Fixture f = new Fixture();
        f.manager.scan.orderedOffsetDistance = 128;
        f.manager.scan.orderedOffsetCount = 257 * 257;
        f.manager.scan.scanOffsetIndex = 30000;
        f.manager.scan.nearScanOffsetIndex = 2000;
        f.manager.scan.presenceAuditOffsetIndex = 18000;
        long ready = f.defer(70, true);
        int id = f.tracker.track(ready, true, false, false, 1_000_000_000L, f.now);
        Method prune = LodRequestManager.class.getDeclaredMethod("pruneStaleGenerationWorkAround", int.class, int.class, int.class);
        prune.setAccessible(true);
        for (int x = 1; x <= 10; x++) {
            f.manager.scan.rebaseScanCursorAfterMove(128);
            prune.invoke(f.manager, x, 0, 128);
        }
        assertEquals(30000, f.manager.scan.scanOffsetIndex);
        assertEquals(2000, f.manager.scan.nearScanOffsetIndex);
        assertEquals(18000, f.manager.scan.presenceAuditOffsetIndex);
        assertTrue(f.tracker.matches(id, ready));
        assertTrue(f.queue.contains(ready));
        prune.invoke(f.manager, 300, 0, 128);
        assertFalse(f.tracker.contains(ready), "out-of-range work must still cancel");
        assertFalse(f.queue.contains(ready));
    }

    @Test
    void oneFreeSlotDoesNotDrainThousandsOfDeferredEntries() throws Exception {
        Fixture f = new Fixture();
        for (int x = -32; x < 32; x++) for (int z = -32; z < 32; z++) {
            long p = PositionUtil.packPosition(x, z);
            f.queue.defer(p); f.misses.add(p);
        }
        var budget = new ScanBudget(4096, Long.MAX_VALUE, () -> 0L);
        assertEquals(1, f.drain(window(1, 0), 96, budget));
        assertEquals(1, 4096 - budget.remainingCandidates(), "do not detach the next 31 ready requests");
        assertEquals(4095, f.queue.queuedEntries());
    }

    @Test
    void stationaryNearGenerationUsesRemainingSlotsWithoutBorrowingOtherBuckets() throws Exception {
        Fixture f = dedicated(8);
        long first = f.defer(1, true), second = f.defer(2, true), third = f.defer(3, true);
        RequestWindow slots = window(2, 0);
        assertEquals(2, f.collect(slots, 2));
        assertEquals(0, slots.remaining());
        assertEquals(2, f.tracker.generationSize());
        assertArrayEquals(new long[]{first, second}, java.util.Arrays.copyOf(f.positions, 2));
        assertTrue(f.queue.contains(third));
    }

    @Test
    void mixedWindowStillReservesDiscoveryWhenGenerationIsReady() throws Exception {
        Fixture f = dedicated(8);
        f.defer(1, true);
        long second = f.defer(2, true);
        var slots = window(2, 1);
        assertEquals(1, f.collect(slots, 2)); // fixture has no discovery offsets
        assertTrue(slots.hasCacheProbeCapacity());
        assertTrue(f.queue.contains(second));
    }

    @Test
    void blockedFirstBatchDoesNotHideReadyWorkInLaterBatch() throws Exception {
        Fixture f = new Fixture();
        for (int i = 1; i <= 40; i++) f.defer(i, false);
        long ready = f.defer(60, true);
        assertEquals(1, f.drain(window(1, 0), 96));
        assertEquals(ready, f.positions[0]);
        assertEquals(40, f.queue.queuedEntries());
    }

    @Test
    void completedInitialNearPassContinuesAtFirstOuterRingWithoutRescanning() throws Exception {
        Fixture f = new Fixture();
        f.manager.scan.orderedOffsetDistance = 128;
        f.manager.scan.orderedOffsetCount = 257 * 257;
        var known = (it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap) field("columnTimestamps").get(f.manager);
        int radius = dev.xantha.vss.common.VSSConstants.NEAR_PRELOAD_RADIUS_CHUNKS;
        for (int x = -radius; x <= radius; x++) for (int z = -radius; z <= radius; z++)
            known.put(PositionUtil.packPosition(x, z), 1L);
        assertEquals(1, f.collect(window(0, 1)));
        assertEquals(radius + 1, Math.max(Math.abs(PositionUtil.unpackX(f.positions[0])),
                Math.abs(PositionUtil.unpackZ(f.positions[0]))));
        assertTrue(f.manager.scan.nearScanCompletedOnce);
    }

    @Test
    void periodicRetryStillRevisitsInnerHolesAfterInitialNearPass() throws Exception {
        Fixture f = new Fixture();
        f.manager.scan.orderedOffsetDistance = 128;
        f.manager.scan.orderedOffsetCount = 257 * 257;
        f.manager.scan.scanOffsetIndex = 257 * 257;
        f.manager.scan.scanCompletedForCurrentOffsets = true;
        f.manager.scan.nearScanCompletedForCurrentOffsets = true;
        f.manager.scan.nearScanCompletedOnce = true;
        assertEquals(1, f.collect(window(0, 1)));
        assertEquals(PositionUtil.packPosition(0, 0), f.positions[0]);
        assertFalse(f.allowGeneration[0], "unknown positions must still probe storage first");
        assertTrue(f.probes[0]);
    }

    @Test
    void dedicatedOuterBacklogDoesNotBlockNearGenerationAndRecoversOnAck() throws Exception {
        Fixture f = dedicated(8);
        int limit = field("MAX_REQUESTS_PER_TICK").getInt(null);
        for (int i = 0; i < limit; i++) {
            f.tracker.track(PositionUtil.packPosition(50 + i % 32, i / 32), false, false, 1_000_000_000L, f.now);
        }
        long outer = f.defer(24, false);
        long inner = f.defer(16, true);
        RequestWindow slots = new RequestWindow(2, 0, 0, 0, 1, 1, 0);
        assertEquals(1, f.drain(slots, 96));
        assertEquals(inner, f.positions[0]);
        assertTrue(f.allowGeneration[0]);
        assertTrue(f.queue.contains(outer));
        f.manager.onColumnNotGenerated(f.tracker.requestIdFor(PositionUtil.packPosition(50, 0)));
        assertEquals(1, f.drain(slots, 96));
        assertEquals(outer, f.positions[0]);
        assertFalse(f.allowGeneration[0]);
        assertFalse(f.probes[0]);
    }

    private static LodAnchorS2CPayload anchor(int x, int z, int miss) {
        return new LodAnchorS2CPayload(ResourceLocation.parse("minecraft:overworld"), x, z, miss);
    }

    @Test
    void frozenBodySkipsImpossibleReadsAndResumesWithoutLocalMotion() throws Exception {
        Fixture f = dedicated(8);
        f.manager.requireServerAnchor(true);
        field("lastDimension").set(f.manager, net.minecraft.world.level.Level.OVERWORLD);
        f.manager.onServerAnchor(anchor(-962, 0, -1));
        assertFalse(f.manager.updateReadWindow(0, 0, 128));
        assertEquals(anchor(0, 0, -1), f.manager.terrainAnchor());
        f.manager.onServerAnchor(anchor(-2049, 0, -1));
        org.junit.jupiter.api.Assertions.assertNull(f.manager.terrainAnchor());
        f.manager.onServerAnchor(anchor(-1772, 0, -1));
        assertEquals(anchor(0, 0, -1), f.manager.terrainAnchor());
        long pos = f.defer(9, false);
        assertEquals(0, f.drain(RequestWindow.shared(1, 0, 1, 1, 0), 96));
        assertTrue(f.queue.contains(pos));
        assertFalse(f.misses.contains(pos));
        assertEquals(0, f.tracker.size());
        f.manager.scan.nearScanCompletedForCurrentOffsets = true;
        field("requestScanPending").setBoolean(f.manager,false);
        f.manager.onServerAnchor(anchor(0, 0, -1));
        assertTrue(f.manager.updateReadWindow(0, 0, 128));
        assertFalse(f.manager.scan.nearScanCompletedForCurrentOffsets);
        assertTrue(field("requestScanPending").getBoolean(f.manager));
        assertEquals(1, f.drain(window(1,1),96));
        assertTrue(f.probes[0]);
        assertEquals(1L,f.manager.nearColumnMetrics().get("readWindowResumes"));
    }

    @Test
    void partialReadWindowHonoursInclusiveServerEdgeAndExpiry() throws Exception {
        Fixture f = dedicated(8);
        f.manager.requireServerAnchor(true);
        f.manager.onServerAnchor(anchor(-152, -160, -1));
        assertTrue(f.manager.updateReadWindow(0,0,128));
        long clipped = f.defer(9,false), edge = f.defer(8,false);
        assertEquals(1,f.drain(RequestWindow.shared(2,0,2,2,0),96));
        assertEquals(edge,f.positions[0]);
        assertFalse(f.allowGeneration[0]);
        assertTrue(f.queue.contains(clipped));
        for(int i=0;i<60;i++) f.manager.ageServerAnchor();
        org.junit.jupiter.api.Assertions.assertNull(f.manager.terrainAnchor());
        assertTrue(f.manager.updateReadWindow(0,0,128));
        assertEquals(1,f.drain(RequestWindow.shared(1,0,1,1,0),96));
        assertEquals(clipped,f.positions[0]);
        assertFalse(f.allowGeneration[0]);
    }

    @Test
    void xaeroReplayNeitherBypassesAnchorNorBlocksRecovery() throws Exception {
        Fixture f = dedicated(8);
        ((CacheOnlyReloadTracker) field("cacheOnlyReload").get(f.manager))
                .begin(List.of("minecraft:overworld"), "minecraft:overworld");
        f.manager.requireServerAnchor(true);
        f.manager.onServerAnchor(anchor(-20, 0, -1));
        long pos = f.defer(8, true);
        assertEquals(1, f.drain(RequestWindow.shared(1, 0, 1, 1, 0), 96));
        assertFalse(f.allowGeneration[0]);
        assertFalse(f.probes[0]);
        f.manager.onColumnNotGenerated(f.tracker.requestIdFor(pos));
        f.manager.onServerAnchor(anchor(0, 0, -1));
        assertEquals(1, f.drain(window(1, 0), 96));
        assertTrue(f.allowGeneration[0]);
    }

    @Test
    void flightUsesRealReadsUntilServerCatchesUpWithoutAnotherLocalMove() throws Exception {
        Fixture f = dedicated(8);
        f.manager.requireServerAnchor(true);
        long pos = f.defer(16, true);
        assertEquals(0, f.drain(window(1, 1), 96), "no speculative generation before first anchor");
        f.manager.onServerAnchor(anchor(-40, 0, -1));
        assertTrue(f.manager.nearDiagnostics().contains("gapChunks=40"));
        assertEquals(1, f.drain(RequestWindow.shared(1, 0, 1, 1, 0), 96));
        assertFalse(f.allowGeneration[0]);
        assertFalse(f.probes[0]);
        f.manager.onColumnNotGenerated(f.tracker.requestIdFor(pos));
        assertTrue(f.manager.strictColumnReady(16, 0));
        f.manager.onServerAnchor(anchor(-1, 0, -1));
        assertFalse(f.queue.contains(pos));
        f.manager.onServerAnchor(anchor(0, 16, -1));
        assertTrue(f.queue.contains(pos), "inclusive corner enters the shared near window");
        f.manager.onServerAnchor(anchor(0, 16, -1));
        assertTrue(f.manager.nearDiagnostics().contains("anchorReadOnly=1,downgradeMisses=0,requeued=1"));
        assertEquals(1, f.drain(window(1, 0), 96));
        assertTrue(f.allowGeneration[0]);
        assertFalse(f.manager.strictColumnReady(16, 0));
        assertTrue(f.manager.nearDiagnostics().contains("reopened=1"));
    }

    @Test
    void radiusDowngradeCompletesAsReadMissWithoutGenerationBackoff() throws Exception {
        Fixture f = dedicated(8);
        f.manager.requireServerAnchor(true);
        f.manager.onServerAnchor(anchor(0, 0, -1));
        long pos = f.defer(10, true);
        assertEquals(1, f.drain(window(1, 0), 96));
        int id = f.tracker.requestIdFor(pos);
        f.manager.onServerAnchor(anchor(-7, 0, id));
        assertEquals(0, f.tracker.generationSize());
        assertFalse(f.queue.contains(pos));
        assertTrue(f.misses.contains(pos));
        f.manager.onServerAnchor(anchor(-6, 0, -1));
        assertEquals(1, f.drain(window(1, 0), 96));
        assertTrue(f.allowGeneration[0]);
        f.manager.onServerAnchor(anchor(-6, 0, id));
        assertEquals(1, f.tracker.generationSize(), "stale completion cannot retire the replacement");
        assertTrue(f.manager.nearDiagnostics().contains("downgradeMisses=1"));
    }

    @Test
    void expiredAnchorCannotPromoteAnInflightProbe() throws Exception {
        Fixture f = dedicated(8);
        f.manager.requireServerAnchor(true);
        f.manager.onServerAnchor(anchor(0, 0, -1));
        long pos = f.defer(3, false);
        assertEquals(1, f.drain(window(0, 1), 96));
        for (int i = 0; i < 60; i++) f.manager.ageServerAnchor();
        assertTrue(f.manager.nearDiagnostics().contains("anchor=waiting,gapChunks=-1,updates=1,expirations=1"));
        f.manager.onColumnNotGenerated(f.tracker.requestIdFor(pos));
        assertEquals(1, f.drain(RequestWindow.shared(1, 0, 1, 1, 0), 96));
        assertFalse(f.allowGeneration[0]);
        assertFalse(f.probes[0]);
        f.manager.onServerAnchor(anchor(0, 0, -1));
        f.manager.onColumnNotGenerated(f.tracker.requestIdFor(pos));
        assertEquals(1, f.drain(window(1, 0), 96));
        assertTrue(f.allowGeneration[0]);
    }

    private static SessionConfigS2CPayload integrated(int radius) {
        return new SessionConfigS2CPayload(1, true, 2048, VSSConstants.CAPABILITY_SHARED_SYNC_WINDOW
                | VSSConstants.generationCapabilities(radius), 0, 8, 4, 2, 2, true, 0L, 1L);
    }

    @Test void changingGenerationRangePreservesRunningRequestsAndThePriorityScan() throws Exception {
        Fixture f = new Fixture();
        f.manager.sessionConfig = integrated(2048);
        assertFalse(f.manager.nearGenerationOnly());
        field("lastPlayerChunkX").setInt(f.manager, 0);
        field("lastPlayerChunkZ").setInt(f.manager, 0);
        long running = f.defer(80, true);
        assertEquals(1, f.drain(window(1, 0), 96));
        assertTrue(f.allowGeneration[0]);
        assertFalse(f.manager.onSessionConfig(integrated(48)));
        f.manager.requireServerAnchor(true);
        f.manager.onServerAnchor(anchor(0, 0, -1));
        assertTrue(f.tracker.contains(running));
        assertFalse(f.manager.outerReadOnly(PositionUtil.packPosition(47, 0)));
        long pos = f.defer(49, false);
        assertTrue(f.manager.outerReadOnly(pos));
        assertEquals(1, f.drain(new RequestWindow(1, 1, 1, 1, 1, 1, 0), 96));
        assertFalse(f.allowGeneration[0]);
        assertFalse(f.probes[0]);
        f.manager.onColumnNotGenerated(f.tracker.requestIdFor(pos));
        assertFalse(f.manager.shouldRequestColumn(pos, f.now));
        assertFalse(f.manager.onSessionConfig(integrated(512)));
        assertEquals(16, f.manager.priorityScanRadius(2048));
        assertEquals(16, f.manager.nearPreloadRadiusChunks());
        assertTrue(f.manager.requeueGenerationCandidate(pos));
        assertEquals(1, f.drain(window(1, 0), 96));
        assertTrue(f.allowGeneration[0]);
        assertTrue(f.tracker.contains(running));
    }

    @Test void eitherCenterCanExposeTheLastStripOfAnIntegratedWindow() throws Exception {
        Fixture f = new Fixture();
        f.manager.sessionConfig = integrated(48);
        field("lastPlayerChunkX").setInt(f.manager, 0);
        field("lastPlayerChunkZ").setInt(f.manager, 0);
        f.manager.requireServerAnchor(true);
        f.manager.onServerAnchor(anchor(0, 0, -1));
        long first = PositionUtil.packPosition(49, 0), second = PositionUtil.packPosition(50, 0);
        f.misses.add(first);
        f.misses.add(second);
        f.manager.movePlayerWindow(1, 0, 1, 2048);
        assertFalse(f.queue.contains(first));
        f.manager.onServerAnchor(anchor(1, 0, -1));
        assertTrue(f.queue.contains(first));
        f.manager.onServerAnchor(anchor(2, 0, -1));
        assertFalse(f.queue.contains(second));
        f.manager.movePlayerWindow(2, 0, 1, 2048);
        assertTrue(f.queue.contains(second));
    }

    private static Fixture dedicated(int midRate) throws Exception {
        Fixture f = new Fixture();
        field("sessionConfig").set(f.manager, new SessionConfigS2CPayload(1, true, 128,
                dev.xantha.vss.common.VSSConstants.CAPABILITY_NEAR_GENERATION_ONLY,
                0, midRate, 4, 2, 4, true, 0L, 1L));
        field("lastPlayerChunkX").setInt(f.manager, 0);
        field("lastPlayerChunkZ").setInt(f.manager, 0);
        return f;
    }

    @Test
    void dedicatedOuterReadSettlesUntilEnteringNearWindow() throws Exception {
        Fixture f = dedicated(8);
        long packed = f.defer(17, false);
        assertEquals(0, f.drain(window(1, 1), 96), "outer reads cannot consume generation or probe slots");
        assertEquals(1, f.drain(new RequestWindow(1, 0, 0, 0, 0, 0, 0), 96));
        assertFalse(f.allowGeneration[0]);
        assertFalse(f.probes[0]);
        f.manager.onColumnNotGenerated(f.tracker.requestIdFor(packed));
        assertTrue(f.manager.strictColumnReady(17, 0));
        f.queue.defer(packed);
        assertEquals(0, f.drain(new RequestWindow(1, 0, 0, 0, 1, 1, 0), 96));
        field("lastPlayerChunkX").setInt(f.manager, 1);
        f.queue.recenter(1, 0);
        f.queue.defer(packed);
        assertEquals(1, f.drain(window(1, 0), 96));
        assertTrue(f.allowGeneration[0]);
        assertFalse(f.manager.strictColumnReady(17, 0));
    }

    @Test
    void dedicatedProbeInFlightWhenLeavingNearRadiusFallsBackToFullRead() throws Exception {
        Fixture f = dedicated(8);
        long packed = f.defer(16, false);
        assertEquals(1, f.drain(window(0, 1), 96));
        assertTrue(f.probes[0]);
        field("lastPlayerChunkX").setInt(f.manager, -1);
        f.manager.onColumnNotGenerated(f.tracker.requestIdFor(packed));
        assertFalse(f.manager.strictColumnReady(16, 0));
        assertEquals(1, f.drain(new RequestWindow(1, 0, 0, 0, 1, 1, 0), 96));
        assertFalse(f.allowGeneration[0]);
        assertFalse(f.probes[0]);
    }

    @Test
    void dedicatedDisabledMidBandDoesNotBlockFarReads() throws Exception {
        Fixture f = dedicated(0);
        f.manager.scan.orderedOffsetDistance = 128;
        f.manager.scan.orderedOffsetCount = ChebyshevRingOffsets.count(128);
        f.manager.scan.nearScanCompletedOnce = true;
        f.manager.scan.nearScanCompletedForCurrentOffsets = true;
        f.manager.scan.scanOffsetIndex = ChebyshevRingOffsets.firstIndexForRing(33);
        RequestWindow far = new RequestWindow(0, 0, 1, 0, 0, 0, 0);
        assertEquals(0, f.collect(far));
        assertEquals(1, f.collect(far));
        assertFalse(f.probes[0]);
        assertFalse(f.allowGeneration[0]);
        assertEquals(65, Math.max(Math.abs(PositionUtil.unpackX(f.positions[0])), Math.abs(PositionUtil.unpackZ(f.positions[0]))));
    }

    private static Fixture sharedReads(int midRate) throws Exception {
        Fixture f = dedicated(midRate);
        f.manager.scan.nextNearAuditNanos = f.now + 5_000_000_000L;
        field("sessionConfig").set(f.manager, new SessionConfigS2CPayload(1, true, 128,
                VSSConstants.CAPABILITY_SHARED_SYNC_WINDOW, 0, midRate, 4, 2, 0, false, 0L, 1L));
        f.manager.scan.orderedOffsetDistance = 128;
        f.manager.scan.orderedOffsetCount = ChebyshevRingOffsets.count(128);
        f.manager.scan.nearScanCompletedOnce = true;
        f.manager.scan.nearScanCompletedForCurrentOffsets = true;
        f.manager.scan.scanOffsetIndex = ChebyshevRingOffsets.firstIndexForRing(33);
        return f;
    }

    private static RequestWindow actualWindow(Fixture f) throws Exception {
        Method create = LodRequestManager.class.getDeclaredMethod("createRequestWindow");
        create.setAccessible(true);
        return (RequestWindow) create.invoke(f.manager);
    }

    @Test
    void readOnlySharedSessionSkipsDisabledRingAndFillsWindowBeyondIt() throws Exception {
        Fixture f = sharedReads(0);
        assertEquals(0, f.collect(actualWindow(f)));
        assertEquals(64, f.collect(actualWindow(f)));
        assertEquals(64, f.tracker.syncSize());
        assertFalse(actualWindow(f).hasAnySyncCapacity());
        for (int i = 0; i < 64; i++) {
            assertEquals(65, Math.max(Math.abs(PositionUtil.unpackX(f.positions[i])),
                    Math.abs(PositionUtil.unpackZ(f.positions[i]))));
        }
    }

    @Test
    void ordinaryFeedbackIgnoresUnknownIdsAndOtherQueues() throws Exception {
        Fixture f = sharedReads(8);
        AdaptiveSyncWindow w = (AdaptiveSyncWindow) field("syncWindow").get(f.manager);
        f.manager.onRateLimited(1234);
        f.manager.onBackpressured(f.tracker.track(1, true, false, 10, 0));
        f.manager.onBackpressured(f.tracker.track(2, false, true, false, 10, 0));
        f.manager.onRateLimited(f.tracker.track(3, false, true, 10, 0));
        assertEquals(64, w.limit());
        f.manager.onBackpressured(f.tracker.track(4, false, false, 10, 0));
        assertEquals(32, w.limit());
        assertTrue(f.manager.onSessionConfig(new SessionConfigS2CPayload(1, true, 128,
                VSSConstants.CAPABILITY_SHARED_SYNC_WINDOW, 0, 0, 4, 2, 0, false, 0L, 2L)));
        assertEquals(64, w.limit());
    }

    @Test
    void firstNearPassGetsTheLastReadSlotBeforeDistantRetries() throws Exception {
        Fixture f = sharedReads(8);
        f.manager.scan.nearScanCompletedOnce = false;
        f.manager.scan.nearScanCompletedForCurrentOffsets = false;
        long retry = f.defer(70, false);
        assertEquals(1, f.collect(RequestWindow.shared(1, 0, 0, 0, 0)));
        assertNotEquals(retry, f.positions[0]);
        assertTrue(f.queue.contains(retry));
        assertTrue(f.manager.scan.nearScanOffsetIndex > 0);
    }

    @Test
    void nearRetriesWinFirstButCannotPermanentlyStarveOuterCursor() throws Exception {
        Fixture f = sharedReads(8);
        int initial = f.manager.scan.scanOffsetIndex;
        for (int i = 1; i <= 8; i++) {
            long near = f.defer(i, false);
            assertEquals(1, f.collect(RequestWindow.shared(1, 0, 0, 0, 0)));
            if (i < 8) assertEquals(near, f.positions[0]);
        }
        assertTrue(f.manager.scan.scanOffsetIndex > initial);
    }

    @Test
    void legacySessionStillHonorsAdvertisedMidLimit() throws Exception {
        Fixture f = sharedReads(8);
        field("sessionConfig").set(f.manager, new SessionConfigS2CPayload(1, true, 128,
                0, 0, 3, 4, 2, 0, false, 0L, 1L));
        assertEquals(3, f.collect(actualWindow(f)));
    }

    private static RequestWindow window(int generation, int probes) {
        return new RequestWindow(0, 0, 0, 0, generation, probes, 0);
    }

    private static SessionConfigS2CPayload config(boolean generation) {
        return new SessionConfigS2CPayload(1, true, 128, 0, 0, 0, 0, 0, 128, generation, 0L, 1L);
    }

    @Test
    void predictionOptionControlsActualRequestWindowWithoutDroppingDeferredGeneration() throws Exception {
        Fixture f = new Fixture();
        Field capabilities = VSSClientNetworking.class.getDeclaredField("serverCapabilities");
        capabilities.setAccessible(true);
        int previousCapabilities = capabilities.getInt(null);
        boolean previousOption = dev.xantha.vss.config.VSSClientConfig.CONFIG.enablePrediction;
        Method create = LodRequestManager.class.getDeclaredMethod("createRequestWindow");
        create.setAccessible(true);
        try {
            capabilities.setInt(null, dev.xantha.vss.common.VSSConstants.CAPABILITY_PREDICTIVE_WORLDGEN);
            dev.xantha.vss.config.VSSClientConfig.CONFIG.enablePrediction = true;
            long waiting = f.defer(3, true);
            RequestWindow held = (RequestWindow) create.invoke(f.manager);
            assertEquals(Math.max(1,config(true).generationConcurrencyLimitPerPlayer()/2), held.generationRemaining());
            assertTrue(held.canSend(true, false, false, 3), "dirty refresh remains available");
            assertTrue(held.canSend(false, false, true, 3), "cache probes remain available");
            assertEquals(1, f.drain(held, 96));
            assertFalse(f.queue.contains(waiting));assertTrue(f.allowGeneration[0]);assertEquals(waiting,f.positions[0]);
            long next=f.defer(4,true);
            dev.xantha.vss.config.VSSClientConfig.CONFIG.enablePrediction = false;
            RequestWindow normal = (RequestWindow) create.invoke(f.manager);
            assertEquals(config(true).generationConcurrencyLimitPerPlayer()-f.tracker.generationSize(), normal.generationRemaining());
            assertEquals(1, f.drain(normal, 96));
            assertTrue(f.allowGeneration[0]);
            assertEquals(next, f.positions[0]);
            // A server without prediction support must use its normal generation quota.
            capabilities.setInt(null, 0);
            dev.xantha.vss.config.VSSClientConfig.CONFIG.enablePrediction = true;
            normal = (RequestWindow) create.invoke(f.manager);
            assertEquals(config(true).generationConcurrencyLimitPerPlayer()-f.tracker.generationSize(), normal.generationRemaining());
        } finally {
            capabilities.setInt(null, previousCapabilities);
            dev.xantha.vss.config.VSSClientConfig.CONFIG.enablePrediction = previousOption;
        }
    }

    @Test
    void runtimePredictionToggleResetsPriorityAndWakesDiscovery() throws Exception {
        Fixture f = new Fixture();
        PredictionGenerationPriority priority = (PredictionGenerationPriority) field("predictionPriority").get(f.manager);
        assertEquals(8, priority.limit(16, true, dev.xantha.vss.client.prediction.PredictionLoadingProgress.INITIALIZING, 0L));
        field("requestScanPending").setBoolean(f.manager, false);
        field("scanTickCounter").setInt(f.manager, 0);

        f.manager.onPredictionOptionChanged(false);

        assertTrue(priority.diagnostics().contains("reason=disabled"), priority.diagnostics());
        assertTrue(field("requestScanPending").getBoolean(f.manager));
        assertEquals(1, field("scanTickCounter").getInt(f.manager));
    }

    private static Field field(String name) throws Exception {
        Field field = LodRequestManager.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static final class Fixture {
        final ClientRequestTracker tracker = new ClientRequestTracker(ignored -> {});
        final LodRequestManager manager = new LodRequestManager("deferred-progress-test", tracker);
        final DeferredColumnQueue queue;
        final LongOpenHashSet misses;
        final long[] positions = manager.requestBuffers.positions;
        final boolean[] allowGeneration = manager.requestBuffers.allowGeneration;
        final boolean[] probes = manager.requestBuffers.cacheProbe;
        long now = System.nanoTime();

        Fixture() throws Exception {
            field("sessionConfig").set(manager, config(true));
            manager.scan.softFrontierRadius = 128;
            queue = (DeferredColumnQueue) field("deferredColumns").get(manager);
            queue.recenter(0, 0);
            misses = (LongOpenHashSet) field("diskMissedColumns").get(manager);
        }

        long defer(int ring, boolean generation) {
            long packed = PositionUtil.packPosition(ring, 0);
            queue.defer(packed);
            if (generation) misses.add(packed);
            return packed;
        }

        int drain(RequestWindow window, int limit) throws Exception {
            return drain(window, limit, new ScanBudget(4096, System.nanoTime() + 60_000_000_000L, System::nanoTime));
        }

        int collect(RequestWindow window) {
            return collect(window, 96);
        }

        int collect(RequestWindow window, int maxCount) {
            return manager.scan.collectRequests(0, 0, 128, 0, maxCount, window, now,
                    new ScanBudget(10000, Long.MAX_VALUE, () -> 0L));
        }

        int drain(RequestWindow window, int limit, ScanBudget budget) throws Exception {
            int x = field("lastPlayerChunkX").getInt(manager);
            return manager.scan.drainDeferredColumns(x == Integer.MIN_VALUE ? 0 : x, 0, 128, 0,
                    0, limit, window, now, budget);
        }
    }
}
