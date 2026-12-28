package dev.xantha.vss.client.prediction;

/** Shared display-only anchor pages; exact placement and captured terrain never read this cache. */
final class PredictionFarGround {
    private final ClientTerrainSampler sampler;
    private final PredictionSharedCache<Long,ClientColumnSample[]> pages = new PredictionSharedCache<>(2048);
    private final PredictionSharedCache<Long,ClientColumnSample> points = new PredictionSharedCache<>(32768);
    final long seed;
    PredictionFarGround(ClientTerrainSampler sampler) {
        this.sampler = sampler;
        seed = seed(sampler);
    }
    static long seed(ClientTerrainSampler sampler) {
        return sampler.profile().seed() ^ PredictionFarDecoration.stringHash(sampler.profile().dimension().toString());
    }
    long root(int gx, int gz) {
        return PredictionFarDecoration.mix(seed ^ ((long)gx * 0x9e3779b97f4a7c15L) ^ ((long)gz * 0xc2b2ae3d27d4eb4fL));
    }
    int x(int gx, long root) { return gx * 5 + (int)Long.remainderUnsigned(PredictionFarDecoration.mix(root ^ 11), 5) - 2; }
    int z(int gz, long root) { return gz * 5 + (int)Long.remainderUnsigned(PredictionFarDecoration.mix(root ^ 17), 5) - 2; }

    ClientColumnSample at(int gx, int gz, Runnable check) {
        if (!(sampler instanceof RustTerrainSampler)) {
            long root = root(gx, gz);
            return sample(x(gx, root), z(gz, root), check);
        }
        int px = Math.floorDiv(gx, 8), pz = Math.floorDiv(gz, 8);
        long key = (long)px << 32 | pz & 0xffffffffL;
        var page = pages.get(key, () -> build(px * 8, pz * 8, check), check);
        return page[Math.floorMod(gz, 8) * 8 + Math.floorMod(gx, 8)];
    }
    ClientColumnSample sample(int x, int z, Runnable check) {
        long key = (long)x << 32 | z & 0xffffffffL;
        return points.get(key, () -> sampler.sampleDisplay(x, z), check);
    }
    ClientColumnSample[] edge(int gx, int gz, long mask, Runnable check) {
        long key = (long)Math.floorDiv(gx,8) << 32 | Math.floorDiv(gz,8) & 0xffffffffL;
        var cached = pages.peek(key);
        if (cached != null) return cached;
        int[] positions = new int[Long.bitCount(mask)*2];
        int n = 0;
        for (long bits=mask;bits!=0;bits&=bits-1) {
            int i=Long.numberOfTrailingZeros(bits), cx=gx+i%8, cz=gz+i/8;
            long root=root(cx,cz);
            positions[n++]=x(cx,root);
            positions[n++]=z(cz,root);
        }
        check.run();
        var result=new ClientColumnSample[64];
        ((RustTerrainSampler)sampler).sampleDisplayPoints(positions,n/2,result);
        // Expand backwards so the compact native output can be reused in place.
        for (long bits=mask;bits!=0;bits^=Long.highestOneBit(bits))
            result[63-Long.numberOfLeadingZeros(bits)]=result[(n-=2)/2];
        return result;
    }
    private ClientColumnSample[] build(int gx, int gz, Runnable check) {
        int[] positions = new int[128];
        for (int i = 0; i < 64; i++) {
            long root = root(gx + i % 8, gz + i / 8);
            positions[i * 2] = x(gx + i % 8, root);
            positions[i * 2 + 1] = z(gz + i / 8, root);
        }
        check.run();
        var result = new ClientColumnSample[64];
        ((RustTerrainSampler)sampler).sampleDisplayPoints(positions, 64, result);
        return result;
    }
}
