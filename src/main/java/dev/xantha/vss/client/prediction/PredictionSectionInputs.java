package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Tile;
import java.util.List;
import java.util.Map;

/** Ordered publication IDs and section-local footprints, never references to retired tiles. */
final class PredictionSectionInputs {
    private static final int MAX_INPUTS = 128;
    private static final int MAX_COLUMNS = 512;
    private final long revision;
    private final long[] ids;
    // Four unsigned coordinates in [0,32] per source. Upper bounds are exclusive.
    private final byte[] bounds;

    private PredictionSectionInputs(long revision, int count) {
        this.revision = revision;
        ids = new long[count];
        bounds = new byte[4 * count];
    }

    /** Called under the same source lock as the tile snapshot. */
    static PredictionSectionInputs capture(List<Tile> tiles, Map<PredictionTileKey, Long> versions,
                                           long revision, long bx, long bz, int step) {
        if (step < 4 || step > 16 || tiles.size() > MAX_INPUTS) return null;
        var result = new PredictionSectionInputs(revision, tiles.size());
        for (int i = 0; i < tiles.size(); i++) {
            Tile tile = tiles.get(i);
            Long id = versions.get(tile.key());
            if (id == null || id <= 0 || id > revision) return null;
            result.ids[i] = id;
            long x = tile.baseX() - bx, z = tile.baseZ() - bz;
            result.bounds[i*4] = (byte)Math.max(0, Math.floorDiv(x, step));
            result.bounds[i*4+1] = (byte)Math.max(0, Math.floorDiv(z, step));
            result.bounds[i*4+2] = (byte)Math.min(32, -Math.floorDiv(-x - tile.span(), step));
            result.bounds[i*4+3] = (byte)Math.min(32, -Math.floorDiv(-z - tile.span(), step));
        }
        return result;
    }

    long bytes() { return 80L + ids.length * 8L + bounds.length; }

    static final class Rect {
        private int x0 = 32, z0 = 32, x1, z1;
        int minX() { return x0; }
        int minZ() { return z0; }
        int maxX() { return x1; }
        int maxZ() { return z1; }
        int columns() { return (x1 - x0) * (z1 - z0); }
        private void include(byte[] ranges, int i) {
            x0 = Math.min(x0, ranges[i*4]);
            z0 = Math.min(z0, ranges[i*4+1]);
            x1 = Math.max(x1, ranges[i*4+2]);
            z1 = Math.max(z1, ranges[i*4+3]);
        }
    }

    /** A new publication always gets a fresh, source-wide increasing ID. In a fixed section
     * every surviving older ID must be a subsequence of the old input order (priority ties
     * matter). Include both sides of replacements; never infer geometry from notifications. */
    Rect changes(PredictionSectionInputs next) {
        if (next == null || next.revision <= revision) return null;
        var dirty = new Rect();
        int old = 0;
        for (int i = 0; i < next.ids.length; i++) {
            long id = next.ids[i];
            if (id > revision) {
                dirty.include(next.bounds, i);
                continue;
            }
            while (old < ids.length && ids[old] != id) dirty.include(bounds, old++);
            if (old == ids.length) return null; // Reordered or missing evidence.
            old++;
        }
        while (old < ids.length) dirty.include(bounds, old++);
        if (dirty.x0 >= dirty.x1 || dirty.z0 >= dirty.z1 || dirty.columns() > MAX_COLUMNS) return null;
        return dirty;
    }
}
