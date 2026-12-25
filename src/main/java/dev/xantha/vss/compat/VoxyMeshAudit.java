package dev.xantha.vss.compat;

import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/** Sampled signatures are diagnostic only. The independent read mask needs no voxel hashes. */
final class VoxyMeshAudit {
    static final int HORIZON = 1, PREDICTION = 2, REAL = 4, NEIGHBOR = 8;
    private static final int SIZE = 4096;
    private final Entry[] table = new Entry[SIZE];
    private static final LongAdder same = new LongAdder(), different = new LongAdder(), unknown = new LongAdder(),
            collisions = new LongAdder(), cleared = new LongAdder(), geometry = new LongAdder();
    private static final LongAdder[] reasons = counters(6), levels = counters(6);
    private static LongAdder[] counters(int size) {
        var a = new LongAdder[size];
        java.util.Arrays.setAll(a, i -> new LongAdder());
        return a;
    }
    static boolean sample(long pos) { return (it.unimi.dsi.fastutil.HashCommon.mix(pos) & 31) == 0; }
    private static final class Entry {
        final long pos;
        int causes;
        VoxySectionSignature.Value[] consumed;
        Entry(long pos) { this.pos = pos; }
    }
    private Entry entry(long pos) {
        int slot = (int)(it.unimi.dsi.fastutil.HashCommon.mix(pos) >>> 5) & (SIZE - 1);
        Entry e = table[slot];
        if (e != null && e.pos == pos) return e;
        if (e != null) collisions.increment();
        return table[slot] = new Entry(pos);
    }
    // Capture only native planes actually read. Composed-cache hits and fallback reads have no proof.
    static final class Faces {
        final long pos;
        final VoxyMeshAudit owner;
        final VoxySectionSignature.Value[] values;
        int directions;
        boolean fallback;
        boolean coveredLod0;
        boolean complete;
        Faces(long pos, VoxyMeshAudit owner) { this.pos = pos; this.owner = owner; values = sample(pos) ? new VoxySectionSignature.Value[6] : null; }
        void record(int direction, VoxyRenderAccess.Voxels raw) {
            if (values != null) values[direction] = VoxySectionSignature.face(raw, direction ^ 1);
        }
    }
    private static final ThreadLocal<Faces> BUILD = new ThreadLocal<>();
    static void enter(Faces faces) { BUILD.set(faces); }
    static Faces building() { return BUILD.get(); }
    static void leave() { BUILD.remove(); }
    static Faces current(long pos, VoxyMeshAudit owner) {
        var f = BUILD.get();
        return f != null && f.pos == pos && f.owner == owner ? f : null;
    }
    void mark(long pos, int cause) {
        if (sample(pos)) entry(pos).causes |= cause;
    }
    void neighbor(long consumer, int direction, VoxyRenderAccess.Voxels real) {
        if (!sample(consumer)) return;
        var e = entry(consumer);
        e.causes |= NEIGHBOR;
        var before = e.consumed == null ? null : e.consumed[direction];
        if (before == null) unknown.increment();
        else if (before.equals(VoxySectionSignature.face(real, direction ^ 1))) same.increment();
        else different.increment();
    }
    int commit(long pos, Faces f) {
        var e = entry(pos);
        int causes = e.causes;
        e.causes = 0;
        e.consumed = f != null && f.complete && f.owner == this && f.pos == pos ? f.values : null;
        return causes;
    }
    static void replaced(long pos, boolean empty, int mask) {
        (empty ? cleared : geometry).increment();
        reasons[switch (mask) {
            case HORIZON -> 0; case PREDICTION -> 1; case REAL -> 2; case NEIGHBOR -> 3;
            case 0 -> 4; default -> 5;
        }].increment();
        int lod = VoxyPredictionBridge.level(pos);
        levels[lod >= 0 && lod < 5 ? lod : 5].increment();
    }
    static Map<String,Long> metrics() {
        var data = new java.util.LinkedHashMap<String,Long>();
        data.put("faceSame", same.sum()); data.put("faceDifferent", different.sum());
        data.put("faceUnknown", unknown.sum()); data.put("collisions", collisions.sum());
        data.put("shortClear", cleared.sum()); data.put("shortGeometry", geometry.sum());
        String[] names = {"Horizon", "Prediction", "Real", "Neighbor", "Unknown", "Mixed"};
        for (int i = 0; i < names.length; i++) {
            data.put("short" + names[i], reasons[i].sum());
            data.put("shortLod" + (i == 5 ? "Other" : i), levels[i].sum());
        }
        return data;
    }
}
