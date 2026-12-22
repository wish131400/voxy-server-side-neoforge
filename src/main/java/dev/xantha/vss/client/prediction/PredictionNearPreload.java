package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;

/** Immutable preview policy. Only the player window reflects real column requests. */
record PredictionNearPreload(int x, int z, int radius, Transit transit) {
    PredictionNearPreload(int x, int z, int radius) { this(x, z, radius, null); }

    PredictionNearPreload withTransit(Transit next) {
        return java.util.Objects.equals(next, transit) ? this : new PredictionNearPreload(x, z, radius, next);
    }

    // Endpoints in blocks. Snap to the smallest tile so sub-tile motion can reuse planning snapshots.
    record Transit(int ax, int az, int bx, int bz) {
        boolean contains(double x, double z) {
            double dx = bx - ax, dz = bz - az;
            double t = Math.clamp(((x - ax) * dx + (z - az) * dz) / Math.max(1, dx * dx + dz * dz), 0., 1.);
            double rx = x - ax - t * dx, rz = z - az - t * dz;
            return rx * rx + rz * rz <= 256 * 256;
        }
    }

    static final PredictionNearPreload OFF = new PredictionNearPreload(0, 0, 0);
    static final int AXIS = 16;

    boolean covers(PredictionTileKey key, VssLodLayout layout) {
        if (key.lod() < 0 || key.lod() >= layout.levelCount()) return false;
        int span = layout.tileBlocks(key.lod()) >> 4;
        if (span > 8) return false; // Ancestors also cover terrain outside the player window.
        int left = key.tileX() * span, top = key.tileZ() * span;
        if (transit != null && transit.contains((left + span * .5) * 16, (top + span * .5) * 16)) return true;
        return playerCovers(left, top, span);
    }

    @FunctionalInterface interface Column { boolean present(int x, int z); }

    /** Partial player-window overlap is a scheduling hint only. Transit never proves ingress. */
    boolean takingOver(PredictionTileKey key, int span, Column real) {
        if (radius <= 0 || span <= 0 || span > 8) return false;
        int left = key.tileX() * span, top = key.tileZ() * span;
        int right = Math.min(left + span - 1, x + radius), bottom = Math.min(top + span - 1, z + radius);
        for (int cz = Math.max(top, z - radius); cz <= bottom; cz++)
            for (int cx = Math.max(left, x - radius); cx <= right; cx++)
                if (real.present(cx, cz)) return true;
        return false;
    }

    boolean playerCovers(int left, int top, int span) {
        return radius > 0 && left >= x - radius && left + span - 1 <= x + radius
                && top >= z - radius && top + span - 1 <= z + radius;
    }
}
