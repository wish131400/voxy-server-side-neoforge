package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import dev.xantha.vss.config.PredictionDetail;
import java.util.*;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.junit.jupiter.api.*;

class PredictionVoxyViewDemandTest {

    @Test void wideGridLimitFollowsHeadroomAndLendsUnusedSlotsBack() {
        assertEquals(2, PredictionTileManager.wideGridLevel(false));
        assertEquals(3, PredictionTileManager.wideGridLevel(true));
        assertEquals(2, PredictionTileManager.wideGridLimit(8, 8, false, 0));
        assertEquals(4, PredictionTileManager.wideGridLimit(8, 8, true, 0));
        assertEquals(1, PredictionTileManager.wideGridLimit(8, 3, true, 1));
        assertEquals(1, PredictionTileManager.wideGridLimit(1, 8, false, 1));
        assertEquals(5, PredictionTileManager.wideGridLimit(8, 5, false, 500_000_000L));
        assertEquals(4, PredictionTileManager.wideGridLimit(4, 8, true, 800_000_000L));
    }

    @Test void wideGridReservationClosesExactlyOnce() {
        var active = new java.util.concurrent.atomic.AtomicInteger();
        var builds = new PredictionBuildLifecycle<>(new PredictionTileStates<Integer>(11, 1), active,
                new java.util.concurrent.atomic.AtomicInteger(), new java.util.concurrent.atomic.AtomicInteger(),
                new java.util.concurrent.atomic.AtomicInteger());
        var wide = builds.reserve(false, false, false, true);
        var near = builds.reserve(false, false, false);
        assertEquals(1, builds.wideGrids());
        wide.close();
        wide.close();
        assertEquals(0, builds.wideGrids());
        assertEquals(1, active.get());
        near.close();
        assertEquals(0, active.get());
    }

    @Test void settledExtraSplitsRespectFocusWithoutRemovingPeripheralCoverage() {
        var input = input(32,80,0,70,0,4096);
        var normal = PredictionVoxyViewDemand.build(input);
        var settled = new HashSet<>(PredictionVoxyViewDemand.build(input,true));
        int saved = 0, refined = 0;
        for (var k : normal) {
            if (k.lod() == 0) { assertTrue(settled.contains(k)); continue; }
            double pixels = input.view().projectedSize(k,input.layout(),input.minY(),input.maxY(),0);
            if (pixels <= input.layout().pixelThreshold() * .5) continue;
            if (!input.view().refinementFocus(k,input.layout(),input.minY(),input.maxY())) {
                assertTrue(settled.contains(k));
                saved++;
            } else if (!settled.contains(k)) refined++;
        }
        assertTrue(saved > 0 && refined > 0, saved + "/" + refined);
    }

    @Test void stationaryViewRequestsFinerVisibleTilesOnlyOnce() {
        var input = input(32,80,0,70,0,4096);
        var regular = PredictionVoxyViewDemand.build(input);
        var finer = PredictionVoxyViewDemand.build(input,true);
        assertTrue(finer.stream().anyMatch(k -> !regular.contains(k)));
        var merged = PredictionVoxyViewDemand.appendExtra(regular, finer);
        assertEquals(regular, merged.subList(0, regular.size()));
        assertEquals(merged.size(), new HashSet<>(merged).size());
        assertTrue(merged.containsAll(finer));
        try (var source = new PredictionVoxySource()) {
            source.refreshDetails(input,0);
            var before = source.detailRequests();
            assertEquals(128, before.size());
            source.refreshDetails(input,1_000_000_000L);
            assertEquals(1L,source.diagnostics().get("viewDemandBuilds"));
            source.refreshDetails(input,2_000_000_000L);
            assertEquals(2L,source.diagnostics().get("viewDemandBuilds"));
            assertEquals(before, source.detailRequests());
            assertEquals(merged.size() - before.size(), source.diagnostics().get("viewPrefetchRemaining"));
            var newFinerTargets = new HashSet<>(finer);
            newFinerTargets.removeAll(regular);
            assertTrue(admitUntil(source, input, 3_000_000_000L,
                    key -> newFinerTargets.contains(new PredictionTileManager.PredictionTileKey(
                            input.dimension(), key.x(), key.z(), key.lod()))));
            assertEquals(2L,source.diagnostics().get("viewDemandBuilds"));
        }
    }

