package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import java.util.Map;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.junit.jupiter.api.*;

class PredictionZoomFocusTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    private static PredictionViewObservation.Snapshot view(double fov, int height, boolean vanilla) {
        return new PredictionViewObservation().observe(
                new Matrix4f().perspective((float)Math.toRadians(fov), 1.6f, .1f, 8192),
                new Matrix4f(), new Vec3(32, 177, 0), height, vanilla, true, 100,
                VssLodProjection.unscopedScale(70, height));
    }

    @Test void projectionZoomIsIndependentOfRenderResolutionAndSmallFovChanges() {
        for (int h : new int[]{360, 1080, 2160}) {
            assertFalse(view(70,h,false).zoomed());
            assertFalse(view(55,h,false).zoomed());
            assertTrue(view(20,h,false).zoomed());
            assertTrue(view(70,h,true).zoomed());
        }
        assertTrue(PredictionZoomFocus.magnified(1600,1000,true));
        assertFalse(PredictionZoomFocus.magnified(1600,1000,false));
    }

    @Test void visibleResidentCliffBecomesNativeDemandAndReleaseDropsOnlyTheFocus() throws Exception {
        var layout = VssLodLayout.of(4096, 6, false, false);
        var shape = PredictionCoverageWorkTest.tile(0, -8, 3, layout);
        int[] heights = new int[65*65];
        java.util.Arrays.fill(heights, 220);
        var sample = new ClientColumnSample(220, 220, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0,
                ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN);
        var samples = new ClientColumnSample[65*65];
        java.util.Arrays.fill(samples, sample);
        var cliff = new PredictionTileManager.PredictionTile(shape.key(), heights, heights, samples,
                shape.data(), new PredictionDepthBound(220,220), 0, 1, 64, 8);
        var snapshot = new PredictionTileManager.RenderSnapshot(Level.OVERWORLD, layout, Map.of(cliff.key(),cliff), Map.of());
        for (boolean vanilla : new boolean[]{true,false}) {
            var frame = view(20,360,vanilla);
            var tracker = new PredictionZoomFocus();
            assertNull(tracker.update(frame,vanilla,false,100,() -> fail("disabled")));
            assertNull(tracker.update(frame,vanilla,true,100,() -> snapshot));
            VssLodFocus focus = null;
            for (int i=0; i<500 && focus==null; i++) {
                Thread.sleep(2);
                focus = tracker.update(frame,vanilla,true,101,() -> fail("duplicate scan"));
            }
            assertNotNull(focus);
            assertEquals(-3584,focus.z(),3);
            assertTrue(focus.radius() <= 96);
            var ordinary = new PredictionVoxySource.DetailInput(32,0,layout,frame.view(),Level.OVERWORLD,null,-64,320);
            var scoped = new PredictionVoxySource.DetailInput(32,0,layout,frame.view(),Level.OVERWORLD,focus,-64,320);
            var hit = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD,0,-57,0);
            var before = PredictionVoxyViewDemand.build(ordinary);
            var after = PredictionVoxyViewDemand.build(scoped);
            assertFalse(before.contains(hit));
            assertTrue(after.contains(hit));
            assertEquals(hit, after.get(0), "near visible work must not displace the distant crosshair");
            assertEquals(-2, PredictionVoxyViewDemand.zoomRank(hit,layout,focus));
            assertEquals(0, PredictionVoxyViewDemand.zoomRank(hit,layout,null));
            assertEquals(0, PredictionVoxyViewDemand.zoomRank(hit,layout,new VssLodFocus(1000,1000,64)));
            assertTrue(after.stream().anyMatch(k -> k.lod()>0));
            assertNull(tracker.update(view(70,360,false),false,true,102,() -> fail("released")));
            assertSame(cliff,snapshot.tiles().get(cliff.key()));
            assertNull(tracker.update(frame,vanilla,true,2_000_000_100L,() -> fail("stale")));
        }
    }
}
