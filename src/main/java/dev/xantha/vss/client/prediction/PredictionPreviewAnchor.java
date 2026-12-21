package dev.xantha.vss.client.prediction;

/** One lazy preliminary-height slot per native batch. Keep it across intervening
 * display getHeight probes, which otherwise evict the row-local last probe. */
final class PredictionPreviewAnchor implements ClientTerrainSampler.TerrainFunction {
    private final Runnable checkActive;
    private final ClientTerrainSampler.TerrainFunction probe;
    private boolean valid;
    private int x, z, height;

    PredictionPreviewAnchor(Runnable checkActive, ClientTerrainSampler.TerrainFunction probe) {
        this.checkActive = checkActive;
        this.probe = probe;
    }

    void rememberPreview(int bx, int bz, int value) {
        if (((bx | bz) & 15) != 0) return;
        x = bx;
        z = bz;
        height = value;
        valid = true;
    }

    @Override public int surfaceY(int bx, int bz) {
        if (valid && bx == x && bz == z) {
            checkActive.run();
            return height;
        }
        int value = probe.surfaceY(bx, bz);
        rememberPreview(bx, bz, value);
        return value;
    }
}