    @Test void cameraCellMovementRefreshesDemandEvenBeforeTheProjectionIsReplaced() {
        var before=input(32,80,0,70,0,4096);
        var after=new PredictionVoxySource.DetailInput(256,0,before.layout(),before.view(),before.dimension(),null,-64,320);
        try(var source=new PredictionVoxySource()) {
            source.refreshDetails(before);source.refreshDetails(after);
            assertEquals(2L,source.diagnostics().get("viewDemandBuilds"));
        }
    }
    @BeforeAll static void bootstrap() {ClientTerrainSamplerTest.bootstrapMinecraft();}
    private static PredictionVoxySource.DetailInput input(double x,double y,double z,double fov,double yaw,int radius) {
        var projection=new Matrix4f().perspective((float)Math.toRadians(fov),1.7f,.1f,1024);
        var model=new Matrix4f().rotateY((float)Math.toRadians(yaw));
        if(y>320)model.rotateX((float)Math.atan2(y-64,radius-1));
        var observed=new PredictionViewObservation().observe(projection,model,new Vec3(x,y,z),1080,
                fov<20,true,System.nanoTime());
        return new PredictionVoxySource.DetailInput(x,z,VssLodLayout.of(radius,6,true,false),observed.view(),
                Level.OVERWORLD,null,-64,320);
    }
    @Test void zoomCreatesFinerTargetsWithoutAnyNativeRequestOrResidentTile() {
        var normal=input(32,80,0,70,0,4096);var zoom=input(32,80,0,5,0,4096);
        var regular=PredictionVoxyViewDemand.build(normal);var magnified=PredictionVoxyViewDemand.build(zoom);
        assertTrue(regular.stream().anyMatch(k->k.lod()>0));
        var target=new PredictionTileManager.PredictionTileKey(Level.OVERWORLD,0,-50,0);
        assertFalse(regular.contains(target));assertTrue(magnified.contains(target));
        try(var source=new PredictionVoxySource()) {
            var changes=source.refreshDetails(zoom);
            assertFalse(changes.empty());
            var detail = new PredictionVoxySource.Detail(0, -50, 0);
            assertTrue(admitUntil(source, zoom, System.nanoTime(), detail::equals),
                    "The view must eventually admit the target without a native request for it");
            assertEquals(1L,source.diagnostics().get("viewDemandBuilds"));
        }
    }
    private static boolean admitUntil(PredictionVoxySource source, PredictionVoxySource.DetailInput input,
            long now, java.util.function.Predicate<PredictionVoxySource.Detail> target) {
        var promoted = new HashSet<PredictionVoxySource.Detail>();
        while (true) {
            var admitted = source.detailRequests();
            assertTrue(((Number) source.diagnostics().get("viewPrefetchPending")).intValue() <= 128);
            if (admitted.stream().anyMatch(target)) return true;
            if (((Number) source.diagnostics().get("viewPrefetchRemaining")).intValue() == 0) return false;
            // Native demand for other tiles frees prefetch slots without requiring a terrain build.
            for (var key : admitted) if (promoted.add(key)) {
                source.requestMeshDetail(VoxyPredictionBridge.position(key.lod(), 2 * key.x(), 0, 2 * key.z()),
                        (x, z) -> false);
            }
            source.refreshDetails(input, now);
        }
    }

    @Test void edgeTargetsCoverTheWholeConfiguredHorizonAtAltitudeAndSignedCoordinates() {
        for(double x:new double[]{32,-3761})for(int radius:new int[]{1024,4096,65536}) {
            var input=input(x,1998,-2460,70,0,radius);
            var keys=PredictionVoxyViewDemand.build(input);
            assertFalse(keys.isEmpty());
            double z=input.z()-radius+1;
            assertTrue(keys.stream().anyMatch(k->{int span=input.layout().tileBlocks(k.lod());
                return x>=k.tileX()*(double)span && x<(k.tileX()+1D)*span
                        && z>=k.tileZ()*(double)span && z<(k.tileZ()+1D)*span;}));
            assertEquals(keys.size(),new HashSet<>(keys).size());
            assertTrue(keys.stream().allMatch(k->k.lod()<=4 && PredictionWorkOrder.distanceSquared(k,input.layout(),input.x(),input.z())
                    <=(double)radius*radius));
        }
    }
    @Test void disabledLoadingDoesNotConsumeObservationAndReenableCreatesDemand() {
        var input=input(-32,80,0,5,0,4096);
        try(var source=new PredictionVoxySource()) {
            source.detailLoading(false);assertTrue(source.refreshDetails(input).empty());
            assertTrue(source.detailRequests().isEmpty());
            source.detailLoading(true);assertFalse(source.refreshDetails(input).empty());
            assertFalse(source.detailRequests().isEmpty());
        }
    }
    @Test void smallTurnInsideZoomRefreshesDemandWhileOrdinaryHeadBobDoesNot() {
        var initial=input(32,80,0,5,0,4096);var turned=input(32,80,0,5,.5,4096);
        assertTrue(turned.view().changedFrom(initial.view()));
        assertFalse(input(32,80,0,70,.5,4096).view().changedFrom(input(32,80,0,70,0,4096).view()));
        try(var source=new PredictionVoxySource()) {
            source.refreshDetails(initial);var before=source.detailRequests();source.refreshDetails(turned);
            assertEquals(2L,source.diagnostics().get("viewDemandBuilds"));
            assertTrue(source.detailRequests().containsAll(before));
        }
    }

