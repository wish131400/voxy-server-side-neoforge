package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.PositionUtil;
import java.util.List;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

class PredictionArrivalTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    private static void announce(int x, int z, long now) {
        ClientPredictionState.markRequested(Level.OVERWORLD, x, z);
        ClientPredictionState.noteIncomingColumn(Level.OVERWORLD, PositionUtil.packPosition(x,z), now);
    }

    @Test void partialOrExpiredOrCancelledDeliveryDoesNotDelayWork() {
        var dim = Level.OVERWORLD;
        try {
            for (int i=0; i<15; i++) announce(-4+i%4, -4+i/4, 0);
            ClientPredictionState.markRequested(dim,-1,-1);
            assertFalse(ClientPredictionState.arrivingFootprint(dim,-4,-4,0));
            announce(-1,-1,0);
            assertTrue(ClientPredictionState.arrivingFootprint(dim,-4,-4,1));
            assertFalse(ClientPredictionState.arrivingFootprint(Level.NETHER,-4,-4,1));
            for (int i=0; i<16; i++) ClientPredictionState.noteIncomingColumn(dim,
                    PositionUtil.packPosition(-4+i%4,-4+i/4), 400_000_000L);
            assertFalse(ClientPredictionState.arrivingFootprint(dim,-4,-4,450_000_000L));
            ClientPredictionState.releaseRequested(dim,-1,-1);
            assertFalse(ClientPredictionState.arrivingFootprint(dim,-4,-4,2));
        } finally {
            for (int i=0; i<16; i++) ClientPredictionState.releaseRequested(dim,-4+i%4,-4+i/4);
        }
    }

    @Test void onlySpeculativeRefinementWaitsAndStationaryViewRetries() {
        var view = new PredictionViewObservation().observe(new Matrix4f().perspective((float)Math.toRadians(70),1.7f,.1f,1024),
                new Matrix4f(),new Vec3(32,80,0),1080,false,true,System.nanoTime());
        var input = new PredictionVoxySource.DetailInput(32,0,VssLodLayout.of(1024,6,true,false),view.view(),
                Level.OVERWORLD,null,-64,320);
        var tile = PredictionVoxyViewDemand.build(input).stream().filter(k -> k.lod()==0).findFirst().orElseThrow();
        int x = tile.tileX()*4, z = tile.tileZ()*4;
        try (var source = new PredictionVoxySource(); var bare = new PredictionVoxySource()) {
            for (int i=0; i<16; i++) announce(x+i%4,z+i/4,0);
            bare.refreshDetails(input,0);
            assertEquals(0L,bare.diagnostics().get("arrivalDeferred"));
            var column = new PredictionVoxySource.Column(List.of(),"minecraft:plains");
            source.put(new PredictionVoxySource.Tile(tile,x*16,z*16,64,1,64,
                    new PredictionVoxySource.Column[]{column},List.of(),256));
            source.refreshDetails(input,0);
            assertEquals(1L,source.diagnostics().get("arrivalDeferred"));
            source.refreshDetails(input,500_000_000L);
            assertEquals(1L,source.diagnostics().get("arrivalResumed"));
        } finally {
            for (int i=0; i<16; i++) ClientPredictionState.releaseRequested(Level.OVERWORLD,x+i%4,z+i/4);
        }
    }
}
