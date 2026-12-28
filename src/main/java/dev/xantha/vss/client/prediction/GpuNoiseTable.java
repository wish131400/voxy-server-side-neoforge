package dev.xantha.vss.client.prediction;

import it.unimi.dsi.fastutil.doubles.DoubleList;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.lang.reflect.Modifier;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.synth.*;

/** Immutable octave data. Layout is shared with terrain_preview.comp. */
final class GpuNoiseTable {
    final IntArrayList words = new IntArrayList();

    // The private Mojang member names are remapped on Forge. Reject unknown layouts.
    private static <T> T field(Object o, Class<T> type, int index) throws ReflectiveOperationException {
        for (var f : o.getClass().getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers()) && f.getType() == type && index-- == 0) {
                f.setAccessible(true);
                @SuppressWarnings("unchecked") T result = (T) f.get(o);
                return result;
            }
        }
        throw new NoSuchFieldException(o.getClass().getName());
    }

    static int bits(double value) {
        if (!Float.isFinite((float)value)) throw new IllegalArgumentException("non-finite coefficient");
        return Float.floatToRawIntBits((float)value);
    }

    int normal(Object holder, double xz, double y) throws ReflectiveOperationException {
        NormalNoise noise = ((DensityFunction.NoiseHolder) holder).noise();
        int start = words.size();
        words.add(0);
        double factor = field(noise, double.class, 0);
        for (int i = 0; i < 2; i++) {
            PerlinNoise perlin = field(noise, PerlinNoise.class, i);
            var levels = field(perlin, ImprovedNoise[].class, 0);
            var amplitudes = field(perlin, DoubleList.class, 0);
            double weight = field(perlin, double.class, 0) * factor;
            double frequency = field(perlin, double.class, 1) * (i == 0 ? 1 : 1.0181268882175227);
            if (levels.length > 32 || amplitudes.size() != levels.length) throw new IllegalArgumentException("octaves");
            for (int j = 0; j < levels.length; j++) {
                if (levels[j] != null)
                    octave(levels[j], xz * frequency, y * frequency, frequency, weight * amplitudes.getDouble(j), 0);
                frequency *= 2;
                weight *= .5;
            }
        }
        words.set(start, words.size());
        return start;
    }

    int blended(BlendedNoise noise) throws ReflectiveOperationException {
        double xz = field(noise, double.class, 0), y = field(noise, double.class, 1);
        double xzFactor = field(noise, double.class, 2), yFactor = field(noise, double.class, 3);
        double smear = field(noise, double.class, 4);
        int start = words.size();
        // selector, low limit, high limit
        for (int i : new int[]{2, 0, 1}) {
            var perlin = field(noise, PerlinNoise.class, i);
            int header = words.size();
            words.add(0);
            for (int j = 0; j < (i == 2 ? 8 : 16); j++) {
                ImprovedNoise n = perlin.getOctaveNoise(j);
                if (n == null) continue;
                double fy = y / (i == 2 ? yFactor : 1) / (1 << j);
                octave(n, xz / (i == 2 ? xzFactor : 1) / (1 << j), fy, 0, 1 << j, smear * fy);
            }
            words.set(header, words.size());
        }
        return start;
    }

    // Q8.56 modulo the permutation period (256). Retain the low word until
    // after multiplication, even at +/-30 million blocks.
    private void scale(double x) {
        double high = x * 0x1p24;
        if (!Double.isFinite(high) || Math.abs(high) > 0x1p52) throw new IllegalArgumentException("scale");
        words.add((int)(long)Math.floor(high));
        words.add((int)(long)((high - Math.floor(high)) * 0x1p32));
    }

    private void octave(ImprovedNoise n, double xz, double y, double frequency, double weight, double smear)
            throws ReflectiveOperationException {
        if (words.size() > 1_000_000) throw new IllegalArgumentException("noise table budget");
        scale(xz);
        scale(y);
        for (double offset : new double[]{n.xo, n.yo, n.zo}) words.add((int)Math.round(offset * 0x1p24));
        words.add(bits(frequency));
        words.add(bits(weight));
        words.add(bits(smear));
        words.add(bits(smear == 0 ? 0 : smear / y));
        var permutation = field(n, byte[].class, 0);
        if (permutation.length != 256) throw new IllegalArgumentException("permutation");
        for (byte b : permutation) words.add(b & 255);
    }
}
