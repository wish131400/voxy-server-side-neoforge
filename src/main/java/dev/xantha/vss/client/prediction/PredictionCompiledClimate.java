package dev.xantha.vss.client.prediction;

import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.world.level.levelgen.DensityFunction;

/** Memoize only the output of a proven 2D climate root, never DFC's internal cache nodes. */
final class PredictionCompiledClimate {
    private static final String PACKAGE = "com.ishland.c2me.opts.dfc.common.gen.jvm.";
    private final LongAdder hits = new LongAdder(), misses = new LongAdder();
    private int lanes;

    DensityFunction wrap(DensityFunction source, DensityFunction evaluator) {
        // The compiled graph itself is opaque. Its original graph is evidence of
        // dependencies only: never substitute that graph for the actual evaluator.
        Class<?> type = source.getClass();
        if ("off".equals(System.getProperty("vss.horizontalClimate"))
                || !(type.getName().equals(PACKAGE + "CompiledDensityFunction")
                || type.getName().equals(PACKAGE + "SubCompiledDensityFunction"))) return evaluator;
        try {
            // Some DFC releases put both compiled types under the same abstract
            // parent. Only inspect known fallback owners, never internal caches.
            if (type.getName().equals(PACKAGE + "CompiledDensityFunction")) type = type.getSuperclass();
            if (type == null) return evaluator;
            if (type.getName().equals(PACKAGE + "SubCompiledDensityFunction")
                    && type.getSuperclass() != null
                    && type.getSuperclass().getName().equals(PACKAGE + "AbstractCompiledDensityFunction"))
                type = type.getSuperclass();
            if (type == null || !(type.getName().equals(PACKAGE + "SubCompiledDensityFunction")
                    || type.getName().equals(PACKAGE + "AbstractCompiledDensityFunction"))) return evaluator;
            var getter = type.getDeclaredMethod("getFallback");
            if (getter.getReturnType() != DensityFunction.class || !getter.trySetAccessible()) return evaluator;
            if (!(getter.invoke(source) instanceof DensityFunction graph)
                    || !PredictionRawDensity.HORIZONTAL.equals(new PredictionRawDensity().inspect(graph))) return evaluator;
            lanes++;
            return new ColumnRoot(evaluator);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unsupported) {
            return evaluator;
        }
    }

    Map<String, Object> snapshot() {
        return Map.of("horizontalRoots", lanes, "hits", hits.sum(), "misses", misses.sum());
    }

    // Every aligned chunk has 16 quart columns. Store full coordinate tags so
    // adjacent chunks, negative coordinates and arbitrary query order remain exact.
    static final class Rows {
        final long[] keys = new long[16];
        final double[] values = new double[16];
        int valid;
        // Preserve the 16 aligned hot columns. A bounded victim table also covers
        // sparse preview steps where every coordinate maps to the same hot slot.
        private final long[] displaced = new long[256];
        private final double[] saved = new double[256];
        private final long[] occupied = new long[4];

        private static int bucket(long key) {
            return (int) it.unimi.dsi.fastutil.HashCommon.mix(key) & 255;
        }
        boolean restore(int slot, long key) {
            int i = bucket(key);
            if ((occupied[i >>> 6] & (1L << i)) == 0 || displaced[i] != key) return false;
            put(slot, key, saved[i]);
            return true;
        }
        void put(int slot, long key, double value) {
            if ((valid & (1 << slot)) != 0) {
                int i = bucket(keys[slot]);
                displaced[i] = keys[slot];
                saved[i] = values[slot];
                occupied[i >>> 6] |= 1L << i;
            }
            keys[slot] = key;
            values[slot] = value;
            valid |= 1 << slot;
        }
    }
    private final class ColumnRoot implements DensityFunction.SimpleFunction {
        private final ThreadLocal<Rows> local = ThreadLocal.withInitial(Rows::new);
        private final DensityFunction delegate;
        ColumnRoot(DensityFunction delegate) { this.delegate = delegate; }
        @Override public double compute(FunctionContext point) {
            if (!(point instanceof SinglePointContext)) return delegate.compute(point);
            int x = point.blockX(), z = point.blockZ();
            int slot = ((x >> 2) & 3) | (z & 12);
            long key = ((long)x << 32) | (z & 0xffffffffL);
            Rows rows = local.get();
            if ((rows.valid & (1 << slot)) != 0 && rows.keys[slot] == key) {
                hits.increment();
                return rows.values[slot];
            }
            if (rows.restore(slot, key)) {
                hits.increment();
                return rows.values[slot];
            }
            double value = delegate.compute(point);
            rows.put(slot, key, value);
            misses.increment();
            return value;
        }
        @Override public double minValue() { return delegate.minValue(); }
        @Override public double maxValue() { return delegate.maxValue(); }
        @Override public KeyDispatchDataCodec<? extends DensityFunction> codec() { return delegate.codec(); }
    }
}
