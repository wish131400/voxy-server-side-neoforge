package dev.xantha.vss.client.prediction;

import it.unimi.dsi.fastutil.HashCommon;
import java.util.AbstractSet;
import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Only the backing index uses mixed keys. Iterators and planning use packed X/Z throughout. */
final class PredictionColumnSet extends AbstractSet<Long> implements PredictionInputSnapshots.SetSource<Long> {
    private final Set<Long> index;
    private PredictionColumnSet previous;

    private PredictionColumnSet(Set<Long> index) { this.index = index; }

    static Set<Long> concurrent() { return new PredictionColumnSet(ConcurrentHashMap.newKeySet()); }
    static Set<Long> tracked() { return new PredictionColumnSet(PredictionInputSnapshots.concurrentSet()); }

    @Override public int size() { return index.size(); }
    @Override public boolean contains(Object value) { return value instanceof Long key && index.contains(HashCommon.mix(key.longValue())); }
    @Override public boolean add(Long key) { return index.add(HashCommon.mix(key.longValue())); }
    @Override public boolean remove(Object value) { return value instanceof Long key && index.remove(HashCommon.mix(key.longValue())); }
    @Override public void clear() { index.clear(); }

    @Override public Iterator<Long> iterator() {
        var it = index.iterator();
        return new Iterator<>() {
            public boolean hasNext() { return it.hasNext(); }
            public Long next() { return HashCommon.invMix(it.next().longValue()); }
            public void remove() { it.remove(); }
        };
    }

    @Override public synchronized Set<Long> snapshot() {
        Set<Long> copy = PredictionInputSnapshots.columnSnapshot(index);
        if (previous == null || previous.index != copy) previous = new PredictionColumnSet(copy);
        return previous;
    }
}
