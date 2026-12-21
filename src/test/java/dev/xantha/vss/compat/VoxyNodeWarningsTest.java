package dev.xantha.vss.compat;

import static org.junit.jupiter.api.Assertions.*;
import java.util.Map;
import org.junit.jupiter.api.Test;

class VoxyNodeWarningsTest {
    @Test void unrelatedWarningsAndUnboundRenderersStayNative() {
        var warnings = new VoxyNodeWarnings();
        var args = new Object[]{"Inner node child existence is changing to 0, this is mild bad"};
        assertTrue(VoxyPredictionBridge.allowNodeWarning(new Object(), args));
        assertTrue(warnings.allow(new Object[]{args[0], new Exception()}, 0));
        assertTrue(warnings.allow(new Object[]{"Request result with child existence of 0, unexpected failure"}, 0));
        assertTrue(warnings.allow(null, 0));
        assertEquals(Map.of("inner", 0L, "request", 0L), warnings.snapshot());
    }

    @Test void repeatedWarningsAreCountedWithoutForwardingPerPosition() {
        var warnings = new VoxyNodeWarnings();
        for (int i = 0; i < 10000; i++) {
            assertFalse(warnings.allow(new Object[]{"Inner node child existence is changing to 0, this is mild bad"}, i));
            assertFalse(warnings.allow(new Object[]{"Request result with child existence of 0, for child pos " + i}, i));
        }
        assertFalse(warnings.allow(new Object[]{"Inner node child existence is changing to 0, this is mild bad"}, 60_000_000_000L));
        assertEquals(Map.of("inner", 10001L, "request", 10000L), warnings.snapshot());
    }
}
