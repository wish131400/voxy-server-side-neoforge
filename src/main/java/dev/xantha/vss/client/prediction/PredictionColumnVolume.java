package dev.xantha.vss.client.prediction;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.IntUnaryOperator;

/** Immutable vertical runs. Air is implicit; each run stores bottom, top, block and fluid kind. */
public final class PredictionColumnVolume {
    static final int MAX_RUNS = 4096;
    private static final int[] EMPTY_RUNS = new int[0];
    private static final Palette PALETTE = new Palette();
    private static final PredictionColumnVolume EMPTY = new PredictionColumnVolume(EMPTY_RUNS);
    private static final ThreadLocal<RunBuffer> BUFFERS = ThreadLocal.withInitial(RunBuffer::new);

    // Only numeric ids are interned. A code keeps its meaning for the lifetime
    // of every volume, even if a later session assigns different registry ids.
    private static final class Palette {
        private static final int LIMIT = 1 << 12;
        private static final int MASK = LIMIT - 1;
        private static final int SLOTS = LIMIT * 2;
        private static final int SHIFT = Integer.numberOfLeadingZeros(SLOTS - 1);
        // A nonzero entry contains (id + 1) in the high bits and the code in
        // the low bits. No removals, rehashing or torn key/value observations.
        private final AtomicLongArray entries = new AtomicLongArray(SLOTS);
        private final AtomicIntegerArray ids = new AtomicIntegerArray(LIMIT);
        private volatile int size;

        int encode(int id) {
            long key = (id + 1L) << 12;
            int slot = (id * 0x9e3779b9) >>> SHIFT;
            // Observe saturation before probing, so a racing last insertion
            // is either visible here or rechecked under the writer lock.
            boolean full = size == LIMIT;
            for (;;) {
                long entry = entries.getAcquire(slot);
                if (entry == 0) return full ? -1 : insert(slot, key, id);
                if ((entry & ~((long) MASK)) == key) return (int) entry & MASK;
                slot = (slot + 1) & (SLOTS - 1);
            }
        }

        private synchronized int insert(int slot, long key, int id) {
            long entry;
            while ((entry = entries.get(slot)) != 0) {
                if ((entry & ~((long) MASK)) == key) return (int) entry & MASK;
                slot = (slot + 1) & (SLOTS - 1);
            }
            int code = size;
            if (code == LIMIT) return -1;
            ids.setRelease(code, id);
            entries.setRelease(slot, key | code);
            size = code + 1;
            return code;
        }
    }

    // Two signed world endpoints biased by 96, a palette code, and the fluid kind.
    // The storage form is canonical, including for negative heights and large mod ids.
    private static final int BIAS = 96;
    private final int[] words;
    // null: in-word codes; nonempty: parallel full ids; EMPTY_RUNS: original wide tuples.
    private final int[] blocks;
    private final int hash;

    private static final class RunBuffer {
        int[] values = new int[64];
        boolean inUse;
    }

    PredictionColumnVolume(int[] runs) {
        this(runs, runs == null ? -1 : runs.length);
    }

    /** Public LOD integration factory; intervals are [bottom, top, block registry ID, fluid kind]. */
    public static PredictionColumnVolume ofRuns(int[] runs) { return new PredictionColumnVolume(runs); }

    // Copy directly from the live prefix of a scratch buffer. No scratch storage escapes.
    PredictionColumnVolume(int[] source, int length) {
        if (length < 0 || (length & 3) != 0 || length > MAX_RUNS * 4 || length > source.length)
            throw new IllegalArgumentException("Invalid column runs");
        int previous = Integer.MIN_VALUE, h = 1;
        for (int i = 0; i < length; i += 4) {
            int lo = source[i], hi = source[i+1], id = source[i+2], fluid = source[i+3];
            if (lo < previous || hi <= lo || id < 0 || fluid < 0 || fluid > 2)
                throw new IllegalArgumentException("Invalid column interval");
            previous = hi;
            h = (((h * 31 + lo) * 31 + hi) * 31 + id) * 31 + fluid;
        }
        hash = h;
        if (length != 0 && (source[0] < -BIAS || previous >= 512 - BIAS)) {
            words = Arrays.copyOf(source, length);
            blocks = EMPTY_RUNS;
            return;
        }
        words = new int[length / 4];
        boolean overflow = false;
        for (int j = 0; j < words.length; j++) {
            int i = j << 2;
            int code = PALETTE.encode(source[i+2]);
            if (code < 0) overflow = true;
            words[j] = (source[i] + BIAS) | (source[i+1] + BIAS) << 9
                    | (code & Palette.MASK) << 18 | source[i+3] << 30;
        }
        // A miss is permanent only after saturation. Thus equal streams always
        // choose the same representation, including a mixed hit/miss column.
        blocks = overflow ? new int[words.length] : null;
        if (overflow) for (int j = 0; j < words.length; j++) blocks[j] = source[4*j+2];
    }

    static PredictionColumnVolume sample(int minY, int height, IntUnaryOperator blockAt, IntUnaryOperator fluidOf) {
        return sample(minY, height, blockAt, fluidOf, null);
    }

