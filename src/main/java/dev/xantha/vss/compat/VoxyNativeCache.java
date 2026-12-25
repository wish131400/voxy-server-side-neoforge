package dev.xantha.vss.compat;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/** Client-only. The cold representation belongs to the same section as its native reference count. */
public final class VoxyNativeCache {
    private VoxyNativeCache() {}
    private static final boolean DISABLED = Boolean.getBoolean("vss.disableNativeCache");
    private static final boolean KEEP_POOL = Boolean.getBoolean("vss.disablePoolTrim");
    private static final boolean SYNCHRONOUS = Boolean.getBoolean("vss.syncNativeCache");
    private static final int LENGTH = 32768;
    private static final int BYTES = LENGTH * Long.BYTES;
    private static final LongAdder encoded = new LongAdder(), restored = new LongAdder(), evicted = new LongAdder(),
            fallback = new LongAdder(), trimmed = new LongAdder(), errors = new LongAdder(), nanos = new LongAdder();
    private static volatile Pool lastPool;
    private static volatile long lastTrim;

    private static final LongAdder hotHits = new LongAdder(), skipped = new LongAdder(), decodeNanos = new LongAdder(),
            busySamples = new LongAdder(), pressureSamples = new LongAdder();
    private static volatile Policy policy = Policy.NORMAL;
    private static volatile long lastSample;

    public interface Entry {
        Job vss$job();
        void vss$job(Job job);
        VoxySectionData vss$coldData();
        void vss$coldData(VoxySectionData value);
    }

    private static Field access(Class<?> type, String name, Class<?> expected, boolean shared)
            throws ReflectiveOperationException {
        Field f = type.getDeclaredField(name);
        if (f.getType() != expected || Modifier.isStatic(f.getModifiers()) != shared
                || (!shared && name.equals("data") && Modifier.isFinal(f.getModifiers())))
            throw new NoSuchFieldException(name);
        f.setAccessible(true);
        return f;
    }

    private record Layout(Field data, Field state, Field dirty, Field saving, Pool pool, boolean nativeNullRelease) {}
    private static final ClassValue<Layout> LAYOUT = new ClassValue<>() {
        @Override protected Layout computeValue(Class<?> type) {
            try {
                Field data = access(type,"data",long[].class,false);
                Field state = access(type,"atomicState",int.class,false);
                Field dirty = access(type,"isDirty",boolean.class,false);
                Field saving = access(type,"inSaveQueue",boolean.class,false);
                Field arrays = access(type,"ARRAY_REUSE_CACHE",ConcurrentLinkedDeque.class,true);
                Field count = access(type,"ARRAY_REUSE_CACHE_COUNT",AtomicInteger.class,true);
                Field max = access(type,"ARRAY_REUSE_CACHE_SIZE",int.class,true);
                @SuppressWarnings("unchecked")
                Pool pool = new Pool((ConcurrentLinkedDeque<long[]>)arrays.get(null), (AtomicInteger)count.get(null), max);
                boolean nativeNullRelease = false;
                try { access(type,"arrayReleased",boolean.class,false); nativeNullRelease = true; }
                catch (NoSuchFieldException ordinary) { /* Dense-only layouts require cancellation. */ }
                return new Layout(data, state, dirty, saving, pool, nativeNullRelease);
            } catch (ReflectiveOperationException | RuntimeException absent) { return null; }
        }
    };

    private static final class Pool {
        final ConcurrentLinkedDeque<long[]> free;
        final AtomicInteger count;
        final Field max;
        volatile int target = 32;
        final LongAdder demand = new LongAdder();
        Pool(ConcurrentLinkedDeque<long[]> free, AtomicInteger count, Field max) {
            this.free = free; this.count = count; this.max = max;
        }
        long[] take() {
            long[] a = free.poll();
            if (a == null) return new long[LENGTH];
            count.decrementAndGet();
            return a;
        }
        void recycle(long[] a) throws IllegalAccessException {
            int limit = Math.min(max.getInt(null), KEEP_POOL ? Integer.MAX_VALUE : target);
            if (count.get() < limit) {
                count.incrementAndGet();
                free.add(a);
            }
        }
    }

    // The hot window stays inside Voxy's own LRU. These are soft limits on delayed
    // work, not extra section allocations. Catch up immediately at high heap usage.
    enum Policy {
        PRESSURE(3, 16), NORMAL(40, 128), BUSY(160, 384);
        final long delay;
        final int limit;
        Policy(int millis, int limit) {
            this.delay = TimeUnit.MILLISECONDS.toNanos(millis);
            this.limit = limit;
        }
        static Policy select(long used, long max, int backlog) {
            if (used >= max - max / 5) return PRESSURE;
            return backlog >= 1024 && max - used >= (256L << 20) ? BUSY : NORMAL;
        }
    }

