package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionTerrainHints.Gate;
import dev.xantha.vss.common.PositionUtil;
import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload.Point;
import dev.xantha.vss.networking.payloads.TerrainRegionC2SPayload;
import dev.xantha.vss.networking.payloads.TerrainRegionS2CPayload;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.MinecraftTestBootstrap;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

class PredictionRegionOwnershipTest {
    private final List<TerrainRegionC2SPayload> packets = new ArrayList<>();
    private final AtomicInteger calls = new AtomicInteger();
    private PredictionTileKey key;
    @BeforeEach void start() {
        MinecraftTestBootstrap.initialize();
        PredictionTerrainHints.clear();
        key = new PredictionTileKey(Level.OVERWORLD, -8, 8, 0);
        long now = System.nanoTime();
        PredictionTerrainHints.tick(key.dimension().location(), 0, 0, 160, now, p -> fail());
        PredictionTerrainHints.tickRegions(true, now, packets::add);
    }
    @AfterEach void reset() { PredictionTerrainHints.clear(); }
    private Object field(PredictionTileManager m, String name) throws Exception {
        var f = PredictionTileManager.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(m);
    }
    @SuppressWarnings("unchecked") private PredictionTileManager manager() throws Exception {
        var sampler = new ClientTerrainSampler(42, new DimensionProfile(key.dimension().location(), -64, 384, "noise", "overworld", 1)) {
            @Override List<String> cacheBiomes() { return List.of("minecraft:plains"); }
            @Override int initialTerrainCellAxis(int lod) { return lod >= 2 ? 8 : 16; }
            @Override public ClientColumnSample samplePreview(int x, int z, int step) {
                calls.incrementAndGet(); return PredictionVoxelFixtures.sample(63);
            }
        };
        var manager = new PredictionTileManager(key.dimension(), sampler,
                new PredictionMemoryBudget(512L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1),
                null, PredictionCpuBudget.fixed(1));
        ((Set<PredictionTileKey>)field(manager, "desiredKeys")).add(key);
        var parent = new PredictionTileKey(key.dimension(), key.tileX() >> 1, key.tileZ() >> 1, key.lod()+1);
        ((Map<PredictionTileKey, PredictionTileManager.PredictionTile>)field(manager, "ready")).put(parent, PredictionParentLodTest.tile(parent, 1, 64));
        return manager;
    }
    private String enqueue(PredictionTileManager manager) throws Exception {
        var method = PredictionTileManager.class.getDeclaredMethod("enqueue", PredictionTileKey.class, int.class, int.class, boolean.class);
        method.setAccessible(true);
        return method.invoke(manager, key, 0, 0, false).toString();
    }
    @Test void independentGridNeedsNeitherPlanNorParentAndDoesNotStartAWorker() throws Exception {
        try (var manager = manager()) {
            ((Map<?,?>)field(manager,"ready")).clear();
            ((Set<?>)field(manager,"desiredKeys")).clear();
            PredictionPlanningTestSupport.set(manager,"workView",PredictionWorkView.of(0,64,0,0,0,1,60,1));
            var check = PredictionTileManager.class.getDeclaredMethod("anticipatePreviews",long.class);
            check.setAccessible(true);
            check.invoke(manager,System.nanoTime());
            assertEquals(1,Gate.BASE_OFFER.count.sum());
            PredictionTerrainHints.tickRegions(true,System.nanoTime(),packets::add);
            var packet = packets.get(0);
            assertEquals(8,packet.axis());
            assertTrue(packet.step()==32 || packet.step()==64);
            check.invoke(manager,System.nanoTime()); // ordinary pruning must not withdraw it
            var point = new Point(0, 63, 63, 0, null, ResourceLocation.parse("minecraft:plains"));
            PredictionTerrainHints.accept(TerrainRegionS2CPayload.pack(packet.id(),Collections.nCopies(100,point)));
            var resume = PredictionTileManager.class.getDeclaredMethod("resumeRegions",int.class,int.class,long.class);
            resume.setAccessible(true);
            synchronized (manager) { resume.invoke(manager,0,0,Long.MAX_VALUE); }
            assertEquals(1,Gate.REAR_PARKED.count.sum());
            assertTrue(((Set<?>)field(manager,"pending")).isEmpty());
            assertEquals(0,calls.get());
            var samples = new ClientColumnSample[100];
            assertTrue(PredictionTerrainHints.seedGrid((ClientTerrainSampler)field(manager,"sampler"),
                    packet.x()-packet.step(),packet.z()-packet.step(),packet.step(),10,samples,true));
            assertEquals(1,Gate.REAR_USED.count.sum());
        }
    }

