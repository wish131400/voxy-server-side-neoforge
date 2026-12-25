package dev.xantha.vss.networking.server.broadcast;

import java.util.*;

/** Built once per dimension per broadcast. Both search strategies preserve signed X/Z order. */
final class PlayerBuckets<T> {
    private final Map<Long, List<T>> buckets = new HashMap<>();
    private List<Long> ordered;

    static long key(int x, int z) { return ((long) x << 32) | (z & 0xffffffffL); }

    void add(long key, T player) {
        buckets.computeIfAbsent(key, ignored -> new ArrayList<>()).add(player);
        ordered = null;
    }

    List<T> candidates(int minX, int maxX, int minZ, int maxZ) {
        List<T> result = new ArrayList<>();
        long width = (long) maxX - minX + 1, height = (long) maxZ - minZ + 1;
        if (width <= 0 || height <= 0) return result;
        if (width > buckets.size() || width * height > buckets.size()) {
            if (ordered == null) {
                ordered = new ArrayList<>(buckets.keySet());
                ordered.sort((a, b) -> Long.compare(a ^ 0x80000000L, b ^ 0x80000000L));
            }
            for (long key : ordered) {
                int x = (int) (key >> 32), z = (int) key;
                if (x > maxX) break;
                if (x >= minX && z >= minZ && z <= maxZ) result.addAll(buckets.get(key));
            }
        } else {
            for (long x = minX; x <= maxX; x++) for (long z = minZ; z <= maxZ; z++) {
                var players = buckets.get(key((int) x, (int) z));
                if (players != null) result.addAll(players);
            }
        }
        return result;
    }
}
