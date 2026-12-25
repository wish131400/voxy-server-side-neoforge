package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload.Point;
import dev.xantha.vss.networking.payloads.TerrainRegionS2CPayload;
import dev.xantha.vss.networking.payloads.TerrainBatchS2CPayload;
import dev.xantha.vss.networking.server.hints.TerrainDemandQueue.Grid;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.LongAdder;

/** One overworld noise epoch. Workers keep their original table even across a server reset. */
final class TerrainRegionNoise {
    @FunctionalInterface interface Estimate { Point at(int x, int z); }
    private record Entry(int x, int z, Point point, long inserted) {}
    private static final int SIZE = 16384;
    private final AtomicReferenceArray<Entry> table = new AtomicReferenceArray<>(SIZE);
    // Completed prediction-only pages are independent of the real-column packet cache.
    // Slot collisions cost a miss. A full key comparison also covers the sign bit of the mask.
    private record Page(Grid grid, long mask, TerrainBatchS2CPayload payload) {}
    private final AtomicReferenceArray<Page> pages = new AtomicReferenceArray<>(128);
    final LongAdder pageHits = new LongAdder();

    private int pageSlot(Grid grid, long mask) {
        return it.unimi.dsi.fastutil.HashCommon.mix(31 * grid.hashCode() + Long.hashCode(mask)) & (pages.length() - 1);
    }

    TerrainBatchS2CPayload page(Grid grid, long mask) {
        Page page = pages.get(pageSlot(grid, mask));
        if (page == null || page.mask != mask || !page.grid.equals(grid)) return null;
        pageHits.increment();
        return page.payload;
    }

    void remember(Grid grid, long mask, TerrainBatchS2CPayload payload) {
        pages.set(pageSlot(grid, mask), new Page(grid, mask, payload));
    }

    private final Object world, random, generator;
    private final long seed;
    final LongAdder sampled = new LongAdder(), reused = new LongAdder();

    TerrainRegionNoise(Object world, long seed, Object random, Object generator) {
        this.world = world;
        this.seed = seed;
        this.random = random;
        this.generator = generator;
    }

    boolean matches(Object world, long seed, Object random, Object generator) {
        return this.world == world && this.seed == seed && this.random == random && this.generator == generator;
    }

    /** Reuse across batch and region transports only inside the captured noise epoch. */
    Estimate share(Estimate delegate) {
        return (x, z) -> point(x, z, delegate);
    }

    // Check all slots for hits and free space. When both groups are full,
    // compare only one hash-selected victim per group. Evicting the oldest
    // of all eight flushes the parent grid during a long refinement scan.
    private static final int WAYS = 4;
    private Point point(int x, int z, Estimate estimate) {
        long hash = it.unimi.dsi.fastutil.HashCommon.murmurHash3(((long)x << 32) | (z & 0xffffffffL));
        int slot = -1;
        Entry victim = null;
        for (int group = 0; group < 2; group++, hash >>>= 32) {
            int first = (int)hash & (SIZE - WAYS);
            for (int offset = 0; offset < WAYS; offset++) {
                int i = first + (((int)hash + offset) & (WAYS - 1));
                Entry entry = table.get(i);
                if (entry != null && entry.x == x && entry.z == z) {
                    reused.increment();
                    return entry.point;
                }
                if (slot < 0 || victim != null && (entry == null
                        || offset == 0 && entry.inserted - victim.inserted < 0)) {
                    slot = i;
                    victim = entry;
                }
            }
        }
        Point value = estimate.at(x, z);
        sampled.increment();
        // Never evict a newer publication when another worker won this slot.
        if (value != null) table.compareAndSet(slot, victim, new Entry(x, z, value, System.nanoTime()));
        return value;
    }

    TerrainRegionS2CPayload compute(TerrainRegionJobs.Job job, long deadline, Estimate estimate) {
        var k = job.key;
        int side = k.axis() + 2;
        var points = new ArrayList<Point>(side * side);
        for (int z = -1; z <= k.axis(); z++) for (int x = -1; x <= k.axis(); x++) {
            if (job.cancelled || System.nanoTime() - deadline >= 0) return null;
            Point p = point(k.x() + x * k.step(), k.z() + z * k.step(), estimate);
            if (p == null) return null;
            points.add(p);
        }
        if (job.cancelled || System.nanoTime() - deadline >= 0) return null;
        return TerrainRegionS2CPayload.pack(0, points);
    }
}
