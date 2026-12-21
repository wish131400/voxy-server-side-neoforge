package dev.xantha.vss.networking.server.generation;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ChunkyCapacityTest {
    private static final long HEAP = 10L << 30;

    @Test void slowSavePipelineDrainsWithoutLosingColumns() {
        ChunkyCapacity c = new ChunkyCapacity();
        ChunkyWorkQueue queue = new ChunkyWorkQueue(new ChunkyArea(0, 0, 128, 128), () -> c.limit(0));
        int saves = 0, rounds = 0;
        while (!queue.finished()) {
            c.refresh(HEAP, HEAP, 24, 0, saves);
            while (!c.full()) {
                var work = queue.reserve();
                if (work == null) break;
                c.submitted();
                c.completed();
                queue.finish(work, true);
                saves += 12;
            }
            assertTrue(saves <= 5120);
            saves = Math.max(0, saves - 113);
            assertTrue(++rounds < 2500);
        }
        assertEquals(16641, queue.completed());
        assertTrue(rounds > 1);
    }

    @Test void residualBacklogCannotStarveTheFirstImportAtLowHeadroom() {
        ChunkyCapacity c = new ChunkyCapacity();
        c.refresh(HEAP, 0, 24, 2, 1);
        assertFalse(c.full());
        c.submitted();
        assertTrue(c.full());
        c.refresh(HEAP, 0, 24, 2, 1);
        assertTrue(c.full());
        c.completed();
        c.refresh(HEAP, 0, 24, 0, 5000);
        assertTrue(c.full());
        assertEquals(1, c.limit(0));
        c.refresh(HEAP, 0, 24, 2, 1);
        assertFalse(c.full());
    }

    @Test void restoresFullWindowAndHonorsManualLimits() {
        ChunkyCapacity c = new ChunkyCapacity();
        c.refresh(HEAP, HEAP, 24, 326531, 0);
        assertTrue(c.full());
        c.refresh(HEAP, HEAP, 24, 0, 22496);
        assertTrue(c.full());
        c.refresh(HEAP, HEAP, 24, 0, 0);
        assertFalse(c.full());
        assertEquals(3, c.limit(3));
        assertTrue(c.limit(0) > 128);
        c.submitted();
        c.refresh(HEAP, 0, 24, 0, 0);
        assertTrue(c.full());
        c.completed();
        assertTrue(c.full()); // handoff is not a native save
        c.refresh(HEAP, 0, 24, 0, 0);
        assertFalse(c.full());
    }
}
