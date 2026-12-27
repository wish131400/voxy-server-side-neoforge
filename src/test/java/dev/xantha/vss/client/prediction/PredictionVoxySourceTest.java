package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import java.util.*;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class PredictionVoxySourceTest {
    @Test void shorelineFilteringPreservesAquaticPlantsDesertPlantsAndOverhangingLeaves() {
        var base = tile(-1,-1,0,32,1,4);
        var boxes = new ArrayList<PredictionVoxySource.Box>();
        var plants = List.of(Blocks.SHORT_GRASS, Blocks.TALL_GRASS, Blocks.OAK_LOG, Blocks.SPRUCE_LOG,
                Blocks.DEAD_BUSH, Blocks.CACTUS, Blocks.SUGAR_CANE, Blocks.SEAGRASS,
                Blocks.KELP, Blocks.OAK_LEAVES, Blocks.MANGROVE_LOG);
        for (var substrate : List.of(Blocks.SAND, Blocks.RED_SAND, Blocks.ICE, Blocks.PACKED_ICE,
                Blocks.FROSTED_ICE, Blocks.BLUE_ICE, Blocks.WATER, Blocks.LAVA, Blocks.GRASS_BLOCK)) {
            boxes.clear();
            var column = new PredictionVoxySource.Column(List.of(
                    new PredictionVoxySource.Run(0,4,substrate.defaultBlockState())), "minecraft:plains");
            Arrays.fill(base.columns(),column);
            for (int x=0;x<plants.size();x++) boxes.add(new PredictionVoxySource.Box(x,4,0,x+1,5,1,
                    plants.get(x).defaultBlockState()));
            var decorated = new PredictionVoxySource.Tile(base.key(),-32,-32,32,32,1,base.columns(),
                    boxes,512,true,0,null,true,1,boxes.size());
            try (var source = new PredictionVoxySource()) {
                source.put(decorated);
                var data = source.section(VoxyPredictionBridge.position(0,-1,0,-1),MAPPER);
                for (int x=0;x<plants.size();x++) {
                    boolean rejected = x<4 && substrate!=Blocks.GRASS_BLOCK;
                    assertEquals(rejected ? 0L : 1L<<27, data[(4<<10)|x] & (0xfffffL<<27),
                            substrate + " " + plants.get(x));
                }
            }
        }
    }

    @Test void retainedLandPlantsFollowTheNewWaterlineWithoutErasingAquaticPlants() {
        var base = tile(0,0,0,32,1,4);
        var boxes = new ArrayList<PredictionVoxySource.Box>();
        var plants = List.of(Blocks.SHORT_GRASS, Blocks.DANDELION, Blocks.TALL_GRASS, Blocks.POPPY,
                Blocks.SEAGRASS, Blocks.KELP, Blocks.LILY_PAD, Blocks.OAK_LEAVES, Blocks.SHORT_GRASS);
        for (int x=0;x<plants.size();x++) {
            int y = x==3 || x==4 || x==5 ? 3 : 4;
            boxes.add(new PredictionVoxySource.Box(x,y,0,x+1,y+1,1,plants.get(x).defaultBlockState()));
        }
        var old = new PredictionVoxySource.Tile(base.key(),0,0,32,32,1,base.columns(),boxes,512,true,0);
        var fine = tile(0,0,0,32,1,4);
        var wet = new PredictionVoxySource.Column(List.of(
                new PredictionVoxySource.Run(0,3,Blocks.DIRT.defaultBlockState()),
                new PredictionVoxySource.Run(3,4,Blocks.WATER.defaultBlockState())), "minecraft:river");
        Arrays.fill(fine.columns(),0,8,wet);
        try (var source = new PredictionVoxySource()) {
            source.put(fine.retainFeatures(old));
            var data = source.section(VoxyPredictionBridge.position(0,0,0,0),MAPPER);
            var map = source.mapChunk(0,0);
            for (int x=0;x<plants.size();x++) {
                int y=boxes.get(x).minY();
                long expected=x<3 ? 0L : x==3 ? 2L : 1L;
                assertEquals(expected<<27, data[(y<<10)|x] & (0xfffffL<<27), plants.get(x).toString());
                var plant=plants.get(x);
                assertEquals(x>=4, map.pixels()[x*16].runs().stream().anyMatch(r -> r.state().is(plant)));
            }
        }
    }

    @Test void retainedGrassOnSnowCoveredIceCannotReplaceAnEarlierValidWrite() {
        var base = tile(0,0,0,32,1,4);
        var boxes = new ArrayList<PredictionVoxySource.Box>();
        for (int x=0;x<32;x++) for (int z=0;z<32;z++) {
            boxes.add(new PredictionVoxySource.Box(x,4,z,x+1,5,z+1,Blocks.DIRT.defaultBlockState()));
            boxes.add(new PredictionVoxySource.Box(x,4,z,x+1,5,z+1,Blocks.SHORT_GRASS.defaultBlockState()));
        }
        var old = new PredictionVoxySource.Tile(base.key(),0,0,32,32,1,base.columns(),boxes,512,true,0);
        var fine = tile(0,0,0,32,1,4);
        fine.columns()[0]=new PredictionVoxySource.Column(List.of(
                new PredictionVoxySource.Run(0,4,Blocks.WATER.defaultBlockState()),
                new PredictionVoxySource.Run(3,4,Blocks.ICE.defaultBlockState()),
                new PredictionVoxySource.Run(4,5,Blocks.SNOW.defaultBlockState())), "minecraft:plains");
        var retained = fine.retainFeatures(old);
        var mapper = new VoxyPredictionBridge.Mapper() {
            @Override public boolean fullSkyFeatures() { return true; }
            @Override public long map(net.minecraft.world.level.block.state.BlockState state, String biome) {
                return (15L<<56) | MAPPER.map(state,biome);
            }
        };
        try (var source=new PredictionVoxySource(); var direct=new PredictionVoxySource()) {
            source.put(retained); direct.put(retained);
            long pos=VoxyPredictionBridge.position(0,0,0,0);
            var data=source.section(pos,mapper);
            assertArrayEquals(direct.section(pos,mapper::map),data);
            assertEquals(3L<<27,data[4<<10] & (0xfffffL<<27));
            assertEquals(1L<<27,data[(4<<10)|1] & (0xfffffL<<27));
        }
    }

    @Test void coarseTemplateProjectionRechecksShorelineWhenTerrainOwnerChanges() {
        var base = tile(0,0,2,32,4,4);
        var boxes = new ArrayList<PredictionVoxySource.Box>();
        for (int x=0;x<128;x+=4) for (int z=0;z<128;z+=4) {
            boxes.add(new PredictionVoxySource.Box(x,4,z,x+4,8,z+4,Blocks.DIRT.defaultBlockState()));
            boxes.add(new PredictionVoxySource.Box(x,4,z,x+4,8,z+4,Blocks.OAK_LOG.defaultBlockState()));
        }
        var old = new PredictionVoxySource.Tile(base.key(),0,0,128,32,4,base.columns(),boxes,512,true,0,null,true);
        var fine = tile(0,0,0,32,1,4);
        var sand=new PredictionVoxySource.Column(List.of(
                new PredictionVoxySource.Run(0,4,Blocks.SAND.defaultBlockState())), "minecraft:plains");
        Arrays.fill(fine.columns(),sand);
        var mapper = new VoxyPredictionBridge.Mapper() {
            @Override public boolean fullSkyFeatures() { return true; }
            @Override public long map(net.minecraft.world.level.block.state.BlockState state, String biome) {
                return (15L<<56) | MAPPER.map(state,biome);
            }
        };
        VoxyPredictionBridge.Mapper directMapper=mapper::map;
        try (var source=new PredictionVoxySource(); var direct=new PredictionVoxySource()) {
            source.put(old); direct.put(old);
            long pos=VoxyPredictionBridge.position(2,0,0,0);
            var initial=source.section(pos,mapper);
            assertEquals(1L<<27,initial[1<<10] & (0xfffffL<<27));
            assertEquals(1L,source.diagnostics().get("projectionBuilds"));
            source.put(fine); direct.put(fine);
            var data=source.section(pos,mapper);
            assertArrayEquals(direct.section(pos,directMapper),data);
            assertEquals(3L<<27,data[1<<10] & (0xfffffL<<27));
            assertEquals(1L<<27,data[(1<<10)|8] & (0xfffffL<<27));
            assertEquals(1L,source.diagnostics().get("projectionHits"));
            for (int face=0;face<6;face++) assertArrayEquals(direct.face(pos,directMapper,face),source.face(pos,mapper,face));
            source.remove(fine.key());
            assertArrayEquals(initial,source.section(pos,mapper));
        }
    }

    @Test void localEditKeepsNeighborUntilExactReplacement() {
        var ground=tile(-1,-1,0,32,1,4);
        var cut=new PredictionVoxySource.Box(8,4,8,9,12,9,Blocks.DIRT.defaultBlockState());
        var tree=new PredictionVoxySource.Box(24,4,8,25,12,9,Blocks.STONE.defaultBlockState());
        var old=new PredictionVoxySource.Tile(ground.key(),-32,-32,32,32,1,ground.columns(),List.of(cut,tree),320,true,0);
        try(var source=new PredictionVoxySource()) {
            source.put(old);
            for(int i=0;i<3;i++) {
                old=ground.afterLocalEdit(old,key->key==((-2L<<32)|0xfffffffeL));
                assertFalse(old.surfaceComplete());
                assertEquals(List.of(tree),old.features());
                source.put(old);
                var data=source.section(VoxyPredictionBridge.position(0,-1,0,-1),MAPPER);
                assertEquals(1L<<27,data[8<<10|8<<5|24]);
                assertEquals(0,data[8<<10|8<<5|8] & (0xfffffL<<27));
            }
            var empty=new PredictionVoxySource.Tile(ground.key(),-32,-32,32,32,1,ground.columns(),List.of(),256,true,0);
            assertSame(empty,empty.afterLocalEdit(old,key->false));
        }
    }

    @Test void cityGroundRejectsInheritedCrownsButKeepsItsHedgeAndNeighbouringTrees() {
        try (var source = new PredictionVoxySource()) {
            var parent=tile(0,0,1,32,2,4);
            var crown=new PredictionVoxySource.Box(8,8,8,24,16,12,Blocks.STONE.defaultBlockState());
            source.put(new PredictionVoxySource.Tile(parent.key(),0,0,64,32,2,parent.columns(),List.of(crown),320,false,0,null,true));
            var fine=tile(0,0,0,32,1,4);
            var natural=fine.columns()[0];
            var city=new PredictionVoxySource.Column(natural.runs(),natural.biome(),true);
            for (int z=0;z<16;z++) java.util.Arrays.fill(fine.columns(),z*32,z*32+16,city);
            var hedge=new PredictionVoxySource.Box(8,4,8,12,6,12,Blocks.STONE.defaultBlockState());
            var road=new PredictionVoxySource.Tile(fine.key(),0,0,32,32,1,fine.columns(),List.of(hedge),320,false,1);
            var structure=new PredictionVoxySource.Box(1,10,1,2,11,2,Blocks.STONE.defaultBlockState());
            var preview=new PredictionVoxySource.Tile(fine.key(),0,0,32,32,1,fine.columns(),
                    List.of(crown,structure),320,true,0,null,true,2,1);
            var retained=road.retainFeatures(preview);
            assertEquals(1,retained.templateFeatures());
            assertEquals(List.of(hedge,new PredictionVoxySource.Box(16,8,8,24,16,12,crown.state()),structure),retained.features());
            source.put(road);
            for(int level:new int[]{0,1}) {
                int i=8>>level;
                var data=source.section(VoxyPredictionBridge.position(level,0,0,0),MAPPER);
                assertEquals(0,data[i<<10|i<<5|i] & (0xfffffL<<27));
                assertEquals(1L<<27,data[i<<10|i<<5|(20>>level)]);
                assertEquals(1L<<27,data[(4>>level)<<10|i<<5|i]);
            }
            var street=source.mapChunk(0,0).pixels()[8*16+8].runs();
            assertTrue(street.stream().anyMatch(r->r.top()==6));
            assertTrue(street.stream().noneMatch(r->r.top()==16));
            assertTrue(source.mapChunk(1,0).pixels()[4*16+8].runs().stream().anyMatch(r->r.top()==16));
        }
    }

    @Test void finerTreesSurviveGroundOnlyRefinementAcrossVoxelLevels() {
        try (var source = new PredictionVoxySource()) {
            var parent=tile(0,0,1,32,2,4);
            var tree=new PredictionVoxySource.Box(8,4,8,12,16,12,Blocks.STONE.defaultBlockState());
            source.put(new PredictionVoxySource.Tile(parent.key(),0,0,64,32,2,parent.columns(),List.of(tree),320,false,0,null,true));
            var old=tile(0,0,0,8,4,4);
            var empty=new PredictionVoxySource.Tile(old.key(),0,0,32,8,4,old.columns(),List.of(),256,false,0,null,true);
            var fine=tile(0,0,0,32,1,4);
            source.put(fine.retainFeatures(empty));
            for(int level:new int[]{0,1,0,1}) {
                int i=8>>level;
                assertEquals(1L<<27,source.section(VoxyPredictionBridge.position(level,0,0,0),MAPPER)[i<<10|i<<5|i]);
            }
            assertTrue(source.mapChunk(0,0).pixels()[8*16+8].runs().stream().anyMatch(r->r.top()==16));
            source.put(new PredictionVoxySource.Tile(fine.key(),0,0,32,32,1,fine.columns(),List.of(),256,true,0));
            assertEquals(0,source.section(VoxyPredictionBridge.position(0,0,0,0),MAPPER)[8<<10|8<<5|8] & (0xfffffL<<27));
        }
    }

    @Test void decodedColumnsRequireMatchingIntervalsEvenWhenHashesCollide() throws java.io.IOException {
        var bytes = new java.io.ByteArrayOutputStream();
        var out = new java.io.DataOutputStream(bytes);
        for (int v : new int[]{0,64,0, 1,33,0, 0,64,0, 0,64,1}) out.writeInt(v);
        var input = new PredictionRecordInput(new java.io.ByteArrayInputStream(bytes.toByteArray()), null);
        var decoder = new PredictionColumnDecoder(4,
                new net.minecraft.world.level.block.state.BlockState[]{Blocks.STONE.defaultBlockState()});
        var first = decoder.read(input, "test:a", 1);
        var other = decoder.read(input, "test:a", 1);
        assertEquals(64, first.runs().get(0).top());
        assertEquals(33, other.runs().get(0).top());
        assertSame(first, decoder.read(input, "test:a", 1));
        assertThrows(java.io.IOException.class, () -> decoder.read(input, "test:a", 1));
    }

    @Test void unfinishedSnowPreviewIsDisplayOnlyAndYieldsToFinalDecoration() {
        var sampler = org.mockito.Mockito.mock(ClientTerrainSampler.class);
        org.mockito.Mockito.when(sampler.cacheBiomeIndices()).thenReturn(Map.of("test:cold", 7));
        org.mockito.Mockito.when(sampler.snowAt(org.mockito.ArgumentMatchers.eq(7), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> ((net.minecraft.core.BlockPos)inv.getArgument(1)).getX() < -1);
        var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, -1, 2, 0);
        var column = new PredictionVoxySource.Column(List.of(new PredictionVoxySource.Run(60, 64,
                Blocks.GRASS_BLOCK.defaultBlockState())), "test:cold");
        var columns = new PredictionVoxySource.Column[9];
        Arrays.fill(columns, column);
        var raw = new PredictionVoxySource.Tile(key, -3, 6, 3, 3, 1, columns, List.of(), 512);
        var samples = new ClientColumnSample[16];
        Arrays.fill(samples, PredictionVoxelFixtures.sample(64));
        samples[4] = snowFixture(0, ClientColumnSample.FLAG_CAPTURED);
        samples[5] = snowFixture(1, 0);
        samples[8] = snowFixture(0, ClientColumnSample.FLAG_CITY_GROUND);
        samples[9] = snowFixture(0, ClientColumnSample.FLAG_CAPTURE_MIP);
        var preview = PredictionSnowCover.preview(raw, samples, sampler);
        assertNotSame(raw, preview);
        assertSame(column, raw.columns()[0]);
        assertSame(preview.columns()[0], preview.columns()[1]);
        var runs = preview.columns()[0].runs();
        assertEquals(63, runs.get(0).top());
        assertTrue(runs.get(1).state().getValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.SNOWY));
        assertEquals(new PredictionVoxySource.Run(64, 65, Blocks.SNOW.defaultBlockState()), runs.get(2));
        for (int i = 2; i < 9; i++) assertSame(column, preview.columns()[i]);
        assertSame(preview, PredictionSnowCover.preview(preview, samples, sampler));
        var complete = raw.withVegetation(PredictionVegetation.Tile.EMPTY, null, true);
        assertSame(complete, PredictionSnowCover.preview(complete, samples, sampler));
    }

    @Test void collidingColumnCandidatesPreserveSnowWaterAndHeight() {
        var profile=new dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile(
                Level.OVERWORLD.location(),42,-64,384,"noise","overworld",1);
        var sampler=org.mockito.Mockito.mock(ClientTerrainSampler.class);
        org.mockito.Mockito.when(sampler.profile()).thenReturn(profile);
        org.mockito.Mockito.when(sampler.cacheBiomes()).thenReturn(List.of("minecraft:plains"));
        var key=new PredictionTileManager.PredictionTileKey(Level.OVERWORLD,-1,2,0);
        var samples=new ClientColumnSample[36];
        Arrays.fill(samples,snowFixture(0,0));
        samples[8]=snowFixture(0,ClientColumnSample.FLAG_SNOW);
        samples[9]=snowFixture(1,0);
        samples[10]=PredictionVoxelFixtures.sample(192);
        var tile=PredictionVoxySource.build(key,samples,6,4,sampler,PredictionVegetation.Tile.EMPTY,null);
        for(int i=0;i<16;i++) {
            var expected=new ArrayList<PredictionVoxySource.Run>();
            PredictionVoxySource.terrain(expected,samples[7+i/4*6+i%4],4,-64);
            assertEquals(expected,tile.columns()[i].runs());
        }
        assertSame(tile.columns()[0],tile.columns()[15]);
    }

    @Test void uniformPageReusePreservesMixedFootprintsAndStopsAtPageBoundaries() {
        try (var shared = new PredictionVoxySource(); var distinct = new PredictionVoxySource()) {
            var a = tile(-1,-1,1,64,2,8);
            var b = tile(-1,-1,1,64,2,8);
            // Reverse traversal starts on the previous column. A peak encountered
            // later in this footprint must still contribute, but never leak to the next.
            a.columns()[2] = new PredictionVoxySource.Column(List.of(
                    new PredictionVoxySource.Run(0,16,Blocks.DIRT.defaultBlockState())), "minecraft:plains");
            for (int i=0;i<a.columns().length;i++) {
                var c = a.columns()[i];
                b.columns()[i] = new PredictionVoxySource.Column(c.runs(),c.biome());
            }
            shared.put(a);
            distinct.put(b);
            long pos = VoxyPredictionBridge.position(2,-1,0,-1);
            var actual = shared.section(pos,MAPPER);
            assertArrayEquals(distinct.section(pos,MAPPER),actual);
            assertEquals(3L<<27,actual[3*1024+1] & (0xfffffL<<27));
            assertEquals(0,actual[3*1024+2] & (0xfffffL<<27));
            assertEquals(1006L,shared.diagnostics().get("uniformColumnReuses"));
            assertEquals(0L,distinct.diagnostics().get("uniformColumnReuses"));
        }
    }

    @Test void coarsePageReadsStopAtFineOwnersAndResumeAtCorrectOffset() {
        try(var source=new PredictionVoxySource()) {
            source.put(tile(0,0,1,64,2,8));
            source.put(tile(1,0,0,12,1,4));
            var data=source.section(VoxyPredictionBridge.position(2,0,0,0),MAPPER);
            for(int z=0;z<32;z++)for(int x=0;x<32;x++) {
                boolean fine=z<3 && x>=3 && x<6;
                int index=z*32+x;
                assertEquals((fine ? 3L : 1L)<<27,data[index] & (0xfffffL<<27));
                assertEquals(fine ? 0 : 1L<<27,data[index+1024] & (0xfffffL<<27));
            }
        }
    }

    private static ClientColumnSample snowFixture(int fluid, int flags) {
        return new ClientColumnSample(64, 64 + fluid, 0, PredictionMaterialPalette.grassBlockIndex(), 0, 0, 0, 0,
                fluid, flags, 0, PredictionMaterialPalette.dirtIndex(), PredictionMaterialPalette.stoneIndex(),
                ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN);
    }

    @Test void stagedColumnReuseMatchesFullRebuildAndRetainsUnchangedColumns() {
        int grid=6,axis=grid-2,step=4;
        var profile=new dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile(
                Level.OVERWORLD.location(),42,-64,384,"noise","overworld",1);
        var sampler=org.mockito.Mockito.mock(ClientTerrainSampler.class);
        org.mockito.Mockito.when(sampler.profile()).thenReturn(profile);
        org.mockito.Mockito.when(sampler.cacheBiomes()).thenReturn(List.of("minecraft:plains"));
        var key=new PredictionTileManager.PredictionTileKey(Level.OVERWORLD,-1,2,0);
        var samples=new ClientColumnSample[grid*grid];
        Arrays.fill(samples,PredictionVoxelFixtures.sample(64));
        var before=PredictionVoxySource.build(key,samples,grid,step,sampler,PredictionVegetation.Tile.EMPTY,null);
        var previous=new ClientColumnSample[(axis+1)*(axis+1)];
        Arrays.fill(previous,samples[0]);
        samples[2*grid+3]=PredictionVoxelFixtures.sample(79);
        var reused=PredictionVoxySource.build(key,samples,grid,step,sampler,PredictionVegetation.Tile.EMPTY,null,false,before,previous);
        var rebuilt=PredictionVoxySource.build(key,samples,grid,step,sampler,PredictionVegetation.Tile.EMPTY,null);
        assertArrayEquals(rebuilt.columns(),reused.columns());
        assertEquals(rebuilt.bytes(),reused.bytes());
        for(int i=0;i<axis*axis;i++)if(i!=axis+2)assertEquals(before.columns()[i],reused.columns()[i]);
        assertNotEquals(before.columns()[axis+2],reused.columns()[axis+2]);
        // Only the reuse path can carry this marker; a rebuilt column takes its biome from the sampler.
        before.columns()[0]=new PredictionVoxySource.Column(before.columns()[0].runs(),"test:kept");
        var marked=PredictionVoxySource.build(key,samples,grid,step,sampler,PredictionVegetation.Tile.EMPTY,null,false,before,previous);
        assertEquals("test:kept",marked.columns()[0].biome());
    }

    @Test void relocatedHorizonProvesOldPredictionAbsentBeforeDeferredCpuRetirement() {
        try(var source=new PredictionVoxySource()) {
            source.put(tile(0,0,0,32,1,8));
            long pos=VoxyPredictionBridge.position(0,0,0,0);
            source.window(0,0,1024);assertTrue(source.mayHavePrediction(pos,MAPPER));
            source.window(10000,10000,1024);
            assertFalse(source.mayHavePrediction(pos,MAPPER),"Resident CPU data outside the new horizon cannot pin a native mesh");
        }
    }
    @Test void deferredRemovalDoesNotBlockTheCallerOrDeleteReactivatedTiles() throws Exception {
        try(var source=new PredictionVoxySource()) {
            var tile=tile(0,0,0,32,1,8);source.put(tile);
            var current=new java.util.concurrent.atomic.AtomicBoolean(true);
            var cancelled=new java.util.concurrent.CountDownLatch(1);
            synchronized(source) {
                assertTimeoutPreemptively(java.time.Duration.ofSeconds(1),
                        ()->source.removeLater(tile.key(),current::get,cancelled::countDown));
                current.set(false);
            }
            assertTrue(cancelled.await(5,java.util.concurrent.TimeUnit.SECONDS));
            long pos=VoxyPredictionBridge.position(0,0,0,0);
            assertNotNull(source.section(pos,MAPPER));
            assertTrue(source.mayHavePrediction(pos,MAPPER));
            assertFalse(source.mayHavePrediction(VoxyPredictionBridge.position(0,0,100,0),MAPPER));
            var removed=new java.util.concurrent.CountDownLatch(1);
            source.removeLater(tile.key(),()->true,removed::countDown);
            assertTrue(removed.await(5,java.util.concurrent.TimeUnit.SECONDS));
            assertNull(source.section(pos,MAPPER));assertFalse(source.mayHavePrediction(pos,MAPPER));
        }
    }
    @Test void detailLoadingControlDoesNotWaitForTheMeshWorkerSourceMonitor() {
        try(var source=new PredictionVoxySource()) {
            // The mesh worker may own this monitor while the render thread updates the switch.
            synchronized(source) {
                assertTimeoutPreemptively(java.time.Duration.ofSeconds(1), () -> source.detailLoading(false));
            }
        }
    }

    private static final VoxyPredictionBridge.Mapper SKY = (state, biome) ->
            (15L<<56) | (7L<<47) | (state.is(Blocks.SEA_LANTERN) ? (15L<<60) | (5L<<27) :
                    state.is(Blocks.SEAGRASS) ? 4L<<27 : PredictionVoxySourceTest.MAPPER.map(state,biome));

    private static PredictionVoxySource.Tile ocean(int spacing,int cap) {
        var key=new PredictionTileManager.PredictionTileKey(Level.OVERWORLD,0,0,3);
        var columns=new PredictionVoxySource.Column[(64/spacing)*(64/spacing)];
        Arrays.fill(columns,new PredictionVoxySource.Column(List.of(
                new PredictionVoxySource.Run(-64,20,Blocks.STONE.defaultBlockState()),
                new PredictionVoxySource.Run(20,31,Blocks.WATER.defaultBlockState()),
                new PredictionVoxySource.Run(31,cap,Blocks.WATER.defaultBlockState())),"minecraft:ocean"));
        return new PredictionVoxySource.Tile(key,0,0,64,64/spacing,spacing,columns,List.of(
                new PredictionVoxySource.Box(0,22,0,1,23,1,Blocks.SEAGRASS.defaultBlockState()),
                new PredictionVoxySource.Box(1,22,0,2,23,1,Blocks.SEA_LANTERN.defaultBlockState())),1024,true,0);
    }

    @Test void retainedLargeCrownsStayInDistantVoxels() {
        for(boolean complete:new boolean[]{false,true})try(var source=new PredictionVoxySource()) {
            var old=tile(0,0,0,2,16,4);
            var crown=new PredictionVoxySource.Box(0,16,0,16,32,16,Blocks.DIRT.defaultBlockState());
            var trunk=new PredictionVoxySource.Box(5,4,5,6,20,6,Blocks.STONE.defaultBlockState());
            var coarse=new PredictionVoxySource.Tile(old.key(),0,0,32,2,16,old.columns(),
                    List.of(crown,trunk),320,complete,0,null,true,16,1);
            var fine=tile(0,0,0,32,1,4);
            long near=VoxyPredictionBridge.position(0,0,0,0);
            for(var stage:List.of(coarse,fine.retainFeatures(coarse))) {
                source.put(stage);
                var data=source.section(near,MAPPER);
                assertEquals(0,data[24<<10|6<<5|6] & (0xfffffL<<27));
                assertEquals(1L<<27,data[18<<10|5<<5|5] & (0xfffffL<<27));
                assertEquals(3L<<27,source.section(VoxyPredictionBridge.position(3,0,0,0),MAPPER)[3<<10] & (0xfffffL<<27));
            }
            source.put(new PredictionVoxySource.Tile(fine.key(),0,0,32,32,1,fine.columns(),List.of(trunk),320,true,0));
            assertEquals(0,source.section(near,MAPPER)[24<<10|6<<5|6] & (0xfffffL<<27));
        }
    }

    @Test void horizonSpansMatchScalarClippingOnAllFacesAndSections() {
        var dark = new VoxyPredictionBridge.Mapper() {
            public boolean hasSkyLight() { return false; }
            public long map(net.minecraft.world.level.block.state.BlockState state, String biome) {
                return state.is(Blocks.SEA_LANTERN) ? (15L << 60) | (5L << 27) : MAPPER.map(state, biome);
            }
        };
        for (var mapper : List.of(SKY, dark)) try (var source = new PredictionVoxySource()) {
            var tile = tile(-1,-1,3,32,8,256);
            // Outside the mask: triggers the padded lighting path, but must not emit after clipping.
            tile.columns()[0] = new PredictionVoxySource.Column(List.of(
                    new PredictionVoxySource.Run(0,256,Blocks.SEA_LANTERN.defaultBlockState())), "minecraft:plains");
            source.put(tile);
            source.window(-96,-160,82);
            var window = PredictionVoxyHorizon.of(-96,-160,82);
            long pos = VoxyPredictionBridge.position(3,-1,0,-1);
            long[] expected = new long[32768];
            long stone = mapper.map(Blocks.STONE.defaultBlockState(), "minecraft:plains");
            long air = mapper.hasSkyLight() ? 15L << 56 : 0;
            for (int z=0; z<32; z++) for (int x=0; x<32; x++) {
                long cell = window.intersects(-256+x*8,-256+z*8,8) ? stone : air;
                for (int y=0; y<32; y++) expected[y<<10 | z<<5 | x] = cell;
            }
            var data = dev.xantha.vss.compat.VoxySectionData.compactCopy(expected);
            for (int face=0; face<6; face++) {
                long[] plane = new long[1024];
                data.copyFace(face, plane);
                assertArrayEquals(plane, source.face(pos,mapper,face), "face=" + face);
            }
            assertArrayEquals(expected, source.section(pos,mapper));
        }
    }

    @Test void sharedColumnSpansMatchIndependentColumnsOnEveryFaceAndSection() {
        for(int lod=0;lod<=1;lod++) try(var shared=new PredictionVoxySource(); var scalar=new PredictionVoxySource()) {
            var tile=ocean(1<<lod,35);
            var dry=new PredictionVoxySource.Column(List.of(
                    new PredictionVoxySource.Run(2,11,Blocks.DIRT.defaultBlockState())),"minecraft:plains");
            var copies=tile.columns().clone();
            for(int i=0;i<copies.length;i++) {
                int x=i%tile.axis();
                if(x==1 || x>=9 && x<17) tile.columns()[i]=dry;
                var column=tile.columns()[i];
                // One distinct identity per output cell forces the scalar path.
                copies[i]=new PredictionVoxySource.Column(column.runs(),column.biome());
            }
            shared.put(tile);
            scalar.put(new PredictionVoxySource.Tile(tile.key(),0,0,64,tile.axis(),tile.step(),copies,
                    tile.features(),1024,true,0));
            long pos=VoxyPredictionBridge.position(lod,0,0,0);
            // Read faces before the full section can satisfy them from cache.
            for(int face=0;face<6;face++)
                assertArrayEquals(scalar.face(pos,SKY,face),shared.face(pos,SKY,face),"lod="+lod+", face="+face);
            assertArrayEquals(scalar.section(pos,SKY),shared.section(pos,SKY),"lod="+lod);
        }
    }

    @Test void underwaterLightTracksDepthAcrossSectionsAndPlacement() {
        try(var source=new PredictionVoxySource()) {
            source.put(ocean(1,35));
            long pos=VoxyPredictionBridge.position(0,0,0,0);
            long[] face=source.face(pos,SKY,3);
            long[] data=source.section(pos,SKY);
            assertEquals(11,face[0]>>>56);
            assertEquals(data[31<<10],face[0]);
            assertEquals(10,data[30<<10]>>>56);
            assertEquals(0,data[20<<10]>>>56);
            assertEquals(0,data[19<<10]>>>56);
            assertEquals((2L<<56)|(7L<<47)|(4L<<27),data[22<<10]);
            assertEquals((242L<<56)|(7L<<47)|(5L<<27),data[(22<<10)+1]);
            long[] upper=source.section(VoxyPredictionBridge.position(0,0,1,0),SKY);
            assertEquals(14,upper[2<<10]>>>56);
            assertEquals(15L<<56,upper[3<<10]);
            source.put(ocean(1,37));
            assertEquals(9,source.section(pos,SKY)[31<<10]>>>56);
        }
    }

    @Test void coarseBedKeepsTheUpperWaterSampleAndOneShallowLayer() {
        for (int spacing : new int[]{1, 16}) for (int floor : new int[]{48, 50, 62}) {
            try (var source = new PredictionVoxySource()) {
                var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, 0, 0, 3);
                int axis = 64 / spacing;
                var columns = new PredictionVoxySource.Column[axis * axis];
                Arrays.fill(columns, new PredictionVoxySource.Column(List.of(
                        new PredictionVoxySource.Run(-64, floor, Blocks.STONE.defaultBlockState()),
                        new PredictionVoxySource.Run(floor, 63, Blocks.WATER.defaultBlockState())), "minecraft:ocean"));
                source.put(new PredictionVoxySource.Tile(key, 0, 0, 64, axis, spacing, columns, List.of(), 1024));
                for (int lod = 1; lod <= 4; lod++) {
                    int step = 1 << lod;
                    int bed = (floor == 48 || lod == 4) ? 48 : floor == 62 ? 64 - step : 48 + step;
                    int y = bed / step;
                    long pos = VoxyPredictionBridge.position(lod, 0, 0, 0);
                    long[] face = source.face(pos, SKY, 0);
                    long[] data = source.section(pos, SKY);
                    assertEquals(1, (data[(y-1)<<10] >>> 27) & 0xfffff);
                    assertEquals(2, (data[y<<10] >>> 27) & 0xfffff);
                    assertEquals(Math.min(14, bed + step - 49), data[y<<10] >>> 56);
                    assertEquals(data[y<<10], face[y<<5]);
                }
            }
        }
    }

    @Test void underwaterLightMatchesReducedAndDirectColumns() {
        try(var fine=new PredictionVoxySource();var coarse=new PredictionVoxySource()) {
            fine.put(ocean(1,63));coarse.put(ocean(16,63));
            for(int lod=1;lod<=4;lod++) {
                long pos=VoxyPredictionBridge.position(lod,0,0,0);
                int y=62>>lod;
                long[] face=fine.face(pos,SKY,0);
                long[] data=fine.section(pos,SKY);
                assertArrayEquals(coarse.section(pos,SKY),data);
                assertEquals(data[y<<10],face[y<<5]);
                assertEquals(14,data[y<<10]>>>56);
                assertEquals(17,data[y<<10]&31);
                assertEquals(0,data[(32>>lod)<<10]>>>56);
            }
        }
    }

    @Test void flatOceanVoxelsRetainNativeOccupancyThroughCoarseTilesAndScratchReuse() {
        for(int step:new int[]{1,2,4,8,16,32})try(var source=new PredictionVoxySource()) {
            var key=new PredictionTileManager.PredictionTileKey(Level.OVERWORLD,0,0,3);
            var runs=List.of(new PredictionVoxySource.Run(-64,40,Blocks.STONE.defaultBlockState()),
                    new PredictionVoxySource.Run(40,63,Blocks.WATER.defaultBlockState()));
            var columns=new PredictionVoxySource.Column[(512/step)*(512/step)];
            Arrays.fill(columns,new PredictionVoxySource.Column(runs,"minecraft:ocean"));
            source.put(new PredictionVoxySource.Tile(key,0,0,512,512/step,step,columns,List.of(),4096));
            for(int lod=1;lod<=4;lod++) {
                long pos=VoxyPredictionBridge.position(lod,0,0,0);
                var mapped=source.mappedSection(pos,MAPPER);
                int voxel=1<<lod;
                long[] expected=mapped.array().clone();
                int lastWater=Math.floorDiv(62,voxel);
                assertEquals(2L<<27,expected[lastWater<<10]&~31L);
                assertEquals(1L,expected[lastWater<<10]&15L,"Sea level 63 retains its one-block rounding remainder");
                assertEquals(0L,expected[(lastWater-1)<<10]&15L,"Only the top cell carries surface precision");
                long[] above=lastWater==31 ? source.section(VoxyPredictionBridge.position(lod,0,1,0),MAPPER) : expected;
                assertEquals(0,above[((lastWater+1)&31)<<10] & (0xfffffL<<27),
                        "The native voxel ceiling defines the mesh boundary");
                source.mappedSection(VoxyPredictionBridge.position(lod,1,-1,0),MAPPER); // Reuses pooled scratch.
                assertArrayEquals(expected,mapped.array(),"Scratch reuse must not mutate published voxels");
                source.releaseMapper(MAPPER);
                assertArrayEquals(expected,source.mappedSection(pos,MAPPER).array());
            }
        }
    }
    @Test void notificationReadsDoNotPromoteColdSectionsOverRepeatedMeshReads() {
        try(var source=new PredictionVoxySource(4)) {
            source.put(tile(0,0,10,8,8192,64));
            long hot=VoxyPredictionBridge.position(0,0,0,0);
            var expected=source.mappedSection(hot,MAPPER);assertSame(expected,source.mappedSection(hot,MAPPER));
            for(int x=1;x<40;x++) {
                long cold=VoxyPredictionBridge.position(0,x,0,0);
                source.mappedSection(cold,MAPPER,false);source.mappedSection(cold,MAPPER,false);
            }
            assertSame(expected,source.mappedSection(hot,MAPPER),"Notification hits must not displace the mesh working set");
        }
    }
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }
    private static final VoxyPredictionBridge.Mapper MAPPER = (state, biome) ->
            state.is(Blocks.WATER) ? 2L << 27 : state.is(Blocks.DIRT) ? 3L << 27 : 1L << 27;
    private static PredictionVoxySource.Tile tile(int tileX, int tileZ, int lod, int axis, int step, int top) {
        var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, tileX, tileZ, lod);
        var col = new PredictionVoxySource.Column(List.of(new PredictionVoxySource.Run(0, top,
                lod == 0 ? Blocks.DIRT.defaultBlockState() : Blocks.STONE.defaultBlockState())), "minecraft:plains");
        var columns = new PredictionVoxySource.Column[axis * axis]; Arrays.fill(columns, col);
        return new PredictionVoxySource.Tile(key, tileX * axis * step, tileZ * axis * step,
                axis * step, axis, step, columns, List.of(), 256);
    }
    @Test void finerColumnsReplaceCoarseColumnsAndRemovingThemRestoresParent() {
        try (var source = new PredictionVoxySource()) {
            source.put(tile(0,0,1,32,2,8));
            source.put(tile(0,0,0,32,1,4));
            long pos = VoxyPredictionBridge.position(0,0,0,0);
            var data = source.section(pos, MAPPER);
            assertEquals(3L << 27, data[3 << 10]);
            assertEquals(0, data[5 << 10] & (0xfffffL << 27), "Known fine air must erase parent terrain");
            source.remove(new PredictionTileManager.PredictionTileKey(Level.OVERWORLD,0,0,0));
            assertEquals(1L << 27, source.section(pos, MAPPER)[5 << 10]);
        }
    }
    @Test void subdivisionWaitsForPublishedSpacingAndDeduplicatesNegativeHorizontalRequests() {
        try (var source = new PredictionVoxySource()) {
            source.put(tile(-1,-1,3,8,64,64));
            long pos = VoxyPredictionBridge.position(4,-1,0,-1);
            assertFalse(source.requestDetail(pos,(x,z)->false));
            assertFalse(source.requestDetail(VoxyPredictionBridge.position(4,-1,7,-1),(x,z)->false));
            assertEquals(Set.of(new PredictionVoxySource.Detail(-1,-1,3)),source.detailRequests());
            // Native LOD 4 rendering a fine voxel array is not evidence of eight-block samples.
            assertNotNull(source.section(pos,MAPPER));
            assertFalse(source.requestDetail(pos,(x,z)->false));
            source.put(tile(-1,-1,3,32,16,64));
            assertFalse(source.requestDetail(pos,(x,z)->false));
            source.put(tile(-1,-1,3,64,8,64));
            assertTrue(source.requestDetail(pos,(x,z)->false));
            source.remove(new PredictionTileManager.PredictionTileKey(Level.OVERWORLD,-1,-1,3));
            assertTrue(source.requestDetail(pos,(x,z)->false),"An absent overlay cannot block real Voxy");
        }
    }
    @Test void latePredictionOnAnAlreadySubdividedNodeStillRequestsSamplesAfterMovement() {
        try (var source = new PredictionVoxySource()) {
            long leaf = VoxyPredictionBridge.position(0,64,1,0);
            source.requestMeshDetail(leaf,(x,z)->false);
            assertTrue(source.detailRequests().isEmpty(),"Native-only nodes do not create prediction work");
            source.window(2064,64,8192);
            source.put(tile(4,0,3,8,64,64));
            assertNotNull(source.section(leaf,MAPPER),"A late coarse overlay can already be drawn by a bottom-level node");
            source.requestMeshDetail(leaf,(x,z)->false);
            source.requestMeshDetail(VoxyPredictionBridge.position(0,65,5,1),(x,z)->false);
            assertEquals(Set.of(new PredictionVoxySource.Detail(32,0,0)),source.detailRequests(),
                    "Bottom-level nodes never subdivide again; their mesh request must create horizontal demand");
            source.put(tile(32,0,0,64,1,16));
            assertEquals(0,((Number)source.diagnostics().get("detailPending")).intValue());
            assertEquals(1,((Number)source.diagnostics().get("detailResidents")).intValue());
            source.requestMeshDetail(leaf,(x,z)->false);
            assertEquals(0,((Number)source.diagnostics().get("detailPending")).intValue());
        }
    }
    @Test void meshDemandUsesNativeSpacingAndFloorDivisionAtEveryNativeLevel() {
        for(int lod=0;lod<=4;lod++)try(var source=new PredictionVoxySource()) {
            source.window(0,0,8192);
            source.put(tile(-1,-1,7,8,1024,64));
            long pos=VoxyPredictionBridge.position(lod,-3,-1,-1);
            source.requestMeshDetail(pos,(x,z)->false);
            assertEquals(Set.of(new PredictionVoxySource.Detail(-2,-1,lod)),source.detailRequests());
        }
        try(var source=new PredictionVoxySource()) {
            source.put(tile(0,0,3,8,64,64));
            source.requestMeshDetail(VoxyPredictionBridge.position(0,0,1,0),(x,z)->true);
            assertTrue(source.detailRequests().isEmpty(),"Authoritative real columns need no prediction sampling");
        }
    }
    @Test void fullTerrainPublicationReleasesPendingCapacityWithoutWaitingForANodeRetry() {
        try(var source=new PredictionVoxySource()) {
            source.put(tile(0,0,3,8,64,64));
            assertFalse(source.requestDetail(VoxyPredictionBridge.position(1,0,0,0),(x,z)->false));
            source.detailChanges();
            source.put(tile(0,0,0,32,2,32));
            assertEquals(1,((Number)source.diagnostics().get("detailPending")).intValue(),"Preview publication is still pending");
            source.put(tile(0,0,0,64,1,32));
            assertEquals(0,((Number)source.diagnostics().get("detailPending")).intValue(),
                    "Completed samples must leave the bounded pending queue immediately");
            assertEquals(1,((Number)source.diagnostics().get("detailResidents")).intValue());
            assertTrue(source.detailChanges().empty(),"Completion preserves desired membership and vegetation demand");
        }
    }
    @Test void deferredMeshOnlyDemandRetriesWhileStationaryWithoutAnotherMeshOrGpuRequest() {
        try(var source=new PredictionVoxySource()) {
            source.window(0,0,65536);
            source.put(tile(0,0,10,8,8192,64));
            for(int i=0;i<4200;i++)
                source.requestMeshDetail(VoxyPredictionBridge.position(0,(i%65)*2,1,(i/65)*2),(x,z)->false);
            assertEquals(4096,source.detailRequests().size());
            var all=new java.util.HashSet<PredictionVoxySource.Detail>();
            for(int i=0;i<4200;i++)all.add(new PredictionVoxySource.Detail(i%65,i/65,0));
            var deferred=new java.util.HashSet<>(all);deferred.removeAll(source.detailRequests());
            assertEquals(104,deferred.size());
            for(var key:source.detailRequests())source.put(tile(key.x(),key.z(),key.lod(),64,1,64));
            for(int tick=0;tick<140;tick++)source.detailChanges();
            assertTrue(source.detailRequests().containsAll(deferred),"Admission must recover after capacity frees without a GPU retry");
            assertEquals(104,((Number)source.diagnostics().get("detailPending")).intValue());
            source.window(-10000,-10000,1024);
            assertEquals(0,((Number)source.diagnostics().get("meshDetailPending")).intValue());
        }
    }
    @Test void allFourFineChildrenAreRequiredAndRealColumnsCanCompleteAHole() {
        try (var source = new PredictionVoxySource()) {
            source.put(tile(0,0,1,8,16,32));
            long pos = VoxyPredictionBridge.position(2,0,0,0);
            for(int z=0;z<2;z++)for(int x=0;x<2;x++) {
                if(x==1 && z==1)continue;
                source.put(tile(x,z,0,32,2,32));
            }
            assertFalse(source.requestDetail(pos,(x,z)->false));
            assertTrue(source.requestDetail(pos,(x,z)->x>=4 && z>=4));
            source.put(tile(1,1,0,32,2,32));
            assertTrue(source.requestDetail(pos,(x,z)->false));
        }
    }
    @Test void requestWindowAndLifecycleReleaseOldDemandWithoutSharingItWithAnotherWorld() {
        var source = new PredictionVoxySource();
        source.put(tile(0,0,1,8,16,32));
        assertFalse(source.requestDetail(VoxyPredictionBridge.position(2,0,0,0),(x,z)->false));
        source.window(10000,10000,1024);
        assertTrue(source.detailRequests().isEmpty());
        assertTrue(source.requestDetail(VoxyPredictionBridge.position(2,0,0,0),(x,z)->false));
        source.close();
        assertTrue(source.detailRequests().isEmpty());
        try(var another=new PredictionVoxySource()) {
            assertTrue(another.detailRequests().isEmpty());
            assertTrue(another.requestDetail(VoxyPredictionBridge.position(2,0,0,0),(x,z)->false));
        }
    }
    @Test void outerTwentyPercentAcceptsNativeRefinementAcrossTheFull4096ChunkHorizon() {
        try (var source = new PredictionVoxySource()) {
            source.window(0, 0, 65536);
            source.put(tile(0, 0, 10, 8, 8192, 64));
            for (double fraction : new double[]{.8, .85, .9, .95, .99, .999}) {
                int x = (int) (65536 * fraction) / 512;
                long pos = VoxyPredictionBridge.position(4, x, 0, 0);
                assertNotNull(source.section(pos, MAPPER), "full horizon has published terrain at " + fraction);
                assertFalse(source.requestDetail(pos, (cx, cz) -> false), "outer refinement is requested at " + fraction);
                assertTrue(source.detailRequests().contains(new PredictionVoxySource.Detail(x, 0, 3)));
            }
            assertTrue(source.requestDetail(VoxyPredictionBridge.position(4, 129, 0, 0), (x, z) -> false),
                    "requests beyond the configured horizon do not create work");
        }
    }

    @Test void repeatedRequestsStayBoundedEvenAcrossThousandsOfVisibleColumns() {
        try(var source=new PredictionVoxySource()) {
            source.window(32768,32768,65536);
            source.put(tile(0,0,10,8,8192,64));
            for(int i=0;i<4200;i++)
                assertFalse(source.requestDetail(VoxyPredictionBridge.position(4,i%65,0,i/65),(x,z)->false));
            assertEquals(4096,source.detailRequests().size());
        }
    }
    @Test void negativeSectionCoordinatesDoNotLeakAcrossTileEdges() {
        try (var source = new PredictionVoxySource()) {
            source.put(tile(-1,-1,0,32,1,4));
            assertNotNull(source.section(VoxyPredictionBridge.position(0,-1,0,-1), MAPPER));
            assertNull(source.section(VoxyPredictionBridge.position(0,0,0,-1), MAPPER));
        }
    }
    @Test void fineTerrainKeepsParentVegetationUntilItsOwnSurfaceIsComplete() {
        try (var source = new PredictionVoxySource()) {
            var parent = tile(0,0,1,32,2,4);
            var tree = new PredictionVoxySource.Box(8,4,8,9,12,9,Blocks.DIRT.defaultBlockState());
            source.put(new PredictionVoxySource.Tile(parent.key(),0,0,64,32,2,parent.columns(),List.of(tree),320));
            long pos = VoxyPredictionBridge.position(0,0,0,0);
            assertEquals(3L<<27,source.section(pos,MAPPER)[8<<10|8<<5|8]);
            source.put(tile(0,0,0,32,1,4));
            assertEquals(3L<<27,source.section(pos,MAPPER)[8<<10|8<<5|8],
                    "A terrain-only child has no evidence that its parent vegetation is empty");
        }
    }


    @Test void progressiveTemplateBlocksSurviveEmptyCoarseCompletionWithoutClaimingUnknownAir() {
        for(boolean coarseHasTree:new boolean[]{false,true})try(var source=new PredictionVoxySource()) {
            var parent=tile(0,0,1,32,2,4);
            var oldTree=new PredictionVoxySource.Box(16,4,16,17,12,17,Blocks.DIRT.defaultBlockState());
            source.put(new PredictionVoxySource.Tile(parent.key(),0,0,64,32,2,parent.columns(),
                    coarseHasTree?List.of(oldTree):List.of(),320,true,0));
            var child=tile(0,0,0,32,1,4);
            var tree=new PredictionVoxySource.Box(8,4,8,9,12,9,Blocks.STONE.defaultBlockState());
            source.put(new PredictionVoxySource.Tile(child.key(),0,0,32,32,1,child.columns(),List.of(tree),320,false,0,null,true));
            long pos=VoxyPredictionBridge.position(0,0,0,0);
            var data=source.section(pos,MAPPER);
            assertEquals(1L<<27,data[8<<10|8<<5|8],"A complete coarse surface cannot hide a finer progressive template");
            assertEquals(coarseHasTree?3L<<27:0,data[8<<10|16<<5|16] & (0xfffffL<<27),
                    "Unknown air in a progressive surface cannot remove inherited trees");
            var map=source.mapChunk(0,0);
            assertNotNull(map);
            assertTrue(map.pixels()[8*16+8].runs().stream().anyMatch(r->r.state().is(Blocks.STONE) && r.top()==12),
                    "Map projection must use the same progressive visibility as native voxels");
            // Exact completion owns absence and replaces both partial and inherited trees.
            source.put(new PredictionVoxySource.Tile(child.key(),0,0,32,32,1,child.columns(),List.of(),256,true,0));
            assertEquals(0,source.section(pos,MAPPER)[8<<10|8<<5|8] & (0xfffffL<<27));
        }
        try(var source=new PredictionVoxySource()) {
            var coarse=tile(0,0,1,32,2,4);
            var tree=new PredictionVoxySource.Box(8,4,8,9,12,9,Blocks.STONE.defaultBlockState());
            source.put(new PredictionVoxySource.Tile(coarse.key(),0,0,64,32,2,coarse.columns(),List.of(tree),320,false,0,null,true));
            var exact=tile(0,0,0,32,1,4);
            source.put(new PredictionVoxySource.Tile(exact.key(),0,0,32,32,1,exact.columns(),List.of(),256,true,0));
            assertEquals(0,source.section(VoxyPredictionBridge.position(0,0,0,0),MAPPER)[8<<10|8<<5|8] & (0xfffffL<<27),
                    "A coarser template cannot override finer completed exact absence");
        }
    }

    @Test void sameFootprintTerrainUpgradeKeepsPublishedVegetation() {
        try (var source = new PredictionVoxySource()) {
            var preview = tile(0,0,0,16,2,4);
            var tree = new PredictionVoxySource.Box(8,4,8,9,12,9,Blocks.DIRT.defaultBlockState());
            var decorated = new PredictionVoxySource.Tile(preview.key(),0,0,32,16,2,preview.columns(),List.of(tree),320);
            source.put(decorated);
            source.put(tile(0,0,0,32,1,4).retainFeatures(decorated));
            assertEquals(3L<<27,source.section(VoxyPredictionBridge.position(0,0,0,0),MAPPER)[8<<10|8<<5|8],
                    "Replacing the terrain grid cannot delete the only available tree representation");
        }
    }

    @Test void partialPlacementSnapshotsAccumulateWithoutLruEvictionDeletingPublishedPlants() {
        var ground=tile(0,0,0,32,1,4);
        var a=new PredictionVoxySource.Box(8,4,8,9,12,9,Blocks.DIRT.defaultBlockState());
        var b=new PredictionVoxySource.Box(12,4,12,13,10,13,Blocks.STONE.defaultBlockState());
        var first=new PredictionVoxySource.Tile(ground.key(),0,0,32,32,1,ground.columns(),List.of(a),320);
        var next=new PredictionVoxySource.Tile(ground.key(),0,0,32,32,1,ground.columns(),List.of(b),320);
        var retained=next.retainFeatures(first);
        assertEquals(Set.of(a,b),new HashSet<>(retained.features()));
        assertFalse(retained.surfaceComplete());
        for(int i=0;i<20;i++)retained=(i%2==0?first:next).retainFeatures(retained);
        assertEquals(2,retained.features().size(),"Repeated partial publications must not duplicate retained boxes");
        var empty=new PredictionVoxySource.Tile(ground.key(),0,0,32,32,1,ground.columns(),List.of(),256,true,0);
        assertSame(empty,empty.retainFeatures(retained),"Completed empty still replaces all earlier partial results");
    }

    @Test void partialPlacementHandoffUsesFreshStateAndCityWithoutReorderingUnchangedPlants() {
        var ground=tile(0,0,0,32,1,4);
        var oldCity=new PredictionVoxySource.Box(1,4,1,4,12,4,Blocks.STONE.defaultBlockState());
        var city=new PredictionVoxySource.Box(2,4,2,5,12,5,Blocks.STONE.defaultBlockState());
        var a=new PredictionVoxySource.Box(8,4,8,9,12,9,Blocks.DIRT.defaultBlockState());
        var b=new PredictionVoxySource.Box(12,4,12,13,10,13,Blocks.STONE.defaultBlockState());
        var old=new PredictionVoxySource.Tile(ground.key(),0,0,32,32,1,ground.columns(),List.of(oldCity,a,b),320,false,1);
        var fresh=new PredictionVoxySource.Tile(ground.key(),0,0,32,32,1,ground.columns(),List.of(city,b,a),320,false,1);
        var retained=fresh.retainFeatures(old);
        assertEquals(List.of(city,a,b),retained.features(),"Source-map iteration order must not churn published geometry");
        var changed=new PredictionVoxySource.Box(8,4,8,9,12,9,Blocks.STONE.defaultBlockState());
        var next=new PredictionVoxySource.Tile(ground.key(),0,0,32,32,1,ground.columns(),List.of(changed),320);
        assertEquals(List.of(changed,b),next.retainFeatures(retained).features());
    }

    @Test void completedChildReplacesPreviewAndCompletedEmptyDoesNotRegrowParentTrees() {
        try (var source = new PredictionVoxySource()) {
            var parent = tile(0,0,1,32,2,4);
            var proxy = new PredictionVoxySource.Box(8,4,8,9,12,9,Blocks.STONE.defaultBlockState());
            source.put(new PredictionVoxySource.Tile(parent.key(),0,0,64,32,2,parent.columns(),List.of(proxy),320));
            var fine = tile(0,0,0,32,1,4);
            var exact = new PredictionVoxySource.Box(12,4,12,13,10,13,Blocks.DIRT.defaultBlockState());
            long pos = VoxyPredictionBridge.position(0,0,0,0);
            var completed = new PredictionVoxySource.Tile(fine.key(),0,0,32,32,1,fine.columns(),List.of(exact),320,true,0);
            source.put(completed);
            long[] data = source.section(pos,MAPPER);
            assertEquals(0,data[8<<10|8<<5|8] & (0xfffffL<<27),"The preview must leave when exact plants arrive");
            assertEquals(3L<<27,data[8<<10|12<<5|12]);
            var empty = new PredictionVoxySource.Tile(fine.key(),0,0,32,32,1,fine.columns(),List.of(),256,true,0);
            assertSame(empty,empty.retainFeatures(completed),"Completed empty is evidence, never a missing preview");
            source.put(empty);
            data=source.section(pos,MAPPER);
            assertEquals(0,data[8<<10|8<<5|8] & (0xfffffL<<27));
            assertEquals(0,data[8<<10|12<<5|12] & (0xfffffL<<27));
        }
    }

    @Test void completedParentVegetationSurvivesChildPreviewAndBuildingsUseCurrentTerrainOwner() {
        try (var source = new PredictionVoxySource()) {
            var parent = tile(0,0,1,32,2,4);
            var tree = new PredictionVoxySource.Box(8,4,8,9,12,9,Blocks.DIRT.defaultBlockState());
            var building = new PredictionVoxySource.Box(20,4,20,24,12,24,Blocks.STONE.defaultBlockState());
            var decorated = new PredictionVoxySource.Tile(parent.key(),0,0,64,32,2,parent.columns(),List.of(building,tree),384,true,1);
            source.put(decorated);
            var fine = tile(0,0,0,32,1,4);
            var proxy = new PredictionVoxySource.Box(8,4,8,9,12,9,Blocks.STONE.defaultBlockState());
            source.put(new PredictionVoxySource.Tile(fine.key(),0,0,32,32,1,fine.columns(),List.of(proxy),320));
            long[] data=source.section(VoxyPredictionBridge.position(0,0,0,0),MAPPER);
            assertEquals(3L<<27,data[8<<10|8<<5|8],"Complete tree beats a temporary simplified child");
            assertEquals(0,data[8<<10|20<<5|20] & (0xfffffL<<27),"City geometry follows the current ground owner");
            var retained=fine.retainFeatures(decorated);
            assertSame(fine,retained,"Feature handoff requires the same tile footprint");
        }
    }

    @Test void sameFootprintHandoffRetainsOnlyVegetationAndKeepsNewCityGeometry() {
        var old=tile(-1,-1,0,16,2,4);
        var city=new PredictionVoxySource.Box(1,4,1,5,12,5,Blocks.STONE.defaultBlockState());
        var tree=new PredictionVoxySource.Box(8,4,8,9,12,9,Blocks.DIRT.defaultBlockState());
        var previous=new PredictionVoxySource.Tile(old.key(),-32,-32,32,16,2,old.columns(),List.of(city,tree),384,true,1);
        var fresh=tile(-1,-1,0,32,1,4);
        var newCity=new PredictionVoxySource.Box(2,4,2,6,12,6,Blocks.STONE.defaultBlockState());
        fresh=new PredictionVoxySource.Tile(fresh.key(),-32,-32,32,32,1,fresh.columns(),List.of(newCity),320,false,1);
        var retained=fresh.retainFeatures(previous);
        assertEquals(List.of(newCity,tree),retained.features());
        assertTrue(retained.surfaceComplete()); assertEquals(256L+retained.columns().length*4L+retained.boxes().bytes()+retained.featureIndex().bytes(),retained.bytes());
        assertTrue(PredictionVoxelData.forVoxy(retained).voxyTile.surfaceComplete());
    }
    @Test void fineTemplateCoverageWithdrawsCoarseCrownsBeforeFallbackFinishes() {
        for(boolean coarseComplete:new boolean[]{false,true})try(var source=new PredictionVoxySource()) {
            var parent=tile(0,0,1,32,2,4);
            var coarse=new PredictionVoxySource.Box(8,4,8,16,16,16,Blocks.DIRT.defaultBlockState());
            var structure=new PredictionVoxySource.Box(20,4,20,21,8,21,Blocks.DIRT.defaultBlockState());
            source.put(new PredictionVoxySource.Tile(parent.key(),0,0,64,32,2,parent.columns(),
                    List.of(coarse,structure),320,coarseComplete,0,null,true,8,1));
            var child=tile(0,0,0,32,1,4);
            var fine=new PredictionVoxySource.Box(8,4,8,9,12,9,Blocks.STONE.defaultBlockState());
            source.put(new PredictionVoxySource.Tile(child.key(),0,0,32,32,1,child.columns(),
                    List.of(fine),320,false,0,null,true,1,1));
            var voxels=source.section(VoxyPredictionBridge.position(0,0,0,0),MAPPER);
            assertEquals(1L<<27,voxels[8<<10|8<<5|8]);
            assertEquals(0,voxels[8<<10|15<<5|15] & (0xfffffL<<27),"Fine template absence must clear the old huge crown");
            assertTrue(source.mapChunk(0,0).pixels()[8*16+8].runs().stream().anyMatch(run->run.state().is(Blocks.STONE)));
            if(coarseComplete)assertEquals(3L<<27,voxels[6<<10|20<<5|20],"Unknown fallback cannot erase a retained structure");
            source.put(new PredictionVoxySource.Tile(child.key(),0,0,32,32,1,child.columns(),List.of(),320,false,0,null,true,1,0));
            voxels=source.section(VoxyPredictionBridge.position(0,0,0,0),MAPPER);
            assertEquals(0,voxels[8<<10|8<<5|8] & (0xfffffL<<27),"An empty fine template stage still owns known template absence");
        }
    }

    @Test void coarsePredictionRemainsAvailableDuringPartialFineArrival() {
        try (var source = new PredictionVoxySource()) {
            source.put(tile(0,0,1,32,2,8));
            long pos = VoxyPredictionBridge.position(1,0,0,0);
            assertNotNull(source.section(pos,MAPPER));
            for (int z=0;z<2;z++) for(int x=0;x<2;x++) {
                source.put(tile(x,z,0,32,1,4));
                assertNotNull(source.section(pos,MAPPER));
            }
            assertEquals(3L<<27,source.section(pos,MAPPER)[0]);
            source.remove(new PredictionTileManager.PredictionTileKey(Level.OVERWORLD,0,0,0));
            assertEquals(1L<<27,source.section(pos,MAPPER)[0]);
        }
    }
    @Test void surfaceSummaryKeepsTheExteriorClosedAndFluidsSurvive() {
        var runs = new ArrayList<PredictionVoxySource.Run>();
        var sample = new ClientColumnSample(64,68,0,PredictionMaterialPalette.grassBlockIndex(),0,0,0,0,
                1,ClientColumnSample.FLAG_SURFACE_ONLY,0,PredictionMaterialPalette.dirtIndex(),
                PredictionMaterialPalette.stoneIndex(),ClientColumnSample.NO_SPAN,ClientColumnSample.NO_SPAN,
                ClientColumnSample.NO_SPAN,ClientColumnSample.NO_SPAN);
        PredictionVoxySource.terrain(runs,sample,4,-64);
        assertTrue(runs.stream().anyMatch(r -> r.bottom() == -64 && r.top() >= 60),
                "Unmeasured underground is the heightfield interior, not proven air under a floating shell");
        assertTrue(runs.stream().anyMatch(r -> r.state().is(Blocks.WATER) && r.bottom()==64 && r.top()==68));
    }
    @Test void explicitFloatingSpansAreNotExtendedToTheDimensionFloor() {
        var sample = new ClientColumnSample(100,100,0,PredictionMaterialPalette.grassBlockIndex(),0,0,0,0,
                0,ClientColumnSample.FLAG_SURFACE_ONLY,0,PredictionMaterialPalette.dirtIndex(),
                PredictionMaterialPalette.stoneIndex(),90,20,10,-64);
        var runs = new ArrayList<PredictionVoxySource.Run>();
        PredictionVoxySource.terrain(runs,sample,4,-64);
        assertTrue(runs.stream().noneMatch(r -> r.bottom()<10 || r.bottom()<90 && r.top()>20));
        assertTrue(runs.stream().anyMatch(r -> r.bottom()==90));
        assertTrue(runs.stream().anyMatch(r -> r.bottom()==10 && r.top()==20));
    }
    @Test void productionHeightfieldBuildHasNoInternalBottomFacesAtAnyVoxyLevel() {
        // Native surface/display records carry SURFACE_ONLY even when their height is accurate.
        int grid=10,step=32;
        var samples=new ClientColumnSample[grid*grid];
        for(int z=0;z<grid;z++) for(int x=0;x<grid;x++) {
            int top=80+x*4+z*4;
            samples[z*grid+x]=new ClientColumnSample(top,top,0,PredictionMaterialPalette.grassBlockIndex(),
                    0,0,0,0,0,ClientColumnSample.FLAG_SURFACE_ONLY|ClientColumnSample.FLAG_APPROXIMATE,
                    0,PredictionMaterialPalette.dirtIndex(),PredictionMaterialPalette.stoneIndex(),
                    ClientColumnSample.NO_SPAN,ClientColumnSample.NO_SPAN,ClientColumnSample.NO_SPAN,ClientColumnSample.NO_SPAN);
        }
        var profile=new dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile(
                net.minecraft.resources.ResourceLocation.tryParse("minecraft:overworld"),42,-64,384,"noise","minecraft:overworld",123);
        var key=new PredictionTileManager.PredictionTileKey(Level.OVERWORLD,-1,-1,2);
        try(var source=new PredictionVoxySource()) {
            var tile=PredictionVoxySource.build(key,samples,grid,step,new ClientTerrainSampler(42,profile),
                    PredictionVegetation.Tile.EMPTY,null);
            assertEquals(-256,tile.baseX()); assertEquals(256,tile.span());
            source.put(tile);
            for(int lod=0;lod<=4;lod++) {
                int size=32<<lod,voxel=1<<lod;
                int sx=Math.floorDiv(-128,size),sz=Math.floorDiv(-128,size);
                long[] lower=source.section(VoxyPredictionBridge.position(lod,sx,-1,sz),MAPPER);
                assertNotNull(lower);
                int xx=Math.floorMod(-128,size)/voxel,zz=Math.floorMod(-128,size)/voxel;
                assertNotEquals(0,lower[31<<10|zz<<5|xx]&(0xfffffL<<27),"Open heightfield underside at LOD "+lod);
                int top=samples[5*grid+5].surfaceY(); // x/z=-128 -> sample (5,5).
                int boundary=-Math.floorDiv(-top,voxel);
                int sy=Math.floorDiv(boundary,32),yy=Math.floorMod(boundary,32);
                long[] upper=source.section(VoxyPredictionBridge.position(lod,sx,sy,sz),MAPPER);
                assertEquals(0,upper[yy<<10|zz<<5|xx]&(0xfffffL<<27),"Height must stay within the native voxel rounding");
                long[] cap=source.section(VoxyPredictionBridge.position(lod,sx,Math.floorDiv(boundary-1,32),sz),MAPPER);
                assertNotEquals(0,cap[Math.floorMod(boundary-1,32)<<10|zz<<5|xx]&(0xfffffL<<27));
            }
        }
    }
    @Test void volumeKeepsCaveAirAndSeparatedSpans() {
        var sample = PredictionColumnVolume.ofRuns(new int[]{0,8,PredictionMaterialPalette.stoneIndex(),0,
                20,24,PredictionMaterialPalette.dirtIndex(),0}).asSample();
        var runs = new ArrayList<PredictionVoxySource.Run>();
        PredictionVoxySource.terrain(runs,sample,1,-64);
        assertEquals(2,runs.size());
        assertTrue(runs.stream().noneMatch(r -> r.bottom() < 20 && r.top() > 8));
    }
    @Test void changingMapperAndClosingWorldInvalidateAllMappedSnapshots() {
        var source = new PredictionVoxySource(); source.put(tile(0,0,0,32,1,4));
        long pos = VoxyPredictionBridge.position(0,0,0,0);
        assertEquals(3L<<27,source.section(pos,MAPPER)[0]);
        VoxyPredictionBridge.Mapper other = (s,b) -> 9L<<27;
        assertEquals(9L<<27,source.section(pos,other)[0]);
        source.close();
        assertNull(source.section(pos,MAPPER));
        source.put(tile(0,0,0,32,1,4));
        assertNull(source.section(pos,MAPPER),"Late old-world completion cannot republish");
    }
    @Test void coarseEndVoxelsKeepTheAirBetweenThinAndThickIslandLayers() {
        try (var source = new PredictionVoxySource()) {
            var key = new PredictionTileManager.PredictionTileKey(Level.END, 0, 0, 0);
            var column = new PredictionVoxySource.Column(List.of(
                    new PredictionVoxySource.Run(0, 1, Blocks.DIRT.defaultBlockState()),
                    new PredictionVoxySource.Run(8, 16, Blocks.DIRT.defaultBlockState())), "minecraft:the_end");
            var columns = new PredictionVoxySource.Column[32 * 32];
            Arrays.fill(columns, column);
            source.put(new PredictionVoxySource.Tile(key, 0, 0, 32, 32, 1, columns, List.of(), 256));
            long[] fine = source.section(VoxyPredictionBridge.position(0, 0, 0, 0), MAPPER);
            long[] coarse = source.section(VoxyPredictionBridge.position(3, 0, 0, 0), MAPPER);
            assertEquals(3L << 27, fine[0] & (0xfffffL << 27));
            assertEquals(0, coarse[0] & (0xfffffL << 27));
            assertEquals(3L << 27, coarse[1 << 10] & (0xfffffL << 27));
        }
    }
    @Test void featuresRetainTheirFootprintAndCoarseLodsKeepNarrowPeaks() {
        try(var source=new PredictionVoxySource()) {
            var base=tile(0,0,0,32,1,4);
            var columns=base.columns().clone();
            columns[0]=new PredictionVoxySource.Column(List.of(new PredictionVoxySource.Run(0,20,Blocks.DIRT.defaultBlockState())),"minecraft:plains");
            source.put(new PredictionVoxySource.Tile(base.key(),0,0,32,32,1,columns,
                    List.of(new PredictionVoxySource.Box(8,4,8,9,12,9,Blocks.DIRT.defaultBlockState())),256));
            long[] fine=source.section(VoxyPredictionBridge.position(0,0,0,0),MAPPER);
            assertEquals(3L<<27,fine[8<<10|8<<5|8]);
            assertEquals(0,fine[8<<10|8<<5|9] & (0xfffffL<<27));
            // The coarse voxel center misses (0,0), but reducing its complete footprint keeps the peak.
            assertEquals(3L<<27,source.section(VoxyPredictionBridge.position(2,0,0,0),MAPPER)[4<<10]);
        }
    }
    @Test void mappedSnapshotsAreLocallyInvalidatedAndReleaseTheirBudgetOnClose() {
        var budget=new PredictionMemoryBudget(64L*PredictionMemoryBudget.MIB,0,()->Long.MAX_VALUE,System::nanoTime,1);
        var source=new PredictionVoxySource(); source.budget(budget);
        source.put(tile(0,0,0,32,1,4)); source.put(tile(2,0,0,32,1,4));
        long first=VoxyPredictionBridge.position(0,0,0,0), distant=VoxyPredictionBridge.position(0,2,0,0);
        long[] one=source.section(first,MAPPER),two=source.section(distant,MAPPER);
        assertEquals(source.diagnostics().get("mappedBytes"),budget.usedBytes());
        assertTrue(budget.usedBytes()<4096,"Flat native sections retain compact voxel runs");
        source.put(tile(0,0,0,32,1,8));
        assertSame(two,source.section(distant,MAPPER)); assertNotSame(one,source.section(first,MAPPER));
        assertEquals(source.diagnostics().get("mappedBytes"),budget.usedBytes()); source.close(); assertEquals(0,budget.usedBytes());
    }
    @Test void rendererMappingReleasePreservesVoxelsAndCannotDiscardANewerRenderersCache() {
        var budget=new PredictionMemoryBudget(64L*PredictionMemoryBudget.MIB,0,()->Long.MAX_VALUE,System::nanoTime,1);
        var source=new PredictionVoxySource();source.budget(budget);
        var open=new java.util.concurrent.atomic.AtomicBoolean(true);
        VoxyPredictionBridge.Mapper old=new VoxyPredictionBridge.Mapper() {
            public boolean isOpen(){return open.get();}
            public long map(net.minecraft.world.level.block.state.BlockState s,String b){return 1L<<27;}
        };
        try(source) {
            source.put(tile(0,0,0,32,1,4));long pos=VoxyPredictionBridge.position(0,0,0,0);
            assertEquals(1L<<27,source.section(pos,old)[0]);assertTrue(budget.usedBytes()>0);
            open.set(false);source.releaseMapper(old);assertEquals(0,budget.usedBytes());
            assertNull(source.section(pos,old),"A stopped renderer cannot retain itself again through a late read");
            var fresh=source.section(pos,MAPPER);assertNotNull(fresh);assertEquals(3L<<27,fresh[0]);
            long bytes=budget.usedBytes();assertTrue(bytes>0);
            source.releaseMapper(old);
            assertSame(fresh,source.section(pos,MAPPER));assertEquals(bytes,budget.usedBytes());
        }
        assertEquals(0,budget.usedBytes());
    }
    @Test void rendererCloseDuringMappingCannotRetainOldWorldOrOverwriteReplacementMappings() throws Exception {
        var budget=new PredictionMemoryBudget(64L*PredictionMemoryBudget.MIB,0,()->Long.MAX_VALUE,System::nanoTime,1);
        try(var source=new PredictionVoxySource()) {
            source.budget(budget);source.put(tile(0,0,0,32,1,4));
            var open=new java.util.concurrent.atomic.AtomicBoolean(true);
            var entered=new java.util.concurrent.CountDownLatch(1);var resume=new java.util.concurrent.CountDownLatch(1);
            VoxyPredictionBridge.Mapper old=new VoxyPredictionBridge.Mapper() {
                public boolean isOpen(){return open.get();}
                public long map(net.minecraft.world.level.block.state.BlockState state,String biome) {
                    entered.countDown();
                    try{assertTrue(resume.await(5,java.util.concurrent.TimeUnit.SECONDS));}
                    catch(InterruptedException e){throw new AssertionError(e);}
                    return 1L<<27;
                }
            };
            var worker=java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                long pos=VoxyPredictionBridge.position(0,0,0,0);
                var pending=worker.submit(()->source.section(pos,old));assertTrue(entered.await(5,java.util.concurrent.TimeUnit.SECONDS));
                open.set(false);source.releaseMapper(old);
                var fresh=source.section(pos,MAPPER);long bytes=budget.usedBytes();assertTrue(bytes>0);
                resume.countDown();assertEquals(1L<<27,pending.get(5,java.util.concurrent.TimeUnit.SECONDS)[0]);
                assertSame(fresh,source.section(pos,MAPPER));assertEquals(bytes,budget.usedBytes());
                assertNull(source.section(pos,old));
            } finally {resume.countDown();worker.shutdownNow();}
        }
        assertEquals(0,budget.usedBytes());
    }
    @Test void aRepeatedSixHundredSectionTraversalRetainsCompactResultsBeyondTheOldCountLimit() {
        try(var source=new PredictionVoxySource()) {
            source.put(tile(0,0,9,1,32768,4));
            for(int pass=0;pass<2;pass++)for(int i=0;i<600;i++)
                assertNotNull(source.mappedSection(VoxyPredictionBridge.position(0,i%32,0,i/32),MAPPER));
            assertEquals(600L,source.diagnostics().get("sectionBuilds"));
            assertEquals(600L,source.diagnostics().get("cacheHits"));
            assertEquals(600,source.diagnostics().get("cachedSections"));
            assertTrue((long)source.diagnostics().get("mappedBytes")<1024*1024);
            System.out.println("600-section replay: "+source.diagnostics());
        }
    }
    @Test void parallelReadsShareOneBuildAndAnUnrelatedPublicationCannotRevokeIt() throws Exception {
        try (var source=new PredictionVoxySource()) {
            source.put(tile(0,0,0,32,1,4));
            var entered=new java.util.concurrent.CountDownLatch(1);var resume=new java.util.concurrent.CountDownLatch(1);
            var calls=new java.util.concurrent.atomic.AtomicInteger();
            VoxyPredictionBridge.Mapper mapper=(state,biome)->{
                if(calls.incrementAndGet()==1) {
                    entered.countDown();
                    try { assertTrue(resume.await(5,java.util.concurrent.TimeUnit.SECONDS)); }
                    catch(InterruptedException e){throw new AssertionError(e);}
                }
                return MAPPER.map(state,biome);
            };
            var workers=java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                long pos=VoxyPredictionBridge.position(0,0,0,0);
                var first=workers.submit(()->source.section(pos,mapper));
                assertTrue(entered.await(5,java.util.concurrent.TimeUnit.SECONDS));
                var second=workers.submit(()->source.section(pos,mapper));
                source.put(tile(4,0,0,32,1,8)); // Unrelated tile is published while this build is in progress.
                resume.countDown();
                long[] data=first.get(5,java.util.concurrent.TimeUnit.SECONDS);
                assertSame(data,second.get(5,java.util.concurrent.TimeUnit.SECONDS));
                assertSame(data,source.section(pos,mapper));
                assertEquals(1,calls.get(),"Identical state/biome pairs share mapping across columns");
                assertEquals(1L,source.diagnostics().get("sectionBuilds"));
            } finally {resume.countDown();workers.shutdownNow();}
        }
    }
    @Test void completedCachePressureKeepsAnInFlightSectionAvailableToConcurrentReaders() throws Exception {
        for (boolean bytePressure : new boolean[]{false, true}) {
            // Palette-coded stripes need more completed sections to exceed the byte budget.
            int sectionCount = bytePressure ? 8 : 4;
            int capacity = bytePressure ? 64 : 2;
            long cacheBytes = bytePressure ? 256L * 1024 : 128L * 1024 * 1024;
            try (var source = new PredictionVoxySource(capacity, cacheBytes)) {
                for (int x = 0; x < sectionCount; x++) {
                    var stripes = tile(x, 0, 0, 32, 1, 16);
                    var stone = new PredictionVoxySource.Column(List.of(
                            new PredictionVoxySource.Run(0, 16, Blocks.STONE.defaultBlockState())), "minecraft:plains");
                    for (int i = 1; i < stripes.columns().length; i += 2) stripes.columns()[i] = stone;
                    source.put(stripes);
                }
                var unit = java.util.concurrent.TimeUnit.SECONDS;
                var entered = new java.util.concurrent.CountDownLatch(1);
                var resume = new java.util.concurrent.CountDownLatch(1);
                var workers = java.util.concurrent.Executors.newFixedThreadPool(3);
                try {
                    long pos = VoxyPredictionBridge.position(0, 0, 0, 0);
                    long[] writable = new long[32768];
                    var owner = workers.submit(() -> source.copySection(pos, MAPPER, true, () -> {
                        entered.countDown();
                        try { assertTrue(resume.await(10, unit)); }
                        catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
                        return writable;
                    }));
                    assertTrue(entered.await(5, unit));
                    for (int x = 1; x < sectionCount; x++)
                        assertNotNull(source.mappedSection(VoxyPredictionBridge.position(0, x, 0, 0), MAPPER));
                    assertTrue((long) source.diagnostics().get("cacheEvictions") > 0);
                    var shared = workers.submit(() -> source.mappedSection(pos, MAPPER));
                    var plane = workers.submit(() -> source.face(pos, MAPPER, 0));
                    long deadline = System.nanoTime() + unit.toNanos(5);
                    while ((long) source.diagnostics().get("coalescedReads") == 0 && !shared.isDone()
                            && System.nanoTime() < deadline) Thread.sleep(1);
                    assertEquals(1L, source.diagnostics().get("coalescedReads"));
                    resume.countDown();
                    assertTrue(owner.get(5, unit));
                    var section = shared.get(5, unit);
                    assertArrayEquals(writable, section.array());
                    long[] expectedFace = new long[1024];
                    section.copyFace(0, expectedFace);
                    assertArrayEquals(expectedFace, plane.get(5, unit));
                    assertSame(section, source.mappedSection(pos, MAPPER));
                    assertEquals((long)sectionCount, source.diagnostics().get("sectionBuilds"));
                    assertEquals(0L, source.diagnostics().get("faceBuilds"));
                } finally {
                    resume.countDown();
                    workers.shutdownNow();
                }
            }
        }
    }
    @Test void relatedPublicationRevokesAnInFlightBuildWithoutPublishingOldVoxelsToTheCache() throws Exception {
        try(var source=new PredictionVoxySource()) {
            source.put(tile(0,0,0,32,1,4));
            var entered=new java.util.concurrent.CountDownLatch(1);var resume=new java.util.concurrent.CountDownLatch(1);
            var once=new java.util.concurrent.atomic.AtomicBoolean();
            VoxyPredictionBridge.Mapper mapper=(state,biome)->{
                if(once.compareAndSet(false,true)) {
                    entered.countDown();try {assertTrue(resume.await(5,java.util.concurrent.TimeUnit.SECONDS));}
                    catch(InterruptedException e){throw new AssertionError(e);}
                }return MAPPER.map(state,biome);
            };
            var worker=java.util.concurrent.Executors.newSingleThreadExecutor();
            try {
                long pos=VoxyPredictionBridge.position(0,0,0,0);
                var old=worker.submit(()->source.section(pos,mapper));assertTrue(entered.await(5,java.util.concurrent.TimeUnit.SECONDS));
                source.put(tile(0,0,0,32,1,8));resume.countDown();
                assertEquals(0,old.get(5,java.util.concurrent.TimeUnit.SECONDS)[6<<10]&(0xfffffL<<27));
                assertEquals(3L<<27,source.section(pos,mapper)[6<<10]);
            } finally {resume.countDown();worker.shutdownNow();}
        }
    }
    @Test void completedVegetationInvalidatesOnlyItsHeightAndRemovingAFineTileRestoresTallerParent() {
        try(var source=new PredictionVoxySource()) {
            var coarse=tile(0,0,1,32,2,80);source.put(coarse);
            var fine=tile(0,0,0,32,1,4);source.put(fine);
            long low=VoxyPredictionBridge.position(0,0,0,0),high=VoxyPredictionBridge.position(0,0,2,0);
            var ground=source.section(low,MAPPER);var knownAir=source.section(high,MAPPER);
            assertEquals(0,knownAir[0]&(0xfffffL<<27));
            var box=new PredictionVoxySource.Box(0,40,0,1,45,1,Blocks.OAK_LEAVES.defaultBlockState());
            source.put(new PredictionVoxySource.Tile(fine.key(),fine.baseX(),fine.baseZ(),fine.span(),fine.axis(),fine.step(),
                    fine.columns(),List.of(box),fine.bytes()+64,true,0));
            assertSame(ground,source.section(low,MAPPER),"A plant-only update above this section must retain its ground cache");
            source.remove(fine.key());
            assertEquals(1L<<27,source.section(high,MAPPER)[0],"Fine known air must not remain cached after revealing a taller parent");
        }
    }
    @Test void sectionsOutsideAllVerticalOccupancyUseSharedEmptyDataWithoutMappingOrRetention() {
        try(var source=new PredictionVoxySource()) {
            source.put(tile(0,0,0,32,1,4));
            var calls=new java.util.concurrent.atomic.AtomicInteger();
            VoxyPredictionBridge.Mapper mapper=(state,biome)->{calls.incrementAndGet();return MAPPER.map(state,biome);};
            var above=source.section(VoxyPredictionBridge.position(0,0,100,0),mapper);
            assertSame(above,source.section(VoxyPredictionBridge.position(0,0,-100,0),mapper));
            assertEquals(0,calls.get());assertEquals(0L,source.diagnostics().get("sectionBuilds"));
            assertTrue(Arrays.stream(above).allMatch(v->v==(15L<<56)));
        }
    }

    @Test void oneShotTraversalCannotEvictHotSectionsAndLocalInvalidationStillRevokesThem() {
        var budget=new PredictionMemoryBudget(64L*PredictionMemoryBudget.MIB,0,()->Long.MAX_VALUE,System::nanoTime,1);
        try(var source=new PredictionVoxySource(8)) {
            source.budget(budget);source.put(tile(0,0,9,1,32768,4));
            long hot=VoxyPredictionBridge.position(0,0,0,0);
            var original=source.mappedSection(hot,MAPPER);
            assertSame(original,source.mappedSection(hot,MAPPER));
            for(int x=1;x<=32;x++)assertNotNull(source.mappedSection(VoxyPredictionBridge.position(0,x,0,0),MAPPER));
            assertSame(original,source.mappedSection(hot,MAPPER),"A full cold scan must not evict a reused section");
            assertEquals(33L,source.diagnostics().get("sectionBuilds"));
            assertEquals(8,source.diagnostics().get("cachedSections"));
            assertEquals(source.diagnostics().get("mappedBytes"),budget.usedBytes());
            source.put(tile(0,0,0,32,1,8));
            assertNotSame(original,source.mappedSection(hot,MAPPER));
            assertEquals(3L<<27,source.section(hot,MAPPER)[6<<10]);
        }
        assertEquals(0,budget.usedBytes());
    }
    @Test void repeatedMaterialMappingKeepsBiomeIdentityAndFeatureStatesSeparate() {
        try(var source=new PredictionVoxySource()) {
            var base=tile(0,0,0,32,1,4);var cols=base.columns().clone();
            for(int x=0;x<32;x++)cols[x]=new PredictionVoxySource.Column(cols[x].runs(),"minecraft:desert");
            var feature=new PredictionVoxySource.Box(0,4,0,1,7,1,Blocks.OAK_LOG.defaultBlockState());
            source.put(new PredictionVoxySource.Tile(base.key(),0,0,32,32,1,cols,List.of(feature),512,true,0));
            var calls=new java.util.concurrent.atomic.AtomicInteger();
            var data=source.section(VoxyPredictionBridge.position(0,0,0,0),(state,biome)->{
                calls.incrementAndGet();return (state.is(Blocks.OAK_LOG)?3L:biome.equals("minecraft:desert")?2L:1L)<<27;
            });
            assertEquals(2L<<27,data[0]);assertEquals(1L<<27,data[1<<5]);assertEquals(3L<<27,data[4<<10]);
            assertEquals(3,calls.get(),"Mapping is once per distinct state and biome within one build");
        }
    }

    @Test void localCaveEvidenceCannotOpenCoarserCellsAndTrueInteriorRemainsOpen() {
        var base = new ClientColumnSample(72,72,0,PredictionMaterialPalette.grassBlockIndex(),0,0,0,0,
                0,ClientColumnSample.FLAG_SURFACE_ONLY,0,PredictionMaterialPalette.dirtIndex(),
                PredictionMaterialPalette.stoneIndex(),68,64,-64,-64);
        var volume = PredictionColumnVolume.ofRuns(new int[]{-64,64,PredictionMaterialPalette.stoneIndex(),0,
                68,72,PredictionMaterialPalette.stoneIndex(),0});
        var profiled = PredictionExteriorColumns.withProfile(base,volume,-64,1);
        for(int step:new int[]{1,2,4,8,16,32}) {
            var runs=new ArrayList<PredictionVoxySource.Run>();
            PredictionVoxySource.terrain(runs,profiled,step,-64);
            boolean filled=runs.stream().anyMatch(r->r.bottom()<=65 && r.top()>65);
            assertEquals(step>1,filled,"Only the measured footprint may retain local cave air, step="+step);
            assertTrue(runs.stream().anyMatch(r->r.state().is(Blocks.GRASS_BLOCK) && r.top()==72));
        }
        var broad = PredictionExteriorColumns.withProfile(base,volume,-64,4);
        for(int step:new int[]{1,2,4}) {
            var runs=new ArrayList<PredictionVoxySource.Run>();PredictionVoxySource.terrain(runs,broad,step,-64);
            assertFalse(runs.stream().anyMatch(r->r.bottom()<=65 && r.top()>65));
        }
        var runs=new ArrayList<PredictionVoxySource.Run>();
        PredictionVoxySource.terrain(runs,volume.asSample(),32,-64);
        assertFalse(runs.stream().anyMatch(r->r.bottom()<=65 && r.top()>65),"Full interior volumes retain genuine air at all LODs");
    }


    @Test void disjointColumnsNeverReachMaterialMapper() {
        try (var source = new PredictionVoxySource()) {
            var tile = ocean(1, 35);
            var above = new PredictionVoxySource.Column(List.of(
                    new PredictionVoxySource.Run(96, 110, Blocks.GOLD_BLOCK.defaultBlockState())), "minecraft:plains");
            for (int z = 0; z < 32; z++) tile.columns()[z * tile.axis() + 10] = above;
            source.put(tile);
            VoxyPredictionBridge.Mapper mapper = (state, biome) -> {
                assertFalse(state.is(Blocks.GOLD_BLOCK), "upper runs cannot contribute to this section");
                return SKY.map(state, biome);
            };
            long pos = VoxyPredictionBridge.position(0, 0, 0, 0);
            var cells = source.section(pos, mapper);
            assertNotNull(cells);
            assertNotEquals(cells[9], cells[10]);
            assertEquals(cells[9], cells[11]);
        }
    }

    @Test void alternatingSideAndFullFootprintsDoNotInheritPreviousOwners() {
        long pos = VoxyPredictionBridge.position(0, -1, 0, -1);
        for (int mode : new int[]{1, 0, 2, 0}) try (var source = new PredictionVoxySource()) {
            var base = tile(-1, -1, 0, 32, 1, 4);
            var box = new PredictionVoxySource.Box(0, 4, 0, 32, 7, 32, Blocks.STONE.defaultBlockState());
            source.put(mode == 0 ? base : new PredictionVoxySource.Tile(base.key(), -32, -32, 32, 32, 1,
                    base.columns(), List.of(box), 320, true, mode == 2 ? 1 : 0));
            long[][] planes = new long[6][];
            for (int face : new int[]{0, 2, 4, 3, 1, 5}) planes[face] = source.face(pos, SKY, face);
            long[] section = source.section(pos, SKY);
            assertEquals(mode == 0 ? 0L : 1L, (section[5 << 10] >>> 27) & 0xfffffL);
            for (int face = 0; face < 6; face++) for (int i = 0; i < 1024; i++)
                assertEquals(section[dev.xantha.vss.compat.VoxyFaceData.index(face, i)], planes[face][i]);
        }
    }
    private static PredictionVoxySource.Tile decorated(PredictionVoxySource.Tile t, int spacing, int height) {
        var tree = new PredictionVoxySource.Box(8,16,8,12,height,12,Blocks.DIRT.defaultBlockState());
        return new PredictionVoxySource.Tile(t.key(),t.baseX(),t.baseZ(),t.span(),t.axis(),t.step(),
                t.columns(),List.of(tree),256,true,0,null,true,spacing,1);
    }

    @Test void finerGroundCannotHideAnUpgradeToTheWinningTemplate() {
        long pos = VoxyPredictionBridge.position(3,0,0,0);
        var parent = tile(0,0,1,32,4,8);
        try (var source = new PredictionVoxySource(); var full = new PredictionVoxySource()) {
            source.put(decorated(parent,4,24));
            for (int z=0;z<2;z++) for (int x=0;x<2;x++) {
                var child = decorated(tile(x,z,0,32,2,8),16,24);
                source.put(child);
                full.put(child);
            }
            var old = source.section(pos,MAPPER);
            var upgraded = decorated(parent,4,32);
            source.put(upgraded);
            full.put(upgraded);
            assertEquals(1,source.diagnostics().get("patchBases"));
            var far = tile(3,0,0,32,2,8);
            source.put(far);
            full.put(far);
            var expected = full.section(pos,MAPPER);
            assertNotEquals(old[3*1024+33],expected[3*1024+33]);
            assertArrayEquals(expected,source.section(pos,MAPPER));
            assertEquals(1L,source.diagnostics().get("patchBuilds"));
        }
    }

    @Test void patchesRebuildRemovedAndAddedColumnsOnBothSidesOfZero() {
        for (int level=2; level<=4; level++) for (int sx : new int[]{-1,0}) {
            int step = 1 << level;
            long pos = VoxyPredictionBridge.position(level,sx,0,sx);
            var parent = tile(sx,sx,level,32,step,16);
            var ground = tile(sx*4,sx*4,0,16,step/2,8);
            var box = new PredictionVoxySource.Box(3,16,2,9,48,10,Blocks.DIRT.defaultBlockState());
            var house = new PredictionVoxySource.Tile(ground.key(),ground.baseX(),ground.baseZ(),ground.span(),
                    ground.axis(),ground.step(),ground.columns(),List.of(box),256,true,1);
            var adjacent = tile(sx*4+1,sx*4,0,16,step/2,24);
            try (var source = new PredictionVoxySource(); var full = new PredictionVoxySource()) {
                source.put(parent);
                full.put(parent);
                long[] original = source.section(pos,MAPPER).clone();
                source.put(house);
                source.put(adjacent);
                full.put(house);
                full.put(adjacent);
                long[] direct = new long[32768];
                Arrays.fill(direct,-1);
                assertTrue(source.copySection(pos,MAPPER,false,()->direct));
                assertArrayEquals(full.section(pos,MAPPER),direct);
                assertFalse(Arrays.equals(original,direct));
                source.remove(house.key());
                source.remove(adjacent.key());
                assertArrayEquals(original,source.section(pos,MAPPER));
                assertEquals(2L,source.diagnostics().get("patchBuilds"));
                assertEquals(256L,source.diagnostics().get("patchColumns"));
            }
        }
    }

    @Test void invalidatedBasesShareCapacityButCannotBeReadOrCrossMapperLifetimes() {
        var budget = new PredictionMemoryBudget(64L*PredictionMemoryBudget.MIB,0,()->Long.MAX_VALUE,System::nanoTime,1);
        try (var source = new PredictionVoxySource(2,256L*1024)) {
            source.budget(budget);
            for (int x=0; x<6; x++) {
                long pos = VoxyPredictionBridge.position(2,x,0,0);
                var ground = tile(x*2,0,0,16,4,16);
                source.put(ground);
                assertNotNull(source.section(pos,MAPPER));
                source.remove(ground.key());
                assertNull(source.section(pos,MAPPER));
                var stats = source.diagnostics();
                assertTrue((int)stats.get("patchBases") <= 2);
                assertEquals(0,stats.get("cachedSections"));
                assertEquals(stats.get("patchBytes"),budget.usedBytes());
                assertEquals(stats.get("mappedBytes"),budget.usedBytes(),"patches share the section cap");
                assertTrue(budget.usedBytes() > 0);
            }
            source.releaseMapper(MAPPER);
            assertEquals(0L,budget.usedBytes());
            assertEquals(0L,source.diagnostics().get("patchBytes"));
            source.put(tile(10,0,0,16,4,32));
            assertNotNull(source.section(VoxyPredictionBridge.position(2,5,0,0),MAPPER));
            assertEquals(0L,source.diagnostics().get("patchBuilds"));
        }
        assertEquals(0L,budget.usedBytes());
    }

    @Test void inputEvidenceRejectsReorderingOversizeAndMissingVersions() {
        var a = tile(0,0,0,16,4,8);
        var b = tile(1,0,0,16,4,8);
        var c = tile(3,3,0,16,4,8);
        var ids = Map.of(a.key(),1L,b.key(),2L,c.key(),3L);
        var before = PredictionSectionInputs.capture(List.of(a,b),ids,2,0,0,8);
        assertNotNull(before);
        assertNull(before.changes(PredictionSectionInputs.capture(List.of(b,a,c),ids,3,0,0,8)));
        assertNull(before.changes(PredictionSectionInputs.capture(List.of(b,c),ids,3,0,0,8)));
        assertNull(PredictionSectionInputs.capture(List.of(c),Map.of(),3,0,0,8));
        assertNull(PredictionSectionInputs.capture(Collections.nCopies(129,a),ids,3,0,0,8));
        assertNull(PredictionSectionInputs.capture(List.of(a),ids,3,0,0,2));
    }

    private static final VoxyPredictionBridge.Mapper PROJECTED = new VoxyPredictionBridge.Mapper() {
        @Override public boolean fullSkyFeatures() { return true; }
        @Override public long map(net.minecraft.world.level.block.state.BlockState state, String biome) {
            long sky = 15L << 56;
            if (state.isAir()) return sky;
            return SKY.map(state, biome) ^ (biome.equals("minecraft:ocean") ? 1L << 47 : 0L);
        }
    };
    private static final VoxyPredictionBridge.Mapper UNFOLDED = PROJECTED::map;

    private static PredictionVoxySource.Tile denseFeatures(int level, int n, int variant) {
        int step = 1 << level;
        var ground = tile(-1,-1,level,32,step,8);
        var boxes = new ArrayList<PredictionVoxySource.Box>();
        var states = List.of(Blocks.AIR, Blocks.DIRT, Blocks.WATER, Blocks.SEA_LANTERN, Blocks.STONE);
        var random = new Random(2046);
        for (int i=0; i<n; i++) {
            int x=random.nextInt(8*step), z=random.nextInt(8*step), y=random.nextInt(36);
            boxes.add(new PredictionVoxySource.Box(x,y,z,x+2,y+5,z+2,states.get(i%5).defaultBlockState()));
        }
        for (int i=0; i<ground.columns().length; i++) {
            ground.columns()[i] = new PredictionVoxySource.Column(List.of(
                    new PredictionVoxySource.Run(0,8,Blocks.STONE.defaultBlockState()),
                    new PredictionVoxySource.Run(8,25,Blocks.WATER.defaultBlockState())),
                    (i+variant)%2==0 ? "minecraft:ocean" : "minecraft:plains");
        }
        return new PredictionVoxySource.Tile(ground.key(),ground.baseX(),ground.baseZ(),ground.span(),32,step,
                ground.columns(),boxes,4096,true,n/4,null,true,step,n/2);
    }

    @Test void denseProjectionMatchesDirectAcrossLayersPatchesAndBiomeRemaps() {
        for (int level=2;level<=4;level++) {
            int step=1<<level;
            long pos=VoxyPredictionBridge.position(level,-1,0,-1);
            try (var source=new PredictionVoxySource(); var direct=new PredictionVoxySource()) {
                var parent=denseFeatures(level,1800,0);
                source.put(parent); direct.put(parent);
                for(int face=0;face<6;face++)assertArrayEquals(direct.face(pos,UNFOLDED,face),source.face(pos,PROJECTED,face));
                assertEquals(0L,source.diagnostics().get("projectionBuilds"));
                long[] expected=direct.section(pos,UNFOLDED);
                assertArrayEquals(expected,source.section(pos,PROJECTED));
                assertEquals(1L,source.diagnostics().get("projectionBuilds"));
                var child=tile(-4,-4,0,16,step/2,32);
                source.put(child);direct.put(child);
                assertArrayEquals(direct.section(pos,UNFOLDED),source.section(pos,PROJECTED));
                assertEquals(1L,source.diagnostics().get("patchBuilds"));
                assertEquals(1L,source.diagnostics().get("projectionHits"));
                source.remove(child.key());direct.remove(child.key());
                assertArrayEquals(expected,source.section(pos,PROJECTED));
                var remap=denseFeatures(level,1800,1);
                source.put(remap);direct.put(remap);
                long[] changed=direct.section(pos,UNFOLDED);
                assertFalse(Arrays.equals(expected,changed));
                assertArrayEquals(changed,source.section(pos,PROJECTED));
                assertEquals(1L,source.diagnostics().get("projectionBuilds"));
                assertEquals(0L,direct.diagnostics().get("projectionBuilds"));
            }
        }
    }

    @Test void denseProjectionRetiresOnGeometryChangeRemovalAndMapperRelease() {
        var budget=new PredictionMemoryBudget(64L*PredictionMemoryBudget.MIB,0,()->Long.MAX_VALUE,System::nanoTime,1);
        try (var source=new PredictionVoxySource()) {
            source.budget(budget);
            long pos=VoxyPredictionBridge.position(3,-1,0,-1);
            var dense=denseFeatures(3,512,0);
            source.put(dense);source.section(pos,PROJECTED);
            var stats=source.diagnostics();
            long bytes=(long)stats.get("projectionBytes");
            assertTrue(bytes>0);
            assertEquals(bytes+(long)stats.get("mappedBytes"),budget.usedBytes());
            source.put(denseFeatures(3,511,0));
            assertEquals(0L,source.diagnostics().get("projectionBytes"));
            source.section(pos,PROJECTED);
            assertEquals(1L,source.diagnostics().get("projectionBuilds"));
            source.put(dense);source.section(pos,PROJECTED);
            assertTrue((long)source.diagnostics().get("projectionBytes")>0);
            source.remove(dense.key());
            assertEquals(0L,source.diagnostics().get("projectionBytes"));
            source.put(dense);source.section(pos,PROJECTED);
            source.releaseMapper(PROJECTED);
            assertEquals(0L,budget.usedBytes());
            assertEquals(0L,source.diagnostics().get("projectionBytes"));
        }
    }

    @Test void varyingSkyAndFineStepsStayOnOrderedPath() {
        var varying = (VoxyPredictionBridge.Mapper)(state,biome) -> state.is(Blocks.DIRT) ? 3L<<56 : PROJECTED.map(state,biome);
        for(int level=0;level<=4;level++)try(var source=new PredictionVoxySource()) {
            source.put(denseFeatures(level,1200,0));
            long pos=VoxyPredictionBridge.position(level,-1,0,-1);
            assertNotNull(source.section(pos,level<2?PROJECTED:varying));
            assertEquals(0L,source.diagnostics().get("projectionBuilds"));
        }
    }

    @Test void partialProjectionNeverPoisonsFullFrameAndLargeSolidsFallBack() {
        var builder=new PredictionFeatureProjection.Builder();
        var tile=denseFeatures(3,1800,0);
        var hits=new it.unimi.dsi.fastutil.ints.IntArrayList();
        for(int i=0;i<tile.features().size();i++)hits.add(i);
        var all=builder.project(tile,hits,-256,0,-256,8,0,32,0,32);
        var partial=builder.project(tile,hits,-256,0,-256,8,2,5,3,6);
        assertTrue(partial.length>0 && partial.length<all.length);
        assertArrayEquals(Arrays.stream(all).filter(v->(v&31)>=2 && (v&31)<5 && (v>>5&31)>=3 && (v>>5&31)<6).toArray(),partial);
        var box=new PredictionVoxySource.Box(0,0,0,256,256,256,Blocks.STONE.defaultBlockState());
        var solid=new PredictionVoxySource.Tile(tile.key(),-256,-256,256,32,8,tile.columns(),Collections.nCopies(1800,box),4096,true,1800);
        assertNull(builder.project(solid,hits,-256,0,-256,8,0,32,0,32));
        assertArrayEquals(all,builder.project(tile,hits,-256,0,-256,8,0,32,0,32));
    }
}
