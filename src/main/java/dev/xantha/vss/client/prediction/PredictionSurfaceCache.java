package dev.xantha.vss.client.prediction;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;

/** Owned by one surface stage. All operations run under the stage's completion lock. */
final class PredictionSurfaceCache<T extends PredictionSurfaceCache.Sized> {
    interface Sized { long bytes(); }
    private final LinkedHashMap<Long,T> recent = new LinkedHashMap<>(64, .75f, true);
    private final LinkedHashMap<Long,T> hot = new LinkedHashMap<>(64, .75f, true);
    private final LinkedHashSet<Long> evicted = new LinkedHashSet<>();
    private final java.util.function.BiConsumer<Long, T> onEviction;
    private final long limit;
    private final int capacity;
    private long bytes, hotBytes, promotions, evictions, rebuilds;

    PredictionSurfaceCache(long limit, int capacity) {
        this(limit, capacity, (key, value) -> {});
    }

    PredictionSurfaceCache(long limit, int capacity, java.util.function.BiConsumer<Long, T> onEviction) {
        this.onEviction = onEviction;
        this.limit = limit;
        this.capacity = capacity;
    }

    T get(long key, boolean grid) {
        T value = hot.get(key);
        if (value != null) return value;
        // A scan of 256 neighboring decoration columns isn't 256 independent grid requests.
        value = grid ? recent.remove(key) : recent.get(key);
        if (value != null && grid) {
            promote(key, value);
            promotions++;
        }
        return value;
    }

    private void promote(long key, T value) {
        hot.put(key, value);
        hotBytes += value.bytes();
        while (hotBytes > limit / 2 || hot.size() > capacity / 2) {
            var oldest = hot.keySet().iterator().next();
            var demoted = hot.remove(oldest);
            hotBytes -= demoted.bytes();
            recent.put(oldest, demoted);
        }
    }

    /** Only the owner of a missing chunk may publish it. */
    void put(long key, T value) {
        boolean rebuilt = evicted.remove(key);
        if (rebuilt) rebuilds++;
        if (value.bytes() > limit) return;
        bytes += value.bytes();
        if (rebuilt) promote(key, value);
        else recent.put(key, value);
        while (bytes > limit || size() > capacity) {
            var victim = recent.keySet().iterator().next();
            T removed = recent.remove(victim);
            bytes -= removed.bytes();
            onEviction.accept(victim, removed);
            evicted.add(victim);
            if (evicted.size() > 4096) evicted.remove(evicted.iterator().next());
            evictions++;
        }
    }

    int size() { return recent.size() + hot.size(); }
    int hotSize() { return hot.size(); }
    long bytes() { return bytes; }
    long promotions() { return promotions; }
    long evictions() { return evictions; }
    long rebuilds() { return rebuilds; }
    void clear() {
        recent.clear(); hot.clear(); evicted.clear();
        bytes = hotBytes = 0;
    }
}
