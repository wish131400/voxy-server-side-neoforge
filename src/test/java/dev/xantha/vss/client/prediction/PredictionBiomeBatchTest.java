package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class PredictionBiomeBatchTest {
    @Test void preservesHeightCollisionsAndOriginalOrderAcrossBatches() {
        var scratch = new PredictionBiomeBatch();
        int[] xyz = {-1,2,3, -1,2,3, -1,3,3, -1,3,-28, -1,2,3, -1,3,3};
        assertEquals(3, scratch.compact(xyz, 6));
        assertArrayEquals(new int[]{-1,2,3, -1,3,3, -1,3,-28}, java.util.Arrays.copyOf(xyz, 9));
        int[] ids = {30,-1,42,0,0,0};
        scratch.expand(ids, 6);
        assertArrayEquals(new int[]{30,30,-1,42,30,-1}, ids);
        int[] grid = new int[64*3];
        for (int i=0; i<64; i++) { grid[3*i] = (i%8)/4; grid[3*i+2] = (i/8)/4; }
        assertEquals(4, scratch.compact(grid, 64));
        int[] result = new int[64];
        for (int i=0; i<4; i++) result[i] = grid[3*i] + 2*grid[3*i+2];
        scratch.expand(result, 64);
        for (int i=0; i<64; i++) assertEquals((i%8)/4 + 2*(i/32), result[i]);
    }
}
