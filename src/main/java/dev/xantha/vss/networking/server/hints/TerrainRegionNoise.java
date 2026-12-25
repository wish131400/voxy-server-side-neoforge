package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload.Point;
import dev.xantha.vss.networking.payloads.TerrainRegionS2CPayload;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.atomic.LongAdder;

/** One overworld noise epoch. Workers keep their original table even across a server reset. */
final class TerrainRegionNoise {
    @FunctionalInterface interface Estimate { Point at(int x, int z); }
    private record Entry(int x, int z, Point point) {}
    private static final int SIZE = 16384;
    private final AtomicReferenceArray<Entry> table = new AtomicReferenceArray<>(SIZE);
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

    // Two independent slots keep aligned grids from repeatedly displacing each other.
    // No waiting on another worker, no publication of failures or cancelled partial grids.
    private Point point(int x, int z, Estimate estimate) {
        long hash = it.unimi.dsi.fastutil.HashCommon.mix(((long)x << 32) | (z & 0xffffffffL));
        int a = (int)hash & (SIZE - 1);
        Entry first = table.get(a);
        if (first != null && first.x == x && first.z == z) {
            reused.increment();
            return first.point;
        }
        int b = (int)(hash >>> 32) & (SIZE - 1);
        Entry second = table.get(b);
        if (second != null && second.x == x && second.z == z) {
            reused.increment();
            return second.point;
        }
        Point value = estimate.at(x, z);
        sampled.increment();
        if (value != null) {
            int slot = first == null ? a : second == null ? b : hash < 0 ? a : b;
            table.set(slot, new Entry(x, z, value));
        }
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
