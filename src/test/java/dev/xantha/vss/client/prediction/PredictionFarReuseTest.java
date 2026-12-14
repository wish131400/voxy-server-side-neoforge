package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.junit.jupiter.api.*;

class PredictionFarReuseTest {
    @Test void exactLeadOnlyForSmallIncomingTilesDuringSteadyFlight() {
        var flight = new PredictionFlightCoverage();
        long now = 1_000_000_000L;
        flight.move(0,0,now-100_000_000L);
        flight.move(40,0,now-50_000_000L);
        flight.move(40,0,now);
        assertTrue(flight.approaching(0,0,1536,-64,128,1024,now));
        assertFalse(flight.approaching(0,0,-1664,-64,128,1024,now));
        assertFalse(flight.approaching(0,0,1536,-64,256,1024,now));
        assertFalse(flight.approaching(0,0,1536,-64,128,1024,now+300_000_000L));
        flight.move(0,40,now+50_000_000L);
        assertFalse(flight.approaching(0,0,1536,-64,128,1024,now+50_000_000L));
        flight.move(0,40,now+100_000_000L);
        assertTrue(flight.approaching(0,0,-64,1536,128,1024,now+100_000_000L));
        flight.move(0,0,now+150_000_000L);
        assertFalse(flight.approaching(0,0,-64,1536,128,1024,now+150_000_000L));
    }
    @BeforeAll static void bootstrap(){TerrainPredictionFixtures.bootstrap();}
    @Test void javaPlanWrapsSurfaceOnceAndKeepsOriginalGeneratorStages() {
        var profile=new DimensionProfile(Level.OVERWORLD.location(),42,-64,384,"noise","overworld",1);
        var source=new ClientTerrainSampler(42,profile);
        var generator=new com.google.gson.JsonObject();
        var plan=new PredictionExecutionPlan(false,true,"custom surface");
        try(var wrapped=plan.javaSampler(source,generator)) {
            assertInstanceOf(PredictionSurfaceTerrainSampler.class,wrapped);
            assertSame(wrapped,plan.javaSampler(wrapped,generator));
            generator.addProperty("vss_original_stages",true);
            assertSame(source,plan.javaSampler(source,generator));
        }
    }
    @Test void surfaceWrapperPreservesFarCapabilityWithoutChangingVolumeRequirements() {
        var profile=new DimensionProfile(Level.OVERWORLD.location(),42,-64,384,"noise","overworld",1);
        try(var wrapper=new PredictionSurfaceTerrainSampler(new ClientTerrainSampler(42,profile){
            @Override boolean supportsFarDecorations(){return true;}
        })) {
            assertTrue(wrapper.interiorTerrain());assertTrue(PredictionFarDecorations.supported(wrapper));
        }
        try(var wrapper=new PredictionSurfaceTerrainSampler(new ClientTerrainSampler(42,profile))) {
            assertFalse(PredictionFarDecorations.supported(wrapper));
        }
    }
    @Test void candidateChoicesSurviveLodChangesAndCapturesAreCheckedAfterCacheLookup() {
        var sampler=mock(ClientTerrainSampler.class);var calls=new AtomicInteger();
        var placed=new MappedRegistry<PlacedFeature>(Registries.PLACED_FEATURE,com.mojang.serialization.Lifecycle.stable());
        when(sampler.decorationContext()).thenReturn(sampler);
        when(sampler.profile()).thenReturn(new DimensionProfile(Level.OVERWORLD.location(),42,-64,384,"noise","overworld",1));
        when(sampler.decorationAccess()).thenReturn(new RegistryAccess.ImmutableRegistryAccess(List.of(placed.freeze())));
        when(sampler.cacheBiomes()).thenReturn(List.of("minecraft:plains"));
        when(sampler.sampleDisplay(anyInt(),anyInt())).thenAnswer(call->{calls.incrementAndGet();return PredictionVoxelFixtures.sample(64);});
        var model=new PredictionFarDecoration(sampler,false,8);
        model.initialize(()->true);
        var tree=new PredictionFarDecoration.Template(List.of(new PredictionFarDecoration.Span(0,0,0,8,Blocks.OAK_LOG.defaultBlockState())),8,true,Set.of());
        model.biomeRules.put(0,List.of(new PredictionFarDecoration.Rule(123,9,List.of(new PredictionFarDecoration.Choice(null,9,List.of(tree))),true)));
        var coarse=model.session();var a=coarse.generate(-64,-64,64,4,true);int initial=calls.get();
        assertTrue(initial>0);assertFalse(a.anchors().isEmpty());
        var fine=model.session();var b=fine.generate(-64,-64,64,1,true);
        assertEquals(a.anchors(),b.anchors());assertEquals(initial,calls.get(),"LOD changes must reuse choices and ground");
        try(var ignored=fine.enter(()->true,key->true,null)) {
            assertTrue(fine.generate(-64,-64,64,1,true).boxes().isEmpty());
        }
        assertEquals(a.anchors(),model.session().generate(-64,-64,64,4,true).anchors());
        assertTrue(model.selections.statistics().get("hits")>0);
        assertTrue(model.selections.statistics().get("bytes")<=8L<<20);
    }
    @Test void projectedChunksMatchOriginalVotesAcrossLodsCapturesAndGroundChanges() {
        FarVanillaTags.bootstrap();
        var sampler = mock(ClientTerrainSampler.class);
        var profile = new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, "noise", "overworld", 1);
        when(sampler.profile()).thenReturn(profile);
        when(sampler.decorationContext()).thenReturn(sampler);
        when(sampler.cacheBiomes()).thenReturn(List.of("minecraft:plains"));
        when(sampler.sampleDisplay(anyInt(), anyInt())).thenReturn(PredictionVoxelFixtures.sample(-3));
        var model = new PredictionFarDecoration(sampler, false, 8);
        var spans = new ArrayList<PredictionFarDecoration.Span>();
        var random = new Random(42);
        for (int i = 0; i < 36; i++) {
            int x = random.nextInt(13) - 6, z = random.nextInt(13) - 6;
            int bottom = random.nextInt(5);
            spans.add(new PredictionFarDecoration.Span(x, z, bottom, bottom + 1 + random.nextInt(6),
                    Blocks.OAK_LEAVES.defaultBlockState()));
            spans.add(new PredictionFarDecoration.Span(x, z, bottom, bottom + 4, Blocks.BIRCH_LEAVES.defaultBlockState()));
        }
        // Leaf-first overlap must retain the otherwise occluded non-leaf evidence.
        spans.add(new PredictionFarDecoration.Span(0, 0, 0, 7, Blocks.OAK_LEAVES.defaultBlockState()));
        spans.add(new PredictionFarDecoration.Span(0, 0, 0, 7, Blocks.OAK_LOG.defaultBlockState()));
        var tree = new PredictionFarDecoration.Template(List.copyOf(spans), 10, true, Set.of());
        var tiny = new PredictionFarDecoration.Template(List.of(new PredictionFarDecoration.Span(0,0,0,1,
                Blocks.FERN.defaultBlockState())), 1, false, Set.of());
        model.biomeRules.put(0, List.of(
                new PredictionFarDecoration.Rule(12, 9, List.of(new PredictionFarDecoration.Choice(null,9,List.of(tree))),true),
                new PredictionFarDecoration.Rule(34, 11, List.of(new PredictionFarDecoration.Choice(null,11,List.of(tiny))),false)));
        var full = new PredictionDecorationRange(true, 1024, -32, -32);
        var narrow = new PredictionDecorationRange(true, 18, -59, -59);
        java.util.function.LongPredicate captured = key -> key == ((long)-3 << 32 | (-4 & 0xffffffffL));
        for (var range : List.of(full, narrow)) {
            try (var window = range.enter()) {
                for (int step : new int[]{8,4,16,2,1,4}) {
                    var base = PredictionVoxelFixtures.flat(new PredictionTileManager.PredictionTileKey(
                            Level.OVERWORLD, -1,-1,0), 64/step, step, -4).voxyTile;
                    assertProjection(model, -64, -64, 64, step, base, key -> false);
                    assertProjection(model, -64, -64, 64, step, base, captured);
                }
            }
        }
        assertTrue((long)model.projections.statistics().get("firstVisitBypasses") > 0);
        assertTrue(projectionCounter(model,"templateStencils","loads") > 0);
        assertTrue(projectionCounter(model,"templateStencils","hits") > 0);
        var before = model.projections.statistics().toString();
        long resolvedHits = projectionCounter(model, "resolvedChunks", "hits");
        long reducedHits = projectionCounter(model, "lodReductions", "hits");
        assertProjection(model, -64, -64, 64, 8, null, key -> false);
        assertProjection(model, -64, -64, 64, 4, null, key -> false);
        assertProjection(model, -64, -64, 64, 8, null, key -> false);
        // First visit bypasses the cache; the first retained 8-block reduction is reused on the next visit.
        assertProjection(model, -64, -64, 64, 8, null, key -> false);
        assertTrue(projectionCounter(model, "resolvedChunks", "hits") > resolvedHits, before);
        assertTrue(projectionCounter(model, "lodReductions", "hits") > reducedHits, before);
        var changedGround = PredictionVoxelFixtures.flat(new PredictionTileManager.PredictionTileKey(
                Level.OVERWORLD,-1,-1,0),8,8,-9).voxyTile;
        assertProjection(model,-64,-64,64,8,changedGround,key->false);
        // A smaller child and a larger parent share the same cache of world-chunk projections.
        assertProjection(model,-128,-128,128,8,null,key->false);
        assertProjection(model,-64,-64,64,4,null,key->false);
        for (String layer : List.of("templateGeometry", "templateStencils", "resolvedChunks", "lodReductions"))
            assertTrue(projectionCounter(model,layer,"bytes") <= 8L << 20);
    }

    private static long projectionCounter(PredictionFarDecoration model, String layer, String counter) {
        return (long)((Map<?,?>)model.projections.statistics().get(layer)).get(counter);
    }

    private static void assertProjection(PredictionFarDecoration model,int x,int z,int span,int step,
            PredictionVoxySource.Tile ground,java.util.function.LongPredicate captured) {
        var old = model.session();
        var next = model.session();
        PredictionFarDecoration.Result expected, actual;
        try (var ignored = old.enter(() -> true,captured,ground)) {
            expected = old.generate(x,z,span,step,true,false);
        }
        try (var ignored = next.enter(() -> true,captured,ground)) {
            actual = next.generate(x,z,span,step,true);
        }
        assertEquals(expected.anchors(),actual.anchors());
        assertEquals(expected.boxes(),actual.boxes(),"step=" + step + ", span=" + span);
        assertEquals(old.emitted,next.emitted);
    }

    @Test void intervalVotesMatchFineVoxelUnionAcrossWordBoundariesAndOverlappingStates() {
        var random=new Random(42);var states=List.of(Blocks.OAK_LEAVES.defaultBlockState(),Blocks.OAK_LOG.defaultBlockState());
        for(var state:states)if(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY.getId(state)<0)
            net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY.add(state);
        assertNotEquals(net.minecraft.world.level.block.Block.getId(states.get(0)),
                net.minecraft.world.level.block.Block.getId(states.get(1)));
        for(int step:new int[]{1,2,3,4,8,16}) {
            var votes=new PredictionFarDecoration.Votes(step);int[] occupied=new int[step*step*step];Arrays.fill(occupied,-1);
            for(int i=0;i<500;i++) {
                int x=random.nextInt(step),z=random.nextInt(step),a=random.nextInt(step),b=a+1+random.nextInt(step-a),state=random.nextInt(2);
                votes.add(states.get(state),x,z,a,b);
                for(int y=a;y<b;y++){int bit=(z*step+x)*step+y;if(occupied[bit]<0)occupied[bit]=state;}
            }
            int[] counts=new int[2];for(int v:occupied)if(v>=0)counts[v]++;
            for(int i=0;i<2;i++)assertEquals(counts[i],votes.weightOf(net.minecraft.world.level.block.Block.getId(states.get(i))));
        }
    }
}
