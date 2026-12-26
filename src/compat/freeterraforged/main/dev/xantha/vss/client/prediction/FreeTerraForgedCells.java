package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.worldgen.FreeTerraForgedVariant;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/** Version-specific filtered storage. Pooled legacy tiles never escape a query. */
final class FreeTerraForgedCells implements AutoCloseable {
    private final Object context, cache;
    private final MethodHandle provide, lookup;
    private final boolean tiled;
    private static final class Column { int x, z; Object cell; }
    /** The last cell of each thread, where a tile unpacks a new one for every lookup. Null where a lookup returns the tile's own. */
    private final ThreadLocal<Column> unpacked;
    private final java.util.concurrent.atomic.LongAdder storageReads = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder storageNanos = new java.util.concurrent.atomic.LongAdder();

    java.util.Map<String, Long> performanceSnapshot() {
        return java.util.Map.of("requests", storageReads.sum(), "nanos", storageNanos.sum());
    }

    java.util.Map<String, Long> requestPerformance() {
        return regions.performanceSnapshot();
    }

    private Object readStorage(int x, int z) throws Throwable {
        if (!PredictionPerformanceMonitor.active()) return (Object) provide.invokeExact(x >> 4, z >> 4);
        long started = System.nanoTime();
        try { return (Object) provide.invokeExact(x >> 4, z >> 4); }
        finally {
            storageReads.increment();
            storageNanos.add(System.nanoTime() - started);
        }
    }
    private final FreeTerraForgedRegions regions = new FreeTerraForgedRegions();

    FreeTerraForgedCells(Object context) throws ReflectiveOperationException {
        this.context = context;
        var handles = MethodHandles.publicLookup();
        var type = context.getClass();
        var loader = type.getClassLoader();
        String prefix = FreeTerraForgedVariant.fromClass(type).worldgenClass("");
        boolean legacy;
        try { type.getField("cache"); legacy = true; }
        catch (NoSuchFieldException chunkCache) { legacy = false; }
        tiled = legacy;
        cache = type.getField(tiled ? "cache" : "filteredChunkCache").get(context);
        var method = cache.getClass().getMethod(tiled ? "provideAtChunk" : "getFilteredChunk", int.class, int.class);
        provide = handles.unreflect(method).bindTo(cache)
                .asType(MethodType.methodType(Object.class, int.class, int.class));
        lookup = (tiled ? handles.unreflect(method.getReturnType().getMethod("lookup", int.class, int.class))
                : handles.unreflect(loader.loadClass(prefix + "cell.filter.ChunkFilterGrid")
                    .getMethod("getPaddedCell", method.getReturnType(), int.class, int.class)))
                .asType(MethodType.methodType(Object.class, Object.class, int.class, int.class));
        unpacked = tiled && unpacks(method.getReturnType()) ? ThreadLocal.withInitial(Column::new) : null;
    }

    /** RTF tells readers to fill a cell of their own where it keeps finished tiles packed. */
    private static boolean unpacks(Class<?> tile) throws NoSuchMethodException {
        Class<?> cell = tile.getMethod("lookup", int.class, int.class).getReturnType();
        try {
            tile.getMethod("read", int.class, int.class, cell);
            return true;
        } catch (NoSuchMethodException whole) {
            return false;
        }
    }

    boolean tiled() { return tiled; }

    // Probe the optional non-generating lookup contract once, never on the sampling path.
    boolean supportsSparsePreview() {
        try {
            if (tiled || FreeTerraForgedVariant.fromClass(context.getClass()) != FreeTerraForgedVariant.CURRENT) return false;
            var loader = context.getClass().getClassLoader();
            String prefix = FreeTerraForgedVariant.CURRENT.worldgenClass("cell.");
            Class<?> cell = loader.loadClass(prefix + "Cell");
            Class<?> world = loader.loadClass(prefix + "heightmap.WorldLookup");
            return cache.getClass().getMethod("getExistingFilteredCell", int.class, int.class).getReturnType() == cell
                    && world.getMethod("applyCell", cell, int.class, int.class, boolean.class, boolean.class)
                            .getReturnType() == boolean.class;
        } catch (ReflectiveOperationException | LinkageError | SecurityException unavailable) {
            return false;
        }
    }

    ClientTerrainSampler.SamplingScope request() {
        // Legacy tile arrays return to an upstream pool and must never be pinned.
        return tiled ? () -> {} : regions.request(context);
    }

    String diagnostics() { return regions.diagnostics(); }

    private Object storageAt(int x, int z) throws Throwable {
        if (tiled) return readStorage(x, z);
        long key = (long) (x >> 4) << 32 | (z >> 4) & 0xffffffffL;
        Object storage = FreeTerraForgedRegions.get(context, key);
        if (storage == null) {
            storage = readStorage(x, z);
            FreeTerraForgedRegions.put(context, key, storage);
        }
        return storage;
    }

    // One filtered lookup for all 256 columns, sharing the task's cache with Java climate and surface rules.
    void readChunk(int baseX, int baseZ, MethodHandle[] fields, Object heightmap, float[] out) throws Throwable {
        if (tiled) throw new IllegalStateException("Only filtered chunks support the native cell bridge");
        Object storage = storageAt(baseX, baseZ);
        int index = 0;
        for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
            Object cell = (Object) lookup.invokeExact(storage, x, z);
            for (var field : fields) out[index++] = (float) field.invokeExact(cell, heightmap);
        }
    }

    /** What {@link #cellAt} does for a caller that only needs the column's terrain to be there: no cell is unpacked for it. */
    void load(int x, int z) {
        if (!tiled) {
            cellAt(x, z);
            return;
        }
        try { readStorage(x, z); }
        catch (RuntimeException | Error failure) { throw failure; }
        catch (Throwable failure) { throw new IllegalStateException("FreeTerraForged filtered cell query failed", failure); }
    }

    Object cellAt(int x, int z) {
        try {
            Object storage = storageAt(x, z);
            Column last = unpacked == null ? null : unpacked.get();
            // After the storage was asked: a read that has to wait must not be answered from here.
            if (last != null && last.cell != null && last.x == x && last.z == z) return last.cell;
            Object cell = (Object) lookup.invokeExact(storage, tiled ? x : x & 15, tiled ? z : z & 15);
            if (last != null) {
                last.x = x;
                last.z = z;
                last.cell = cell;
            }
            return cell;
        } catch (RuntimeException | Error failure) { throw failure; }
        catch (Throwable failure) { throw new IllegalStateException("FreeTerraForged filtered cell query failed", failure); }
    }

    @Override public void close() throws ReflectiveOperationException {
        if (tiled) {
            if (FreeTerraForgedVariant.fromClass(context.getClass()) == FreeTerraForgedVariant.LEGACY) {
                // Overlay-aware RTF owns a generator lease in addition to the tile cache.
                try {
                    context.getClass().getMethod("fluvialOverlay");
                    context.getClass().getMethod("close").invoke(context);
                    return;
                } catch (NoSuchMethodException legacy) {
                    // Earlier releases expose only the original tile-cache lifecycle.
                }
            }
            FreeTerraForgedCompat.releaseTileCache(cache);
        } else context.getClass().getMethod("close").invoke(context);
    }
}
