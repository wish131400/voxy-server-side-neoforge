package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class PredictionVoxelCacheIntegrationTest {
    private static final DimensionProfile PROFILE = new DimensionProfile(ResourceLocation.tryParse("minecraft:overworld"),
            42L,-64,384,"noise","minecraft:overworld",123L);
    @TempDir Path directory;
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }
    @AfterEach void cleanup() throws Exception {
        PredictionCacheTestFiles.awaitBackgroundClose();
    }

    @Test void cacheWorkerRestoresCompleteFineVoxelsWithoutTerrainOrVegetationGenerationUnderCpuPressure() throws Exception {
        restoreComplete(false);
    }

    @Test void finalTemplatesRestoreAsReadyWithoutSchedulingAnotherSurfacePass() throws Exception {
        restoreComplete(true);
    }

    @Test void earlySamplerRestoresTemplatesWithoutPreloadOrGeneration() throws Exception {
        restoreComplete(true, true);
    }

    private void restoreComplete(boolean templates) throws Exception {
        restoreComplete(templates, false);
    }

    private void restoreComplete(boolean templates, boolean early) throws Exception {
        var key=new PredictionTileKey(PROFILE.levelKey(),-1,-1,1);
        var original=PredictionVoxelCacheTest.tile(key,64,true);
        if (templates) {
            var v = original.data().voxyTile;
            original.data().voxyTile = new PredictionVoxySource.Tile(key,v.baseX(),v.baseZ(),v.span(),v.axis(),
                    v.step(),v.columns(),v.features(),v.terrainBytes(),true,1,null,true);
            original.data().completedTemplates = true;
        }
        var calls = new AtomicInteger();
        ClientTerrainSampler sampler = early ? PredictionCacheStartupTest.cacheSampler(PROFILE) : sampler(calls, templates);
        int value = 3 | PredictionVegetation.runtimeSettings(PROFILE.dimension());
        try(var cache=new PredictionDiskCache(directory,77);var lease=cache.lease(PredictionDiskCache.Key.voxels(-1,-1,1))) {
            assertTrue(cache.writeVoxelsLater(lease,original,value,PredictionVoxelCache.identity(sampler)).get(5,TimeUnit.SECONDS));
        }
        var budget=new PredictionMemoryBudget(512L*PredictionMemoryBudget.MIB,0,()->Long.MAX_VALUE,System::nanoTime,1);
        try(var cache=new PredictionDiskCache(directory,77);var manager=new PredictionTileManager(PROFILE.levelKey(),sampler,budget,cache,
                new PredictionCpuBudget(()->1, System::nanoTime))) {
            setup(manager,key,32);
            // No real-chunk generation session: stored templates must still be reusable.
            cache.probeTerrain(List.of(PredictionDiskCache.Key.terrain(-1,-1,1)));cache.flush();
            enqueue(manager,key,true);await(manager);
            var restored=manager.readyTiles().iterator().next();
            assertEquals(64,restored.cellAxis());assertEquals(0,calls.get());
            assertEquals(original.data().voxyTile.features(),restored.data().voxyTile.features());
            assertTrue(restored.data().voxyTile.surfaceComplete());
            assertTrue(((Set<?>)field("surfaceReady").get(manager)).contains(key));
            var count=field("voxelRestores");assertEquals(1,((java.util.concurrent.atomic.LongAdder)count.get(manager)).sum());
            assertEquals(templates ? 1 : 0,((java.util.concurrent.atomic.LongAdder)field("templateRestores").get(manager)).sum());
            assertEquals(templates,restored.data().completedTemplates);
            if (templates) assertNull(field("farDecorations").get(manager));
            assertTrue(manager.readyVoxelBytes()>0);
            manager.connectVoxy();assertSame(restored,manager.readyTiles().iterator().next(),"renderer reconnection retains restored data");
        }
        assertEquals(0,budget.usedBytes());assertEquals(0,budget.activeBuildCount());
    }

    @Test void restoredPartialVoxelsCanRefineAndPersistTheNewStageWithoutLosingFeatures() throws Exception {
        var key=new PredictionTileKey(PROFILE.levelKey(),-1,-1,1);
        var original=PredictionVoxelCacheTest.tile(key,16,false);
        var calls=new AtomicInteger();var sampler=sampler(calls);
        int value = 3 | PredictionVegetation.runtimeSettings(PROFILE.dimension());
        try(var cache=new PredictionDiskCache(directory,77);var lease=cache.lease(PredictionDiskCache.Key.voxels(-1,-1,1))) {
            assertTrue(cache.writeVoxelsLater(lease,original,value,PredictionVoxelCache.identity(sampler)).get(5,TimeUnit.SECONDS));
        }
        try(var cache=new PredictionDiskCache(directory,77);var manager=new PredictionTileManager(PROFILE.levelKey(),sampler,
                new PredictionMemoryBudget(512L*PredictionMemoryBudget.MIB,0,()->Long.MAX_VALUE,System::nanoTime,1),cache,
                new PredictionCpuBudget(()->8, System::nanoTime))) {
            setup(manager,key,32);cache.probeTerrain(List.of(PredictionDiskCache.Key.terrain(-1,-1,1)));cache.flush();
            enqueue(manager,key,true);await(manager);assertEquals(16,manager.readyTiles().iterator().next().cellAxis());
            assertEquals(0,calls.get());assertFalse(((Set<?>)field("surfaceReady").get(manager)).contains(key));
            enqueue(manager,key,false);await(manager);cache.flush();
            var refined=manager.readyTiles().iterator().next();assertEquals(32,refined.cellAxis());assertTrue(calls.get()>0);
            assertEquals(original.data().voxyTile.features().subList(1,2),refined.data().voxyTile.features(),
                    "terrain-only refinement retains existing vegetation");
            try(var lease=cache.lease(PredictionDiskCache.Key.voxels(-1,-1,1))) {
                var saved=cache.readVoxels(lease,key,value | PredictionVoxelCache.SURFACE_PREVIEW_VERSION,PredictionVoxelCache.identity(sampler));assertNotNull(saved);
                assertEquals(32,saved.voxels().axis());assertEquals(refined.data().voxyTile.features(),saved.voxels().features());
            }
        }
    }

    @Test void surfaceRequestRestoresCompletedVoxelsAtTheSameTerrainAxisBeforeCpuAdmission() throws Exception {
        var key=new PredictionTileKey(PROFILE.levelKey(),-1,-1,1);
        var original=PredictionVoxelCacheTest.tile(key,32,true);
        var calls=new AtomicInteger();var sampler=sampler(calls);
        int settings=3|PredictionVegetation.runtimeSettings(PROFILE.dimension());
        try(var cache=new PredictionDiskCache(directory,77);var lease=cache.lease(PredictionDiskCache.Key.voxels(-1,-1,1))) {
            assertTrue(cache.writeVoxelsLater(lease,original,settings,PredictionVoxelCache.identity(sampler)).get(5,TimeUnit.SECONDS));
        }
        var budget=new PredictionMemoryBudget(512L*PredictionMemoryBudget.MIB,0,()->Long.MAX_VALUE,System::nanoTime,1);
        try(var cache=new PredictionDiskCache(directory,77);var manager=new PredictionTileManager(PROFILE.levelKey(),sampler,budget,cache,
                new PredictionCpuBudget(()->1, System::nanoTime))) {
            setup(manager,key,32);
            @SuppressWarnings("unchecked")var ready=(Map<PredictionTileKey,PredictionTile>)field("ready").get(manager);
            ready.put(key,PredictionVoxelCacheTest.tile(key,32,false));
            @SuppressWarnings("unchecked")var wanted=(Set<PredictionTileKey>)field("surfaceDesired").get(manager);wanted.add(key);
            var method=PredictionTileManager.class.getDeclaredMethod("enqueue",PredictionTileKey.class,int.class,int.class,boolean.class,boolean.class);
            method.setAccessible(true);method.invoke(manager,key,0,0,true,false);await(manager);
            var restored=ready.get(key);
            assertTrue(restored.data().voxyTile.surfaceComplete());assertEquals(32,restored.cellAxis());
            assertEquals(original.data().voxyTile.features(),restored.data().voxyTile.features());
            assertEquals(0,calls.get());assertTrue(((Set<?>)field("surfaceReady").get(manager)).contains(key));
            assertEquals(1,((java.util.concurrent.atomic.LongAdder)field("voxelRestores").get(manager)).sum());
        }
        assertEquals(0,budget.usedBytes());assertEquals(0,budget.activeBuildCount());
    }

    @Test void completedCoarseTerrainCanPublishAndAccumulateTheNextSurfaceResolution() throws Exception {
        var key=new PredictionTileKey(PROFILE.levelKey(),-1,-1,1);
        var calls=new AtomicInteger();
        var sampler=new ClientTerrainSampler(PROFILE.seed(),PROFILE) {
            @Override boolean stagedSurface(){return true;}
            @Override boolean interiorTerrain(){return true;}
            @Override boolean basicInteriorTerrain(){return false;}
            @Override public ClientColumnSample samplePreview(int x,int z,int step){return PredictionSurfaceRefinement.basic(PredictionVoxelFixtures.sample(64));}
            @Override ClientColumnSample sampleInterior(int x,int z){
                calls.incrementAndGet();
                return PredictionColumnVolume.sample(-64,128,y->y<64?PredictionMaterialPalette.stoneIndex():-1,id->0).asSample();
            }
        };
        try(var manager=new PredictionTileManager(PROFILE.levelKey(),sampler,
                new PredictionMemoryBudget(512L*PredictionMemoryBudget.MIB,0,()->Long.MAX_VALUE,System::nanoTime,1),null,PredictionCpuBudget.fixed(1))) {
            setup(manager,key,32);
            @SuppressWarnings("unchecked") var residents=(Map<PredictionTileKey,PredictionTile>)field("ready").get(manager);
            residents.put(key,PredictionVoxelCacheTest.tile(key,16,false));
            enqueue(manager,key,false);await(manager);
            var refined=residents.get(key);
            assertEquals(32,refined.cellAxis(),"A completed coarse grid must admit finer bounded surface slices");
            assertTrue(calls.get()>0);
            int before=calls.get();
            for(int turn=0;turn<40 && PredictionSurfaceRefinement.pending(residents.get(key));turn++) {
                enqueue(manager,key,false);await(manager);
            }
            assertFalse(PredictionSurfaceRefinement.pending(residents.get(key)),"Each accepted slice must accumulate progress");
            assertTrue(calls.get()>=before);
        }
    }

    private static ClientTerrainSampler sampler(AtomicInteger calls) {
        return sampler(calls,false);
    }
    private static ClientTerrainSampler sampler(AtomicInteger calls, boolean templates) {
        return new ClientTerrainSampler(PROFILE.seed(),PROFILE) {
            @Override boolean supportsFarDecorations() {return templates;}
            @Override public ClientColumnSample sample(int x,int z) {calls.incrementAndGet();return PredictionVoxelFixtures.sample(64);}
            @Override public ClientColumnSample sampleForLod(int x,int z,int step) {return sample(x,z);}
            @Override public ClientColumnSample samplePreview(int x,int z,int step) {return sample(x,z);}
        };
    }
    @SuppressWarnings("unchecked") private static void setup(PredictionTileManager manager,PredictionTileKey key,int axis) throws Exception {
        field("unifiedVoxy").setBoolean(manager,true);
        for(String name:List.of("desiredKeys","terrainLeaves")) ((Set<PredictionTileKey>)field(name).get(manager)).add(key);
        field("terrainTargets").set(manager,Map.of(key,axis));field("ordinaryTargets").set(manager,Map.of(key,axis));
    }
    private static java.lang.reflect.Field field(String name) throws Exception {
        var f=PredictionTileManager.class.getDeclaredField(name);f.setAccessible(true);return f;
    }
    private static void enqueue(PredictionTileManager manager,PredictionTileKey key,boolean cached) throws Exception {
        var method=PredictionTileManager.class.getDeclaredMethod("enqueue",PredictionTileKey.class,int.class,int.class,boolean.class,boolean.class);
        method.setAccessible(true);method.invoke(manager,key,0,0,false,cached);
    }
    private static void await(PredictionTileManager manager) throws Exception {
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(15);
        while(manager.pendingCount()>0 && System.nanoTime()<deadline)Thread.sleep(5);
        assertEquals(0,manager.pendingCount());assertEquals(0,manager.failedTileCount(),manager.surfaceDiagnostics());
    }
}
