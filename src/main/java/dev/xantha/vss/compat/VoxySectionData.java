package dev.xantha.vss.compat;

import java.lang.ref.WeakReference;
import java.util.Arrays;

/** Immutable run storage for disposable render snapshots. Values include light and biome bits. */
public final class VoxySectionData {
    // Only run boundaries, never voxel/state/world references. Avoid a second 32K scan
    // for ordinary terrain without keeping another dense section beside the cache.
    private static final int MAX_BOUNDARIES = 21846; // Dense sections become cheaper at this run count.
    private static final ThreadLocal<int[]> BOUNDARIES = ThreadLocal.withInitial(() -> new int[2048]);
    private final long[] values;
    private final int[] ends;
    private WeakReference<long[]> expanded;
    private volatile VoxySectionSignature.Value contentIdentity;
    private Object[] faceIdentities;
    private static final ThreadLocal<long[]> FACE_BUFFER=ThreadLocal.withInitial(()->new long[1024]);

    private VoxySectionData(long[] values, int[] ends, long[] original) {
        this.values = values; this.ends = ends;
        expanded = new WeakReference<>(original);
    }

    public static VoxySectionData compact(long[] data) {
        return compact(data, false);
    }

    /** The caller may immediately reuse its scratch array after this method returns. */
    public static VoxySectionData compactCopy(long[] data) {
        return compact(data, true);
    }

    /** Immutable neighbor plane, detached from the worker's reusable scratch. */
    public static VoxySectionData compactFaceCopy(long[] data) {
        if (data.length != 1024) throw new IllegalArgumentException("A native face has 1024 voxels");
        return compactRuns(data,true);
    }

    private static VoxySectionData compact(long[] data, boolean copy) {
        if (data.length != 32768) throw new IllegalArgumentException("A native section has 32768 voxels");
        return compactRuns(data,copy);
    }

    private static VoxySectionData compactRuns(long[] data, boolean copy) {
        int[] boundaries = BOUNDARIES.get();
        int runs = 1;
        int denseAt = (data.length * 2 + 2) / 3;
        int start = 0;
        for (int i = 1; i < data.length; i++) {
            if (data[i] == data[i - 1]) {
                // Only pay for a bulk comparison on long runs. Comparing adjacent
                // ranges finds the first transition, including a one-cell tail.
                if (i - start == 8) {
                    int delta = Arrays.mismatch(data, i, data.length - 1, data, i + 1, data.length);
                    if (delta < 0) break;
                    i += delta;
                }
                continue;
            }
            if (++runs >= denseAt) {
                long[] owned = copy ? data.clone() : data;
                return new VoxySectionData(owned, null, owned);
            }
            if (runs > boundaries.length) {
                boundaries = Arrays.copyOf(boundaries, Math.min(MAX_BOUNDARIES, boundaries.length * 2));
                BOUNDARIES.set(boundaries);
            }
            boundaries[runs-2] = start = i;
        }
        long[] values = new long[runs]; int[] ends = new int[runs];
        boundaries[runs-1] = data.length;
        System.arraycopy(boundaries, 0, ends, 0, runs);
        for (int i = 0; i < runs; i++) values[i] = data[ends[i]-1];
        return new VoxySectionData(values, ends, copy ? null : data);
    }

    // Reserve the maximum lazy identity storage too, before the cache takes its lease.
    public long bytes() {
        int size=ends==null?values.length:ends[ends.length-1];
        long overhead=size==1024?144L:464L;
        return overhead + values.length * 8L + (ends == null ? 0 : 16L + ends.length * 4L);
    }

    /** Small immutable evidence; no expansion or retention of a native array. */
    public Object contentIdentity() {
        var identity=contentIdentity;
        if(identity==null)contentIdentity=identity=VoxySectionSignature.compact(values,ends);
        return identity;
    }
    public synchronized Object faceIdentity(int face) {
        if(faceIdentities==null)faceIdentities=new Object[6];
        if(faceIdentities[face]==null) {
            long[] buffer=FACE_BUFFER.get();copyFace(face,buffer);
            faceIdentities[face]=compactFaceCopy(buffer).contentIdentity();
        }
        return faceIdentities[face];
    }

    public void copyTo(long[] target) {
        if (ends == null) { System.arraycopy(values, 0, target, 0, values.length); return; }
        int start = 0;
        for (int i = 0; i < ends.length; i++) { Arrays.fill(target, start, ends[i], values[i]); start = ends[i]; }
    }

    /** Reads a plane directly from runs; never materializes a 256 KiB expansion. */
    public void copyFace(int face,long[] target) {
        int first = VoxyFaceData.index(face, 0);
        if (ends == null) { copyDenseFace(values, face, target, 0); return; }
        if (values.length == 1) { Arrays.fill(target, 0, 1024, values[0]); return; }
        if ((face >> 1) == 1) {
            // Y planes are contiguous; seek directly to the top plane's first run.
            int run = first == 0 ? 0 : Arrays.binarySearch(ends, first + 1);
            if (run < 0) run = ~run;
            for (int i = 0; i < 1024; run++) {
                int limit = Math.min(1024, ends[run] - first);
                Arrays.fill(target, i, limit, values[run]);
                i = limit;
            }
            return;
        }
        int run = 0;
        for (int i = 0; i < 1024; i++) {
            int index = VoxyFaceData.index(face, i);
            while (index >= ends[run]) run++;
            target[i] = values[run];
        }
    }

    static void copyDenseFace(long[] data, int face, long[] target, int offset) {
        int first = VoxyFaceData.index(face, 0);
        switch (face >> 1) {
            case 0 -> {
                for (int i = 0; i < 1024; i++) target[offset + i] = data[first + (i << 5)];
            }
            case 1 -> System.arraycopy(data, first, target, offset, 1024);
            case 2 -> {
                for (int y = 0; y < 32; y++)
                    System.arraycopy(data, first + (y << 10), target, offset + (y << 5), 32);
            }
        }
    }

    /** Compatibility readers may share a live expansion; the cache itself retains only compact data. */
    public synchronized long[] array() {
        if (ends == null) return values;
        long[] data = expanded.get();
        if (data == null) { data = new long[ends[ends.length-1]]; copyTo(data); expanded = new WeakReference<>(data); }
        return data;
    }
}