    @Test void consumedResultCanBeReusedButOnlyItsReplacementCanParkAgain() throws Exception {
        var owners = new PredictionRegionOwnership();
        var dim = key.dimension().location();
        int x = key.tileX() * 64, z = key.tileZ() * 64;
        var point = new Point(0, 63, 63, 0, null, ResourceLocation.parse("minecraft:plains"));
        try (var manager = manager()) {
            var sampler = (ClientTerrainSampler)field(manager, "sampler");
            for (int i = 0; i < 2; i++) {
                long now = System.nanoTime();
                assertNotNull(PredictionTerrainHints.anticipateGrid(dim, x, z, 4, 16, now));
                PredictionTerrainHints.tickRegions(true, now, packets::add);
                PredictionTerrainHints.accept(TerrainRegionS2CPayload.pack(packets.get(i).id(), Collections.nCopies(324, point)));
                assertTrue(owners.park(key, 4, 16, System.nanoTime()));
                assertEquals(i + 1, Gate.REAR_PARKED.count.sum());
                assertEquals(0, Gate.BASE_UNUSED_EVICTED.count.sum());
                for (int reuse = 0; reuse < 2; reuse++) {
                    assertTrue(PredictionTerrainHints.seedGrid(sampler, x - 4, z - 4, 4, 18, new ClientColumnSample[324], true));
                    assertTrue(owners.park(key, 4, 16, System.nanoTime()));
                    assertEquals(i + 1, Gate.REAR_PARKED.count.sum());
                    assertEquals(i + 1, Gate.REAR_USED.count.sum());
                }
                PredictionTerrainHints.invalidate(PositionUtil.packPosition(x >> 4, z >> 4));
                assertFalse(owners.park(key, 4, 16, System.nanoTime()));
            }
        }
    }

    @Test void rejectedRearOfferDoesNotLaunchAClientWorker() throws Exception {
        key = new PredictionTileKey(Level.OVERWORLD,0,-24,0);
        try (var manager = manager()) {
            PredictionPlanningTestSupport.set(manager,"workView",PredictionWorkView.of(0,64,0,0,0,1,60,1));
            PredictionPlanningTestSupport.set(manager,"scheduledPlan",List.of(key));
            var check = PredictionTileManager.class.getDeclaredMethod("anticipatePreviews",long.class);
            check.setAccessible(true);
            check.invoke(manager,System.nanoTime());
            PredictionTerrainHints.tickRegions(true,System.nanoTime(),packets::add);
            PredictionTerrainHints.accept(TerrainRegionS2CPayload.ack(packets.get(0).id(),false));
            var resume = PredictionTileManager.class.getDeclaredMethod("resumeRegions",int.class,int.class,long.class);
            resume.setAccessible(true);
            synchronized (manager) { resume.invoke(manager,0,0,Long.MAX_VALUE); }
            assertEquals(1,Gate.REAR_BACKOFF.count.sum());
            assertTrue(((Set<?>)field(manager,"pending")).isEmpty());
            assertEquals(0,calls.get());
            check.invoke(manager,System.nanoTime()+200_000_000L);
            assertEquals(1,Gate.REAR_OFFER.count.sum());
        }
    }

