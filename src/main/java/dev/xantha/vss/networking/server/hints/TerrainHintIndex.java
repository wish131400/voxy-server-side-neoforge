package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.common.processing.EncodedColumnData;
import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload;
import java.util.Arrays;
import java.util.LinkedHashMap;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

/** Sparse shared tiles learned only from trusted cache commits, index scans and completed NBT reads.
 * Absence in this index is UNKNOWN. Never infer empty terrain from it. */
final class TerrainHintIndex {
    record Region(ResourceKey<Level> dimension, int x, int z) {}
    record Key(ResourceKey<Level> dimension, int x, int z) {
        Region region() { return new Region(dimension, x >> 5, z >> 5); }
        int slot() { return (z & 31) * 32 + (x & 31); }
    }
    static final class Entry {
        final Key key;
        final long version, serial;
        final boolean absent;
        // Noise-only preview of an unknown column: not evidence about its NBT or coverage.
        final boolean forecast;
        boolean needsNoise() { return forecast || absent; }
        boolean matches(EncodedColumnData data) {
            return !needsNoise() && data != null && data.completeColumn() && !data.coverage().isFiltered()
                    && data.encodedSize() > 0
                    && data.chunkX() == key.x() && data.chunkZ() == key.z() && data.columnStamp() == version;
        }
        volatile EncodedColumnData source;
        // Workers serialize only on the same column. The server thread never takes this lock.
        // All grid resolutions use the same 4-block lattice; invalidation retires all views.
        final TerrainHintS2CPayload.Point[] samples = new TerrainHintS2CPayload.Point[16];
        volatile int sampled;
        boolean canSampleWithoutRead(int local) {
            return needsNoise() || source != null || (sampled & (1 << local)) != 0;
        }
        volatile boolean failed;
        Entry(Key key, long version, long serial, boolean absent, EncodedColumnData source) {
            this(key, version, serial, absent, source, false);
        }
        private Entry(Key key, long version, long serial, boolean absent, EncodedColumnData source, boolean forecast) {
            this.forecast = forecast;
            this.key = key;
            this.version = version;
            this.serial = serial;
            this.absent = absent;
            this.source = source;
        }
    }
    // One spatial tile contains 4 x 4 columns, or 16 x 16 samples at the finest spacing.
    private record Tile(ResourceKey<Level> dim, int x, int z) {
        static Tile of(Key k) { return new Tile(k.dimension, k.x >> 2, k.z >> 2); }
    }
    private final LinkedHashMap<Tile, LinkedHashMap<Integer, Entry>> tiles = new LinkedHashMap<>();
    // Negative reads are much more frequent than real commits. Never evict real summaries for them.
    private final LinkedHashMap<Key, Entry> missing = new LinkedHashMap<>();
    private final LinkedHashMap<Key, Entry> warm = new LinkedHashMap<>();
    synchronized Entry pollWarm() { return warm.isEmpty() ? null : warm.pollFirstEntry().getValue(); }
    // Worker holds e, not the index, during all hashing, decoding and I/O. Recheck after that work.
    synchronized boolean install(Entry e, java.util.List<TerrainHintS2CPayload.Point> points) {
        if (get(e.key) != e || e.needsNoise() || e.failed || e.sampled != 0) return false;
        for (var point : points) e.samples[point.slot()] = point;
        e.sampled = 0xffff;
        if (e.source != null) retained -= e.source.encodedSize();
        e.source = null;
        warm.remove(e.key);
        return true;
    }
    // Separate budget: speculative work must never evict real data or confirmed misses.
    private final LinkedHashMap<Key, Entry> forecasts = new LinkedHashMap<>();
    synchronized Entry preview(Key k) {
        var known = get(k);
        return known != null ? known : forecasts.get(k);
    }
    synchronized Entry forecast(Key k) {
        var prior = preview(k);
        if (prior != null) return prior;
        var e = new Entry(k, 0, ++serial, false, null, true);
        forecasts.put(k, e);
        if (forecasts.size() > 16384) forecasts.pollFirstEntry();
        return e;
    }
    private long serial;
    private int size, retained;
    synchronized void clear() { tiles.clear(); forecasts.clear(); missing.clear(); warm.clear(); size = retained = 0; }
    synchronized Entry get(Key k) {
        var region = tiles.get(Tile.of(k));
        var real = region == null ? null : region.get(k.slot());
        return real != null ? real : missing.get(k);
    }
    synchronized void remove(Key k) {
        var region = tiles.get(Tile.of(k));
        forecasts.remove(k); missing.remove(k); warm.remove(k);
        if (region == null) return;
        var old = region.remove(k.slot());
        if (old != null) {
            size--;
            if (old.source != null) retained -= old.source.encodedSize();
        }
        if (region.isEmpty()) tiles.remove(Tile.of(k));
    }
    synchronized void observe(Key k, long stamp, boolean absent, EncodedColumnData data) {
        if (absent && data != null) return;
        forecasts.remove(k);
        Entry old = get(k);
        if (old != null) {
            if (absent || !old.absent && (old.version > stamp || old.version == stamp && data == null)) return;
            // Same manifest/CRC does not establish equality. Only reuse identical encoded contents.
            if (old.source != null && old.version == stamp && old.matches(data) && old.matches(old.source)
                    && old.source.schemaVersion() == data.schemaVersion()
                    && old.source.encodedCrc32c() == data.encodedCrc32c() && old.source.compression() == data.compression()
                    && old.source.rawSize() == data.rawSize() && Arrays.equals(old.source.encodedBytes(), data.encodedBytes())) return;
            remove(k);
        }
        if (data != null && (!data.completeColumn() || data.coverage().isFiltered() || data.encodedSize() > 65536)) return;
        var e = new Entry(k, stamp, ++serial, absent, data);
        if (absent) {
            missing.put(k, e);
            if (missing.size() > 65536) missing.pollFirstEntry();
            return;
        }
        if (data != null) {
            warm.put(k, e);
            if (warm.size() > 512) warm.pollFirstEntry();
        }
        tiles.computeIfAbsent(Tile.of(k), ignored -> new LinkedHashMap<>()).put(k.slot(), e);
        size++;
        if (data != null) retained += data.encodedSize();
        while (size > 8192 || retained > 8 * 1024 * 1024)
            remove(tiles.firstEntry().getValue().firstEntry().getValue().key);
    }
    synchronized Entry next() {
        if (tiles.isEmpty()) return missing.isEmpty() ? null : missing.firstEntry().getValue();
        var region = tiles.pollFirstEntry();
        tiles.put(region.getKey(), region.getValue());
        var entries = region.getValue();
        var sample = entries.pollFirstEntry();
        entries.put(sample.getKey(), sample.getValue());
        return sample.getValue();
    }
}
