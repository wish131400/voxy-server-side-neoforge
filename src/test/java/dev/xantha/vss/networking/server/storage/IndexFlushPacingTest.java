package dev.xantha.vss.networking.server.storage;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static dev.xantha.vss.networking.server.storage.PersistentColumnWriter.indexFlushDue;

class IndexFlushPacingTest {
    @Test void coalesceSmallBatchesButAllowFirstFlushDeadlineAndBacklog() {
        assertFalse(indexFlushDue(0, 1, 0));
        assertTrue(indexFlushDue(1, -10, 0));
        assertFalse(indexFlushDue(63, 99, 100));
        assertTrue(indexFlushDue(64, 99, 100));
        assertTrue(indexFlushDue(1, 100, 100));
        assertTrue(indexFlushDue(1, Long.MIN_VALUE, Long.MAX_VALUE));
    }
}
