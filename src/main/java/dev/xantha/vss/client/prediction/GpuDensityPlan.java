package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.GpuNoiseTable.bits;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import net.minecraft.core.Holder;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.synth.BlendedNoise;

/** Bounded post-order bytecode. Data packs never supply shader source.
 * Eight words per instruction: destination, opcode and up to six operands.
 * Horizontal operations run once per column, vertical ones on each probe. */
record GpuDensityPlan(int[] code, int[] table) {
    static GpuDensityPlan compile(DensityFunction estimate, DensityFunction density, int floor, int ceiling)
            throws ReflectiveOperationException {
        if (ceiling - floor > 512 || ceiling <= floor) throw new IllegalArgumentException("height range");
        var b = new Builder();
        int first = b.visit(estimate);
        int split = b.vertical.size();
        int last = b.visit(density);
        // Vertical instructions shared by the roots must be evaluated at the new Y as well.
        var header = new IntArrayList(new int[]{floor, ceiling, first, last, 8 + b.horizontal.size(),
                8 + b.horizontal.size() + split, 8 + b.horizontal.size() + b.vertical.size(), b.count});
        header.addAll(b.horizontal);
        header.addAll(b.vertical);
        return new GpuDensityPlan(header.toIntArray(), b.noise.words.toIntArray());
    }

    private static final class Builder {
        final GpuNoiseTable noise = new GpuNoiseTable();
        final IdentityHashMap<Object,Integer> seen = new IdentityHashMap<>();
        final IntArrayList horizontal = new IntArrayList(), vertical = new IntArrayList();
        final boolean[] varies = new boolean[1024];
        final java.util.Map<List<Integer>, Integer> common = new java.util.HashMap<>();
        int count, depth;

        int visit(Object node) throws ReflectiveOperationException {
            Integer id = seen.get(node);
            if (id != null) return id;
            if (++depth > 128 || seen.size() > 8192 || node == null) throw new IllegalArgumentException("graph depth");
            int value = translate(node);
            seen.put(node, value);
            depth--;
            return value;
        }

        private int emit(boolean verticalInput, int op, int... args) {
            if (count == varies.length || args.length > 6) throw new IllegalArgumentException("graph budget");
            var key = new java.util.ArrayList<Integer>(args.length+1);
            key.add(op);
            for (int arg : args) key.add(arg);
            Integer previous = common.putIfAbsent(key, count);
            if (previous != null) return previous;
            var list = verticalInput ? vertical : horizontal;
            list.add(count);
            list.add(op);
            for (int i = 0; i < 6; i++) list.add(i < args.length ? args[i] : 0);
            varies[count] = verticalInput;
            return count++;
        }

