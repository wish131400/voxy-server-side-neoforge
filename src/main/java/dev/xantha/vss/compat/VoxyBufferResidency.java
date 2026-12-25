package dev.xantha.vss.compat;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.LongAdder;
import org.lwjgl.opengl.GL;
import static org.lwjgl.opengl.ARBSparseBuffer.*;
import static org.lwjgl.opengl.GL15C.*;
import static dev.xantha.vss.common.ReflectionAccess.*;

/** Keep the allocator high water mark paired with the upload batch that the renderer consumed. */
public final class VoxyBufferResidency {
    private VoxyBufferResidency() {}
    private static final long M = 1L << 20;
    private static final boolean KEEP_GPU = Boolean.getBoolean("vss.disableSparseTrim");
    private static final boolean KEEP_CPU = Boolean.getBoolean("vss.disableScratchTrim");
    private record Batch(WeakReference<Object> owner, long end) {}
    private static final Map<Object,Batch> pending = new WeakHashMap<>();
    private static final Map<Object,Window> scratch = new WeakHashMap<>();
    private static final Map<Object,Window> tails = new WeakHashMap<>();
    private static final Map<Object,Boolean> leased = java.util.Collections.synchronizedMap(new WeakHashMap<>());
    public static void borrowed(Object buffer) { if (buffer != null) leased.put(buffer,true); }
    public static void returned(Object buffer) { leased.remove(buffer); }
    private static final LongAdder errors = new LongAdder(), released = new LongAdder(),
            shrinks = new LongAdder(), scratchReleased = new LongAdder(), resets = new LongAdder();
    private static volatile long live = -1, end = -1, committed = -1, scratchPeak;
    static final class Window {
        long start, high;
        int samples;
        boolean ready(long now, long value) {
            if (samples++ == 0) start = now;
            high = Math.max(high,value);
            return samples >= 16 && now - start >= 2_000_000_000L;
        }
        void clear() { high = 0; samples = 0; }
    }

    public static void publish(Object nodes, Object results) {
        Batch batch = null;
        try {
            Object arena = field(field(nodes,"geometryManager"),"allocationHeap");
            long extent = Math.multiplyExact((long)call(arena,"getSize"), 8L);
            batch = new Batch(new WeakReference<>(nodes), extent);
        } catch (ReflectiveOperationException | RuntimeException unavailable) { errors.increment(); }
        synchronized (pending) {
            if (batch == null) pending.remove(results);
            else pending.put(results,batch);
        }
    }

    static long trimTo(long used, long extent, long old, long capacity, int page) {
        if (used < 0 || used > extent || extent > capacity || old > capacity || old <= extent
                || page <= 0 || (page & (page - 1)) != 0 || page > 65536 || old % 65536 != 0
                || old - extent < 48*M) return old;
        return (extent + 16*M + 65535) & ~65535L;
    }

    // Only called on the GL thread after this batch's copies and metadata updates.
    public static void applied(Object nodes, Object results) {
        Batch batch;
        synchronized (pending) { batch = pending.remove(results); }
        if (batch == null || batch.owner.get() != nodes) return;
        try {
            Object data = field(nodes,"geometryData");
            Object buffer = field(data,"geometryBuffer");
            long used = (long)field(results,"usedGeometry");
            live = used;
            end = batch.end;
            if (!(boolean)call(buffer,"isSparse")) { committed = -1; return; }
            long old = (long)field(data,"sparseCommitment");
            committed = old;
            if (KEEP_GPU || ((boolean)field(data,"isExternalGeometryBuffer") && !leased.containsKey(buffer))) return;
            Window window;
            synchronized (tails) { window = tails.computeIfAbsent(data,k -> new Window()); }
            if (used < 0 || used > batch.end || batch.end > old) { window.clear(); return; }
            if (!window.ready(System.nanoTime(), batch.end)) return;
            long high = window.high;
            window.clear();
            if (old-high < 48*M || !GL.getCapabilities().GL_ARB_sparse_buffer) return;
            long next = trimTo(used, high, old, (long)call(buffer,"size"), glGetInteger(GL_SPARSE_BUFFER_PAGE_SIZE_ARB));
            if (next == old) return;
            int id = (int)field(buffer,"id");
            if (id <= 0 || !glIsBuffer(id)) return;
            Field size = data.getClass().getDeclaredField("sparseCommitment");
            if (Modifier.isFinal(size.getModifiers()) || Modifier.isStatic(size.getModifiers())) return;
            size.setAccessible(true);
            int previous = glGetInteger(GL_ARRAY_BUFFER_BINDING);
            try {
                glBindBuffer(GL_ARRAY_BUFFER,id);
                if (glGetInteger(GL_ARRAY_BUFFER_BINDING) != id) return;
                // Same-context GL command ordering protects prior draws. Understate first:
                // native ensureAccessable will recommit even if the driver rejects this request.
                size.setLong(data,next);
                glBufferPageCommitmentARB(GL_ARRAY_BUFFER,next,old-next,false);
                committed = next;
                released.add(old-next);
                shrinks.increment();
            } finally { glBindBuffer(GL_ARRAY_BUFFER,previous); }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { errors.increment(); }
    }

    // Called at reset entry, after the upload has been copied out, before arena.reset erases its extent.
    public static void reset(Object copy) {
        try {
            Object old = field(copy,"scratchDataBuffer");
            long capacity = (long)field(old,"size");
            scratchPeak = Math.max(scratchPeak,capacity);
            resets.increment();
            if (KEEP_CPU || capacity <= 2*M) return;
            long extent = Math.multiplyExact((long)call(field(copy,"arena"),"getSize"),8L);
            Window window;
            synchronized (scratch) { window = scratch.computeIfAbsent(copy,k -> new Window()); }
            if (extent < 0 || extent > capacity) { window.clear(); return; }
            if (!window.ready(System.nanoTime(),extent)) return;
            long high = window.high;
            window.clear();
            if (high > capacity / 4) return;
            long next = Math.max(M, Long.highestOneBit(Math.max(1, high)) * 4);
            if (next > capacity / 2) return;
            Field slot = copy.getClass().getDeclaredField("scratchDataBuffer");
            if (Modifier.isFinal(slot.getModifiers()) || Modifier.isStatic(slot.getModifiers())) return;
            slot.setAccessible(true);
            var free = method(old.getClass(),"free",0);
            Object smaller = old.getClass().getConstructor(long.class).newInstance(next);
            try { slot.set(copy,smaller); }
            catch (IllegalAccessException | RuntimeException failure) { free.invoke(smaller); throw failure; }
            free.invoke(old);
            scratchReleased.add(capacity-next);
        } catch (ReflectiveOperationException | RuntimeException unavailable) { errors.increment(); }
    }

    public static Map<String,Long> diagnostics() {
        return Map.of("liveBytes",live,"arenaEnd",end,"committedBytes",committed,"trimRequests",shrinks.sum(),
                "requestedBytes",released.sum(),"scratchReleased",scratchReleased.sum(),"scratchPeak",scratchPeak,
                "resets",resets.sum(),"errors",errors.sum());
    }
}
