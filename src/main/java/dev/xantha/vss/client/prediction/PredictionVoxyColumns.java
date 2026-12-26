package dev.xantha.vss.client.prediction;

import java.util.*;
import net.minecraft.world.level.block.state.BlockState;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Column;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Run;

/** Lossless tile-local palettes. Fine flat columns share immutable runs and lists. */
final class PredictionVoxyColumns {
    private final Map<Column, Column> columns = new HashMap<>();
    private final Palette palette = new Palette();

    Column retain(Column column) {
        // Do not keep entire old dictionaries alive through an unchanged cell.
        if (column.runs() instanceof Slice) return intern(column, column.runs());
        var previous = columns.putIfAbsent(column, column);
        if (previous != null) return previous;
        palette.bytes += 64L + 48L * column.runs().size();
        return column;
    }

    Column column(List<Run> input, String biome) {
        return column(input, biome, false);
    }

    Column column(List<Run> input, String biome, boolean cityGround) {
        // The caller may reuse input. Never put this lookup key in the map.
        return intern(new Column(input, biome, cityGround), input);
    }

    private Column intern(Column lookup, List<Run> input) {
        var previous = columns.get(lookup);
        if (previous != null) return previous;
        var stored = new Column(palette.store(input), lookup.biome(), lookup.cityGround());
        columns.put(stored, stored);
        return stored;
    }

    long bytes(int cells) { return 256L + cells * 8L + palette.bytes; }

    // Only pages, dictionaries and immutable runs survive publication. Neither
    // the lookup table nor a reference back to the builder is retained.
    private static final class Dictionary {
        Run[] data = new Run[64];
    }

    private record Page(Dictionary dictionary, char[] ids) {}

    private static final class Slice extends AbstractList<Run> implements RandomAccess {
        private final Page page;
        private final int range;

        Slice(Page page, int start, int count) {
            this.page = page;
            range = count << 16 | start;
        }

        @Override public int size() { return range >>> 16; }

        @Override public Run get(int i) {
            Objects.checkIndex(i, size());
            return page.dictionary.data[page.ids[(range & 65535) + i]];
        }
    }

    static final class Palette {
        private Dictionary dictionary;
        private Page page;
        private int[] slots;
        private int used, position;
        private long bytes;

        long bytes() { return bytes; }

        // Reserve enough ids for the worst case before writing a column. A
        // single very long column stays in its original, full-width format.
        private void reserve(int count) {
            if (dictionary == null || used + count > 65536) {
                dictionary = new Dictionary();
                slots = new int[128];
                used = 0;
                page = null;
                bytes += 32L + 4L * dictionary.data.length;
            }
            if (page == null || position + count > page.ids.length) {
                int capacity = page == null ? 512 : Math.min(8192, page.ids.length * 2);
                page = new Page(dictionary, new char[Math.max(count, capacity)]);
                bytes += 40L + 2L * page.ids.length;
                position = 0;
            }
        }

        private static int hash(int bottom, int top, BlockState state) {
            int h = bottom * 0x9e3779b9 ^ top * 0x85ebca6b ^ System.identityHashCode(state);
            h = (h ^ (h >>> 16)) * 0x7feb352d;
            return h ^ (h >>> 15);
        }

        private void grow() {
            var data = dictionary.data;
            dictionary.data = Arrays.copyOf(data, data.length * 2);
            bytes += 4L * data.length;
            slots = new int[slots.length * 2];
            for (int i = 0; i < used; i++) {
                var run = data[i];
                int slot = hash(run.bottom(), run.top(), run.state()) & (slots.length - 1);
                while (slots[slot] != 0) slot = (slot + 1) & (slots.length - 1);
                slots[slot] = i + 1;
            }
        }

        private char index(int bottom, int top, BlockState state) {
            int slot = hash(bottom, top, state) & (slots.length - 1);
            while (slots[slot] != 0) {
                int id = slots[slot] - 1;
                Run run = dictionary.data[id];
                if (run.bottom() == bottom && run.top() == top && run.state() == state) return (char) id;
                slot = (slot + 1) & (slots.length - 1);
            }
            if (used == dictionary.data.length) {
                grow();
                return index(bottom, top, state);
            }
            dictionary.data[used] = new Run(bottom, top, state);
            slots[slot] = used + 1;
            bytes += 24;
            return (char) used++;
        }

        List<Run> store(List<Run> input) {
            int n = input.size();
            if (n <= 2 || n > 65535) {
                bytes += 64L + 32L * n;
                return List.copyOf(input);
            }
            reserve(n);
            int start = position;
            for (int i = 0; i < n; i++) {
                Run r = input.get(i);
                page.ids[position++] = index(r.bottom(), r.top(), r.state());
            }
            bytes += 48;
            return new Slice(page, start, n);
        }

        List<Run> decode(int[] triples, int n, BlockState[] states) {
            if (n <= 2 || n > 65535) {
                Run[] plain = new Run[n];
                for (int i = 0; i < n; i++)
                    plain[i] = new Run(triples[3*i], triples[3*i+1], states[triples[3*i+2]]);
                bytes += 64L + 32L * n;
                return List.of(plain);
            }
            reserve(n);
            int start = position;
            for (int i = 0; i < n*3; i += 3)
                page.ids[position++] = index(triples[i], triples[i+1], states[triples[i+2]]);
            bytes += 48;
            return new Slice(page, start, n);
        }
    }
}