    static PredictionColumnVolume sample(int minY, int height, IntUnaryOperator blockAt,
                                         IntUnaryOperator fluidOf, PredictionColumnVolume adjacent) {
        if (height < 1 || height > MAX_RUNS || (long) minY + height > Integer.MAX_VALUE)
            throw new IllegalArgumentException("Unsupported column height");
        RunBuffer buffer = BUFFERS.get();
        // Block queries may reenter sampling. Nested calls must not overwrite
        // the outer scan, and no scratch array may escape into a column.
        if (buffer.inUse) buffer = new RunBuffer();
        buffer.inUse = true;
        try {
            int[] result = buffer.values;
            int size = 0, start = minY, previous = -1;
            for (int offset = 0; offset <= height; offset++) {
                int y = minY + offset;
                if ((y & 15) == 0 && Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
                int block = offset == height ? -1 : blockAt.applyAsInt(y);
                if (block == previous) continue;
                if (previous >= 0) {
                    if (size + 4 > result.length) {
                        int next = Math.min(MAX_RUNS * 4, Math.max(size + 4, result.length * 2));
                        buffer.values = result = Arrays.copyOf(result, next);
                    }
                    result[size++] = start; result[size++] = y;
                    result[size++] = previous; result[size++] = fluidOf.applyAsInt(previous);
                }
                start = y; previous = block;
            }
            if (size == 0) return EMPTY;
            // Compare the complete run stream, including caves, overhangs, materials and fluid kinds.
            if (adjacent != null && adjacent.matches(result, size)) return adjacent;
            return new PredictionColumnVolume(result, size);
        } finally {
            buffer.inUse = false;
        }
    }

    private boolean matches(int[] source, int length) {
        if (size() * 4 != length) return false;
        for (int j = 0; j < length; j += 4) {
            int i = j >> 2;
            if (bottom(i) != source[j] || top(i) != source[j+1]
                    || block(i) != source[j+2] || fluid(i) != source[j+3]) return false;
        }
        return true;
    }

    int size() { return blocks == EMPTY_RUNS ? words.length / 4 : words.length; }
    int bottom(int i) { return blocks == EMPTY_RUNS ? words[i * 4] : (words[i] & 511) - BIAS; }
    int top(int i) { return blocks == EMPTY_RUNS ? words[i * 4 + 1] : ((words[i] >>> 9) & 511) - BIAS; }
    int block(int i) {
        if (blocks != null) return blocks == EMPTY_RUNS ? words[i * 4 + 2] : blocks[i];
        return PALETTE.ids.getAcquire((words[i] >>> 18) & Palette.MASK);
    }
    int fluid(int i) { return blocks == EMPTY_RUNS ? words[i * 4 + 3] : words[i] >>> 30; }
    int minY() { return size() == 0 ? 0 : bottom(0); }
    int maxY() { return size() == 0 ? 0 : top(size() - 1); }
    long bytes() {
        long array = 16L + 8L * ((words.length + 1) / 2);
        return 24L + array + (blocks != null && blocks != EMPTY_RUNS ? array : 0);
    }

    int blockAt(int y) {
        for (int i = 0; i < size(); i++) {
            if (bottom(i) > y) break;
            if (top(i) > y) return block(i);
        }
        return ClientColumnSample.NO_BLOCK;
    }

    /**
     * This column with some of its solid blocks exchanged. blocks[i] is the registry ID for the block at bottom + i, or NO_BLOCK
     * to keep the one there. Air and fluids stay as they are, whatever is given for them.
     */
    PredictionColumnVolume withBlocks(int bottom, int[] blocks) {
        int[] runs = new int[(size() + 2 * blocks.length) * 4];
        int length = 0;
        for (int i = 0; i < size(); i++) {
            int y = bottom(i), end = top(i);
            while (y < end) {
                int given = fluid(i) != 0 || y < bottom || y >= bottom + blocks.length ? ClientColumnSample.NO_BLOCK : blocks[y - bottom];
                int next = given != ClientColumnSample.NO_BLOCK || fluid(i) == 0 && y >= bottom && y < bottom + blocks.length ? y + 1
                        : fluid(i) == 0 && y < bottom ? Math.min(end, bottom) : end;
                int block = given == ClientColumnSample.NO_BLOCK ? block(i) : given;
                if (length != 0 && runs[length - 3] == y && runs[length - 2] == block && runs[length - 1] == fluid(i)) runs[length - 3] = next;
                else {
                    runs[length++] = y; runs[length++] = next;
                    runs[length++] = block; runs[length++] = fluid(i);
                }
                y = next;
            }
        }
        return new PredictionColumnVolume(Arrays.copyOf(runs, length));
    }

    boolean occupied(int y, boolean solidOnly) {
        for (int i = 0; i < size(); i++) {
            if (bottom(i) > y) return false;
            if (top(i) > y && (!solidOnly || fluid(i) == 0)) return true;
        }
        return false;
    }

    static PredictionColumnVolume empty() { return EMPTY; }

    int highestSolid() {
        for (int i = size() - 1; i >= 0; i--) if (fluid(i) == 0) return i;
        return -1;
    }

    ClientColumnSample asSample() {
        int solid = highestSolid();
        int solidTop = solid < 0 ? minY() : top(solid);
        int block = solid < 0 ? ClientColumnSample.NO_BLOCK : block(solid);
        return new ClientColumnSample(solidTop, solidTop, -1, block, 0, 0, 0, 0, 0,
                block == ClientColumnSample.NO_BLOCK ? ClientColumnSample.FLAG_NO_SURFACE : 0,
                0, block, block, ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN,
                ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN, this);
    }

    @Override public boolean equals(Object other) {
        return this == other || other instanceof PredictionColumnVolume v && hash == v.hash
                && Arrays.equals(words, v.words) && Arrays.equals(blocks, v.blocks);
    }
    @Override public int hashCode() { return hash; }
}
