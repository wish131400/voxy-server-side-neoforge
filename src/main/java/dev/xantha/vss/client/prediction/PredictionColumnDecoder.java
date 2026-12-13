package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionVoxySource.Column;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Run;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.List;
import net.minecraft.world.level.block.state.BlockState;

/** Tile-local decoder. Materialize immutable columns only on a full-content miss. */
final class PredictionColumnDecoder {
    private final BlockState[] states;
    private final Column[] table;
    private final Run[] recent;
    private int[] triples = new int[48];
    private long bytes;

    PredictionColumnDecoder(int cells, BlockState[] states) {
        this.states = states;
        table = new Column[Integer.highestOneBit(cells) * 4];
        recent = new Run[Math.min(4096, table.length)];
        bytes = 256L + 8L * cells;
    }

    long bytes() { return bytes; }

    Column read(DataInputStream in, String biome, int count) throws IOException {
        if (count * 3 > triples.length) triples = new int[count * 3];
        int hash = biome.hashCode() * 31 + count;
        for (int j = 0; j < count * 3; j += 3) {
            int bottom = in.readInt(), top = in.readInt(), id = in.readInt();
            if (top <= bottom || id < 0 || id >= states.length) throw new IOException("voxel interval invalid");
            triples[j] = bottom;
            triples[j + 1] = top;
            triples[j + 2] = id;
            hash = ((hash * 31 + bottom) * 31 + top) * 31 + id;
        }
        int slot = mix(hash) & (table.length - 1);
        while (table[slot] != null) {
            Column candidate = table[slot];
            if (biome.equals(candidate.biome()) && matches(candidate.runs(), count)) return candidate;
            slot = (slot + 1) & (table.length - 1);
        }
        Run[] runs = new Run[count];
        for (int i = 0; i < count; i++) {
            int bottom = triples[i * 3], top = triples[i * 3 + 1], id = triples[i * 3 + 2];
            int index = mix((bottom * 31 + top) * 31 + id) & (recent.length - 1);
            Run run = recent[index];
            if (run == null || run.bottom() != bottom || run.top() != top || run.state() != states[id]) {
                recent[index] = run = new Run(bottom, top, states[id]);
                bytes += 40;
            }
            runs[i] = run;
        }
        bytes += 64L + 8L * count;
        return table[slot] = new Column(List.of(runs), biome);
    }

    private boolean matches(List<Run> runs, int count) {
        if (runs.size() != count) return false;
        for (int i = 0; i < count; i++) {
            Run r = runs.get(i);
            if (r.bottom() != triples[3*i] || r.top() != triples[3*i+1] || r.state() != states[triples[3*i+2]]) return false;
        }
        return true;
    }

    private static int mix(int value) {
        int h = (value ^ (value >>> 16)) * 0x7feb352d;
        return h ^ (h >>> 15);
    }
}
