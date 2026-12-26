package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.worldgen.FreeTerraForgedVariant;
import dev.xantha.vss.common.worldgen.WorldgenRuntimeHooks;
import java.io.IOException;
import java.lang.reflect.Field;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import org.spongepowered.asm.mixin.transformer.meta.MixinMerged;

/** A density cell may omit material evaluation only when every aquifer result is air. */
final class FreeTerraForgedAir {
    private static final String MIXIN = "etcodehome.freeterraforged.mixin.MixinNoiseChunk";
    // The FTF picker is not a public contract. Bind its audited implementation, never a mod version.
    private static final String PICKER_SOURCE = "f52a6e3afc6721ccd619d79d7782c053b2f2643b6afa32ebdad214c704b56bf7";
    private final Access access;
    private final int sea;
    private final LongAdder chunks = new LongAdder(), skipped = new LongAdder();
    private volatile boolean unsupported;

    private FreeTerraForgedAir(Access access, int sea) {
        this.access = access;
        this.sea = sea;
    }

    static FreeTerraForgedAir create(RandomState random, int sea) {
        try {
            if (FreeTerraForgedCompat.variant(random) != FreeTerraForgedVariant.CURRENT) return null;
            var loader = random.getClass().getClassLoader();
            if (!auditedPicker(loader) || !unchangedNoiseChunk()
                    || WorldgenRuntimeHooks.changed(Aquifer.NoiseBasedAquifer.class)
                    || WorldgenRuntimeHooks.changed(Aquifer.FluidStatus.class)) return null;
            var api = new FreeTerraForgedCompat.Api(loader, FreeTerraForgedVariant.CURRENT);
            Object preset = api.stateType.getMethod("preset").invoke(random);
            Object world = preset.getClass().getMethod("world").invoke(preset);
            Object properties = world.getClass().getField("properties").get(world);
            int lava = properties.getClass().getField("lavaLevel").getInt(properties);
            int depth = properties.getClass().getField("oceanDepth").getInt(properties);
            if (!boundedPicker(sea, lava, depth)) return null;
            return new FreeTerraForgedAir(new Access(loader), sea);
        } catch (ReflectiveOperationException | NoSuchAlgorithmException | IOException | RuntimeException | LinkageError ignored) {
            return null;
        }
    }

    static boolean boundedPicker(int sea, int lava, int depth) {
        // Both candidates in FTF's coastal lava interpolation must be at or below sea.
        return sea >= -4096 && sea <= 4096 && lava >= -4096 && lava <= sea && depth >= 0 && depth <= 4096;
    }