    @Test void rearResultStaysAsSamplesUntilCameraTurns() throws Exception {
        key = new PredictionTileKey(Level.OVERWORLD,0,-24,0);
        try (var manager = manager()) {
            PredictionPlanningTestSupport.set(manager,"workView",PredictionWorkView.of(0,64,0,0,0,1,60,1));
            PredictionPlanningTestSupport.set(manager,"scheduledPlan",List.of(key));
            var check = PredictionTileManager.class.getDeclaredMethod("anticipatePreviews",long.class);
            check.setAccessible(true);
            check.invoke(manager,System.nanoTime());
            assertEquals(1,Gate.REAR_OFFER.count.sum());
            PredictionTerrainHints.tickRegions(true,System.nanoTime(),packets::add);
            var packet = packets.get(0);
            var point = new Point(0, 63, 63, 0, null, ResourceLocation.parse("minecraft:plains"));
            PredictionTerrainHints.accept(TerrainRegionS2CPayload.pack(packet.id(),Collections.nCopies(324,point)));
            assertEquals("DEFERRED",enqueue(manager));
            assertEquals(1,Gate.REAR_PARKED.count.sum());
            assertEquals(0,calls.get());
            assertTrue(((Set<?>)field(manager,"pending")).isEmpty());
            assertFalse(((PredictionRegionOwnership)field(manager,"regionOwners")).contains(key));
            PredictionPlanningTestSupport.set(manager,"workView",PredictionWorkView.of(0,64,0,0,0,-1,60,1));
            assertEquals("QUEUED",enqueue(manager));
            for (int i=0;i<500 && Gate.GRID_BYPASSES.count.sum()==0;i++) Thread.sleep(10);
            assertEquals(1,Gate.REAR_USED.count.sum());
            assertEquals(0,calls.get());
            assertEquals(1,packets.size());
        }
    }

