package dev.xantha.vss.compat;

import dev.xantha.vss.common.PositionUtil;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLongArray;

/** Ownership of actual 16-cube writes, independent of queue acceptance and rendering. */
final class VoxyRealCoverage implements VoxyPredictionBridge.RealColumn {
    private static final Map<Object, VoxyRealCoverage> WORLDS = Collections.synchronizedMap(new WeakHashMap<>());
    // A 32x32 chunk region normally needs one word per column. Keep the page
    // origin stable even when ingest precedes verticalRange or the range changes.
    private final ConcurrentHashMap<Long, Page> regions = new ConcurrentHashMap<>();
    private record Range(int min, int count) {}
    private volatile Range range = new Range(0, 0);
    private static final class Page {
        final long min;
        final AtomicLongArray bits = new AtomicLongArray(1024);
        volatile Page next;
        Page(long min) { this.min = min; }

        Page find(long y, boolean create) {
            for (Page p = this; ; ) {
                if (y >= p.min && y < p.min + 64) return p;
                Page next = p.next;
                if (next == null) {
                    if (!create) return null;
                    synchronized (p) {
                        next = p.next;
                        if (next == null) p.next = next = new Page(min + ((y - min) & ~63L));
                    }
                }
                p = next;
            }
        }
        long word(int i, long y) {
            Page page = find(y, false);
            return page == null ? 0 : page.bits.get(i);
        }
    }
    private volatile boolean closed;

    static VoxyRealCoverage of(Object engine) {
        synchronized (WORLDS) { return WORLDS.computeIfAbsent(engine, ignored -> new VoxyRealCoverage()); }
    }

    static void reset() {
        synchronized (WORLDS) {
            WORLDS.values().forEach(coverage -> coverage.closed = true);
            WORLDS.clear();
        }
    }

    private static int index(int x, int z) { return (z & 31) * 32 + (x & 31); }
    private Page page(int x, int z) {
        return closed ? null : regions.get(PositionUtil.packPosition(x >> 5, z >> 5));
    }
    boolean mark(int x, int y, int z) {
        if (closed) return false;
        long key = PositionUtil.packPosition(x >> 5, z >> 5);
        Page root = regions.get(key);
        if (root == null) root = regions.computeIfAbsent(key, ignored -> new Page(range.min));
        Page page = root.find(y, true);
        int i = index(x, z);
        long bit = 1L << (y - page.min);
        for (;;) {
            long before = page.bits.get(i);
            if ((before & bit) != 0) return false;
            if (page.bits.compareAndSet(i, before, before | bit)) return true;
        }
    }

    @Override public boolean mayHaveCoverage(int sx, int sy, int sz, int lod) {
        if (lod < 0 || lod > 4) return true;
        int shift = 4 - lod;
        return !closed && regions.containsKey(PositionUtil.packPosition(sx >> shift, sz >> shift));
    }

    void verticalRange(int minY, int count) {
        Range previous = range;
        if (previous.min != minY || previous.count != count) range = new Range(minY, count);
    }

    @Override public boolean contains(int x, int z) {
        Range r = range;
        Page p = page(x, z);
        if (p == null || r.count <= 0) return false;
        int i = index(x, z);
        long y = r.min, end = y + r.count;
        while (y < end) {
            int start = (int)(y - p.min) & 63;
            int n = (int)Math.min(64 - start, end - y);
            long mask = (-1L >>> (64 - n)) << start;
            if ((p.word(i, y) & mask) != mask) return false;
            y += n;
        }
        return true;
    }

    @Override public boolean containsSection(int x, int y, int z) {
        Page p = page(x, z);
        return p != null && (p.word(index(x, z), y) & (1L << (y - p.min))) != 0;
    }

    @Override public int coverageMask(int x, int firstY, int z, int count, int lod) {
        Page p = page(x, z);
        if (p == null || count <= 0) return 0;
        int i = index(x, z), limit = Math.min(32, count), shift = (int)(firstY - p.min) & 63;
        long bits = p.word(i, firstY) >>> shift;
        if (shift + limit > 64) bits |= p.word(i, firstY + (64L - shift)) << (64 - shift);
        return (int)bits & (-1 >>> (32 - limit));
    }
}
