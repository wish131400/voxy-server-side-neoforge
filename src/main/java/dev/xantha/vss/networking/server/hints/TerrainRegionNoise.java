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

    // Direct mapped, exact coordinate check. Racing misses may duplicate a sample, never wait on another worker.
    private Point point(int x, int z, Estimate estimate) {
        int hash = (x >> 2) * 0x9e3779b9 + (z >> 2) * 0x85ebca6b;
        int index = (hash ^ (hash >>> 16)) & (SIZE - 1);
        Entry entry = table.get(index);
        if (entry != null && entry.x == x && entry.z == z) {
            reused.increment();
            return entry.point;
        }
        Point value = estimate.at(x, z);
        sampled.increment();
        if (value != null) table.set(index, new Entry(x, z, value));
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
