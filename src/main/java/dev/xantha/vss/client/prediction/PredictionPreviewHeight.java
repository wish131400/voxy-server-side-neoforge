package dev.xantha.vss.client.prediction;

/** One Java surface evaluation only. Never retain a mutable JNI row or publish approximate heights. */
final class PredictionPreviewHeight implements ClientTerrainSampler.TerrainFunction {
    private final Runnable checkActive;
    private final ClientTerrainSampler.TerrainFunction probe;
    private final boolean previewRow;
    private final int x, z, height;
    private boolean hasProbe;
    private int lastX, lastZ, lastHeight;

    PredictionPreviewHeight(Runnable checkActive, ClientTerrainSampler.TerrainFunction probe,
                            boolean previewRow, int x, int z, int height) {
        this.checkActive = checkActive;
        this.probe = probe;
        this.previewRow = previewRow;
        this.x = x;
        this.z = z;
        this.height = height;
    }

    @Override public int surfaceY(int bx, int bz) {
        // Display/decoration rows are not previewPoints results, even at identical coordinates.
        if (previewRow && bx == x && bz == z) {
            checkActive.run();
            return height;
        }
        // ClientSurfaceResolver maps all preliminary corners to the same cell anchor.
        if (hasProbe && bx == lastX && bz == lastZ) {
            checkActive.run();
            return lastHeight;
        }
        int value = probe.surfaceY(bx, bz); // Native miss checks the handle; commit only on success.
        lastX = bx;
        lastZ = bz;
        lastHeight = value;
        hasProbe = true;
        return value;
    }
}
