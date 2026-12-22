package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTile;
import java.util.HashMap;
import java.util.Map;

/** Read-only publication audit. No tile references or per-point history survive compare(). */
public final class PredictionVisualAudit {
    private static final int MAX_SIDE = 16;
    private long pairs, incomparablePairs, incomparablePoints;
    private long fluidChanges, fluidLevelPoints, fluidLevelAbsBlocks;
    private long materialPoints, materialChanges, materialUnavailable;
    private long projectionUnavailable;
    private final Errors height = new Errors();
    private final Errors interpolation = new Errors();

    /** pixelsPerBlock is the local projected scale, not the camera focal length. */
    public synchronized void compare(PredictionTile previous, PredictionTile next, double pixelsPerBlock) {
        if (!valid(previous) || !valid(next) || !previous.key().equals(next.key())
                || previous.spanBlocks() != next.spanBlocks() || previous.cellAxis() > next.cellAxis()) {
            incomparablePairs++;
            return;
        }
        if (!(pixelsPerBlock > 0 && Double.isFinite(pixelsPerBlock))) {
            projectionUnavailable++;
            pixelsPerBlock = 0;
        }
        long before = height.points + interpolation.points;
        // The GCD lattice contains exactly the shared world coordinates, including both edges.
        int common = gcd(previous.cellAxis(), next.cellAxis());
        int side = Math.min(common + 1, MAX_SIDE);
        int oldStride = previous.cellAxis() / common;
        int newStride = next.cellAxis() / common;
        for (int row = 0; row < side; row++) {
            int z = coordinate(row, common, side);
            for (int col = 0; col < side; col++) {
                int x = coordinate(col, common, side);
                int a = index(previous, x * oldStride, z * oldStride);
                int b = index(next, x * newStride, z * newStride);
                ClientColumnSample old = previous.samples()[a], fine = next.samples()[b];
                if (!surface(old) || !surface(fine)) {
                    incomparablePoints++;
                    continue;
                }
                height.add(Math.abs((long) previous.heights()[a] - next.heights()[b]), pixelsPerBlock);
                if (old.hasFluid() != fine.hasFluid() || (old.hasFluid() && old.fluid() != fine.fluid())) {
                    fluidChanges++;
                } else if (old.hasFluid()) {
                    fluidLevelPoints++;
                    fluidLevelAbsBlocks += Math.abs((long) old.fluidY() - fine.fluidY());
                }
                if (old.topBlockIndex() == ClientColumnSample.NO_BLOCK || fine.topBlockIndex() == ClientColumnSample.NO_BLOCK) {
                    materialUnavailable++;
                } else {
                    materialPoints++;
                    if (old.topBlockIndex() != fine.topBlockIndex()) materialChanges++;
                }
            }
        }
        if (newStride > 1) compareInterior(previous, next, newStride, pixelsPerBlock);
        if (height.points + interpolation.points == before) incomparablePairs++;
        else pairs++;
    }

    private void compareInterior(PredictionTile old, PredictionTile fine, int sharedStride, double scale) {
        int axis = fine.cellAxis();
        int side = Math.min(axis + 1, MAX_SIDE);
        for (int row = 0; row < side; row++) {
            int z = coordinate(row, axis, side);
            for (int col = 0; col < side; col++) {
                int x = coordinate(col, axis, side);
                if (x % sharedStride == 0 && z % sharedStride == 0) {
                    if (x == axis || coordinate(col + 1, axis, side) == x + 1) continue;
                    // Avoid aliasing a regular subsample onto only coarse vertices.
                    x++;
                }
                int target = index(fine, x, z);
                int bx = x * fine.spacingBlocks(), bz = z * fine.spacingBlocks();
                int step = old.spacingBlocks();
                int x0 = bx / step, z0 = bz / step;
                int dx = bx % step, dz = bz % step;
                // An aligned edge needs only its two endpoints, never an adjacent cell.
                int x1 = dx == 0 ? x0 : x0 + 1, z1 = dz == 0 ? z0 : z0 + 1;
                int a = index(old, x0, z0), b = index(old, x1, z0);
                int c = index(old, x0, z1), d = index(old, x1, z1);
                ClientColumnSample[] samples = old.samples();
                if (!surface(fine.samples()[target]) || !surface(samples[a]) || !surface(samples[b])
                        || !surface(samples[c]) || !surface(samples[d])) {
                    incomparablePoints++;
                    continue;
                }
                int[] h = old.heights();
                double u = (double) dx / step, v = (double) dz / step;
                double top = h[a] + u * ((double) h[b] - h[a]);
                double bottom = h[c] + u * ((double) h[d] - h[c]);
                interpolation.add(Math.abs(top + v * (bottom - top) - fine.heights()[target]), scale);
            }
        }
    }

    private static boolean valid(PredictionTile tile) {
        if (tile == null || tile.key() == null || tile.cellAxis() <= 0 || tile.spacingBlocks() <= 0
                || (long) tile.cellAxis() * tile.spacingBlocks() > Integer.MAX_VALUE) return false;
        long side = tile.cellAxis() + 1L;
        return tile.samples() != null && tile.samples().length == side * side
                && tile.heights() != null && tile.heights().length == side * side;
    }

    private static boolean surface(ClientColumnSample sample) {
        return sample != null && sample.hasSurface();
    }

    private static int gcd(int a, int b) {
        while (b != 0) {
            int remainder = a % b;
            a = b;
            b = remainder;
        }
        return a;
    }

    private static int coordinate(int i, int axis, int side) {
        return i * axis / (side - 1);
    }

    private static int index(PredictionTile tile, int x, int z) {
        return z * (tile.cellAxis() + 1) + x;
    }

    private static final class Errors {
        long points, projectedPoints, atLeastOnePixel;
        double sum, max, pixelMax;

        void add(double blocks, double scale) {
            points++;
            sum += blocks;
            max = Math.max(max, blocks);
            if (scale > 0) {
                projectedPoints++;
                double pixels = blocks * scale;
                pixelMax = Math.max(pixelMax, pixels);
                if (pixels >= 1) atLeastOnePixel++;
            }
        }

        void put(Map<String, Long> out, String prefix) {
            out.put(prefix + "Points", points);
            out.put(prefix + "AbsMilliBlocks", Math.round(sum * 1000));
            out.put(prefix + "MaxMilliBlocks", Math.round(max * 1000));
            out.put(prefix + "ProjectedPoints", projectedPoints);
            out.put(prefix + "AtLeastOnePixel", atLeastOnePixel);
            out.put(prefix + "MaxMilliPixels", Math.round(pixelMax * 1000));
        }
    }

    public synchronized Map<String, Long> snapshot() {
        Map<String, Long> out = new HashMap<>();
        out.put("comparedPairs", pairs);
        out.put("incomparablePairs", incomparablePairs);
        out.put("incomparablePoints", incomparablePoints);
        out.put("projectionUnavailable", projectionUnavailable);
        out.put("fluidChanges", fluidChanges);
        out.put("fluidLevelPoints", fluidLevelPoints);
        out.put("fluidLevelAbsBlocks", fluidLevelAbsBlocks);
        out.put("materialPoints", materialPoints);
        out.put("materialChanges", materialChanges);
        out.put("materialUnavailable", materialUnavailable);
        height.put(out, "height");
        interpolation.put(out, "interpolation");
        return Map.copyOf(out);
    }
}