    private static final class Worker {
        static final ThreadLocal<long[]> scratch = ThreadLocal.withInitial(() -> new long[LENGTH]);
        static final ThreadPoolExecutor executor = new ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(4096), action -> {
                    Thread thread = new Thread(null, action, "VSS cold sections", 0, false);
                    thread.setDaemon(true);
                    thread.setPriority(Thread.NORM_PRIORITY - 1);
                    return thread;
                }, (task, executor) -> {
                    // Never run compression on a caller that may hold a tracker lock.
                    ((Job)task).reject();
                });
    }

    // A fresh identity for each unload prevents stale publication, even when the
    // same section and the same pooled array have already been reused together.
    public static final class Job extends WeakReference<Entry> implements Runnable {
        private final long since = System.nanoTime();

        Job(Entry entry) { super(entry); }

        private void reject() {
            skipped.increment();
            Entry entry = get();
            if (entry != null) finish(entry);
        }

        private synchronized void finish(Entry entry) {
            if (entry.vss$job() == this) entry.vss$job(null);
        }

        @Override public void run() {
            Entry entry = get();
            if (entry == null || entry.vss$job() != this) return;
            try {
                while (entry.vss$job() == this) {
                    Policy mode = policy;
                    long wait = mode.delay - (System.nanoTime() - since);
                    if (wait <= 0 || Worker.executor.getQueue().size() >= mode.limit) break;
                    LockSupport.parkNanos(Math.min(wait, 2_000_000L));
                    if (Thread.interrupted()) return;
                }
                if (entry.vss$job() == this) compress(entry, LAYOUT.get(entry.getClass()), this);
            } finally {
                finish(entry);
            }
        }
    }

    // Called after native trySetFreed succeeded and before taking the global LRU write lock.
    public static void cool(Object section) {
        if (!(section instanceof Entry entry)) return;
        Layout a = LAYOUT.get(section.getClass());
        if (a == null) return;
        lastPool = a.pool;
        a.pool.demand.increment();
        if (DISABLED || entry.vss$coldData() != null || entry.vss$job() != null) return;
        try {
            if (eligible(entry, a) == null) return;
            if (SYNCHRONOUS) {
                compress(entry, a, null);
                return;
            }
            Job job = new Job(entry);
            entry.vss$job(job);
            try { Worker.executor.execute(job); }
            catch (RuntimeException unavailable) { job.reject(); errors.increment(); }
        } catch (IllegalAccessException | RuntimeException incompatible) { errors.increment(); }
    }

    private static long[] eligible(Entry entry, Layout a) throws IllegalAccessException {
        if (a.state.getInt(entry) != 0 || a.dirty.getBoolean(entry) || a.saving.getBoolean(entry)) return null;
        long[] data = (long[])a.data.get(entry);
        return data != null && data.length == LENGTH ? data : null;
    }

    private static void compress(Entry entry, Layout a, Job job) {
        long start = System.nanoTime();
        try {
            long[] data, input;
            if (job == null) {
                data = input = eligible(entry, a);
                if (data == null) return;
            } else {
                input = Worker.scratch.get();
                synchronized (job) {
                    if (entry.vss$job() != job || (data = eligible(entry, a)) == null) return;
                    System.arraycopy(data, 0, input, 0, LENGTH);
                }
            }
            // No native lock or job monitor is held during background encoding.
            VoxySectionData packed = VoxySectionData.compactCold(input);
            if (packed.bytes() >= BYTES * 7 / 8) { fallback.increment(); return; }
            if (job == null) {
                publish(entry, a, packed);
            } else synchronized (job) {
                if (entry.vss$job() != job || eligible(entry, a) != data) return;
                publish(entry, a, packed);
                entry.vss$job(null);
            }
            a.pool.recycle(data);
        } catch (IllegalAccessException | RuntimeException incompatible) { errors.increment(); }
        finally { nanos.add(System.nanoTime() - start); }
    }

    private static void publish(Entry entry, Layout a, VoxySectionData packed) throws IllegalAccessException {
        a.data.set(entry, null);
        entry.vss$coldData(packed);
        encoded.increment();
    }

    private static void cancel(Entry entry, boolean reuse) {
        Job job = entry.vss$job();
        if (job == null) return;
        synchronized (job) {
            if (entry.vss$job() != job) return;
            entry.vss$job(null);
            if (reuse) hotHits.increment();
        }
    }

    public static void restore(Entry section) {
        cancel(section, true);
        VoxySectionData packed = section.vss$coldData();
        if (packed == null) return;
        long start = System.nanoTime();
        Layout a = LAYOUT.get(section.getClass());
        long[] data = a.pool.take();
        packed.copyTo(data);
        try { a.data.set(section, data); }
        catch (IllegalAccessException impossible) { throw new IllegalStateException("Cannot restore Voxy section", impossible); }
        section.vss$coldData(null);
        restored.increment();
        decodeNanos.add(System.nanoTime() - start);
    }

    public static boolean discard(Entry section) {
        cancel(section, false);
        if (section.vss$coldData() == null) return false;
        section.vss$coldData(null);
        evicted.increment();
        return !LAYOUT.get(section.getClass()).nativeNullRelease;
    }

    static int target(long rate, long used, long max) {
        if (used >= max - max / 5) return 8;
        return rate < 16 ? 16 : rate < 256 ? 32 : 96;
    }

    public static void maintain(Object renderer) {
        long now = System.nanoTime();
        if (!DISABLED && !SYNCHRONOUS && (lastSample == 0 || now - lastSample >= 100_000_000L)) {
            lastSample = now;
            Runtime heap = Runtime.getRuntime();
            policy = Policy.select(heap.totalMemory() - heap.freeMemory(), heap.maxMemory(),
                    VoxyRenderAccess.meshBacklog(renderer));
            if (policy == Policy.BUSY) busySamples.increment();
            if (policy == Policy.PRESSURE) pressureSamples.increment();
        }
        Pool pool = lastPool;
        if (pool == null || KEEP_POOL) return;
        if (now - lastTrim < 1_000_000_000L && lastTrim != 0) return;
        lastTrim = now;
        Runtime vm = Runtime.getRuntime();
        pool.target = target(pool.demand.sumThenReset(), vm.totalMemory() - vm.freeMemory(), vm.maxMemory());
        for (int i = 0; i < 32 && pool.count.get() > pool.target; i++) {
            if (pool.free.pollLast() == null) break;
            pool.count.decrementAndGet();
            trimmed.increment();
        }
    }

    private static java.lang.ref.WeakReference<Object> observed = new java.lang.ref.WeakReference<>(null);
    private static long observedAt;
    private static Map<String,Long> snapshot;
    public static synchronized Map<String,Long> diagnostics(Object engine) {
        long now = System.nanoTime();
        if (snapshot != null && observed.get() == engine && now - observedAt < 900_000_000L) return snapshot;
        observed = new java.lang.ref.WeakReference<>(engine);
        observedAt = now;
        long sections = 0, bytes = 0, active = 0, entries = 0;
        // A bounded read-only observation. Do not retain the engine or block a writer.
        if (engine != null) try {
            Object tracker = dev.xantha.vss.common.ReflectionAccess.field(engine, "sectionTracker");
            var lock = (java.util.concurrent.locks.StampedLock)dev.xantha.vss.common.ReflectionAccess.field(tracker, "lruLock");
            var cache = (Map<?,?>)dev.xantha.vss.common.ReflectionAccess.field(tracker, "lruSecondaryCache");
            var loaded = (AtomicInteger)dev.xantha.vss.common.ReflectionAccess.field(tracker, "loadedSections");
            active = loaded.get();
            long stamp = lock.tryReadLock();
            if (stamp != 0) {
                try {
                    entries = cache.size();
                    for (Object value : cache.values()) {
                        if (value instanceof Entry e && e.vss$coldData() != null) {
                            sections++;
                            bytes += e.vss$coldData().bytes();
                        } else {
                            Layout a = LAYOUT.get(value.getClass());
                            if (a != null && a.data.get(value) != null) bytes += BYTES;
                        }
                    }
                } finally { lock.unlockRead(stamp); }
            } else entries = -1;
        } catch (ReflectiveOperationException | RuntimeException absent) { entries = -1; }
        Pool pool = lastPool;
        return snapshot = Map.ofEntries(Map.entry("encoded",encoded.sum()),
                Map.entry("hotHits",hotHits.sum()), Map.entry("queueFull",skipped.sum()),
                Map.entry("decodeNanos",decodeNanos.sum()), Map.entry("busySamples",busySamples.sum()),
                Map.entry("pressureSamples",pressureSamples.sum()), Map.entry("restored",restored.sum()),
                Map.entry("evicted",evicted.sum()), Map.entry("skippedDense",fallback.sum()),
                Map.entry("errors",errors.sum()), Map.entry("encodeNanos",nanos.sum()),
                Map.entry("poolArrays", pool == null ? -1L : (long)pool.count.get()),
                Map.entry("trimmed",trimmed.sum()), Map.entry("coldSections",sections),
                Map.entry("activeSections",active), Map.entry("secondaryEntries",entries), Map.entry("secondaryBytes",bytes));
    }
}
