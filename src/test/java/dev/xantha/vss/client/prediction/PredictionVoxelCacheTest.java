package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import dev.xantha.vss.client.prediction.PredictionTileManager.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class PredictionVoxelCacheTest {
    @TempDir Path directory;
    private final PredictionTileKey key = new PredictionTileKey(Level.OVERWORLD,-2,1,1);
    private final byte[] identity = new byte[32];
    private PredictionDiskCache.Key diskKey() { return PredictionDiskCache.Key.voxels(key.tileX(),key.tileZ(),key.lod()); }
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }
    @AfterEach void cleanup() throws Exception { PredictionCacheTestFiles.awaitBackgroundClose(); }

    @Test void completeLargeForestRestoresAcrossPageBoundariesAndWorldReentry() throws Exception {
        var original=tile(key,32,true);var base=original.data().voxyTile;
        var boxes=new PredictionVoxyBoxes.Builder();int count=539_773;
        for(int i=0;i<count;i++)boxes.add(i%128,64+i/16384,i/128%128,
                i%128+1,65+i/16384,i/128%128+1,Blocks.OAK_LEAVES.defaultBlockState());
        original.data().voxyTile=new PredictionVoxySource.Tile(key,base.baseX(),base.baseZ(),base.span(),base.axis(),base.step(),
                base.columns(),boxes.build(),base.terrainBytes(),true,0);
        try(var disk=new PredictionDiskCache(directory,77);var lease=disk.lease(diskKey())) {
            assertTrue(disk.writeVoxelsLater(lease,original,3,identity).get(15,TimeUnit.SECONDS),"A large complete forest must not reject the entire voxel record");
        }
        try(var disk=new PredictionDiskCache(directory,77);var lease=disk.lease(diskKey())) {
            var saved=disk.readVoxels(lease,key,3,identity);assertNotNull(saved);
            assertEquals(count,saved.voxels().features().size());assertTrue(saved.voxels().surfaceComplete());
            assertEquals(original.data().voxyTile.features(),saved.voxels().features());
            byte[] encoded=PredictionCacheTestFiles.read(disk,diskKey());
            PredictionCacheTestFiles.write(disk,diskKey(),Arrays.copyOf(encoded,encoded.length/2));
            assertNull(disk.readVoxels(lease,key,3,identity),"Partial pages must fall back atomically, never expose a partial forest");
        }
    }

    @Test void duplicateContentSharesPendingWriteAndCommittedResultButInvalidationAndSettingsStillRewrite() throws Exception {
        try(var disk=new PredictionDiskCache(directory,77);var lease=disk.lease(diskKey());var gate=new Gate()) {
            var first=disk.writeVoxelsLater(lease,tile(key,32,true),3,identity);
            var same=disk.writeVoxelsLater(lease,tile(key,32,true),3,identity);
            assertSame(first,same,"Identical immutable data must share pending persistence");
            gate.release();assertTrue(first.get(5,TimeUnit.SECONDS));
            assertSame(first,disk.writeVoxelsLater(lease,tile(key,32,true),3,identity));
            assertTrue(disk.diagnostics().contains("unchangedVoxelWrites=2"));
            assertTrue(disk.writeVoxelsLater(lease,tile(key,32,true),4,identity).get(5,TimeUnit.SECONDS));
            disk.invalidate(List.of(diskKey()));disk.flush();
            try(var fresh=disk.lease(diskKey())) {
                assertTrue(disk.writeVoxelsLater(fresh,tile(key,32,true),4,identity).get(5,TimeUnit.SECONDS));
                assertNotNull(disk.readVoxels(fresh,key,4,identity));
            }
        }
    }
    @Test void restoredUnchangedVoxelsDoNotEnterCompressionAgain() throws Exception {
        try(var disk=new PredictionDiskCache(directory,77);var lease=disk.lease(diskKey())) {
            assertTrue(disk.writeVoxelsLater(lease,tile(key,32,true),3,identity).get(5,TimeUnit.SECONDS));
        }
        try(var disk=new PredictionDiskCache(directory,77);var lease=disk.lease(diskKey())) {
            var data=disk.readVoxels(lease,key,3,identity);assertNotNull(data);
            var restored=data.restore(123,false);assertNotNull(restored.data().cacheContentIdentity);
            assertTrue(disk.writeVoxelsLater(lease,restored,3,identity).get(5,TimeUnit.SECONDS));
            assertTrue(disk.diagnostics().contains("deferredEncodes=0"));
            assertTrue(disk.diagnostics().contains("unchangedVoxelWrites=1"));
        }
    }

    @Test void modernReadHashesDecodedBytesWithoutReencodingAndKeepsDigestStableAcrossBiomeMappings() throws Exception {
        var before=new PredictionCacheMappings(List.of("minecraft:plains","minecraft:forest"),List.of(),List.of());
        var after=new PredictionCacheMappings(List.of("minecraft:forest","minecraft:plains"),List.of(),List.of());
        for(boolean mapped:new boolean[]{false,true}) {
            Path path=directory.resolve(mapped?"mapped":"numeric");
            try(var disk=new PredictionDiskCache(path,77,mapped?before:null);var lease=disk.lease(diskKey())) {
                assertTrue(disk.writeVoxelsLater(lease,tile(key,32,true),3,identity).get(5,TimeUnit.SECONDS));
            }
            try(var disk=new PredictionDiskCache(path,77,mapped?after:null);var lease=disk.lease(diskKey())) {
                var data=disk.readVoxels(lease,key,3,identity);assertNotNull(data);
                var field=PredictionDiskCache.class.getDeclaredField("encodedStates");field.setAccessible(true);
                assertTrue(((Map<?,?>)field.get(disk)).isEmpty(),"A modern read must not reencode the block palette for its digest");
                assertArrayEquals(PredictionVoxelCache.contentIdentity(data,0,new byte[32],null,disk),data.cacheIdentity(),
                        "The streamed digest must have the same write-deduplication semantics");
            }
        }
    }

    @Test void emptyAndPartialFinalFeaturePagesRoundTrip() throws Exception {
        for(int count:new int[]{0,PredictionVoxelCache.FEATURE_PAGE_SIZE,PredictionVoxelCache.FEATURE_PAGE_SIZE+1}) {
            var original=tile(key,8,true);var base=original.data().voxyTile;var builder=new PredictionVoxyBoxes.Builder();
            for(int i=0;i<count;i++)builder.add(i,64,0,i+1,65,1,Blocks.OAK_LOG.defaultBlockState());
            original.data().voxyTile=new PredictionVoxySource.Tile(key,base.baseX(),base.baseZ(),base.span(),base.axis(),base.step(),base.columns(),builder.build(),base.terrainBytes(),true,0);
            try(var disk=new PredictionDiskCache(directory.resolve("count-"+count),77);var lease=disk.lease(diskKey())) {
                assertTrue(disk.writeVoxelsLater(lease,original,3,identity).get(5,TimeUnit.SECONDS));
                assertEquals(count,disk.readVoxels(lease,key,3,identity).voxels().features().size());
            }
        }
    }

    @Test void invalidPageCountsAreRejectedAndVersionTenRecordsRemainReadable() throws Exception {
        var original=tile(key,8,true);
        try(var disk=new PredictionDiskCache(directory,77)) {
            var bytes=new java.io.ByteArrayOutputStream();
            try(var out=new java.io.DataOutputStream(bytes)) {PredictionVoxelCache.write(out,PredictionVoxelCache.Data.snapshot(original),3,identity,null,disk);}
            byte[] raw=bytes.toByteArray();int pageAt;
            try(var in=new java.io.DataInputStream(new java.io.ByteArrayInputStream(raw))) {
                in.readInt();in.readInt();in.skipNBytes(32);assertFalse(in.readBoolean());
                in.readInt();in.readBoolean();in.readInt();in.readInt();in.readInt();
                int states=in.readInt();for(int i=0;i<states;i++)in.readUTF();
                int biomes=in.readInt();for(int i=0;i<biomes;i++)in.readUTF();
                for(int i=0;i<64;i++){in.readInt();int runs=in.readInt();in.skipNBytes(runs*12L);}
                assertEquals(2,in.readInt());pageAt=raw.length-in.available();
            }
            for(int invalid:new int[]{0,-1,3,PredictionVoxelCache.FEATURE_PAGE_SIZE+1,Integer.MAX_VALUE}) {
                var corrupt=raw.clone();java.nio.ByteBuffer.wrap(corrupt).putInt(pageAt,invalid);
                try(var in=new java.io.DataInputStream(new java.io.ByteArrayInputStream(corrupt))) {
                    assertThrows(java.io.IOException.class,()->PredictionVoxelCache.read(in,key,3,identity,null,disk,PredictionVoxelCache.VERSION));
                }
            }
            try(var in=new java.io.DataInputStream(new java.io.ByteArrayInputStream(Arrays.copyOf(raw,raw.length-1)))) {
                var restored=PredictionVoxelCache.read(in,key,3,identity,null,disk,11);
                assertEquals(original.data().voxyTile.features(),restored.voxels().features());
                assertNull(restored.refinement());
                assertArrayEquals(PredictionVoxelCache.contentIdentity(restored,0,new byte[32],null,disk),restored.cacheIdentity());
            }
            var legacy=new byte[raw.length-5];System.arraycopy(raw,0,legacy,0,pageAt);
            System.arraycopy(raw,pageAt+4,legacy,pageAt,raw.length-pageAt-5);
            try(var in=new java.io.DataInputStream(new java.io.ByteArrayInputStream(legacy))) {
                var restored=PredictionVoxelCache.read(in,key,3,identity,null,disk,10);
                assertEquals(original.data().voxyTile.features(),restored.voxels().features());
                assertEquals(-1,in.read());
            }
        }
    }

    @Test void stagedVoxelsRestoreHaloProgressAndRejectLateLowerQualityWrites() throws Exception {
        var original=tile(key,8,false);
        var progress=new ClientColumnSample[100];
        Arrays.fill(progress,PredictionSurfaceRefinement.basic(original.samples()[0]));
        // Completion in the halo is invisible in the cropped samples, but must survive reload.
        progress[0]=original.samples()[0];original.data().surfaceRefinement=progress;
        try(var disk=new PredictionDiskCache(directory,77);var lease=disk.lease(diskKey())) {
            assertTrue(disk.writeVoxelsLater(lease,original,3,identity).get(5,TimeUnit.SECONDS));
            var restored=disk.readVoxels(lease,key,3,identity).restore(2,false);
            assertTrue(PredictionSurfaceRefinement.pending(restored));
            assertArrayEquals(progress,restored.data().surfaceRefinement);
            assertFalse(restored.data().surfaceRefinement[0].surfacePending());
            assertTrue(restored.data().surfaceRefinement[1].surfacePending());
            var regressed=tile(key,8,false);
            regressed.data().surfaceRefinement=progress.clone();
            regressed.data().surfaceRefinement[0]=progress[1];
            assertFalse(disk.writeVoxelsLater(lease,regressed,3,identity).get(5,TimeUnit.SECONDS));
        }
    }

    @Test void voxelCheckpointsSkipSmallSurfaceSlicesAndKeepTheFinishedTile() throws Exception {
        var initial = tile(key, 64, false);
        var complete = initial.samples()[0];
        var progress = new ClientColumnSample[66 * 66];
        Arrays.fill(progress, PredictionSurfaceRefinement.basic(complete));
        initial.data().surfaceRefinement = progress.clone();
        try (var disk = new PredictionDiskCache(directory, 77); var lease = disk.lease(diskKey())) {
            assertTrue(disk.writeVoxelsLater(lease, initial, 3, identity).get(5, TimeUnit.SECONDS));

            var nextSlice = tile(key, 64, false);
            progress[0] = complete;
            nextSlice.data().surfaceRefinement = progress.clone();
            assertFalse(disk.writeVoxelsLater(lease, nextSlice, 3, identity).join());

            var checkpoint = tile(key, 64, false);
            Arrays.fill(progress, 0, 140, complete);
            checkpoint.data().surfaceRefinement = progress.clone();
            assertTrue(disk.writeVoxelsLater(lease, checkpoint, 3, identity).get(5, TimeUnit.SECONDS));

            assertTrue(disk.writeVoxelsLater(lease, tile(key, 64, false), 3, identity).get(5, TimeUnit.SECONDS));
            var restored = disk.readVoxels(lease, key, 3, identity).restore(2, false);
            assertFalse(PredictionSurfaceRefinement.pending(restored));
        }
    }

    @Test void structureRunsSurviveWarmRestoreOutsideTheCrownResolutionGate() throws Exception {
        var original = tile(key,16,true);
        var v = original.data().voxyTile;
        var boxes = new ArrayList<>(v.features());
        boxes.add(new PredictionVoxySource.Box(31,64,32,32,70,33,Blocks.COBBLESTONE.defaultBlockState()));
        boxes.add(new PredictionVoxySource.Box(32,64,32,33,66,33,Blocks.AIR.defaultBlockState()));
        original.data().voxyTile = new PredictionVoxySource.Tile(key,v.baseX(),v.baseZ(),v.span(),v.axis(),
                v.step(),v.columns(),boxes,v.terrainBytes(),true,1,null,true,8,1);
        original.data().completedTemplates = true;
        try (var disk = new PredictionDiskCache(directory,77); var lease = disk.lease(diskKey())) {
            assertTrue(disk.writeVoxelsLater(lease,original,3,identity).get(5,TimeUnit.SECONDS));
            var restored = disk.readVoxels(lease,key,3,identity,true).voxels();
            assertFalse(restored.templateFits(1));
            assertTrue(restored.template(1));
            assertFalse(restored.template(2));
            assertEquals(boxes, restored.features());
            assertEquals(1,disk.readVoxels(lease,key,3,identity,false).voxels().features().size());
        }
    }

    @Test void restoredStreetExcludesTemplatesWithoutLiveHintsOrLeakingToSharedColumns() throws Exception {
        try (var disk = new PredictionDiskCache(directory,77)) {
            var original=tile(key,8,true);
            var v=original.data().voxyTile;
            original.samples()[0]=new ClientColumnSample(64,ClientColumnSample.NO_SPAN,0,1,0,0,0,0,0,
                    ClientColumnSample.FLAG_SURFACE_ONLY | ClientColumnSample.FLAG_CITY_GROUND,0,1,1,
                    ClientColumnSample.NO_SPAN,ClientColumnSample.NO_SPAN,ClientColumnSample.NO_SPAN,ClientColumnSample.NO_SPAN);
            var bytes=new java.io.ByteArrayOutputStream();
            PredictionVoxelCache.write(new java.io.DataOutputStream(bytes),PredictionVoxelCache.Data.snapshot(original),
                    3,identity,null,disk);
            var restored=PredictionVoxelCache.read(new java.io.DataInputStream(
                    new java.io.ByteArrayInputStream(bytes.toByteArray())),key,3,identity,null,disk,PredictionVoxelCache.VERSION).voxels();
            var mask=PredictionCityGeometry.templateExclusions(null,restored,k->false);
            long first=((long)(v.baseX()>>4)<<32) | ((v.baseZ()>>4)&0xffffffffL);
            assertTrue(mask.test(first));
            assertFalse(mask.test(first+(1L<<32)));
            assertFalse(mask.test(first+1));
        }
    }

    @Test void oldTemplateCachesReopenDecorationsButPreserveAllTerrain() throws Exception {
        try (var disk = new PredictionDiskCache(directory,77)) {
            for (var dimension : java.util.List.of(Level.OVERWORLD, Level.END, Level.NETHER))
            for (int axis : new int[]{8, 16, 32, 64}) for (int cities : new int[]{0, 1}) {
                var key = new PredictionTileManager.PredictionTileKey(dimension, 0, 0, 0);
                var original = tile(key, axis, true);
                var v = original.data().voxyTile;
                original.data().voxyTile = new PredictionVoxySource.Tile(key,v.baseX(),v.baseZ(),v.span(),v.axis(),
                        v.step(),v.columns(),v.features(),v.terrainBytes(),true,cities,null,true);
                original.data().completedTemplates = true;
                var bytes = new java.io.ByteArrayOutputStream();
                PredictionVoxelCache.write(new java.io.DataOutputStream(bytes),PredictionVoxelCache.Data.snapshot(original),
                        3,identity,null,disk);
                for (int version = 13; version <= PredictionVoxelCache.TEMPLATE_VERSION; version++) {
                    var restored = PredictionVoxelCache.read(new java.io.DataInputStream(
                            new java.io.ByteArrayInputStream(bytes.toByteArray())),key,3,identity,null,disk,version);
                    boolean reopen = version < (dimension == Level.OVERWORLD ? 23 : 22);
                    assertEquals(!reopen, restored.completedTemplates());
                    assertEquals(!reopen, restored.voxels().surfaceComplete());
                    assertEquals(reopen ? cities : 2, restored.voxels().features().size());
                    assertArrayEquals(original.heights(), restored.heights());
                    if (reopen) assertNull(restored.cacheIdentity());
                }
            }
        }
    }

    @Test void templateUpgradeSurvivesReentryButNeverMasqueradesAsExact() throws Exception {
        var original = tile(key,32,true);
        var v = original.data().voxyTile;
        original.data().voxyTile = new PredictionVoxySource.Tile(key,v.baseX(),v.baseZ(),v.span(),v.axis(),
                v.step(),v.columns(),v.features(),v.terrainBytes(),true,1,null,true);
        original.data().completedTemplates = true;
        var clipped = PredictionVoxelCache.persistable(original,new PredictionDecorationRange(true,1,0,0));
        assertFalse(clipped.data().voxyTile.surfaceComplete());
        assertSame(original,PredictionVoxelCache.persistable(original,new PredictionDecorationRange(true,8192,0,0)));
        try (var disk = new PredictionDiskCache(directory,77); var lease = disk.lease(diskKey())) {
            assertTrue(disk.writeVoxelsLater(lease,clipped,3,identity).get(5,TimeUnit.SECONDS));
            assertTrue(disk.writeVoxelsLater(lease,original,3,identity).get(5,TimeUnit.SECONDS));
        }
        try (var disk = new PredictionDiskCache(directory,77); var lease = disk.lease(diskKey())) {
            // A reader in exact mode must not lower the quality recorded for the disk copy.
            assertFalse(disk.readVoxels(lease,key,3,identity,false).completedTemplates());
            assertFalse(disk.writeVoxelsLater(lease,clipped,3,identity).get(5,TimeUnit.SECONDS));
            var saved = disk.readVoxels(lease,key,3,identity,true);
            assertTrue(PredictionVoxelCache.improves(saved,clipped));
            var restored = saved.restore(2,false);
            assertTrue(restored.data().completedTemplates);
            assertTrue(restored.data().voxyTile.template(1));
            assertFalse(restored.data().voxyTile.needsDecorationRefinement());
            assertEquals(v.features(),restored.data().voxyTile.features());
            assertArrayEquals(original.data().cacheContentIdentity,restored.data().cacheContentIdentity);
            var exact = disk.readVoxels(lease,key,3,identity,false);
            assertFalse(exact.voxels().surfaceComplete());
            assertEquals(1,exact.voxels().features().size());
            assertNull(exact.cacheIdentity());
        }
    }

    @Test void emptyTemplatesAreCompleteButMixedOrInvalidOnesAreNot() throws Exception {
        var original = tile(key,32,true);
        var v = original.data().voxyTile;
        original.data().completedTemplates = true;
        original.data().voxyTile = new PredictionVoxySource.Tile(key,v.baseX(),v.baseZ(),v.span(),v.axis(),
                v.step(),v.columns(),List.of(),v.terrainBytes(),true,0,null,true);
        try (var disk = new PredictionDiskCache(directory,77); var lease = disk.lease(diskKey())) {
            assertTrue(disk.writeVoxelsLater(lease,original,3,identity).get(5,TimeUnit.SECONDS));
            var saved = disk.readVoxels(lease,key,3,identity,true);
            assertTrue(saved.completedTemplates());
            assertEquals(0,saved.voxels().templateFeatures());
        }
        for (int step : new int[]{v.step(),v.step()+1}) {
            var mixed = new PredictionVoxySource.Tile(key,v.baseX(),v.baseZ(),v.span(),v.axis(),v.step(),
                    v.columns(),v.features(),v.terrainBytes(),true,1,null,true,step,step == v.step() ? 0 : 1);
            assertFalse(PredictionVoxelCache.validTemplates(mixed));
        }
    }

    @Test void retainedCrownsSurviveTerrainUpgradeWithoutClaimingFinalDetail() throws Exception {
        var fine = tile(key,32,true);
        var v = fine.data().voxyTile;
        fine.data().voxyTile = new PredictionVoxySource.Tile(key,v.baseX(),v.baseZ(),v.span(),v.axis(),
                v.step(),v.columns(),v.features(),v.terrainBytes(),true,1,null,true,32,1);
        fine.data().completedTemplates = true;
        var saved = PredictionVoxelCache.persistable(fine,new PredictionDecorationRange(true,8192,0,0));
        assertSame(fine,saved);
        try (var disk = new PredictionDiskCache(directory,77); var lease = disk.lease(diskKey())) {
            assertTrue(disk.writeVoxelsLater(lease,saved,3,identity).get(5,TimeUnit.SECONDS));
        }
        try (var disk = new PredictionDiskCache(directory,77); var lease = disk.lease(diskKey())) {
            var restored = disk.readVoxels(lease,key,3,identity,true).restore(3,false);
            assertTrue(restored.data().completedTemplates);
            assertTrue(restored.data().voxyTile.needsDecorationRefinement());
            assertEquals(32,restored.data().voxyTile.decorationStep());
            assertEquals(v.features(),restored.data().voxyTile.features());
        }
    }

    @Test void warmRestoreKeepsTerrainFromAProvisionalDecorationTile() throws Exception {
        var original = tile(key,8,true);
        var voxels = original.data().voxyTile;
        original.data().voxyTile = new PredictionVoxySource.Tile(key,voxels.baseX(),voxels.baseZ(),voxels.span(),
                voxels.axis(),voxels.step(),voxels.columns(),voxels.features(),voxels.terrainBytes(),true,1,null,true);
        var window = new PredictionDecorationRange(true,8192,0,0);
        var saved = PredictionVoxelCache.persistable(original,window);
        try (var disk = new PredictionDiskCache(directory,77); var lease = disk.lease(diskKey())) {
            assertTrue(disk.writeVoxelsLater(lease,saved,3,identity).get(5,TimeUnit.SECONDS));
        }
        assertNull(original.data().cacheContentIdentity);
        assertEquals(2,original.data().voxyTile.features().size());
        try (var disk = new PredictionDiskCache(directory,77); var lease = disk.lease(diskKey())) {
            var restored = disk.readVoxels(lease,key,3,identity).restore(2,false);
            assertArrayEquals(voxels.columns(),restored.data().voxyTile.columns());
            assertArrayEquals(original.heights(),restored.heights());
            assertArrayEquals(original.groundHeights(),restored.groundHeights());
            assertEquals(List.of(voxels.features().get(0)),restored.data().voxyTile.features());
            assertFalse(restored.data().voxyTile.surfaceComplete());
            assertFalse(PredictionSurfaceRefinement.pending(restored));
        }
    }

    @Test void sameAxisRestorePrefersFinishedTerrainOverCompletedDecoration() {
        var resident = tile(key,8,true);
        resident.data().surfaceRefinement = new ClientColumnSample[100];
        Arrays.fill(resident.data().surfaceRefinement,PredictionSurfaceRefinement.basic(resident.samples()[0]));
        var complete = tile(key,8,false);
        var cached = PredictionVoxelCache.Data.snapshot(complete);
        assertTrue(PredictionVoxelCache.improves(cached,resident));
        assertFalse(PredictionVoxelCache.improves(PredictionVoxelCache.Data.snapshot(resident),complete));
        var restored = cached.restore(2,false,resident);
        assertFalse(PredictionSurfaceRefinement.pending(restored));
        assertTrue(restored.data().voxyTile.surfaceComplete());
    }

    @Test void completedCroppedGridOutranksNearlyCompleteHaloAtTheSameResolution() throws Exception {
        try(var disk=new PredictionDiskCache(directory,77);var lease=disk.lease(diskKey())) {
            assertTrue(disk.writeVoxelsLater(lease,tile(key,8,false),3,identity).get(5,TimeUnit.SECONDS));
            var pending=tile(key,8,false);
            pending.data().surfaceRefinement=new ClientColumnSample[100];
            Arrays.fill(pending.data().surfaceRefinement,pending.samples()[0]);
            pending.data().surfaceRefinement[0]=PredictionSurfaceRefinement.basic(pending.samples()[0]);
            assertFalse(disk.writeVoxelsLater(lease,pending,3,identity).get(5,TimeUnit.SECONDS));
            assertFalse(PredictionSurfaceRefinement.pending(disk.readVoxels(lease,key,3,identity).restore(2,false)));
        }
    }

    @Test void completeVoxelRoundTripPreservesStatesFeaturesBiomesAndRefinementInputs() throws Exception {
        var original = tile(key,32,true);
        var before = new PredictionCacheMappings(List.of("minecraft:plains","minecraft:forest"),List.of(),List.of());
        var after = new PredictionCacheMappings(List.of("minecraft:forest","minecraft:plains"),List.of(),List.of());
        try (var disk = new PredictionDiskCache(directory,77,before); var lease = disk.lease(diskKey())) {
            assertTrue(disk.writeVoxelsLater(lease,original,3,identity).get(5,TimeUnit.SECONDS));
        }
        try (var disk = new PredictionDiskCache(directory,77,after); var lease = disk.lease(diskKey())) {
            var saved = disk.readVoxels(lease,key,3,identity); assertNotNull(saved);
            var restored = saved.restore(99,false);
            assertArrayEquals(original.heights(),restored.heights());
            assertArrayEquals(original.groundHeights(),restored.groundHeights());
            assertEquals(original.depthBound(),restored.depthBound());
            assertEquals(original.data().voxyTile.features(),saved.voxels().features());
            assertArrayEquals(original.data().voxyTile.columns(),saved.voxels().columns());
            assertSame(saved.voxels().columns()[0],saved.voxels().columns()[saved.voxels().columns().length-1],
                    "Disk restore shares equal immutable columns without changing voxel content");
            assertTrue(saved.voxels().surfaceComplete()); assertEquals(1,saved.voxels().cityFeatures());
            assertEquals(1,restored.samples()[0].biomeIndex(),"sample IDs must remap by stable biome name");
            assertEquals(99,restored.revision()); assertNull(restored.data().parentLod);
            assertEquals(1,restored.data().retainedSampleObjects);
            assertEquivalentSections(original.data().voxyTile,saved.voxels());
        }
    }

    @Test void legacyPreviewVoxelRecordIsRejectedWhileFullPlacementCacheSurvives() throws Exception {
        var surfaceKey = PredictionDiskCache.Key.surface(0, 0, 31);
        var fullTree = Map.of(new net.minecraft.core.BlockPos(1, 65, 1), Blocks.OAK_LOG.defaultBlockState(),
                new net.minecraft.core.BlockPos(1, 66, 1), Blocks.OAK_LEAVES.defaultBlockState());
        try (var disk = new PredictionDiskCache(directory, 77); var lease = disk.lease(diskKey())) {
            assertTrue(disk.writeVoxelsLater(lease, tile(key, 32, false), 3, identity).get(5, TimeUnit.SECONDS));
            try (var surface = disk.lease(surfaceKey)) { assertTrue(disk.writeSurface(surface, fullTree, true)); }
            disk.flush();
            byte[] raw;
            try (var in = new java.util.zip.InflaterInputStream(new java.io.ByteArrayInputStream(
                    PredictionCacheTestFiles.read(disk, diskKey())))) { raw = in.readAllBytes(); }
            java.nio.ByteBuffer.wrap(raw).putInt(4, 9);
            var encoded = new java.io.ByteArrayOutputStream();
            try (var out = new java.util.zip.DeflaterOutputStream(encoded)) { out.write(raw); }
            PredictionCacheTestFiles.write(disk, diskKey(), encoded.toByteArray());
            assertNull(disk.readVoxels(lease, key, 3, identity), "Old finished tiles can contain artificial preview crowns");
            try (var surface = disk.lease(surfaceKey)) { assertEquals(fullTree, disk.readSurface(surface)); }
        }
    }

    @Test void fineAndCompleteResultsCannotBeReplacedByLateCoarseOrIncompleteWrites() throws Exception {
        try (var disk = new PredictionDiskCache(directory,77); var lease = disk.lease(diskKey()); var gate = new Gate()) {
            var fine = disk.writeVoxelsLater(lease,tile(key,32,true),3,identity);
            assertFalse(disk.writeVoxelsLater(lease,tile(key,8,true),3,identity).join());
            assertFalse(disk.writeVoxelsLater(lease,tile(key,32,false),3,identity).join());
            gate.release(); assertTrue(fine.get(5,TimeUnit.SECONDS));
            assertFalse(disk.writeVoxelsLater(lease,tile(key,16,true),3,identity).join());
            assertEquals(32,disk.readVoxels(lease,key,3,identity).voxels().axis());
            // Generation settings form a new content identity, not a lower-quality result.
            assertTrue(disk.writeVoxelsLater(lease,tile(key,8,false),1,identity).get(5,TimeUnit.SECONDS));
            assertNotNull(disk.readVoxels(lease,key,1,identity));
        }
    }

    @Test void restoringFinerTerrainRetainsAlreadyCompletedResidentVegetation() {
        var previous=tile(key,16,true);
        var saved=PredictionVoxelCache.Data.snapshot(tile(key,64,false));
        var restored=saved.restore(99,false,previous);
        assertEquals(64,restored.cellAxis());assertTrue(restored.data().voxyTile.surfaceComplete());
        assertEquals(previous.data().voxyTile.features(),restored.data().voxyTile.features());
        assertEquals(previous.depthBound(),restored.depthBound());
    }

    @Test void heightOnlyBackendWithoutBiomeIndicesStillRestoresTheNamedDisplayBiome() throws Exception {
        var mappings=new PredictionCacheMappings(List.of(),List.of(),List.of());
        try(var disk=new PredictionDiskCache(directory,77,mappings);var lease=disk.lease(diskKey())) {
            assertTrue(disk.writeVoxelsLater(lease,tile(key,32,true),3,identity).get(5,TimeUnit.SECONDS));
            var saved=disk.readVoxels(lease,key,3,identity);assertNotNull(saved);
            assertEquals("minecraft:plains",saved.voxels().columns()[0].biome());
            assertEquals(0,saved.samples()[0].biomeIndex());
        }
    }

    @Test void pendingCompletionCoalescesAndCopiesMutableSampleAndHeightArrays() throws Exception {
        try (var disk = new PredictionDiskCache(directory,77); var lease = disk.lease(diskKey()); var gate = new Gate()) {
            var partial = disk.writeVoxelsLater(lease,tile(key,32,false),3,identity);
            var complete = tile(key,32,true);
            var result = disk.writeVoxelsLater(lease,complete,3,identity);
            complete.heights()[0]=999; complete.samples()[0]=PredictionVoxelFixtures.sample(999);
            assertFalse(partial.join()); assertTrue(disk.diagnostics().contains("deferredEncodes=0"));
            gate.release(); assertTrue(result.get(5,TimeUnit.SECONDS));
            var saved=disk.readVoxels(lease,key,3,identity);
            assertEquals(64,saved.heights()[0]); assertEquals(64,saved.samples()[0].surfaceY());
            assertTrue(saved.voxels().surfaceComplete());
        }
    }

    @Test void invalidationRejectsQueuedOldVoxelsAndOnlyPublishesTheReplacement() throws Exception {
        try (var disk=new PredictionDiskCache(directory,77); var gate=new Gate()) {
            CompletableFuture<Boolean> old;
            try (var lease=disk.lease(diskKey())) { old=disk.writeVoxelsLater(lease,tile(key,32,true),3,identity); }
            disk.invalidate(List.of(PredictionDiskCache.Key.terrain(key.tileX(),key.tileZ(),key.lod())));
            CompletableFuture<Boolean> replacement;
            try (var lease=disk.lease(diskKey())) {
                assertNull(disk.readVoxels(lease,key,3,identity));
                replacement=disk.writeVoxelsLater(lease,tile(key,16,false),3,identity);
            }
            disk.finishWrites();
            gate.release(); assertFalse(old.get(5,TimeUnit.SECONDS)); assertTrue(replacement.get(5,TimeUnit.SECONDS));
            try(var reopened=new PredictionDiskCache(directory,77);var lease=reopened.lease(diskKey())) {
                assertEquals(16,reopened.readVoxels(lease,key,3,identity).voxels().axis());
            }
        }
    }

    @Test void worldCloseDrainsAcceptedVoxelsOffThreadBeforeReopeningTheDirectory() throws Exception {
        try(var disk=new PredictionDiskCache(directory,77);var gate=new Gate();var lease=disk.lease(diskKey())) {
            var result=disk.writeVoxelsLater(lease,tile(key,32,true),3,identity);
            disk.finishWrites();
            assertFalse(result.isDone(),"the client must return while disk IO is blocked");
            assertFalse(disk.writeVoxelsLater(lease,tile(key,64,true),3,identity).join());
            gate.release();
            try(var reopened=new PredictionDiskCache(directory,77);var restored=reopened.lease(diskKey())) {
                assertTrue(result.get(5,TimeUnit.SECONDS));
                assertNotNull(reopened.readVoxels(restored,key,3,identity));
            }
        }
    }

    @Test void voxelOnlyRecordIsDiscoveredByTheExistingCacheRestoreLane() throws Exception {
        var terrain=PredictionDiskCache.Key.terrain(key.tileX(),key.tileZ(),key.lod());
        try(var disk=new PredictionDiskCache(directory,77);var lease=disk.lease(diskKey())) {
            assertTrue(disk.writeVoxelsLater(lease,tile(key,64,true),3,identity).get(5,TimeUnit.SECONDS));
        }
        try(var disk=new PredictionDiskCache(directory,77)) {
            disk.probeTerrain(List.of(terrain)); disk.flush();
            assertEquals(64,disk.cachedTerrainAxis(terrain));
            disk.invalidateChunk(-16,8); disk.flush();
            try(var lease=disk.lease(diskKey())) { assertNull(disk.readVoxels(lease,key,3,identity)); }
        }
    }

    @Test void changedSettingsProfileCatalogOrTruncatedDataFallBackToGeneration() throws Exception {
        try(var disk=new PredictionDiskCache(directory,77,null,"a".repeat(64));var lease=disk.lease(diskKey())) {
            assertTrue(disk.writeVoxelsLater(lease,tile(key,32,true),3,identity).get(5,TimeUnit.SECONDS));
            assertNull(disk.readVoxels(lease,key,1,identity));
            var other=identity.clone();other[0]=1;assertNull(disk.readVoxels(lease,key,3,other));
        }
        try(var disk=new PredictionDiskCache(directory,77,null,"b".repeat(64));var lease=disk.lease(diskKey())) {
            assertNull(disk.readVoxels(lease,key,3,identity));
            assertTrue(disk.writeVoxelsLater(lease,tile(key,32,true),3,identity).get(5,TimeUnit.SECONDS));
            byte[] bytes=PredictionCacheTestFiles.read(disk,diskKey());
            PredictionCacheTestFiles.write(disk,diskKey(),Arrays.copyOf(bytes,bytes.length-7));
            assertNull(disk.readVoxels(lease,key,3,identity));
        }
    }

    @Test void scatteredTemplatesDoNotDependOnTheNumbering() throws Exception {
        var original=tile(key,32,true);
        var v=original.data().voxyTile;
        original.data().voxyTile=new PredictionVoxySource.Tile(key,v.baseX(),v.baseZ(),v.span(),v.axis(),
                v.step(),v.columns(),v.features(),v.terrainBytes(),true,1,null,true);
        original.data().completedTemplates=true;
        String catalog="a".repeat(64);
        try(var disk=new PredictionDiskCache(directory,77,null,PredictionVoxelCache.plantIdentity(catalog,"1".repeat(64)));var lease=disk.lease(diskKey())) {
            assertTrue(disk.writeVoxelsLater(lease,original,3,identity).get(5,TimeUnit.SECONDS));
        }
        PredictionCacheTestFiles.awaitBackgroundClose();
        try(var disk=new PredictionDiskCache(directory,77,null,PredictionVoxelCache.plantIdentity(catalog,"2".repeat(64)));var lease=disk.lease(diskKey())) {
            var saved=disk.readVoxels(lease,key,3,identity,true);
            assertTrue(saved.completedTemplates());
            assertEquals(v.features(),saved.voxels().features());
        }
    }

    /** The templates and the numbering share one field of the record. Only a new numbering leaves the terrain usable. */
    @Test void onlyAnotherNumberingKeepsTheTerrain() throws Exception {
        String a="a".repeat(64),b="b".repeat(64),one="1".repeat(64),two="2".repeat(64);
        assertNull(PredictionVoxelCache.plantIdentity(null,null));
        assertEquals(a,PredictionVoxelCache.plantIdentity(a,null));
        String[][] terrainOnly={{a,one,a,two},{a,one,a,null},{a,null,a,one},{null,one,null,two},{null,one,null,null},{null,null,null,one}};
        String[][] nothing={{a,one,b,one},{a,null,b,one},{a,one,null,one},{null,null,a,one}};
        for(var rows:List.of(terrainOnly,nothing)) for(var row:rows) {
            String label=java.util.Arrays.toString(row);
            try(var disk=new PredictionDiskCache(directory,77,null,PredictionVoxelCache.plantIdentity(row[0],row[1]));var lease=disk.lease(diskKey())) {
                disk.writeVoxelsLater(lease,tile(key,32,true),3,identity).get(5,TimeUnit.SECONDS);
                assertTrue(disk.readVoxels(lease,key,3,identity).voxels().surfaceComplete(),label);
            }
            PredictionCacheTestFiles.awaitBackgroundClose();
            try(var disk=new PredictionDiskCache(directory,77,null,PredictionVoxelCache.plantIdentity(row[2],row[3]));var lease=disk.lease(diskKey())) {
                var saved=disk.readVoxels(lease,key,3,identity);
                if(rows==nothing) assertNull(saved,label);
                else {
                    assertFalse(saved.voxels().surfaceComplete(),label);
                    assertEquals(tile(key,32,true).data().voxyTile.features().subList(0,1),saved.voxels().features(),label);
                }
            }
            PredictionCacheTestFiles.awaitBackgroundClose();
        }
    }

    static PredictionTile tile(PredictionTileKey key,int axis,boolean complete) {
        int span=64<<key.lod(),step=span/axis;
        var sample=PredictionVoxelFixtures.sample(64);
        var samples=new ClientColumnSample[(axis+1)*(axis+1)];Arrays.fill(samples,sample);
        var heights=new int[samples.length];Arrays.fill(heights,64);
        var ground=heights.clone();Arrays.fill(ground,60);
        var water=Blocks.WATER.defaultBlockState().setValue(BlockStateProperties.LEVEL,3);
        var column=new PredictionVoxySource.Column(List.of(new PredictionVoxySource.Run(-64,60,Blocks.STONE.defaultBlockState()),
                new PredictionVoxySource.Run(60,64,water)),"minecraft:plains");
        var columns=new PredictionVoxySource.Column[axis*axis];Arrays.fill(columns,column);
        var leaves=Blocks.OAK_LEAVES.defaultBlockState().setValue(BlockStateProperties.PERSISTENT,true);
        var features=List.of(new PredictionVoxySource.Box(2,64,2,8,70,8,Blocks.OAK_PLANKS.defaultBlockState()),
                new PredictionVoxySource.Box(10,70,10,16,76,16,leaves));
        var voxels=new PredictionVoxySource.Tile(key,key.tileX()*span,key.tileZ()*span,span,axis,step,
                columns,features,256+columns.length*160L+features.size()*64L,complete,1);
        var data=PredictionVoxelData.forVoxy(voxels);data.retainedSampleObjects=1;
        return new PredictionTile(key,heights,ground,samples,data,new PredictionDepthBound(-64,76),0,1,axis,step);
    }

    private void assertEquivalentSections(PredictionVoxySource.Tile original,PredictionVoxySource.Tile restored) {
        try(var a=new PredictionVoxySource();var b=new PredictionVoxySource()) {
            a.put(original);b.put(restored);
            long pos=dev.xantha.vss.compat.VoxyPredictionBridge.position(key.lod(),key.tileX()*2,0,key.tileZ()*2);
            dev.xantha.vss.compat.VoxyPredictionBridge.Mapper mapper=(state,biome)->((long)(state.hashCode()&0xfffff)<<27);
            assertArrayEquals(a.section(pos,mapper),b.section(pos,mapper));
        }
    }

    private static final class Gate implements AutoCloseable {
        final CountDownLatch release=new CountDownLatch(1);
        final Future<?> task;
        Gate() throws Exception {
            var f=PredictionDiskCache.class.getDeclaredField("COMMITS");f.setAccessible(true);
            var entered=new CountDownLatch(1);
            task=((ExecutorService)f.get(null)).submit(()->{entered.countDown();release.await();return null;});
            assertTrue(entered.await(5,TimeUnit.SECONDS));
        }
        void release() {release.countDown();}
        @Override public void close() throws Exception {release();task.get(5,TimeUnit.SECONDS);}
    }
}
