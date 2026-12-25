package dev.xantha.vss.networking.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertIterableEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.xantha.vss.common.PositionUtil;
import java.util.List;
import org.junit.jupiter.api.Test;

class DeferredColumnQueueTest {

    @Test
    void duplicateNormalDefersKeepSingleQueuedEntry() {
        DeferredColumnQueue queue = new DeferredColumnQueue(10);

        queue.defer(1L);
        queue.defer(1L);

        assertEquals(1, queue.size());
        assertEquals(1, queue.queuedEntries());
        assertIterableEquals(List.of(1L), queue.pollClosestCandidates(10));
    }

    @Test
    void urgentDefersMoveColumnToFront() {
        DeferredColumnQueue queue = new DeferredColumnQueue(10);

        long normal = position(1, 0);
        long urgent = position(8, 0);
        queue.recenter(0, 0);
        queue.defer(normal);
        queue.defer(urgent, true);

        assertIterableEquals(List.of(urgent, normal), queue.pollClosestCandidates(10));
    }

    @Test
    void capacityEvictsFurthestNormalColumn() {
        DeferredColumnQueue queue = new DeferredColumnQueue(2);

        long near = position(1, 0);
        long far = position(8, 0);
        long middle = position(4, 0);
        queue.recenter(0, 0);
        queue.defer(near);
        queue.defer(far);
        queue.defer(middle);

        assertTrue(queue.contains(near));
        assertTrue(queue.contains(middle));
        assertFalse(queue.contains(far));
        assertIterableEquals(List.of(near, middle), queue.pollClosestCandidates(10));
    }

    @Test
    void removedColumnsAreSkippedWhenPollingCandidates() {
        DeferredColumnQueue queue = new DeferredColumnQueue(10);

        queue.defer(1L);
        queue.remove(1L);

        assertIterableEquals(List.of(), queue.pollClosestCandidates(10));
        assertEquals(0, queue.queuedEntries());
    }

    @Test
    void requeueAddsAnotherQueueEntryForExistingColumn() {
        DeferredColumnQueue queue = new DeferredColumnQueue(10);

        queue.defer(1L);
        assertIterableEquals(List.of(1L), queue.pollClosestCandidates(10));
        queue.requeue(1L, false);

        assertTrue(queue.contains(1L));
        assertIterableEquals(List.of(1L), queue.pollClosestCandidates(10));
    }

    @Test
    void repeatedRequeueKeepsOnePhysicalQueueEntry() {
        DeferredColumnQueue queue = new DeferredColumnQueue(10);
        long packed = position(3, 4);
        queue.recenter(0, 0);

        for (int i = 0; i < 1_000; i++) {
            queue.requeue(packed, false);
        }

        assertEquals(1, queue.size());
        assertEquals(1, queue.queuedEntries());
        assertIterableEquals(List.of(packed), queue.pollClosestCandidates(10));
        assertEquals(0, queue.queuedEntries());
    }

    @Test
    void recenterChangesPollOrder() {
        DeferredColumnQueue queue = new DeferredColumnQueue(10);
        long west = position(-8, 0);
        long east = position(8, 0);

        queue.recenter(0, 0);
        queue.defer(west);
        queue.defer(east);

        queue.recenter(10, 0);

        assertIterableEquals(List.of(east, west), queue.pollClosestCandidates(10));
    }

    @Test
    void urgentColumnsAreProtectedFromNormalEviction() {
        DeferredColumnQueue queue = new DeferredColumnQueue(2);
        long urgentFar = position(32, 0);
        long normalNear = position(1, 0);
        long incomingNear = position(0, 0);

        queue.recenter(0, 0);
        queue.defer(urgentFar, true);
        queue.defer(normalNear);
        queue.defer(incomingNear);

        assertTrue(queue.contains(urgentFar));
        assertFalse(queue.contains(normalNear));
        assertTrue(queue.contains(incomingNear));
    }

    @Test
    void fullQueueRejectsNewNormalColumnWhenItIsFurthest() {
        DeferredColumnQueue queue = new DeferredColumnQueue(2);
        long near = position(1, 0);
        long middle = position(4, 0);
        long far = position(8, 0);

        queue.recenter(0, 0);
        queue.defer(near);
        queue.defer(middle);
        queue.defer(far);

        assertTrue(queue.contains(near));
        assertTrue(queue.contains(middle));
        assertFalse(queue.contains(far));
        assertIterableEquals(List.of(near, middle), queue.pollClosestCandidates(10));
    }

    @Test
    void urgentPollingKeepsNormalCandidatesForTheNextBatch() {
        DeferredColumnQueue queue = new DeferredColumnQueue(10);
        long normal = position(1, 0);
        long urgent = position(4, 0);

        queue.recenter(0, 0);
        queue.defer(normal);
        queue.defer(urgent, true);

        assertIterableEquals(List.of(urgent), queue.pollClosestCandidates(1));
        assertTrue(queue.contains(normal));
        assertIterableEquals(List.of(normal), queue.pollClosestCandidates(10));
    }

    @Test
    void flightReordersAtLastCenterIncludingEditsAndEviction() {
        var queue = new DeferredColumnQueue(4);
        queue.recenter(0, 0);
        queue.defer(position(-500, 0));
        queue.defer(position(2, 0));
        queue.defer(position(505, 2));
        queue.defer(position(501, 0));
        assertIterableEquals(List.of(position(2, 0)), queue.pollClosestCandidates(1));
        queue.recenter(30, 0);
        queue.remove(position(505, 2));
        queue.recenter(500, 0);
        queue.defer(position(2, 0), true);
        queue.defer(position(503, 0));
        queue.defer(position(502, 0));
        assertFalse(queue.contains(position(-500, 0)));
        assertEquals(4, queue.queuedEntries());
        assertIterableEquals(List.of(position(2, 0), position(501, 0), position(502, 0), position(503, 0)),
                queue.pollClosestCandidates(8));
        queue.requeue(position(501, 0), false);
        queue.compact();
        queue.recenter(-10, 0);
        assertEquals(4, queue.pollClosestCandidates(8).size());
        assertEquals(0, queue.queuedEntries());
    }

    private static long position(int cx, int cz) {
        return PositionUtil.packPosition(cx, cz);
    }

    @Test void detachedMembersAreRestoredExactlyOnceAcrossPartialPolls() {
        var queue = new DeferredColumnQueue(3);
        queue.recenter(0, 0);
        queue.defer(1L);
        queue.defer(2L);
        queue.defer(3L);
        var batch = new it.unimi.dsi.fastutil.longs.LongArrayList();
        queue.pollInto(1, batch);
        queue.pollInto(2, batch);
        assertEquals(3, queue.size());
        assertEquals(0, queue.queuedEntries());
        queue.remove(2L);
        queue.restoreDeferred(batch, k -> k == 3L);
        queue.restoreDeferred(batch, k -> false);
        assertEquals(2, queue.queuedEntries());
        assertIterableEquals(List.of(3L, 1L), queue.pollClosestCandidates(3));
        queue.recenter(6, 1);
        queue.restoreDeferred(batch, k -> true);
        assertEquals(2, queue.pollClosestCandidates(3).size());
        assertFalse(queue.contains(2L));
    }
}
