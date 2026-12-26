package dev.xantha.vss.client.prediction;

import java.util.BitSet;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PredictionSurfaceAnchorsTest {
    @Test void onlyExactAlignedPostHookColumnsSurviveEviction() {
        var columns = new PredictionColumnVolume[256];
        var biomes = new int[256];
        var ice = new BitSet(256);
        for (int i = 0; i < 256; i++) {
            columns[i] = PredictionColumnVolume.ofRuns(new int[]{-16, i + 1, 1, 0});
            biomes[i] = i + 2048;
            ice.set(i, i % 16 == 8);
        }
        var anchors = new PredictionSurfaceAnchors(600);
        anchors.retain(-1, columns, biomes, ice);
        var page = anchors.get(-1);
        assertNotNull(page);
        for (int z = -16; z < 0; z++) for (int x = -16; x < 0; x++) {
            int slot = PredictionSurfaceAnchors.Page.slot(x, z);
            if (x % 8 != 0 || z % 8 != 0) {
                assertEquals(-1, slot);
                continue;
            }
            int full = (z + 16) * 16 + (x + 16);
            assertSame(columns[full], page.columns()[slot]);
            assertEquals(biomes[full], page.biomes()[slot]);
            assertEquals(ice.get(full), page.ice().get(slot));
        }
        long cost = anchors.bytes();
        assertTrue(cost > 0 && cost <= 600);
        anchors.retain(-1, columns, biomes, ice);
        assertEquals(cost, anchors.bytes());
        anchors.retain(7, columns, biomes, ice);
        assertNull(anchors.get(-1));
        assertEquals(1, anchors.evictions());
        assertEquals(cost, anchors.bytes());
        anchors.retain(7, columns, null, ice);
        assertNull(anchors.get(7));
        assertEquals(0, anchors.bytes());
        anchors.retain(17, columns, biomes, ice);
        anchors.clear();
        assertNull(anchors.get(17));
        assertEquals(0, anchors.bytes());
    }
}
