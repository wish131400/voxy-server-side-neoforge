package dev.xantha.vss.compat;

import static org.junit.jupiter.api.Assertions.*;
import java.util.Arrays;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class VoxyCompressionResidencyTest {
    static class Section implements VoxyNativeCache.Entry {
        static final int ARRAY_REUSE_CACHE_SIZE = 400;
        static final AtomicInteger ARRAY_REUSE_CACHE_COUNT = new AtomicInteger();
        static final ConcurrentLinkedDeque<long[]> ARRAY_REUSE_CACHE = new ConcurrentLinkedDeque<>();
        volatile int atomicState;
        volatile boolean isDirty, inSaveQueue;
        long[] data = new long[32768];
        volatile VoxySectionData cold;
        volatile VoxyNativeCache.Job job;
        public VoxyNativeCache.Job vss$job() { return job; }
        public void vss$job(VoxyNativeCache.Job value) { job = value; }
        public VoxySectionData vss$coldData() { return cold; }
        public void vss$coldData(VoxySectionData value) { cold = value; }
    }

    private static void awaitCooling(Section section) {
        long start = System.nanoTime();
        while (section.job != null) {
            if (System.nanoTime() - start > 5_000_000_000L) fail("background compression did not finish");
            java.util.concurrent.locks.LockSupport.parkNanos(500_000);
        }
    }

    @Test void pressureOverridesMeshBacklogAndUnavailableCountersDoNotEnableBusyMode() {
        long m = 1L << 20;
        assertEquals(VoxyNativeCache.Policy.NORMAL, VoxyNativeCache.Policy.select(100*m, 1024*m, -1));
        assertEquals(VoxyNativeCache.Policy.BUSY, VoxyNativeCache.Policy.select(500*m, 1024*m, 2000));
        assertEquals(VoxyNativeCache.Policy.PRESSURE, VoxyNativeCache.Policy.select(820*m, 1024*m, 2000));
        assertEquals(VoxyNativeCache.Policy.NORMAL, VoxyNativeCache.Policy.select(300*m, 512*m, 2000));
    }

    @Test void staleWorkCannotTouchReusedArraysOrCancelNewerWork() {
        var s = new Section();
        long[] data = s.data;
        var stale = s.job = new VoxyNativeCache.Job(s);
        VoxyNativeCache.restore(s);
        assertNull(s.job);
        assertSame(data, s.data);
        Arrays.fill(data, 90210L);
        var next = s.job = new VoxyNativeCache.Job(s);
        stale.run();
        assertSame(next, s.job);
        assertFalse(VoxyNativeCache.discard(s));
        next.run();
        assertNull(s.job);
        assertNull(s.cold);
        assertSame(data, s.data);
        assertEquals(90210L, data[32767]);
    }

    @Test void jobRechecksDirtyFlagBeforeTakingSnapshot() {
        var s = new Section();
        var work = s.job = new VoxyNativeCache.Job(s);
        s.isDirty = true;
        work.run();
        assertNull(s.job);
        assertNull(s.cold);
        assertNotNull(s.data);
    }

    @Test void repeatedCoolingAndImmediateReuseRetainsEveryGeneration() {
        var s = new Section();
        for (int i = 1; i <= 5000; ++i) {
            s.data[1] = i;
            s.data[32767] = -i;
            VoxyNativeCache.cool(s);
            VoxyNativeCache.restore(s);
            assertNull(s.job);
            assertNull(s.cold);
            assertEquals(i, s.data[1]);
            assertEquals(-i, s.data[32767]);
        }
        VoxyNativeCache.cool(s);
        awaitCooling(s);
        VoxyNativeCache.restore(s);
        assertEquals(5000, s.data[1]);
        assertEquals(-5000, s.data[32767]);
    }

    @Test void nativeArraysCanBeOverwrittenBeforeRestoringAllVoxelBits() {
        for (int stride : new int[]{3,32,32768}) {
            var s = new Section();
            long[] original = s.data;
            Arrays.setAll(original, i -> Long.rotateLeft(0xef12345678ab9876L, (i/stride)%61));
            var expected = original.clone();
            VoxyNativeCache.cool(s);
            awaitCooling(s);
            assertNull(s.data);
            Arrays.fill(original, -1);
            assertArrayEquals(expected, s.cold.array());
            VoxyNativeCache.restore(s);
            assertNull(s.cold);
            assertArrayEquals(expected,s.data);
            VoxyNativeCache.cool(s);
            awaitCooling(s);
            assertTrue(VoxyNativeCache.discard(s));
            assertFalse(VoxyNativeCache.discard(s));
            assertNull(s.cold);
        }
    }

    @Test void leaveOwnedDirtyQueuedUniformOrIncompressibleSectionsAlone() {
        for (int i=0;i<6;i++) {
            var s = new Section();
            switch (i) {
                case 0 -> s.atomicState = 1;
                case 1 -> s.atomicState = 3;
                case 2 -> s.isDirty = true;
                case 3 -> s.inSaveQueue = true;
                case 4 -> s.data = null;
                case 5 -> Arrays.setAll(s.data, j -> j);
            }
            var original = s.data;
            VoxyNativeCache.cool(s);
            awaitCooling(s);
            assertNull(s.cold);
            assertSame(original,s.data);
        }
        VoxyNativeCache.cool(new Object());
    }

    @Test void independentSectionsShareThePoolAcrossThreads() {
        java.util.stream.IntStream.range(1,257).parallel().forEach(i -> {
            var s = new Section();
            Arrays.fill(s.data, Long.MIN_VALUE+i);
            VoxyNativeCache.cool(s);
            awaitCooling(s);
            VoxyNativeCache.restore(s);
            for (long value : s.data) if (value != Long.MIN_VALUE+i) fail("pool alias");
        });
        assertEquals(Section.ARRAY_REUSE_CACHE.size(),Section.ARRAY_REUSE_CACHE_COUNT.get());
        assertEquals(8,VoxyNativeCache.target(400,85,100));
        assertEquals(96,VoxyNativeCache.target(400,20,100));
        assertEquals(16,VoxyNativeCache.target(1,20,100));
    }

    @Test void sparseReleaseRespectsHolesAlignmentAndPeakWithinTheWindow() {
        long m = 1L<<20, old=256*m;
        assertEquals(old,VoxyBufferResidency.trimTo(2*m,240*m,old,old,65536));
        assertEquals(144*m+65536,VoxyBufferResidency.trimTo(2*m,128*m+1,old,old,4096));
        assertEquals(old,VoxyBufferResidency.trimTo(2*m,1,old,old,4096));
        assertEquals(old,VoxyBufferResidency.trimTo(2*m,128*m,old,old-1,4096));
        assertEquals(old,VoxyBufferResidency.trimTo(2*m,128*m,old,old,131072));
        var window=new VoxyBufferResidency.Window();
        for (int i=0;i<15;i++) assertFalse(window.ready(i*200000000L,i==3 ? old : 0));
        assertTrue(window.ready(3500000000L,0));
        assertEquals(old,window.high);
        window.clear();
        assertFalse(window.ready(4000000000L,1));
        assertEquals(1,window.high);
    }
}
