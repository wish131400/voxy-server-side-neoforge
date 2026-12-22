package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTile;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Detail;
import dev.xantha.vss.client.prediction.PredictionVoxySource.DetailInput;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PredictionVisualPrefetchTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    private static DetailInput input() {
        var projection = new Matrix4f().perspective((float)Math.toRadians(70), 1.7f, .1f, 1024);
        var observed = new PredictionViewObservation().observe(projection, new Matrix4f(),
                new Vec3(32, 80, 0), 1080, false, true, System.nanoTime());
        return new DetailInput(32, 0, VssLodLayout.of(4096, 6, true, false), observed.view(),
                Level.OVERWORLD, null, -64, 320);
    }

    // Completed residents remain in detailRequests(), so membership alone cannot prove readiness.
    private static PredictionVoxyDetailQueue queue(PredictionVoxySource source) throws ReflectiveOperationException {
        var field = PredictionVoxySource.class.getDeclaredField("details");
        field.setAccessible(true);
        return (PredictionVoxyDetailQueue)field.get(source);
    }

    private static PredictionTileKey tileKey(Detail key) {
        return new PredictionTileKey(Level.OVERWORLD, key.x(), key.z(), key.lod());
    }

    private static void publishCoarse(PredictionVoxySource source, PredictionTileKey key) {
        int span = 64 << key.lod();
        var column = new PredictionVoxySource.Column(List.of(new PredictionVoxySource.Run(0, 64,
                Blocks.STONE.defaultBlockState())), "minecraft:plains");
        var columns = new PredictionVoxySource.Column[64];
        Arrays.fill(columns, column);
        source.put(new PredictionVoxySource.Tile(key, key.tileX() * span, key.tileZ() * span,
                span, 8, span / 8, columns, List.of(), 256));
    }

    @Test void optionalChildrenStopAtPublishedParentButResumeForZoomOrCoast() throws Exception {
        var residents = new HashMap<PredictionTileKey, PredictionTile>();
        var input = input();
        var key = new PredictionTileKey(Level.OVERWORLD,0,-26,1);
        if (PredictionVisualQuality.control(key)) key = new PredictionTileKey(Level.OVERWORLD,1,-26,1);
        var child = new PredictionTileKey(Level.OVERWORLD,key.tileX()*2+1,-51,0);
        var parent = PredictionParentLodTest.tile(key,1,64);
        residents.put(key,parent);
        parent.data().visualEvidence = new PredictionRelief(0,false,16,true);
        var check = PredictionVoxySource.class.getDeclaredMethod("parentMeetsView",DetailInput.class,PredictionTileKey.class);
        check.setAccessible(true);
        try (var source = new PredictionVoxySource(residents)) {
            assertEquals(false,check.invoke(source,input,child));
            publishCoarse(source,key);
            assertEquals(true,check.invoke(source,input,child));
            var zoom = new PredictionViewObservation().observe(new Matrix4f().perspective((float)Math.toRadians(15),1.7f,.1f,1024),
                    new Matrix4f(),new Vec3(32,80,0),1080,true,true,System.nanoTime());
            assertEquals(false,check.invoke(source,new DetailInput(32,0,input.layout(),zoom.view(),Level.OVERWORLD,null,-64,320),child));
            parent.data().visualEvidence = new PredictionRelief(1,false,16,true,true);
            assertEquals(false,check.invoke(source,input,child));
        }
    }

    @Test void visualCompletionRefillsOneSlotAndNativeSubdivisionCanReopenIt() throws Exception {
        var residents = new HashMap<PredictionTileKey, PredictionTile>();
        var input = input();
        try (var source = new PredictionVoxySource(residents)) {
            source.refreshDetails(input, 0L);
            var queue = queue(source);
            var key = source.detailRequests().stream().filter(k -> k.lod() < 4).findFirst().orElseThrow();
            var tile = tileKey(key);
            var resident = PredictionParentLodTest.tile(tile, 1, 64);
            residents.put(tile, resident);
            int remaining = (int)source.diagnostics().get("viewPrefetchRemaining");
            assertTrue(remaining > 0);
            assertEquals(128, source.diagnostics().get("viewPrefetchPending"));

            resident.data().visualHeld = true;
            source.refreshDetails(input, 1L);
            assertTrue(queue.waitingFor(key), "Resident without published coverage must keep waiting");
            publishCoarse(source, tile);
            resident.data().visualHeld = false;
            source.refreshDetails(input, 2L);
            assertTrue(queue.waitingFor(key), "Coarse publication alone is not visual completion");
            assertEquals(remaining, source.diagnostics().get("viewPrefetchRemaining"));

            resident.data().visualHeld = true;
            source.refreshDetails(input, 3L);
            assertFalse(queue.waitingFor(key));
            assertTrue(source.detailRequests().contains(key));
            assertEquals(128, source.diagnostics().get("viewPrefetchPending"));
            assertEquals(remaining - 1, source.diagnostics().get("viewPrefetchRemaining"));

            long position = VoxyPredictionBridge.position(key.lod() + 1, key.x(), 0, key.z());
            assertFalse(source.requestDetail(position, (x, z) -> false));
            source.refreshDetails(input, 4L);
            assertTrue(queue.waitingFor(key), "Native spacing still requires refinement");
            assertEquals(remaining - 1, source.diagnostics().get("viewPrefetchRemaining"));
        }
    }

    @Test void nativeMeshPromotionBeforeRefillSurvivesVisualHold() throws Exception {
        var residents = new HashMap<PredictionTileKey, PredictionTile>();
        var input = input();
        try (var source = new PredictionVoxySource(residents)) {
            source.refreshDetails(input, 0L);
            var key = source.detailRequests().iterator().next();
            var tile = tileKey(key);
            var resident = PredictionParentLodTest.tile(tile, 1, 64);
            resident.data().visualHeld = true;
            residents.put(tile, resident);
            publishCoarse(source, tile);
            source.requestMeshDetail(VoxyPredictionBridge.position(key.lod(), 2 * key.x(), 0, 2 * key.z()),
                    (x, z) -> false);
            assertEquals(127, source.diagnostics().get("viewPrefetchPending"));
            source.refreshDetails(input, 1L);
            assertEquals(128, source.diagnostics().get("viewPrefetchPending"));
            assertTrue(queue(source).waitingFor(key));
            assertTrue(source.refreshDemand(input).rendererDemand().containsKey(key));
        }
    }
}