        private int translate(Object n) throws ReflectiveOperationException {
            if (n instanceof DensityCompilation.Root r) return visit(r.original());
            if (n instanceof DensityMemo.Memoized m) return visit(m.delegate());
            if (n instanceof Holder<?> h) return visit(h.value());
            Class<?> type = n.getClass();
            if (type == BlendedNoise.class) return emit(true, 23, noise.blended((BlendedNoise)n));
            String name = type.getName(), kind = type.getSimpleName();
            if (!name.startsWith("net.minecraft.world.level.levelgen.DensityFunctions$")
                    && !name.equals("net.minecraft.util.CubicSpline$Constant")
                    && !name.equals("net.minecraft.util.CubicSpline$Multipoint"))
                throw new IllegalArgumentException(name);
            if (kind.equals("BlendAlpha")) return emit(false, 0, bits(1));
            if (kind.equals("BlendOffset") || kind.equals("BeardifierMarker")) return emit(false, 0, 0);
            if (!type.isRecord()) throw new IllegalArgumentException(name);
            var fields = type.getRecordComponents();
            Object[] p = new Object[fields.length];
            for (int i = 0; i < p.length; i++) p[i] = PredictionRawDensity.recordValue(n, fields[i]);
            return switch (kind) {
                case "Constant" -> emit(false, 0, f(p[0]));
                case "HolderHolder", "Coordinate", "Spline", "BlendDensity" -> visit(p[0]);
                case "Marker" -> {
                    int child = visit(p[1]);
                    // Retain Cell boundaries. Raw preview evaluates these as identity.
                    yield varies[child] && ((Enum<?>) p[0]).name().equals("Interpolated")
                            ? emit(true, 24, child) : child;
                }
                case "YClampedGradient" -> emit(true, 1, f(p[0]), f(p[1]), f(p[2]), f(p[3]));
                case "Clamp" -> {
                    int a = visit(p[0]);
                    yield emit(varies[a], 2, a, f(p[1]), f(p[2]));
                }
                case "Mapped", "MulOrAdd", "Ap2" -> {
                    int a = visit(p[1]);
                    int b = kind.equals("Ap2") ? visit(p[2]) : kind.equals("MulOrAdd") ? emit(false, 0, f(p[4])) : a;
                    int op = switch (((Enum<?>)p[0]).name()) {
                        case "ABS" -> 3;
                        case "SQUARE" -> 4;
                        case "CUBE" -> 5;
                        case "HALF_NEGATIVE" -> 6;
                        case "QUARTER_NEGATIVE" -> 7;
                        case "SQUEEZE" -> 8;
                        case "ADD" -> 9;
                        case "MUL" -> 10;
                        case "MIN" -> 11;
                        case "MAX" -> 12;
                        default -> throw new IllegalArgumentException("arithmetic");
                    };
                    yield emit(varies[a] || varies[b], op, a, b);
                }
                case "RangeChoice" -> {
                    int a = visit(p[0]), b = visit(p[3]), c = visit(p[4]);
                    yield emit(varies[a] || varies[b] || varies[c], 13, a, b, c, f(p[1]), f(p[2]));
                }
                case "Multipoint" -> spline(p);
                case "Shift", "ShiftA", "ShiftB" -> emit(kind.equals("Shift"),
                        kind.equals("ShiftA") ? 16 : kind.equals("ShiftB") ? 17 : 15, noise.normal(p[0], .25, .25));
                case "Noise" -> emit(d(p[2]) != 0, 18, noise.normal(p[0], d(p[1]), d(p[2])));
                case "ShiftedNoise" -> {
                    int x = visit(p[0]), y = visit(p[1]), z = visit(p[2]);
                    yield emit(varies[x] || varies[y] || varies[z] || d(p[4]) != 0, 19,
                            noise.normal(p[5], d(p[3]), d(p[4])), x, y, z);
                }
                case "WeirdScaledSampler" -> {
                    int a = visit(p[0]);
                    double[] ratios = switch (((Enum<?>)p[2]).name()) {
                        case "TYPE1" -> new double[]{.75, 1, 1.5, 2};
                        case "TYPE2" -> new double[]{.5, .75, 1, 2, 3};
                        default -> throw new IllegalArgumentException("rarity");
                    };
                    int[] args = new int[ratios.length + 1];
                    args[0] = a;
                    for (int i = 0; i < ratios.length; i++)
                        args[i+1] = noise.normal(p[1], 1 / ratios[i], 1 / ratios[i]);
                    yield emit(true, ratios.length == 4 ? 20 : 21, args);
                }
                default -> throw new IllegalArgumentException(name);
            };
        }

        private int spline(Object[] p) throws ReflectiveOperationException {
            int a = visit(p[0]);
            float[] xs = (float[])p[1], slopes = (float[])p[3];
            var children = (List<?>)p[2];
            if (xs.length < 1 || xs.length > 64 || xs.length != children.size() || xs.length != slopes.length)
                throw new IllegalArgumentException("spline layout");
            int[] refs = new int[xs.length];
            boolean verticalInput = varies[a];
            for (int i = 0; i < xs.length; i++) {
                refs[i] = visit(children.get(i));
                verticalInput |= varies[refs[i]];
            }
            int offset = noise.words.size();
            for (int i = 0; i < xs.length; i++) {
                if (i > 0 && xs[i] <= xs[i-1]) throw new IllegalArgumentException("spline order");
                noise.words.add(bits(xs[i]));
                noise.words.add(refs[i]);
                noise.words.add(bits(slopes[i]));
            }
            return emit(verticalInput, 14, a, offset, xs.length);
        }

        private static double d(Object x) { return ((Number)x).doubleValue(); }
        private static int f(Object x) { return bits(d(x)); }
    }
}
