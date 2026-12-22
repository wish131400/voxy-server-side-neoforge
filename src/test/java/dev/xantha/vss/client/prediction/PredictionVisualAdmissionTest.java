package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PredictionVisualAdmissionTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }
    private static final VssLodLayout LAYOUT = VssLodLayout.of(4096,2,true,false);
    private static final PredictionRelief FLAT = new PredictionRelief(0,false,2,true);

    @Test void materialBudgetDoesNotReduceFullCoverageOrIgnoreHazards() {
        assertEquals(64,PredictionVisualQuality.displayAxis(FLAT,1.2,1.2,LAYOUT,0,false,0));
        assertEquals(64,PredictionVisualQuality.displayAxis(FLAT,.2,.2,LAYOUT,0,false,64));
        assertEquals(0,PredictionVisualQuality.displayAxis(FLAT,1.4,1.4,LAYOUT,0,false,64));
        assertEquals(64,PredictionVisualQuality.displayAxis(FLAT,1.4,1.4,LAYOUT,0,true,64));
        assertEquals(0,PredictionVisualQuality.displayAxis(FLAT,1.6,1.6,LAYOUT,0,true,64));
        assertEquals(0,PredictionVisualQuality.displayAxis(FLAT,1.2,Double.NaN,LAYOUT,0,false,64));
        var shore = new PredictionRelief(0,false,1,true,true);
        assertEquals(0,PredictionVisualQuality.displayAxis(shore,1.2,1.2,LAYOUT,0,true,64));
        assertEquals(0,PredictionVisualQuality.displayAxis(new PredictionRelief(1,false,1),.1,.1,LAYOUT,0,false,64));
    }

    @Test @SuppressWarnings("unchecked")
    void fullGridSelectedByRealPrefetchStopsUntilNativeDemandOrApproach() throws Exception {
        var projection = new org.joml.Matrix4f().perspective((float)Math.toRadians(70),1.7f,.1f,1024);
        var view = new PredictionViewObservation().observe(projection,new org.joml.Matrix4f(),
                new net.minecraft.world.phys.Vec3(0,80,0),1080,false,true,System.nanoTime()).view();
        var input = new PredictionVoxySource.DetailInput(0,0,LAYOUT,view,Level.OVERWORLD,null,-64,320);
        var key = PredictionVoxyViewDemand.build(input).stream().filter(k -> k.lod() == 0
                && !PredictionVisualQuality.control(k) && !PredictionVisualQuality.near(k,LAYOUT,0,0,PredictionNearPreload.OFF)
                && PredictionVisualQuality.scale(view,k,LAYOUT,-64,384,1) > 1.01
                && PredictionVisualQuality.scale(view,k,LAYOUT,-64,384,1) < 1.25).findFirst().orElseThrow();
        var profile = new dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile(
                key.dimension().location(),-64,384,"noise","minecraft:overworld",1);
        var sampler = new ClientTerrainSampler(42,profile) {
            @Override boolean stagedSurface() { return true; }
            @Override boolean basicInteriorTerrain() { return false; }
            @Override boolean floatingTerrain() { return false; }
        };
        try (var manager = new PredictionTileManager(key.dimension(),sampler,
                new PredictionMemoryBudget(512L * PredictionMemoryBudget.MIB,0,() -> Long.MAX_VALUE,System::nanoTime,1),
                null, PredictionCpuBudget.fixed(1))) {
            var tile = PredictionVoxelFixtures.tile(key.tileX(),key.tileZ(),0,LAYOUT);
            java.util.Arrays.fill(tile.samples(), PredictionSurfaceRefinement.basic(PredictionVoxelFixtures.sample(64)));
            tile.data().visualEvidence = PredictionRelief.of(tile);
            var residents = (java.util.Map<PredictionTileKey,PredictionTileManager.PredictionTile>)PredictionPlanningTestSupport.get(manager,"ready");
            residents.put(key,tile);
            PredictionPlanningTestSupport.set(manager,"layout",LAYOUT);
            PredictionPlanningTestSupport.set(manager,"workView",view);
            PredictionPlanningTestSupport.set(manager,"ordinaryTargets",java.util.Map.of(key,64));
            PredictionPlanningTestSupport.set(manager,"terrainTargets",java.util.Map.of(key,64));
            var needed = PredictionTileManager.class.getDeclaredMethod("terrainBuildNeeded",PredictionTileKey.class);
            needed.setAccessible(true);
            assertEquals(false,needed.invoke(manager,key));
            assertTrue(tile.data().visualHeld);
            assertTrue(PredictionSurfaceRefinement.pending(tile));
            assertTrue(PredictionVisualQuality.stillSatisfied(tile,view,LAYOUT,-64,384,1,0,0,PredictionNearPreload.OFF));
            PredictionPlanningTestSupport.set(manager,"rendererDemand",java.util.Map.of(PredictionVoxyWorkPreparation.detail(key),1L));
            assertEquals(true,needed.invoke(manager,key));
            assertFalse(tile.data().visualHeld);
            PredictionPlanningTestSupport.set(manager,"rendererDemand",java.util.Map.of());
            assertEquals(false,needed.invoke(manager,key));
            PredictionPlanningTestSupport.set(manager,"cameraBlockX",key.tileX()*64D);
            PredictionPlanningTestSupport.set(manager,"cameraBlockZ",key.tileZ()*64D);
            assertEquals(true,needed.invoke(manager,key));
            assertFalse(tile.data().visualHeld);
        }
    }

    @Test void zoomAndUncertainEvidenceReleaseWithoutChangingCompleteness() {
        var q = new PredictionVisualQuality();
        var key = new PredictionTileKey(Level.OVERWORLD,1,0,0);
        assertFalse(PredictionVisualQuality.control(key));
        var tile = PredictionParentLodTest.tile(key,1,64);
        tile.data().surfacePending = true;
        assertFalse(q.evaluate(tile,0,LAYOUT,64));
        assertFalse(q.evaluate(tile,16,LAYOUT,64));
        assertTrue(q.evaluate(tile,8,LAYOUT,64));
        assertFalse(q.evaluate(tile,32,LAYOUT,64));
        assertTrue(q.evaluate(tile,8,LAYOUT,64));
        assertFalse(q.evaluate(tile,0,LAYOUT,64));
        assertFalse(tile.data().visualHeld);
        assertTrue(tile.data().surfacePending);
        assertEquals(2L,q.snapshot().get("denseHolds"));
        assertEquals(2L,q.snapshot().get("wakes"));
    }

    @Test void screenGoalHysteresisRidgesAndShorelines() {
        assertEquals(8,PredictionVisualQuality.projectedAxis(FLAT,.20,LAYOUT,0,false));
        assertEquals(16,PredictionVisualQuality.projectedAxis(FLAT,.24,LAYOUT,0,false));
        assertEquals(8,PredictionVisualQuality.projectedAxis(FLAT,.24,LAYOUT,0,true));
        assertEquals(32,PredictionVisualQuality.projectedAxis(FLAT,.55,LAYOUT,0,false));
        assertEquals(0,PredictionVisualQuality.projectedAxis(FLAT,1.1,LAYOUT,0,true));
        for (var shape : new PredictionRelief[]{new PredictionRelief(8,false,4,true),new PredictionRelief(1,false,4,true,true)}) {
            assertEquals(32,PredictionVisualQuality.projectedAxis(shape,.4,LAYOUT,0,false));
            assertEquals(0,PredictionVisualQuality.projectedAxis(shape,.6,LAYOUT,0,false));
        }
    }

    @Test void controlContinuesAndUntrustedScalesFailOpen() {
        var tile = PredictionParentLodTest.tile(new PredictionTileKey(Level.OVERWORLD,0,0,0),1,64);
        assertFalse(new PredictionVisualQuality().evaluate(tile,8,LAYOUT,64));
        assertTrue(tile.data().visualControl);
        for(double scale : new double[]{Double.NaN,Double.POSITIVE_INFINITY,0,-1})
            assertEquals(0,PredictionVisualQuality.projectedAxis(FLAT,scale,LAYOUT,0,true));
        assertEquals(0,PredictionVisualQuality.projectedAxis(null,.1,LAYOUT,0,true));
        assertEquals(0,PredictionVisualQuality.projectedAxis(FLAT,.6,VssLodLayout.of(4096,1,true,false),0,true));
    }
    @SuppressWarnings("unchecked")
    @Test void realProjectionStopsOnlySpeculativeWorkAndNeverBlocksRepair() throws Exception {
        var key = new PredictionTileKey(Level.OVERWORLD,0,-48,0);
        if (PredictionVisualQuality.control(key)) key = new PredictionTileKey(Level.OVERWORLD,1,-48,0);
        var profile = new dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile(
                key.dimension().location(),-64,384,"noise","minecraft:overworld",1);
        var sampler = new ClientTerrainSampler(42,profile) {
            @Override boolean stagedSurface() { return true; }
            @Override boolean basicInteriorTerrain() { return false; }
            @Override boolean floatingTerrain() { return false; }
        };
        assertTrue(PredictionVisualQuality.supported(sampler));
        try (var manager = new PredictionTileManager(key.dimension(),sampler,
                new PredictionMemoryBudget(512L * PredictionMemoryBudget.MIB,0,() -> Long.MAX_VALUE,System::nanoTime,1),
                null, PredictionCpuBudget.fixed(1))) {
            var samples = new ClientColumnSample[289];
            java.util.Arrays.fill(samples,PredictionParentLodTest.sample(64));
            var tile = new PredictionTileManager.PredictionTile(key,new int[289],new int[289],samples,
                    PredictionVoxelFixtures.flat(key,16,4,64),new PredictionDepthBound(64,64),1,1,16,4);
            tile.data().visualEvidence = PredictionRelief.of(tile);
            ((java.util.Map<PredictionTileKey,PredictionTileManager.PredictionTile>)PredictionPlanningTestSupport.get(manager,"ready")).put(key,tile);
            PredictionPlanningTestSupport.set(manager,"layout",LAYOUT);
            PredictionPlanningTestSupport.set(manager,"terrainTargets",java.util.Map.of(key,64));
            var needed = PredictionTileManager.class.getDeclaredMethod("terrainBuildNeeded",PredictionTileKey.class);
            needed.setAccessible(true);
            assertEquals(true,needed.invoke(manager,key));
            var projection = new org.joml.Matrix4f().perspective((float)Math.toRadians(70),1.7f,.1f,1024);
            var view = new PredictionViewObservation().observe(projection,new org.joml.Matrix4f(),
                    new net.minecraft.world.phys.Vec3(0,80,0),1080,false,true,System.nanoTime()).view();
            PredictionPlanningTestSupport.set(manager,"workView",view);
            assertEquals(false,needed.invoke(manager,key));
            assertTrue(tile.data().visualHeld);
            var target = PredictionTileManager.class.getDeclaredMethod("targetCellAxis",PredictionTileKey.class);
            target.setAccessible(true);
            assertEquals(16,target.invoke(manager,key));
            PredictionPlanningTestSupport.set(manager,"schedulingPixels",1800D);
            assertEquals(32,target.invoke(manager,key));
            assertEquals(true,needed.invoke(manager,key));
            PredictionPlanningTestSupport.set(manager,"schedulingPixels",1D);
            assertEquals(false,needed.invoke(manager,key));
            var snapshot = new PredictionTileManager.RenderSnapshot(key.dimension(),LAYOUT,java.util.Map.of(key,tile),java.util.Map.of());
            var requests = new java.util.HashMap<PredictionVoxySource.Detail,Long>();
            var input = new PredictionVoxyWorkPreparation.Input(LAYOUT,null,view,0,80,0,1,-64,384,512,0,0,
                    java.util.Set.of(key),java.util.Set.of(),java.util.Set.of(key),java.util.Set.of(),snapshot,java.util.Map.of(),0,true,requests);
            assertTrue(PredictionVoxyWorkPreparation.build(input).terrain().isEmpty());
            requests.put(PredictionVoxyWorkPreparation.detail(key),1L);
            assertTrue(PredictionVoxyWorkPreparation.build(input).terrain().contains(key));
            PredictionPlanningTestSupport.set(manager,"rendererDemand",java.util.Map.of(PredictionVoxyWorkPreparation.detail(key),1L));
            assertEquals(true,needed.invoke(manager,key));
            assertFalse(tile.data().visualHeld);
            assertEquals(64,target.invoke(manager,key));
            PredictionPlanningTestSupport.set(manager,"rendererDemand",java.util.Map.of());
            assertEquals(false,needed.invoke(manager,key));
            ((java.util.Set<PredictionTileKey>)PredictionPlanningTestSupport.get(manager,"dirtyTiles")).add(key);
            assertEquals(true,needed.invoke(manager,key));
            assertFalse(tile.data().visualHeld);
        }
    }
}
