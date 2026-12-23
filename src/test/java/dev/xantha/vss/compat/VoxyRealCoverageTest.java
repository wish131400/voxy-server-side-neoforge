package dev.xantha.vss.compat;

import static org.junit.jupiter.api.Assertions.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class VoxyRealCoverageTest {
    @Test void lateRangeNegativeRegionsAndPageBoundaries() {
        var c = VoxyRealCoverage.of(new Object());
        assertTrue(c.mark(-33, -65, -1));
        assertFalse(c.contains(-33, -1));
        c.verticalRange(-65, 134);
        for (int y = -64; y < 69; y++) if (y != -1) c.mark(-33, y, -1);
        assertFalse(c.contains(-33, -1));
        for (int y = -98; y < 100; y++) for (int n = 0; n <= 36; n++) {
            int expected = 0;
            for (int i = 0; i < Math.min(32, n); i++)
                if (y+i >= -65 && y+i < 69 && y+i != -1) expected |= 1 << i;
            assertEquals(expected, c.coverageMask(-33, y, -1, n, 3));
        }
        assertTrue(c.mark(-33, -1, -1));
        assertTrue(c.contains(-33, -1));
        assertFalse(c.containsSection(-1, -1, -1));
        assertFalse(c.containsSection(-33, -1, -33));
        c.verticalRange(-65, 135);
        assertFalse(c.contains(-33, -1));
    }

    @Test void concurrentFirstWritesAreUniqueAcrossPages() {
        var c = VoxyRealCoverage.of(new Object());
        c.verticalRange(-16, 192);
        var first = new AtomicInteger();
        IntStream.range(0, 192 * 32).parallel().forEach(i -> {
            if (c.mark(31, (i % 192) - 16, 32)) first.incrementAndGet();
        });
        assertEquals(192, first.get());
        assertTrue(c.contains(31, 32));
        assertEquals(-1, c.coverageMask(31, 47, 32, 32, 0));
    }
}