    @Test void actualAdmissionHoldsBeforeSendAndThroughAckThenWorkerSkipsEntireGrid() throws Exception {
        verifyGrid(false);
    }
    @Test void wideLodFourNeedsBothPeersAndSkipsOneHundredSamples() throws Exception {
        key = new PredictionTileKey(Level.OVERWORLD, -2, 1, 4);
        assertFalse(PredictionTerrainHints.supportedStep(128, 8));
        PredictionTerrainHints.tickRegions(true, true, System.nanoTime(), packets::add);
        verifyGrid(true);
    }
    private void verifyGrid(boolean wide) throws Exception {
        try (var manager = manager()) {
            assertEquals("DEFERRED", enqueue(manager));
            assertEquals(1, Gate.OWNER_CLAIM.count.sum());
            assertEquals("DEFERRED", enqueue(manager));
            assertTrue(((Set<?>)field(manager, "pending")).isEmpty());
            PredictionTerrainHints.tickRegions(true, wide, System.nanoTime(), packets::add);
            assertEquals(1, packets.size());
            var packet = packets.get(0);
            assertEquals(wide ? 8 : 16, packet.axis());
            assertEquals(wide ? 128 : 4, packet.step());
            PredictionTerrainHints.accept(TerrainRegionS2CPayload.ack(packet.id(), true));
            assertEquals("DEFERRED", enqueue(manager));
            assertEquals(0, calls.get());
            var point = new Point(0, 63, 63, 0, null, ResourceLocation.parse("minecraft:plains"));
            PredictionTerrainHints.accept(TerrainRegionS2CPayload.pack(packet.id(), Collections.nCopies(wide ? 100 : 324, point)));
            var resume = PredictionTileManager.class.getDeclaredMethod("resumeRegions", int.class, int.class, long.class);
            resume.setAccessible(true);
            synchronized (manager) { resume.invoke(manager, 0, 0, Long.MAX_VALUE); }
            assertEquals(1, Gate.OWNER_RESUMED.count.sum());
            for (int i=0; i<500 && Gate.GRID_BYPASSES.count.sum()==0; i++) Thread.sleep(10);
            assertEquals(1, Gate.REGION_USED.count.sum());
            assertTrue(PredictionTerrainHints.parkRegion(key, packet.step(), packet.axis(), System.nanoTime()));
            assertEquals(0, Gate.REAR_PARKED.count.sum());
            assertEquals(1, Gate.GRID_BYPASSES.count.sum());
            assertEquals(0, calls.get());
        }
    }
    @Test @SuppressWarnings("unchecked")
    void uncoveredRendererTurnTransfersBackAsSoonAsCameraFacesIt() throws Exception {
        key = new PredictionTileKey(Level.OVERWORLD, 0, -24, 0);
        try (var manager = manager()) {
            ((Map<?,?>)field(manager, "ready")).clear();
            PredictionPlanningTestSupport.set(manager, "unifiedVoxy", true);
            ((Set<PredictionTileKey>)field(manager, "voxyDetailTargets")).add(key);
            PredictionPlanningTestSupport.set(manager, "workView", PredictionWorkView.of(0, 64, 0, 0, 0, 1, 60, 1));
            assertEquals("DEFERRED", enqueue(manager));
            assertEquals(1, Gate.OWNER_CLAIM.count.sum());
            PredictionTerrainHints.tickRegions(true, System.nanoTime(), packets::add);
            assertEquals(1, packets.size());
            PredictionTerrainHints.accept(TerrainRegionS2CPayload.ack(packets.get(0).id(), true));
            PredictionPlanningTestSupport.set(manager, "workView", PredictionWorkView.of(0, 64, 0, 0, 0, -1, 60, 1));
            var check = PredictionTileManager.class.getDeclaredMethod("anticipatePreviews", long.class);
            check.setAccessible(true);
            check.invoke(manager, System.nanoTime());
            assertEquals(key, ((PredictionRegionOwnership)field(manager, "regionOwners")).next(System.nanoTime()));
            assertEquals("QUEUED", enqueue(manager));
            PredictionTerrainHints.tickRegions(true, System.nanoTime(), packets::add);
            assertEquals(2, packets.size());
            assertTrue(packets.get(1).cancel());
            assertEquals(packets.get(0).id(), packets.get(1).id());
            assertEquals(1, Gate.OWNER_FALLBACK.count.sum());
        }
    }
    @Test void rejectionResumesWithoutIssuingAnotherRequest() throws Exception {
        try (var manager = manager()) {
            assertEquals("DEFERRED", enqueue(manager));
            PredictionTerrainHints.tickRegions(true, System.nanoTime(), packets::add);
            PredictionTerrainHints.accept(TerrainRegionS2CPayload.ack(packets.get(0).id(), false));
            assertEquals("QUEUED", enqueue(manager));
            assertEquals(1, Gate.OWNER_FALLBACK.count.sum());
            PredictionTerrainHints.tickRegions(true, System.nanoTime(), packets::add);
            assertEquals(1, packets.size());
        }
    }
    @Test void timeoutRemainsLocalAcrossAdmissionRefusalsAndSessionsDoNotLeak() {
        var owners = new PredictionRegionOwnership();
        assertTrue(owners.claim(key,4,16,10));
        PredictionTerrainHints.tickRegions(true,20,packets::add);
        assertTrue(owners.holds(key,16,true,30));
        assertFalse(owners.holds(key,16,true,400_000_000L));
        assertEquals(key,owners.next(400_000_001L));
        assertFalse(owners.claim(key,4,16,400_000_002L));
        owners.admitted(key);
        assertTrue(owners.claim(key,4,16,400_000_003L));
        PredictionTerrainHints.clear();
        assertFalse(owners.holds(key,16,true,400_000_004L));
        assertEquals(1,packets.size());
    }
}