    @Test void cachedOrderingKeepsNearestFirstAndLodTieBreak() {
        var in = input(-32, 80, 0, 70, 15, 8192);
        for (boolean settled : new boolean[]{false, true}) {
            var keys = PredictionVoxyViewDemand.build(in, settled);
            assertFalse(keys.isEmpty());
            var sorted = keys.stream().sorted(Comparator.comparingDouble((PredictionTileManager.PredictionTileKey k) ->
                    PredictionWorkOrder.orderingDistance(k, in.layout(), in.x(), in.z(), in.focus()))
                    .thenComparingInt(PredictionTileManager.PredictionTileKey::lod)).toList();
            assertEquals(sorted, keys);
        }
    }

    private static PredictionVoxySource.DetailInput preset(PredictionDetail detail) {
        var base = input(32,80,0,70,0,8192);
        return new PredictionVoxySource.DetailInput(base.x(),base.z(),VssLodLayout.of(8192,detail,true,false),
                base.view(),base.dimension(),null,-64,320);
    }

    @Test void detailPresetsKeepProjectionAndReduceSpeculativeWork() {
        var low = preset(PredictionDetail.LOW);
        var normal = preset(PredictionDetail.NORMAL);
        var high = preset(PredictionDetail.HIGH);
        var coarse = PredictionVoxyViewDemand.build(low);
        var standard = PredictionVoxyViewDemand.build(normal);
        var fine = PredictionVoxyViewDemand.build(high);
        assertTrue(coarse.size() < standard.size() && standard.size() < fine.size(),
                coarse.size() + "/" + standard.size() + "/" + fine.size());
        assertEquals(VssLodLayout.of(8192,2,true,false),normal.layout());
        assertEquals(coarse,PredictionVoxyViewDemand.build(low,true));
        assertTrue(PredictionVoxyViewDemand.build(high,true).size() > fine.size());
        assertTrue(coarse.stream().anyMatch(key -> key.lod() == 0));
        for (var tile : coarse) {
            var layout = low.layout();
            double projected = low.view().projectedSize(tile,layout,low.minY(),low.maxY(),0);
            if (projected * 8 / layout.tileBlocks(tile.lod()) > 3)
                assertTrue(PredictionWorkOrder.surfaceTile(tile,layout));
        }
    }

    @Test void detailPresetsChangeWithoutMovingAndRetainNativeRequests() {
        var low = preset(PredictionDetail.LOW);
        var high = preset(PredictionDetail.HIGH);
        try (var source = new PredictionVoxySource()) {
            source.refreshDetails(high,0);
            source.refreshDetails(high,2_000_000_000L);
            var nativeKey = new PredictionVoxySource.Detail(0, -50, 0);
            source.requestMeshDetail(VoxyPredictionBridge.position(0,0,0,-100),(x,z) -> false);
            source.refreshDetails(low,3_000_000_000L);
            source.refreshDetails(low,30_000_000_000L);
            assertTrue(source.detailRequests().contains(nativeKey));
            assertEquals(3L,source.diagnostics().get("viewDemandBuilds"));
            assertEquals((long) PredictionVoxyViewDemand.build(low).size(),source.diagnostics().get("viewDemandTargets"));
            source.refreshDetails(high,31_000_000_000L);
            source.refreshDetails(high,34_000_000_000L);
            assertEquals(5L,source.diagnostics().get("viewDemandBuilds"));
        }
    }

    @Test void detailPresetsPreserveConfigAndFallbacks() {
        assertEquals(PredictionDetail.NORMAL,PredictionDetail.fromName(null));
        assertEquals(PredictionDetail.NORMAL,PredictionDetail.fromName("medium"));
        assertEquals(PredictionDetail.NORMAL,PredictionDetail.fromName("unknown"));
        assertEquals(PredictionDetail.LOW,PredictionDetail.fromName(" LOW "));
        assertEquals(2,PredictionDetail.maxOption("normal"));
        assertEquals(3,PredictionDetail.maxOption("extreme"));
        for (var detail : PredictionDetail.values()) {
            assertEquals(detail,PredictionDetail.fromName(detail.configName()));
            assertEquals(detail,PredictionDetail.option(detail.ordinal()));
        }
    }
}
