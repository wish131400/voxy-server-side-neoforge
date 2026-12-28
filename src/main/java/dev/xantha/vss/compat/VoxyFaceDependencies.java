package dev.xantha.vss.compat;

import java.util.concurrent.atomic.AtomicLong;

/** Keep the proof on the existing section token: removal, version changes and world
 * resets cannot leave a reusable entry behind. Never retain meshes or planes. */
final class VoxyFaceDependencies extends AtomicLong {
    // A neighbor proof may be read under the context monitor. Keep composition off that path.
    final Object composition = new Object();
    private long generation = -1;
    private int reads = -1;
    private int pending;
    // Only the last accepted build may prove independence from predicted terrain.
    private boolean coveredLod0;

    VoxyFaceDependencies(long version) { super(version); }

    // Run before any neighbor read. An abandoned build (e.g. model bake retry)
    // disables this shortcut until the next generation rather than guessing.
    synchronized void begin(long version) {
        if (get() != version) return;
        if (generation != version) {
            generation = version;
            pending = 0;
        }
        reads = -1;
        coveredLod0 = false;
        pending++;
    }

    void commit(long version, int mask) {
        commit(version, mask, false);
    }

    synchronized void commit(long version, int mask, boolean covered) {
        if (generation != version || get() != version) return;
        reads = pending == 1 ? mask : -1;
        coveredLod0 = covered && reads > 0 && reads <= 63;
        if (pending > 0) pending--;
    }

    synchronized void forget(long version) {
        if (generation == version) {
            reads = -1;
            coveredLod0 = false;
        }
    }

    synchronized boolean hasCoveredMesh() {
        return coveredLod0 && pending == 0 && generation >= 0 && generation == get();
    }

    // Only prediction surface notifications can use this proof. Real edits,
    // horizon changes and propagated lighting have separate dependencies.
    boolean skipsPrediction(long pos, VoxyPredictionBridge.RealColumn authority) {
        return hasCoveredMesh() && VoxyPredictionBridge.coveredLod0Neighborhood(pos, authority)
                && hasCoveredMesh();
    }

    synchronized boolean canSkip(int direction) {
        return reads >= 0 && generation == get() && (reads & (1 << direction)) == 0;
    }

    // Half-open, unpadded edit bounds. The renderer reads only six planes, not
    // corners or edges. Never apply this proof to propagated lighting or horizons.
    boolean skipsBorder(long pos, int x0, int y0, int z0, int x1, int y1, int z1) {
        int lod = VoxySectionPosition.level(pos);
        if (lod > 4) return false;
        long span = 32L << lod;
        long x = VoxySectionPosition.x(pos) * span;
        long y = VoxySectionPosition.y(pos) * span;
        long z = VoxySectionPosition.z(pos) * span;
        int sides = (x1 <= x ? 1 : x0 >= x + span ? 2 : 0)
                | (y1 <= y ? 4 : y0 >= y + span ? 8 : 0)
                | (z1 <= z ? 16 : z0 >= z + span ? 32 : 0);
        if (sides == 0) return false;
        synchronized (this) {
            return reads >= 0 && generation == get() && ((sides & (sides - 1)) != 0 || (reads & sides) == 0);
        }
    }
}
