package dev.xantha.vss.compat;

import it.unimi.dsi.fastutil.longs.AbstractLong2ByteMap;
import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongComparator;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import java.util.NoSuchElementException;

/**
 * Hands the pending root columns of one Voxy ring to its per-frame budget nearest first.
 * Positions and the centre are in root columns (512 blocks). Render thread only; a new
 * instance is needed after the ring changes its pending operations.
 */
public final class VoxyRootOrder implements ObjectIterator<Long2ByteMap.Entry> {
    private final Long2ByteOpenHashMap operations;
    private final long[] sequence;
    private int next;

    public VoxyRootOrder(Long2ByteOpenHashMap operations, int centerX, int centerZ) {
        this.operations = operations;
        var additions = new LongArrayList();
        var removals = new LongArrayList();
        var pending = operations.long2ByteEntrySet().fastIterator();
        while (pending.hasNext()) {
            var entry = pending.next();
            // An addition cancelled before it was handed out needs no native call.
            if (entry.getByteValue() == 0) pending.remove();
            else (entry.getByteValue() > 0 ? additions : removals).add(entry.getLongKey());
        }
        LongComparator nearest = (a, b) -> Long.compare(
                distanceSquared(a, centerX, centerZ), distanceSquared(b, centerX, centerZ));
        additions.sort(nearest);
        removals.sort(nearest.reversed());
        // Alternate, so that repeated long teleports cannot pile up roots that wait for removal.
        sequence = new long[additions.size() + removals.size()];
        for (int i = 0, out = 0; out < sequence.length; i++) {
            if (i < additions.size()) sequence[out++] = additions.getLong(i);
            if (i < removals.size()) sequence[out++] = removals.getLong(i);
        }
    }

    private static long distanceSquared(long column, int centerX, int centerZ) {
        long dx = (long) (int) column - centerX, dz = (column >> 32) - centerZ;
        return dx * dx + dz * dz;
    }

    @Override public boolean hasNext() { return next < sequence.length; }

    @Override public Long2ByteMap.Entry next() {
        if (!hasNext()) throw new NoSuchElementException();
        long column = sequence[next++];
        return new AbstractLong2ByteMap.BasicEntry(column, operations.get(column));
    }

    @Override public void remove() {
        if (next == 0) throw new IllegalStateException();
        operations.remove(sequence[next - 1]);
    }
}
