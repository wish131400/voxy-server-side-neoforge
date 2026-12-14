package dev.xantha.vss.client.prediction;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

/** Session scratch for a single page of native display anchors. Never retained by the world cache. */
final class PredictionAnchorGrid {
    private final RustTerrainSampler rust;
    private final PredictionVoxySource.Tile tile;
    private final ClientColumnSample[] samples;
    private final Runnable check;
    private final int[] positions = new int[128];
    private final ClientColumnSample[] output = new ClientColumnSample[64];
    private final Long2ObjectOpenHashMap<ClientColumnSample> page = new Long2ObjectOpenHashMap<>(64);
    private int count;

    PredictionAnchorGrid(RustTerrainSampler rust, PredictionVoxySource.Tile tile, ClientColumnSample[] samples, Runnable check) {
        this.rust = rust;
        this.tile = tile;
        this.samples = samples;
        this.check = check;
    }

    static long mask(int gx, int gz, int minX, int minZ, int maxX, int maxZ) {
        int left = Math.max(0, minX - gx), right = Math.min(8, maxX - gx + 1);
        long row = (1L << right) - (1L << left);
        long mask = 0;
        for (int z = Math.max(0, minZ - gz); z <= Math.min(7, maxZ - gz); z++) mask |= row << (z * 8);
        return mask;
    }

    private ClientColumnSample resident(int x, int z) {
        int dx = x - tile.baseX(), dz = z - tile.baseZ(), step = tile.step();
        if (dx < 0 || dz < 0 || dx >= tile.span() || dz >= tile.span() || dx % step != 0 || dz % step != 0) return null;
        var s = samples[(dz / step) * (tile.axis() + 1) + dx / step];
        return s != null && (s.flags() & ClientColumnSample.FLAG_DISPLAY) != 0 && s.reusableForDisplay()
                && !s.captured() && !s.surfacePending() && s.biomeIndex() >= 0 ? s : null;
    }

    void clear() { page.clear(); count = 0; }
    private static long key(int x, int z) { return (long)x << 32 | (z & 0xffffffffL); }
    void request(int x, int z) {
        long key = key(x,z);
        if (page.containsKey(key)) return;
        var value = resident(x,z);
        page.put(key,value);
        if (value != null) return;
        positions[2*count] = x;
        positions[2*count+1] = z;
        if (++count == 64) flush();
    }
    void flush() {
        if (count == 0) return;
        check.run();
        rust.sampleDisplayPoints(positions,count,output);
        for (int i=0;i<count;i++) page.put(key(positions[2*i],positions[2*i+1]),output[i]);
        count = 0;
    }
    ClientColumnSample get(int x, int z) { return page.get(key(x,z)); }
}
