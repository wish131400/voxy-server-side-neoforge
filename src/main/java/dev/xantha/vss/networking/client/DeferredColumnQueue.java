package dev.xantha.vss.networking.client;

import dev.xantha.vss.common.PositionUtil;
import it.unimi.dsi.fastutil.ints.Int2ObjectAVLTreeMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.function.LongPredicate;

final class DeferredColumnQueue implements Iterable<Long> {
    private final Long2ObjectOpenHashMap<Entry> columns = new Long2ObjectOpenHashMap<>();
    private final ArrayList<Entry> active = new ArrayList<>();
    private final Rings urgent = new Rings(), normal = new Rings();
    private final int maxColumns;
    private int centerCx = Integer.MIN_VALUE, centerCz = Integer.MIN_VALUE;
    private boolean moved;
    private int queued;

    DeferredColumnQueue(int maxColumns) {
        this.maxColumns = Math.max(1, maxColumns);
    }

    boolean contains(long packed) { return columns.containsKey(packed); }
    int size() { return active.size(); }
    int queuedEntries() { return queued; }

    @Override
    public Iterator<Long> iterator() { return columns.keySet().iterator(); }

    void clear() {
        columns.clear();
        active.clear();
        normal.clear();
        urgent.clear();
        queued = 0;
        moved = false;
        centerCx = centerCz = Integer.MIN_VALUE;
    }

    boolean remove(long packed) {
        Entry entry = columns.remove(packed);
        if (entry == null) return false;
        unlink(entry);
        Entry last = active.remove(active.size() - 1);
        if (last != entry) {
            active.set(entry.slot, last);
            last.slot = entry.slot;
        }
        return true;
    }

    void recenter(int playerCx, int playerCz) {
        if (playerCx == centerCx && playerCz == centerCz) return;
        centerCx = playerCx;
        centerCz = playerCz;
        // A full request window can skip polling for several ticks. Only the
        // next poll or capacity eviction needs distances at the latest center.
        moved = true;
        queued = active.size();
    }

    void defer(long packed) { defer(packed, false); }
    void defer(long packed, boolean priority) { offer(packed, priority, false); }
    void requeue(long packed, boolean priority) { offer(packed, priority, true); }

    private void offer(long packed, boolean priority, boolean retry) {
        Entry entry = columns.get(packed);
        if (entry == null) {
            if (active.size() >= maxColumns && !makeRoom(packed, priority)) return;
            entry = new Entry(packed, active.size());
            columns.put(packed, entry);
            active.add(entry);
        } else {
            if (moved) {
                entry.urgent |= priority;
                return;
            }
            if (!retry && entry.bucket != null && (!priority || entry.urgent)) return;
            unlink(entry);
        }
        entry.urgent |= priority;
        if (!moved) enqueue(entry);
        queued++;
    }

    private boolean makeRoom(long packed, boolean priority) {
        refreshRings();
        Rings candidates = priority && normal.empty() ? urgent : normal;
        if (candidates.empty()) return false;
        Bucket far = candidates.last();
        if ((!priority || candidates == urgent) && ringFor(packed) >= far.ring) return false;
        return remove(far.tail.packed);
    }

    LongList pollClosestCandidates(int maxAttempts) {
        int count = Math.min(queued, Math.max(0, maxAttempts));
        LongArrayList candidates = new LongArrayList(count);
        pollInto(count, candidates);
        return candidates;
    }

    /** A poll detaches the ring link, never the membership entry. */
    void pollInto(int maxAttempts, LongArrayList candidates) {
        int count = Math.min(queued, Math.max(0, maxAttempts));
        if (count == 0) return;
        refreshRings();
        while (count-- > 0) {
            Entry entry = (urgent.empty() ? normal : urgent).first().head;
            unlink(entry);
            candidates.add(entry.packed);
        }
    }

    /** Restore only detached members. Sent or discarded columns must stay removed. */
    void restoreDeferred(LongArrayList candidates, java.util.function.LongPredicate dirty) {
        if (moved) return; // The next poll rebuilds all links from active membership.
        for (int i = 0; i < candidates.size(); i++) {
            Entry entry = columns.get(candidates.getLong(i));
            if (entry == null || entry.bucket != null) continue;
            entry.urgent = dirty.test(entry.packed);
            enqueue(entry);
            queued++;
        }
    }

    void compact() {
        moved = true;
        queued = active.size();
    }

    LongOpenHashSet matchingOutside(int x, int z, int radius, LongPredicate matches) {
        LongOpenHashSet result = new LongOpenHashSet();
        // Ring links can still refer to an older center until the next poll.
        for (int i = 0; i < active.size(); i++) {
            long packed = active.get(i).packed;
            if (PositionUtil.isOutOfRange(packed, x, z, radius) && matches.test(packed)) result.add(packed);
        }
        return result;
    }

    private void refreshRings() {
        if (!moved) return;
        normal.clear();
        urgent.clear();
        for (int i = 0; i < active.size(); i++) enqueue(active.get(i));
        moved = false;
    }

    private int ringFor(long packed) {
        if (centerCx == Integer.MIN_VALUE || centerCz == Integer.MIN_VALUE) return 0;
        return PositionUtil.chebyshevDistance(PositionUtil.unpackX(packed), PositionUtil.unpackZ(packed), centerCx, centerCz);
    }

    private void enqueue(Entry entry) {
        Bucket bucket = (entry.urgent ? urgent : normal).bucket(ringFor(entry.packed));
        entry.bucket = bucket;
        entry.previous = bucket.tail;
        entry.next = null;
        if (bucket.tail == null) bucket.head = entry;
        else bucket.tail.next = entry;
        bucket.tail = entry;
    }

    private void unlink(Entry entry) {
        if (moved) {
            queued--;
            return;
        }
        Bucket bucket = entry.bucket;
        if (bucket == null) return;
        queued--;
        if (entry.previous == null) bucket.head = entry.next;
        else entry.previous.next = entry.next;
        if (entry.next == null) bucket.tail = entry.previous;
        else entry.next.previous = entry.previous;
        if (bucket.head == null) (entry.urgent ? urgent : normal).remove(bucket.ring);
        entry.bucket = null;
        entry.next = entry.previous = null;
    }

    // Membership is already unique in columns. Link the same entries directly
    // instead of hashing every position into two more sets on every chunk crossing.
    private static final class Entry {
        final long packed;
        int slot;
        boolean urgent;
        Bucket bucket;
        Entry previous, next;
        Entry(long packed, int slot) { this.packed = packed; this.slot = slot; }
    }

    private static final class Bucket {
        final int ring;
        Entry head, tail;
        Bucket(int ring) { this.ring = ring; }
    }

    private static final class Rings {
        private final Int2ObjectOpenHashMap<Bucket> index = new Int2ObjectOpenHashMap<>();
        private final Int2ObjectAVLTreeMap<Bucket> ordered = new Int2ObjectAVLTreeMap<>();

        Bucket bucket(int ring) {
            Bucket bucket = index.get(ring);
            if (bucket == null) {
                bucket = new Bucket(ring);
                index.put(ring, bucket);
                ordered.put(ring, bucket);
            }
            return bucket;
        }
        boolean empty() { return ordered.isEmpty(); }
        Bucket first() { return index.get(ordered.firstIntKey()); }
        Bucket last() { return index.get(ordered.lastIntKey()); }
        void remove(int ring) { index.remove(ring); ordered.remove(ring); }
        void clear() { index.clear(); ordered.clear(); }
    }
}