    private static boolean auditedPicker(ClassLoader loader) throws IOException, NoSuchAlgorithmException {
        try (var source = loader.getResourceAsStream(MIXIN.replace('.', '/') + ".class")) {
            return source != null && PICKER_SOURCE.equals(HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(source.readAllBytes())));
        }
    }

    private static boolean unchangedNoiseChunk() {
        for (var method : NoiseChunk.class.getDeclaredMethods()) {
            var merged = method.getDeclaredAnnotation(MixinMerged.class);
            if (merged != null && !merged.mixin().equals(MIXIN)
                    && !merged.mixin().startsWith("dev.xantha.vss.")
                    && method.getDeclaredAnnotation(org.spongepowered.asm.mixin.gen.Accessor.class) == null
                    && method.getDeclaredAnnotation(org.spongepowered.asm.mixin.gen.Invoker.class) == null) return false;
        }
        return true;
    }

    private static final class Access {
        final Field caches, actualPicker, ownerPicker, second, values;
        final Class<?> all, binary;

        Access(ClassLoader loader) throws ReflectiveOperationException {
            all = loader.loadClass(NoiseChunk.class.getName() + "$CacheAllInCell");
            binary = loader.loadClass(DensityFunctions.class.getName() + "$Ap2");
            // Ap2 identifies the final marker only. selectCellYZ already ran its transformed
            // fillArray. The consumer of those exact values must still be the vanilla cell cache.
            if (WorldgenRuntimeHooks.changed(all))
                throw new NoSuchFieldException("Transformed final density");
            caches = field(NoiseChunk.class, "cellCaches", List.class);
            actualPicker = field(Aquifer.NoiseBasedAquifer.class, "globalFluidPicker", Aquifer.FluidPicker.class);
            ownerPicker = field(NoiseChunk.class, "freeterraforged$fluidPicker", Aquifer.FluidPicker.class);
            second = field(binary, "argument2", DensityFunction.class);
            values = field(all, "values", double[].class);
        }

        private static Field field(Class<?> type, String name, Class<?> expected) throws ReflectiveOperationException {
            Field field = type.getDeclaredField(name);
            if (field.getType() != expected || !field.trySetAccessible()) throw new NoSuchFieldException(name);
            return field;
        }

        double[] density(NoiseChunk work, DensityFunction marker) throws IllegalAccessException {
            if (work.aquifer().getClass() != Aquifer.NoiseBasedAquifer.class) return null;
            Object picker = ownerPicker.get(work);
            if (picker == null || picker != actualPicker.get(work.aquifer())) return null;
            double[] result = null;
            for (Object cache : (List<?>) caches.get(work)) {
                if (cache.getClass() != all || !(cache instanceof DensityFunctions.MarkerOrMarked m)) continue;
                // NoiseChunk caches finalDensity + this work's structure marker. Never rely on list order.
                DensityFunction function = m.wrapped();
                if (function.getClass() != binary || second.get(function) != marker) continue;
                if (result != null) return null;
                result = (double[]) values.get(cache);
            }
            return result;
        }
    }

    Gate bind(NoiseChunk work, ChunkPos pos, DensityFunction marker, int size) {
        if (unsupported) return null;
        try {
            double[] density = access.density(work, marker);
            if (density != null && density.length == size) {
                int limit = ceiling(pos.getMinBlockX(), pos.getMinBlockZ(), sea, work::preliminarySurfaceLevel);
                return limit == Integer.MAX_VALUE ? null : new Gate(limit, density);
            }
        } catch (PredictionWorkDeferred | PredictionBiomeCache.LookupFailure | CancellationException deferred) {
            throw deferred;
        } catch (IllegalAccessException | RuntimeException | LinkageError unavailable) {
            // These optional neighbor queries can exceed a third-party sampler's available region.
        }
        unsupported = true;
        return null;
    }

    @FunctionalInterface interface Height { int at(int x, int z); }

    static int ceiling(int x, int z, int sea, Height heights) {
        // The 12 nearest-center candidates for any block lie in a 3x3 horizontal grid
        // across this chunk. Offsets 0..9 snap to 0,4,8 in preliminarySurfaceLevel.
        // Every early fluid status comes from the bounded picker. Randomized levels
        // are capped by a minimum that includes the center's preliminary height.
        int highest = sea;
        for (int dx = -16; dx <= 16; dx += 16) for (int dz = -16; dz <= 16; dz += 16) {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException();
            for (int u = 0; u <= 8; u += 4) for (int v = 0; v <= 8; v += 4) {
                int y = heights.at(x + dx + u, z + dz + v);
                if (y < -4096 || y > 4096) return Integer.MAX_VALUE;
                highest = Math.max(highest, y);
            }
        }
        // For unequal levels L and H and block bottom y >= H+5, pressure uses
        // (H-y-0.5)/2.5 <= -2.2. No barrier noise is consulted. Equal levels give
        // zero pressure. All participating similarities are positive or ignored.
        return highest + 5;
    }

    static final class Gate {
        private final int ceiling;
        private final double[] values;
        private int skipped;

        Gate(int ceiling, double[] values) {
            this.ceiling = ceiling;
            this.values = values;
        }

        boolean air(int bottom) {
            if (bottom < ceiling) return false;
            for (double value : values) if (!(value <= 0.0)) return false;
            skipped += values.length;
            return true;
        }
    }

    void complete(Gate gate) {
        chunks.increment();
        skipped.add(gate.skipped);
    }

    Map<String, Long> snapshot() {
        return Map.of("chunks", chunks.sum(), "skippedVoxels", skipped.sum(), "unsupported", unsupported ? 1L : 0L);
    }
}
