package dev.xantha.vss.compat;

import dev.xantha.vss.common.ReflectionAccess;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.LongAdder;
import org.lwjgl.system.MemoryUtil;

/** Only the sole owner of a completed mesh (the async upload manager) can replace its buffer. */
public final class VoxyQuadCompression {
    private VoxyQuadCompression() { }
    private static final Map<Object, WeakReference<Object>> OWNERS = new WeakHashMap<>();
    private static final Map<Object, Boolean> READY = new WeakHashMap<>();
    private static final ThreadLocal<VoxyQuadPages> WORK = ThreadLocal.withInitial(VoxyQuadPages::new);
    private static final boolean PROFILE = Boolean.getBoolean("vss.profileQuads");
    private static final boolean DISABLED = Boolean.getBoolean("vss.disableQuadCompression");
    private static final LongAdder seen = new LongAdder(), accepted = new LongAdder(), errors = new LongAdder(),
            input = new LongAdder(), output = new LongAdder(), reserved = new LongAdder(), allocated = new LongAdder(),
            pages = new LongAdder(), rawPages = new LongAdder(), smallPages = new LongAdder(),
            tails = new LongAdder(), keys = new LongAdder(), nanos = new LongAdder(), renderers = new LongAdder();
    private static volatile boolean unavailable;

    public static synchronized void attach(Object nodes) {
        try {
            OWNERS.put(ReflectionAccess.field(nodes, "geometryManager"),
                    new WeakReference<>(ReflectionAccess.field(nodes, "geometryData")));
        } catch (ReflectiveOperationException | RuntimeException missing) { errors.increment(); }
    }

    public static synchronized void renderer(Object data) {
        boolean ok = VoxyQuadShaders.takeReady();
        READY.put(data, ok);
        if (ok) renderers.increment();
    }

    private static synchronized boolean enabled(Object manager) {
        var data = OWNERS.get(manager);
        return data != null && Boolean.TRUE.equals(READY.get(data.get()));
    }

    public static Map<String, Long> diagnostics() {
        return Map.ofEntries(Map.entry("readyRenderers", renderers.sum()), Map.entry("uploads", seen.sum()),
                Map.entry("compressed", accepted.sum()), Map.entry("errors", errors.sum()),
                Map.entry("inputBytes", input.sum()), Map.entry("uploadBytes", output.sum()),
                Map.entry("arenaBefore", reserved.sum()), Map.entry("arenaAfter", allocated.sum()),
                Map.entry("pages", pages.sum()), Map.entry("rawPages", rawPages.sum()),
                Map.entry("keysCapped65", keys.sum()), Map.entry("smallPages", smallPages.sum()),
                Map.entry("tailQuads", tails.sum()), Map.entry("encodeNanos", nanos.sum()));
    }

    private record Access(Field buffer, Field position, Field offsets, Field children, Field aabb, Field occupancy,
                          Field address, Field size, Constructor<?> allocate, Constructor<?> section, Method free) { }
    private static final ClassValue<Access> ACCESS = new ClassValue<>() {
        @Override protected Access computeValue(Class<?> type) {
            try {
                Field geometry = type.getField("geometryBuffer");
                Class<?> mem = geometry.getType();
                return new Access(geometry, type.getField("position"), type.getField("offsets"),
                        type.getField("childExistence"), type.getField("aabb"), type.getField("occupancy"),
                        mem.getField("address"), mem.getField("size"), mem.getConstructor(long.class),
                        type.getConstructor(long.class, byte.class, int.class, mem, int[].class, mem), mem.getMethod("free"));
            } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
        }
    };

    /** Invoked before arena allocation. Allocation/free and cancellation retain the native physical key. */
    public static Object prepare(Object manager, Object section, int count, int alignment) {
        long mask = alignment - 1L;
        if (unavailable || (DISABLED && !PROFILE) || (!PROFILE && !enabled(manager))) return section;
        seen.increment();
        long before = ((count + mask) & ~mask) * 8L;
        reserved.add(before);
        input.add(count * 8L);
        int physical = count;
        long start = System.nanoTime();
        try {
            if (count <= 0 || count > VoxyQuadPages.LIMIT || (!PROFILE && count <= alignment)) return section;
            Access access = ACCESS.get(section.getClass());
            Object original = access.buffer.get(section);
            var offsets = (int[]) access.offsets.get(section);
            if (offsets == null || offsets.length != 8 || offsets[0] != 0 || access.size.getLong(original) != 8L * count)
                return section;
            long position = access.position.getLong(section);
            VoxyQuadPages worker = WORK.get();
            MemoryUtil.memLongBuffer(access.address.getLong(original), count).get(worker.input, 0, count);
            int words = worker.encode(position, count);
            pages.add(worker.pages);
            rawPages.add(worker.rawPages);
            smallPages.add(worker.smallPages);
            keys.add(worker.keys);
            tails.add(worker.tail);
            // Require an actual saving after allocator rounding, including the header and tail.
            if (DISABLED || ((words + mask) & ~mask) * 8L >= before || (PROFILE && !enabled(manager))) return section;
            Object replacement = access.allocate.newInstance(words * 8L);
            boolean transferred = false;
            try {
                MemoryUtil.memLongBuffer(access.address.getLong(replacement), words).put(worker.packed, 0, words);
                int[] tagged = offsets.clone();
                for (int i = 0; i < tagged.length; i++) tagged[i]++;
                Object result = access.section.newInstance(position, access.children.getByte(section),
                        access.aabb.getInt(section), replacement, tagged, access.occupancy.get(section));
                access.free.invoke(original);
                transferred = true;
                physical = words;
                accepted.increment();
                return result;
            } finally {
                if (!transferred) access.free.invoke(replacement);
            }
        } catch (ReflectiveOperationException | RuntimeException incompatible) {
            unavailable = true;
            errors.increment();
            return section;
        } finally {
            output.add(physical * 8L);
            allocated.add(((physical + mask) & ~mask) * 8L);
            nanos.add(System.nanoTime() - start);
        }
    }

    /** Tag all eight offsets and the end together, so each logical draw count stays exact. */
    public static int logicalSize(Object result, Object original, int count) {
        return result == original ? count : count + 1;
    }
}
