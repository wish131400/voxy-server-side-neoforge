package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Tile;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Set;

/** Sparse, pre-material geometry for one tile in one native 32^3 section. */
final class PredictionFeatureProjection {
    static final int MIN_BOXES = 512;
    static final long MAX_BYTES = 8L << 20;
    record Key(PredictionTileKey tile, int x, int y, int z, int step) { }

    /** Hits are in publication order: city, template, then exact/partial. Within
     * each layer, preserve prior writes when a conditional plant might be rejected.
     * The current terrain owner can change independently of this cached projection. */
    static final class Builder {
        private static final int MAX_CELLS = 16384;
        private final short[] slots = new short[32768];
        private long[] entries = new long[512];

        long[] project(Tile tile, IntArrayList hits, int bx, int by, int bz, int step,
                       int x0, int x1, int z0, int z1) {
            var boxes = tile.boxes();
            int shift = Integer.numberOfTrailingZeros(step);
            int dx = tile.baseX() - bx, dz = tile.baseZ() - bz;
            int size = 0, first = 0, previous = -1;
            // Large procedural solids can expand into more work than direct painting.
            long remaining = 8L * hits.size();
            for (int i = 0; i < hits.size(); i++) {
                int f = hits.getInt(i);
                // Filter before slot assignment, not in paintProjection: a later grass
                // write must not evict the only surviving ground cell on cache hits.
                if (PredictionVegetationTraits.omitGroundCover(boxes.state(f), boxes.coordinate(f, 1), step)) continue;
                int layer = f < tile.cityFeatures() ? 0 : tile.template(f) ? 1 : 2;
                boolean conditional = layer != 0 && PredictionPlantSupport.needsCheck(boxes.state(f), layer == 1);
                if (layer != previous) { first = size; previous = layer; }
                int minX = Math.max(x0, (dx + boxes.coordinate(f, 0)) >> shift);
                int minY = Math.max(0, (boxes.coordinate(f, 1) - by) >> shift);
                int minZ = Math.max(z0, (dz + boxes.coordinate(f, 2)) >> shift);
                int maxX = Math.min(x1, 1 + ((dx + boxes.coordinate(f, 3) - 1) >> shift));
                int maxY = Math.min(32, 1 + ((boxes.coordinate(f, 4) - by - 1) >> shift));
                int maxZ = Math.min(z1, 1 + ((dz + boxes.coordinate(f, 5) - 1) >> shift));
                if (minX >= maxX || minY >= maxY || minZ >= maxZ) continue;
                remaining -= (maxX - minX) * (maxZ - minZ) * (maxY - minY);
                if (remaining < 0) return null;
                for (int y = minY; y < maxY; y++) for (int z = minZ; z < maxZ; z++) {
                    for (int x = minX; x < maxX; x++) {
                        int cell = (y << 10) | (z << 5) | x;
                        int slot = slots[cell];
                        // Validate against this layer's live prefix; stale slots need no clearing.
                        if (conditional || slot < first || slot >= size || (int) entries[slot] != cell) {
                            if (size == MAX_CELLS) return null;
                            if (size == entries.length) entries = Arrays.copyOf(entries, size * 2);
                            slots[cell] = (short) (slot = size++);
                        }
                        entries[slot] = ((long) f << 32) | cell;
                    }
                }
            }
            return Arrays.copyOf(entries, size);
        }
    }

    // Guarded by the owning source's monitor. No reference to tiles, states or mappers.
    // Replacement retires the whole tile unless its geometry and layer partition survived.
    private record Entry(long[] cells, VoxyPredictionBridge.Retention lease) {
        long bytes() { return cost(cells); }
    }
    private final LinkedHashMap<Key, Entry> frames = new LinkedHashMap<>(64, .75f, true);
    private final HashMap<PredictionTileKey, Set<Key>> byTile = new HashMap<>();
    private long bytes;
    private long hits;

    long bytes() { return bytes; }
    long hits() { return hits; }
    private static long cost(long[] cells) { return 512L + cells.length * 8L; }

    long[] get(Key key) {
        Entry entry = frames.get(key);
        if (entry == null) return null;
        hits++;
        return entry.cells;
    }

    void put(Key key, long[] cells, long limit, PredictionVoxySource source) {
        long cost = cost(cells);
        if (cells.length == 0 || cost > limit || frames.containsKey(key)) return;
        trim(limit - cost);
        var lease = source.retainSection(cost);
        if (lease == null) return;
        frames.put(key, new Entry(cells, lease));
        byTile.computeIfAbsent(key.tile, ignored -> new HashSet<>()).add(key);
        bytes += cost;
    }

    private void release(Entry entry) {
        bytes -= entry.bytes();
        entry.lease.close();
    }

    void retire(PredictionTileKey tile) {
        Set<Key> keys = byTile.remove(tile);
        if (keys != null) for (Key key : keys) release(frames.remove(key));
    }

    void trim(long limit) {
        while (bytes > limit && !frames.isEmpty()) {
            var iterator = frames.entrySet().iterator();
            var oldest = iterator.next();
            Key key = oldest.getKey();
            release(oldest.getValue());
            iterator.remove();
            var keys = byTile.get(key.tile);
            keys.remove(key);
            if (keys.isEmpty()) byTile.remove(key.tile);
        }
    }
}
