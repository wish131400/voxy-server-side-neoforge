package dev.xantha.vss.client.prediction;

import java.util.*;
import java.util.concurrent.atomic.AtomicLongArray;
import dev.xantha.vss.compat.VoxyPredictionBridge;

/** Stable conservative mask for predicted voxels; real Voxy data is merged afterwards. */
record PredictionVoxyHorizon(double x,double z,int radius) {
    static int cellSize(int radius) { return radius >= 8192 ? 128 : 64; }
    static PredictionVoxyHorizon of(double x,double z,int radius) {
        // Pad by the half diagonal, rounded outwards: even at a signed cell corner
        // the entire requested circle remains inside. Keep short ranges tight.
        int cell = cellSize(radius);
        return new PredictionVoxyHorizon(Math.floor(x/cell)*cell+cell/2, Math.floor(z/cell)*cell+cell/2,
                radius + (cell == 128 ? 91 : 46));
    }
    boolean intersects(double bx,double bz,double span) {
        double dx=Math.max(0,Math.max(bx-x,x-bx-span)),dz=Math.max(0,Math.max(bz-z,z-bz-span));
        return dx*dx+dz*dz<=(double)radius*radius;
    }
    boolean contains(double bx,double bz,double span) {
        double dx=Math.max(Math.abs(bx-x),Math.abs(bx+span-x)),dz=Math.max(Math.abs(bz-z),Math.abs(bz+span-z));
        return dx*dx+dz*dz<=(double)radius*radius;
    }
    boolean affected(long pos,PredictionVoxyHorizon next) {
        int span=32<<VoxyPredictionBridge.level(pos),step=border(VoxyPredictionBridge.level(pos));
        double bx=(double)VoxyPredictionBridge.x(pos)*span-step,bz=(double)VoxyPredictionBridge.z(pos)*span-step;
        return (intersects(bx,bz,span+2*step) || next.intersects(bx,bz,span+2*step))
                && !(contains(bx,bz,span+2*step) && next.contains(bx,bz,span+2*step));
    }
    // One independent stream per native LOD. No mask arrays or per-position history.
    static final class Shadow {
        static final int STRIDE = 64;
        private static final int LEVELS = 5;
        private final AtomicLongArray candidates = new AtomicLongArray(LEVELS);
        private final AtomicLongArray same = new AtomicLongArray(LEVELS);
        private final AtomicLongArray faces = new AtomicLongArray(LEVELS);
        private final AtomicLongArray centers = new AtomicLongArray(LEVELS);

        void observe(long pos, PredictionVoxyHorizon before, PredictionVoxyHorizon next, boolean sky) {
            if (!sky) return; // A dark world's light halo is not described by the five masks.
            int lod = VoxyPredictionBridge.level(pos);
            if (lod < 0 || lod >= LEVELS || candidates.getAndIncrement(lod) % STRIDE != 0) return;
            switch (before.maskDelta(pos, next)) {
                case CENTER -> centers.incrementAndGet(lod);
                case FACE_ONLY -> faces.incrementAndGet(lod);
                case SAME -> same.incrementAndGet(lod);
            }
        }

        Map<String, Object> snapshot() {
            var levels = new LinkedHashMap<String, Object>();
            for (int lod = 0; lod < LEVELS; lod++) {
                long equal = same.get(lod), face = faces.get(lod), center = centers.get(lod);
                levels.put(Integer.toString(lod), Map.of("candidates", candidates.get(lod),
                        "samples", equal + face + center, "same", equal, "faceOnly", face, "centerChanged", center));
            }
            return Map.of("stride", STRIDE, "byLod", levels);
        }
    }

    enum MaskDelta { CENTER, FACE_ONLY, SAME }

    // Match clipHorizon's closed cell intersection, not a cell-center distance.
    // Top/bottom reuse the center footprint. Diagonal neighbors supply no faces.
    MaskDelta maskDelta(long pos, PredictionVoxyHorizon next) {
        int step = 1 << VoxyPredictionBridge.level(pos);
        double bx = (double)VoxyPredictionBridge.x(pos) * 32 * step;
        double bz = (double)VoxyPredictionBridge.z(pos) * 32 * step;
        for (int iz = 0; iz < 32; iz++) {
            double cz = bz + iz * step;
            for (int ix = 0; ix < 32; ix++)
                if (differs(next, bx + ix * step, cz, step)) return MaskDelta.CENTER;
        }
        for (int i = 0; i < 32; i++) {
            double cx = bx + i * step, cz = bz + i * step;
            if (differs(next, bx - step, cz, step) || differs(next, bx + 32 * step, cz, step)
                    || differs(next, cx, bz - step, step) || differs(next, cx, bz + 32 * step, step))
                return MaskDelta.FACE_ONLY;
        }
        return MaskDelta.SAME;
    }

    private boolean differs(PredictionVoxyHorizon next, double bx, double bz, int step) {
        return intersects(bx, bz, step) != next.intersects(bx, bz, step);
    }

    boolean clips(long pos) {
        int span=32<<VoxyPredictionBridge.level(pos),step=border(VoxyPredictionBridge.level(pos));
        return !contains((double)VoxyPredictionBridge.x(pos)*span-step,
                (double)VoxyPredictionBridge.z(pos)*span-step,span+2*step);
    }
    private static int border(int lod) {
        int step=1<<lod;
        return ((PredictionVoxyLighting.REACH+step-1)/step)*step;
    }
    record Box(int x,int z,int span) { }
    /** Visit only boundary buckets, skipping common interior and exterior subtrees. */
    List<Box> changes(PredictionVoxyHorizon next) {
        if(equals(next))return List.of();
        int minX=(int)Math.floor(Math.min(x-radius,next.x-next.radius)/512)*512;
        int minZ=(int)Math.floor(Math.min(z-radius,next.z-next.radius)/512)*512;
        double maxX=Math.max(x+radius,next.x+next.radius),maxZ=Math.max(z+radius,next.z+next.radius);
        int size=512;while(minX+(double)size<maxX || minZ+(double)size<maxZ)size*=2;
        var result=new ArrayList<Box>();collect(next,minX,minZ,size,result);return result;
    }
    private void collect(PredictionVoxyHorizon next,int bx,int bz,int size,List<Box> result) {
        if(!intersects(bx,bz,size) && !next.intersects(bx,bz,size)
                || contains(bx,bz,size) && next.contains(bx,bz,size))return;
        // Teleports and distance changes can invalidate whole subtrees. Keep
        // these as one indexed query instead of expanding every interior bucket.
        if(size==512 || contains(bx,bz,size) && !next.intersects(bx,bz,size)
                || next.contains(bx,bz,size) && !intersects(bx,bz,size)) {
            result.add(new Box(bx,bz,size));return;
        }
        int half=size/2;
        for(int dz=0;dz<2;dz++)for(int dx=0;dx<2;dx++)collect(next,bx+dx*half,bz+dz*half,half,result);
    }
}
