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
    private final char[] stops;
    private final byte[] indices;
    private static final boolean PALETTE = !Boolean.getBoolean("vss.disableSectionPalette");
    private static final ThreadLocal<Palette> PALETTES = ThreadLocal.withInitial(Palette::new);

    /** Scratch owns primitives only. A 32^3 section fits an unsigned 16-bit exclusive stop. */
    private static final class Palette {
        final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap lookup =
                new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap(256);
        final long[] entries = new long[256];
        final byte[] ids = new byte[MAX_BOUNDARIES];

        VoxySectionData encode(long[] data, int[] boundaries, int runs, boolean copy) {
            lookup.clear();
            for (int i = 0; i < runs; i++) {
                long value = data[boundaries[i] - 1];
                int next = lookup.size();
                int known = lookup.putIfAbsent(value, next + 1);
                if (known == 0) {
                    if (next == 256) return null;
                    entries[next] = value;
                }
                ids[i] = (byte) (known == 0 ? next : known - 1);
            }
            if (paletteCost(runs, lookup.size()) >= 16L + runs * 12L) return null;
            char[] stops = new char[runs];
            for (int i = 0; i < runs; i++) stops[i] = (char) boundaries[i];
            return new VoxySectionData(Arrays.copyOf(entries, lookup.size()), stops,
                    Arrays.copyOf(ids, runs), copy ? null : data);
        }
    }

    private static long paletteCost(int runs, int count) {
        return 48L + count * 8L + ((runs * 2 + 7) & ~7) + ((runs + 7) & ~7);
    }

    private VoxySectionData(long[] values, char[] stops, byte[] indices, long[] original) {
        this.values = values;
        this.stops = stops;
        this.indices = indices;
        this.ends = null;
        this.expanded = new WeakReference<>(original);
    }
    private int length() {
        if (stops != null) return stops[stops.length - 1];
        return ends == null ? values.length : ends[ends.length - 1];
    }
    private int end(int run) { return stops == null ? ends[run] : stops[run]; }
    private long value(int run) { return indices == null ? values[run] : values[indices[run] & 255]; }

    private WeakReference<long[]> expanded;
    private volatile VoxySectionSignature.Value contentIdentity;
    private Object[] faceIdentities;
    private static final ThreadLocal<long[]> FACE_BUFFER=ThreadLocal.withInitial(()->new long[1024]);

    private VoxySectionData(long[] values, int[] ends, long[] original) {
        this.values = values; this.ends = ends; this.stops = null; this.indices = null;
        expanded = new WeakReference<>(original);
    }

    /** The native pool can overwrite the input immediately. Dense results must be rejected. */
    static VoxySectionData compactCold(long[] data) {
        VoxySectionData result = compact(data, false);
        result.expanded.clear();
        return result;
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
        boundaries[runs-1] = data.length;
        if (PALETTE && runs >= 16) {
            VoxySectionData packed = PALETTES.get().encode(data, boundaries, runs, copy);
            if (packed != null) return packed;
        }
        long[] values = new long[runs]; int[] ends = new int[runs];
        System.arraycopy(boundaries, 0, ends, 0, runs);
        for (int i = 0; i < runs; i++) values[i] = data[ends[i]-1];
        return new VoxySectionData(values, ends, copy ? null : data);
    }

    // Reserve the maximum lazy identity storage too, before the cache takes its lease.
    public long bytes() {
        int size = length();
        long overhead=size==1024?144L:464L;
        if (stops != null) return overhead + paletteCost(stops.length, values.length);
        return overhead + values.length * 8L + (ends == null ? 0 : 16L + ends.length * 4L);
    }

    /** Small immutable evidence; no expansion or retention of a native array. */
    public Object contentIdentity() {
        var identity=contentIdentity;
        if (identity == null) contentIdentity = identity = stops == null
                ? VoxySectionSignature.compact(values, ends)
                : VoxySectionSignature.palette(values, indices, stops);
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
        if (ends == null && stops == null) { System.arraycopy(values, 0, target, 0, values.length); return; }
        int start = 0;
        int runs = stops == null ? ends.length : stops.length;
        for (int i = 0; i < runs; i++) {
            int limit = end(i);
            Arrays.fill(target, start, limit, value(i));
            start = limit;
        }
    }

    /** Reads a plane directly from runs; never materializes a 256 KiB expansion. */
    public void copyFace(int face,long[] target) {
        int first = VoxyFaceData.index(face, 0);
        if (ends == null && stops == null) { copyDenseFace(values, face, target, 0); return; }
        if (values.length == 1) { Arrays.fill(target, 0, 1024, values[0]); return; }
        if ((face >> 1) == 1) {
            // Y planes are contiguous; seek directly to the top plane's first run.
            int run = first == 0 ? 0 : stops == null ? Arrays.binarySearch(ends, first + 1)
                    : Arrays.binarySearch(stops, (char) (first + 1));
            if (run < 0) run = ~run;
            for (int i = 0; i < 1024; run++) {
                int limit = Math.min(1024, end(run) - first);
                Arrays.fill(target, i, limit, value(run));
                i = limit;
            }
            return;
        }
        int run = 0;
        for (int i = 0; i < 1024; i++) {
            int index = VoxyFaceData.index(face, i);
            while (index >= end(run)) run++;
            target[i] = value(run);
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
        if (ends == null && stops == null) return values;
        long[] data = expanded.get();
        if (data == null) { data = new long[length()]; copyTo(data); expanded = new WeakReference<>(data); }
        return data;
    }
}
