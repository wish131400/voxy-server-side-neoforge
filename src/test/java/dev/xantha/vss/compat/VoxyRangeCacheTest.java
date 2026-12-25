package dev.xantha.vss.compat;

import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class VoxyRangeCacheTest {
    @Test void repeatedWritesDiscardPendingAndCachedResults() throws Exception {
        var started = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var cache = new VoxyRangeCache(key -> {
            int call = calls.incrementAndGet();
            started.countDown();
            try { release.await(5, java.util.concurrent.TimeUnit.SECONDS); }
            catch (InterruptedException e) { throw new AssertionError(e); }
            return new VoxyRangeCache.Section(new java.util.BitSet(), call == 1 ? 0 : 255);
        });
        assertNull(cache.lookup(5));
        assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS));
        cache.invalidate(5);
        assertNull(cache.lookup(5));
        release.countDown();
        for (int i = 0; i < 500 && cache.lookup(5) == null; i++) Thread.sleep(10);
        assertEquals(0, cache.lookup(5).sample(0, 0, 0));
        assertEquals(2, calls.get());
        cache.invalidate(5);
        assertNull(cache.lookup(5));
        cache.clear();
        assertFalse(cache.used());
    }

    @Test void negativeCoordinatesAndNativeOwnership() throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        long[] data = new long[32768];
        data[31 | 19 << 10 | 3 << 5] = 1L << 27;
        data[30 | 19 << 10 | 3 << 5] = 2L << 27;
        var section = VoxyRangeCache.decode(new VoxyRenderAccess.Voxels(data, 0),
                id -> (id == 1 ? Blocks.STONE : Blocks.WATER).defaultBlockState(),
                (x, z) -> x == -2 && z == 1, -1, -1, 0);
        assertEquals(1, section.sample(-1, -13, 3));
        assertEquals(0, section.sample(-2, -13, 3));
        assertEquals(0, section.sample(-3, -13, 3));
        assertEquals(0, section.sample(-31, -31, 17));
        assertEquals(-1, section.sample(-31, -31, 3));
    }
}
