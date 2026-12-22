package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.PositionUtil;
import dev.xantha.vss.networking.payloads.TerrainRegionC2SPayload;
import dev.xantha.vss.networking.payloads.TerrainRegionS2CPayload;
import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload.Point;
import java.util.ArrayList;
import java.util.Collections;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;

class PredictionRegionTest {
    final ResourceLocation dim = ResourceLocation.parse("minecraft:overworld");
    final ArrayList<TerrainRegionC2SPayload> sent = new ArrayList<>();
    final Point point = new Point(0, 60, 63, 1, null, ResourceLocation.parse("minecraft:plains"));
    @AfterEach void reset() { PredictionTerrainHints.clear(); }
    PredictionTerrainHints.GridTicket request() {
        PredictionTerrainHints.tick(dim, 0, 0, 128, 1, p -> fail());
        PredictionTerrainHints.tickRegions(true, 1, sent::add);
        var ticket = PredictionTerrainHints.anticipateGrid(dim, 512, 512, 8, 8, 2);
        assertNotNull(ticket);
        PredictionTerrainHints.tickRegions(true, 3, sent::add);
        PredictionTerrainHints.tick(dim, 0, 0, 128, 4, p -> fail());
        assertTrue(ticket.outstanding(4));
        return ticket;
    }
    @Test void distinguishAckTimeoutFromMissingResultAndEarlyRelease() {
        PredictionTerrainHints.clear();
        var t = request();
        PredictionTerrainHints.tickRegions(true, t.deadline, sent::add);
        t = request();
        PredictionTerrainHints.acceptRegion(TerrainRegionS2CPayload.ack(sent.get(2).id(), true), 10);
        PredictionTerrainHints.tickRegions(true, t.deadline, sent::add);
        t = request();
        t.cancelRegion(PredictionTerrainHints.Gate.REGION_PRUNED);
        t.cancelRegion();
        PredictionTerrainHints.tickRegions(true, t.deadline, sent::add);
        assertEquals(3, PredictionTerrainHints.Gate.REGION_CANCEL.count.sum());
        assertEquals(1, PredictionTerrainHints.Gate.REGION_CANCEL_ACKED.count.sum());
        assertEquals(1, PredictionTerrainHints.Gate.REGION_TIMEOUT_ACK.count.sum());
        assertEquals(1, PredictionTerrainHints.Gate.REGION_TIMEOUT_RESULT.count.sum());
        assertEquals(1, PredictionTerrainHints.Gate.REGION_PRUNED.count.sum());
    }
    @Test void atomicHaloAndSingleAcknowledgementExtension() {
        var t = request();
        var id = sent.get(0).id();
        var ack = TerrainRegionS2CPayload.ack(id, true);
        PredictionTerrainHints.acceptRegion(ack, 10);
        long deadline = t.deadline;
        PredictionTerrainHints.acceptRegion(ack, 11);
        assertEquals(deadline, t.deadline);
        assertTrue(t.outstanding(400_000_000L));
        PredictionTerrainHints.acceptRegion(TerrainRegionS2CPayload.pack(id, Collections.nCopies(100, point)), 500_000_000L);
        assertTrue(t.complete());
        assertEquals(100, PredictionTerrainHints.regionPoints(dim, 504, 504, 8, 10, 500_000_001L).size());
        assertNull(PredictionTerrainHints.regionPoints(dim, 512, 512, 8, 10, 500_000_001L));
        PredictionTerrainHints.invalidate(PositionUtil.packPosition(31, 31));
        assertNull(PredictionTerrainHints.regionPoints(dim, 504, 504, 8, 10, 500_000_002L));
    }
    @Test void cancelledDirtyRegionIgnoresLatePayload() {
        var t = request();
        PredictionTerrainHints.invalidate(PositionUtil.packPosition(32, 32));
        PredictionTerrainHints.tickRegions(true, 10, sent::add);
        assertTrue(t.complete());
        assertTrue(sent.get(1).cancel());
        PredictionTerrainHints.acceptRegion(TerrainRegionS2CPayload.pack(sent.get(0).id(), Collections.nCopies(100, point)), 11);
        assertNull(PredictionTerrainHints.regionPoints(dim, 504, 504, 8, 10, 12));
    }
    @Test void rejectionTimeoutAndWrongSizeReleaseLease() {
        var t = request();
        PredictionTerrainHints.acceptRegion(TerrainRegionS2CPayload.ack(sent.get(0).id(), false), 4);
        assertTrue(t.complete());
        t = request();
        PredictionTerrainHints.tickRegions(true, t.deadline, sent::add);
        assertTrue(t.complete());
        t = request();
        PredictionTerrainHints.acceptRegion(TerrainRegionS2CPayload.pack(sent.get(3).id(), Collections.nCopies(324, point)), 6);
        assertTrue(t.complete());
        assertNull(PredictionTerrainHints.regionPoints(dim, 504, 504, 8, 10, 7));
    }
}
