package dev.xantha.vss.compat;

import java.util.*;
import it.unimi.dsi.fastutil.longs.Long2LongLinkedOpenHashMap;

/** Native sections fit inside one aligned 512-block region at every supported LOD. */
final class VoxyPendingSections extends AbstractSet<Long> {
    // One entry per position also records its first invalidation. Repeated edits
    // cannot reset the wait measurement or push older work to the tail.
    private final Long2LongLinkedOpenHashMap positions = new Long2LongLinkedOpenHashMap();
    private final long[] waits = new long[512];
    private long claims;
    private final Map<Long, Set<Long>> regions = new LinkedHashMap<>();
    private final Map<Long,Set<Long>> urgent = new HashMap<>();
    private final Map<Long, Set<Long>> coarse = new HashMap<>();
    private final Map<Long, Integer> uploadedRoots = new HashMap<>();
    private final Map<Long, Integer> coveredRegions = new HashMap<>();
    private final PriorityQueue<Long> order = new PriorityQueue<>(Comparator
            .comparingDouble((Long region) -> priority(region)).thenComparingLong(Long::longValue));
    private final PriorityQueue<Long> urgentOrder = new PriorityQueue<>(order.comparator());
    private final PriorityQueue<Long> coverageOrder = new PriorityQueue<>(Comparator
            .comparingDouble((Long region) -> coveragePriority(region)).thenComparingLong(Long::longValue));
    private volatile View view = new View(0, 0, 0, 0, 4, VoxyPredictionBridge.FlightLead.NONE);
    private View orderedView;
    private int turns;
    private record Ring(double x, double z, int radius) { }
    private Ring restore;
    private final TreeMap<Integer, ArrayDeque<Long>> ringBands = new TreeMap<>();
    synchronized void cancelRestore() { restore = null; ringBands.clear(); }
    synchronized void restoreRing(double x, double z, int radius) {
        cancelRestore();
        if (!positions.isEmpty()) restore = new Ring(x, z, radius);
    }
    // Only the notification worker indexes the bounded handoff area, once per enable.
    private void indexRing(Ring ring) {
        int reach = ring.radius + 128;
        for (int x=(int)Math.floor((ring.x-reach)/512); x<=(int)Math.floor((ring.x+reach)/512); x++)
            for (int z=(int)Math.floor((ring.z-reach)/512); z<=(int)Math.floor((ring.z+reach)/512); z++) {
                var bucket = regions.get(key(x,z));
                if (bucket == null) continue;
                for (long pos : bucket) {
                    int lod = VoxyPredictionBridge.level(pos);
                    if (lod > 4) continue;
                    int span = 32 << lod;
                    double dx = Math.abs((VoxyPredictionBridge.x(pos)+0.5)*span-ring.x);
                    double dz = Math.abs((VoxyPredictionBridge.z(pos)+0.5)*span-ring.z);
                    double distance = Math.max(dx,dz);
                    double gap = Math.max(0, Math.abs(distance-ring.radius)-span/2);
                    if (gap > 128 || distance+span/2 < ring.radius-32) continue;
                    int rank = (int)(gap/32)*5 + 4-lod;
                    ringBands.computeIfAbsent(rank, ignored -> new ArrayDeque<>()).add(pos);
                }
            }
        if (ringBands.isEmpty()) cancelRestore();
    }
    private Long nextRing() {
        while (!ringBands.isEmpty()) {
            var band = ringBands.firstEntry().getValue();
            Long pos = band.removeFirst();
            if (band.isEmpty()) ringBands.pollFirstEntry();
            if (ringBands.isEmpty()) restore = null;
            if (positions.containsKey(pos.longValue())) return pos;
        }
        return null;
    }
    private long coverageTurns, oldestTurns;
    record View(int x, int z, int lookX, int lookZ, int coverageRange, VoxyPredictionBridge.FlightLead lead) { }
    /** Publication is cheap on the render thread; only the consumer rebuilds region priorities. */
    void view(double x, double z, double lookX, double lookZ) {
        view(x, z, lookX, lookZ, 4096);
    }
    void view(double x, double z, double lookX, double lookZ, int distance) {
        view(x, z, lookX, lookZ, distance, VoxyPredictionBridge.FlightLead.NONE);
    }
    void view(double x, double z, double lookX, double lookZ, int distance, VoxyPredictionBridge.FlightLead lead) {
        view = new View((int)Math.floor(x / 64), (int)Math.floor(z / 64),
                (int)Math.round(lookX * 4), (int)Math.round(lookZ * 4), Math.max(2, distance / 1024), lead);
    }
    synchronized void rootUploaded(long pos, boolean drawable) {
        if (VoxyPredictionBridge.level(pos) != 4) return;
        long region = region(pos);
        if (drawable) {
            if (uploadedRoots.merge(pos, 1, Integer::sum) != 1) return;
            // PriorityQueue.remove scans the heap even for an absent region.
            if (coveredRegions.merge(region, 1, Integer::sum) == 1 && !coverageOrder.isEmpty()
                    && coarse.containsKey(region) && coverageRegion(region)) coverageOrder.remove(region);
        } else if (uploadedRoots.containsKey(pos)
                && uploadedRoots.compute(pos, (key, count) -> count == 1 ? null : count - 1) == null) {
            if (coveredRegions.compute(region, (key, count) -> count == 1 ? null : count - 1) == null
                    && coarse.containsKey(region) && coverageRegion(region)) coverageOrder.add(region);
        }
    }
    private boolean coverageRegion(long region) {
        if (orderedView == null) return false;
        double dx = (int)(region >> 32) + 0.5 - orderedView.x() / 8.0;
        double dz = (int)region + 0.5 - orderedView.z() / 8.0;
        int range = orderedView.coverageRange();
        return dx * dx + dz * dz <= (long) range * range
                && (Math.abs(dx) <= 1 && Math.abs(dz) <= 1
                    || dx * orderedView.lookX() + dz * orderedView.lookZ() >= 0
                    || onRoute(dx, dz, orderedView.lead()));
    }
    private static boolean onRoute(double x, double z, VoxyPredictionBridge.FlightLead lead) {
        int length2 = lead.x()*lead.x() + lead.z()*lead.z();
        double along = x*lead.x() + z*lead.z(), cross = x*lead.z() - z*lead.x();
        return along > 0 && along <= length2 && cross*cross <= 9.0*length2;
    }
    private double coveragePriority(long region) {
        View v = orderedView;
        if (v == null || v.lead().equals(VoxyPredictionBridge.FlightLead.NONE)) return priority(region);
        double x = (int)(region >> 32) + 0.5 - v.x()/8.0, z = (int)region + 0.5 - v.z()/8.0;
        double distance = x*x + z*z;
        // An empty root on the flight path should not wait behind an equally
        // distant side region when looking sideways. Keep immediate holes first.
        if (distance <= 2) return distance;
        return 2 + distance * (onRoute(x, z, v.lead()) ? 0.25 : 1);
    }
    synchronized void promote(long pos) {
        if(!positions.containsKey(pos))return;
        long region=region(pos);
        urgent.computeIfAbsent(region, key -> {
            // The first poll builds the heap from urgent using the latest view.
            if (orderedView != null) urgentOrder.add(key);
            return new LinkedHashSet<>();
        }).add(pos);
    }
    private double priority(long region) {
        View v = orderedView==null ? view : orderedView;
        double dx = (int)(region >> 32) * 512.0 + 256 - v.x() * 64.0;
        double dz = (int)region * 512.0 + 256 - v.z() * 64.0;
        double distance = Math.max(0, Math.abs(dx) - 256) * Math.max(0, Math.abs(dx) - 256)
                + Math.max(0, Math.abs(dz) - 256) * Math.max(0, Math.abs(dz) - 256);
        return distance * (dx * v.lookX() + dz * v.lookZ() < 0 ? 2 : 1);
    }
    /** Preserve coverage and region rotation while giving old positions a bounded share. */
    synchronized Long poll() { return poll(pos -> { }); }
    synchronized Long poll(java.util.function.LongConsumer claimed) { return poll(claimed, System.nanoTime()); }
    synchronized Long poll(java.util.function.LongConsumer claimed, long now) {
        if (positions.isEmpty()) return null;
        if (!view.equals(orderedView)) {
            orderedView = view; order.clear(); order.addAll(regions.keySet());
            urgentOrder.clear();urgentOrder.addAll(urgent.keySet());
            coverageOrder.clear();
            for (long region : coarse.keySet())
                if (!coveredRegions.containsKey(region) && coverageRegion(region)) coverageOrder.add(region);
        }
        if (restore != null) {
            if (Math.abs(orderedView.x()*64.0-restore.x)>192 || Math.abs(orderedView.z()*64.0-restore.z)>192)
                cancelRestore();
            else if (ringBands.isEmpty()) indexRing(restore);
        }
        int turn = ++turns & 7;
        if ((turn == 4 || turn == 7) && now - positions.get(positions.firstLongKey()) >= 500_000_000L) {
            long pos = positions.firstLongKey();
            oldestTurns++;
            claim(pos, claimed); return pos;
        }
        if ((turn == 2 || turn == 6 || restore != null && turn == 5 || turn == 3 && !orderedView.lead().equals(VoxyPredictionBridge.FlightLead.NONE))
                && !coverageOrder.isEmpty()) {
            coverageTurns++;
            long pos = coarse.get(coverageOrder.peek()).iterator().next();
            claim(pos, claimed); return pos;
        }
        // Borrow unused coverage turns. Old work and live mesh requests keep their turns.
        if (restore != null && turn != 0 && (turn != 3 || urgent.isEmpty())) {
            Long pos = nextRing();
            if (pos != null) { claim(pos, claimed); return pos; }
        }
        if (turn != 0 && !urgent.isEmpty()) {
            long pos = urgent.get(urgentOrder.peek()).iterator().next();
            claim(pos, claimed); return pos;
        }
        Long region = turn == 0 ? regions.keySet().iterator().next() : order.peek();
        if (region == null) return null;
        // Ordinary turns prioritize the chosen region. The oldest-region turn
        // keeps the rest of the horizon moving while visible updates stream in.
        Set<Long> roots = turn == 0 ? null : coarse.get(region);
        long pos = (roots == null ? regions.get(region) : roots).iterator().next();
        claim(pos, claimed);
        if (turn == 0) {
            Set<Long> remaining = regions.remove(region);
            if (remaining != null) regions.put(region, remaining);
        }
        return pos;
    }
    private void claim(long pos, java.util.function.LongConsumer claimed) {
        claimed.accept(pos);
        waits[(int) (claims++ % waits.length)] = System.nanoTime() - positions.get(pos);
        remove(pos);
    }
    private static long key(int x, int z) { return (long)x << 32 | z & 0xffffffffL; }
    private static long region(long position) {
        int shift = 4 - VoxyPredictionBridge.level(position);
        if (shift < 0)
            return key(VoxyPredictionBridge.x(position) << -shift, VoxyPredictionBridge.z(position) << -shift);
        return key(VoxyPredictionBridge.x(position) >> shift, VoxyPredictionBridge.z(position) >> shift);
    }
    synchronized void defer(long position) {
        // Repeated edits to an in-flight mesh need no new boxed key or timestamp.
        if (!positions.containsKey(position)) insert(position);
    }
    @Override public synchronized boolean add(Long position) {
        if (positions.containsKey(position.longValue())) return false;
        insert(position);
        return true;
    }
    private void insert(Long position) {
        positions.put(position.longValue(), System.nanoTime());
        long region = region(position);
        Set<Long> bucket = regions.get(region);
        if (bucket == null) {
            bucket = new LinkedHashSet<>(); regions.put(region, bucket);
            if (orderedView != null) order.add(region);
        }
        bucket.add(position);
        if (VoxyPredictionBridge.level(position) == 4) {
            coarse.computeIfAbsent(region, key -> {
                if (!coveredRegions.containsKey(region) && coverageRegion(region)) coverageOrder.add(region);
                return new LinkedHashSet<>();
            }).add(position);
        }
    }
    @Override public synchronized boolean remove(Object value) {
        if (!(value instanceof Long position) || !positions.containsKey(position.longValue())) return false;
        positions.remove(position.longValue());
        if (positions.isEmpty()) cancelRestore();
        long key = region(position); Set<Long> bucket = regions.get(key);
        Set<Long> promoted=urgent.get(key);
        if(promoted!=null && promoted.remove(position) && promoted.isEmpty()) {
            urgent.remove(key);urgentOrder.remove(key);
        }
        if (VoxyPredictionBridge.level(position) == 4) {
            Set<Long> roots = coarse.get(key);
            if (roots != null && roots.remove(position) && roots.isEmpty()) {
                coarse.remove(key);
                if (!coverageOrder.isEmpty() && !coveredRegions.containsKey(key) && coverageRegion(key))
                    coverageOrder.remove(key);
            }
        }
        bucket.remove(position);
        if (bucket.isEmpty()) { regions.remove(key); order.remove(key); }
        return true;
    }
    @Override public synchronized void clear() {
        cancelRestore();
        positions.clear(); regions.clear(); urgent.clear(); coarse.clear();
        order.clear(); urgentOrder.clear(); coverageOrder.clear(); orderedView = null; turns = 0;
    }
    synchronized void resetUploads() {
        uploadedRoots.clear();
        coveredRegions.clear();
        coverageOrder.clear();
        orderedView = null;
    }
    synchronized Map<String, Object> coverageDiagnostics() {
        long oldest = positions.isEmpty() ? 0 : System.nanoTime() - positions.get(positions.firstLongKey());
        long[] sorted = Arrays.copyOf(waits, (int) Math.min(claims, waits.length));
        Arrays.sort(sorted);
        long p95 = sorted.length == 0 ? 0 : sorted[(sorted.length * 95 - 1) / 100];
        return Map.of("priorityPublications", coverageTurns, "drawableRootRegions", coveredRegions.size(),
                "pendingPriorityRegions", coverageOrder.size(), "oldestPendingNanos", oldest,
                "claimed", claims, "oldestTurns", oldestTurns, "queueWaitP95Nanos", p95);
    }
    @Override public synchronized boolean contains(Object value) { return value instanceof Long key && positions.containsKey(key.longValue()); }
    @Override public synchronized int size() { return positions.size(); }
    @Override public synchronized Iterator<Long> iterator() {
        Iterator<Long> iterator = new ArrayList<Long>(positions.keySet()).iterator();
        return new Iterator<>() {
            Long current;
            public boolean hasNext() { return iterator.hasNext(); }
            public Long next() { return current = iterator.next(); }
            public void remove() { if (current == null) throw new IllegalStateException(); VoxyPendingSections.this.remove(current); current = null; }
        };
    }
    synchronized boolean intersects(int minX, int minZ, int maxX, int maxZ) {
        if (regions.isEmpty()) return false;
        int firstX = minX >> 5, firstZ = minZ >> 5, lastX = maxX >> 5, lastZ = maxZ >> 5;
        long count = ((long)lastX - firstX + 1) * ((long)lastZ - firstZ + 1);
        if (count == 1 || count < regions.size()) {
            for (int z = firstZ; z <= lastZ; z++) for (int x = firstX; x <= lastX; x++) {
                Long region = key(x, z);
                if (intersects(region, regions.get(region), minX, minZ, maxX, maxZ)) return true;
            }
        } else for (var entry : regions.entrySet()) {
            int x = (int)(entry.getKey() >> 32), z = (int)(long)entry.getKey();
            if (x >= firstX && x <= lastX && z >= firstZ && z <= lastZ
                    && intersects(entry.getKey(), entry.getValue(), minX, minZ, maxX, maxZ)) return true;
        }
        return false;
    }
    private boolean intersects(Long region, Set<Long> bucket, int minX, int minZ, int maxX, int maxZ) {
        if (bucket == null) return false;
        // Both callers already checked region overlap. A pending LOD 4 root
        // spans the entire region, even if many fine edits precede it.
        if (bucket.size() > 1 && !coarse.isEmpty() && coarse.containsKey(region)) return true;
        for (long position : bucket) {
            long span = 2L << VoxyPredictionBridge.level(position);
            long x = (long)VoxyPredictionBridge.x(position)*span, z = (long)VoxyPredictionBridge.z(position)*span;
            if (x <= maxX && z <= maxZ && x + span > minX && z + span > minZ) return true;
        }
        return false;
    }
}
