package dev.xantha.vss.common.worldgen;

import net.minecraft.core.Holder;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;

final class TectonicDensitySnapshot {
    private TectonicDensitySnapshot() { }

    private static final String LEGACY_CONFIG = "dev.worldgen.tectonic.worldgen.ConfigDensityFunction";
    private static final String LEGACY_EROSION = "dev.worldgen.tectonic.worldgen.ErosionNoiseDensityFunction";
    private static final String PACKAGE = "dev.worldgen.tectonic.worldgen.densityfunction.";

    static boolean owns(DensityFunction function) {
        String name = function.getClass().getName();
        return name.startsWith(PACKAGE) || name.equals(LEGACY_CONFIG) || name.equals(LEGACY_EROSION);
    }

    static DensityFunction capture(DensityFunction function) {
        String name = function.getClass().getName();
        if (name.equals(LEGACY_CONFIG) || name.equals(LEGACY_EROSION)) return legacy(function);
        try {
            if (name.equals(PACKAGE + "ConfigConstant")) {
                return DensityFunctions.constant((double) function.getClass().getMethod("value").invoke(function));
            }
            if (name.equals(PACKAGE + "ConfigNoise")) {
                // 3.0.28 retains ConfigNoise when smootherScaling is enabled;
                // its mapAll does not call Visitor.apply for that branch.
                // Read the optional accessor instead of requiring a legacy constructor.
                var type = function.getClass();
                var noise = (DensityFunction.NoiseHolder) type.getMethod("noise").invoke(function);
                var shiftX = (DensityFunction) type.getMethod("shiftX").invoke(function);
                var shiftZ = (DensityFunction) type.getMethod("shiftZ").invoke(function);
                double scale = (double) type.getMethod("scale").invoke(function);
                double multiplier = (double) type.getMethod("multiplier").invoke(function);
                double offset = (double) type.getMethod("offset").invoke(function);
                boolean smootherScaling;
                try {
                    smootherScaling = (boolean) type.getMethod("smootherScaling").invoke(function);
                } catch (NoSuchMethodException legacyRelease) {
                    smootherScaling = false;
                }
                shiftX = DensityFunctionSnapshot.applied(shiftX);
                shiftZ = DensityFunctionSnapshot.applied(shiftZ);
                if (smootherScaling) {
                    // Tectonic: (coordinate + shift) * scale.
                    // Vanilla shiftedNoise: coordinate * scale + shift.
                    // Scale the shift too; omitting it changes the generated terrain.
                    shiftX = DensityFunctions.mul(shiftX, DensityFunctions.constant(scale));
                    shiftZ = DensityFunctions.mul(shiftZ, DensityFunctions.constant(scale));
                }
                var shifted = shifted(noise, shiftX, shiftZ, scale);
                return DensityFunctions.add(DensityFunctions.mul(shifted, DensityFunctions.constant(multiplier)),
                        DensityFunctions.constant(offset));
            }
            return function;
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Cannot capture applied Tectonic density function " + name, failure);
        }
    }

    // The legacy records read live server settings in compute(), even when their
    // codec only contains an option name. Freeze that choice for the wire graph.
    private static DensityFunction legacy(DensityFunction function) {
        Class<?> type = function.getClass();
        try {
            Class<?> handler = Class.forName("dev.worldgen.tectonic.config.ConfigHandler", false, type.getClassLoader());
            Object config = handler.getMethod("getConfig").invoke(null);
            if (config == null) return function;
            var getValue = config.getClass().getMethod("getValue", String.class);
            if (type.getName().equals(LEGACY_CONFIG)) {
                String option = (String) type.getMethod("option").invoke(function);
                double value = (double) getValue.invoke(config, option);
                if (!Double.isFinite(value)) return function;
                if ("terrain_scale".equals(option)) return DensityFunctions.constant(value);
                var selected = (Holder<?>) type.getMethod(value == 1.0 ? "trueArgument" : "falseArgument").invoke(function);
                DensityFunction branch = unvisited((DensityFunction) selected.value());
                return branch == null ? function : branch;
            }
            double scale = (double) getValue.invoke(config, "horizontal_mountain_scale");
            if (!Double.isFinite(scale)) return function;
            var noise = (DensityFunction.NoiseHolder) type.getMethod("noise").invoke(function);
            var x = unvisited((DensityFunction) type.getMethod("shiftX").invoke(function));
            var z = unvisited((DensityFunction) type.getMethod("shiftZ").invoke(function));
            if (x == null || z == null) return function;
            return shifted(noise, x, z, scale);
        } catch (ReflectiveOperationException | ClassCastException | LinkageError unsupported) {
            // Leave the original codec visible to the Java fallback on unknown contracts.
            return function;
        }
    }

    // Legacy mapAll seeds only the outer erosion noise. Its raw shift inputs
    // still evaluate to zero for unbound vanilla ShiftA/B. Serializing those
    // shifts normally would bind new noise and move mountain ranges.
    private static DensityFunction unvisited(DensityFunction input) {
        class RawVisitor implements DensityFunction.Visitor {
            DensityFunction.NoiseHolder pending;
            boolean unsupported;
            public DensityFunction.NoiseHolder visitNoise(DensityFunction.NoiseHolder value) {
                if (value.noise() == null) {
                    if (pending != null) unsupported = true;
                    pending = value;
                }
                return value;
            }
            public DensityFunction apply(DensityFunction value) {
                if (pending != null) {
                    var data = pending.noiseData();
                    pending = null;
                    if (value.equals(DensityFunctions.shiftA(data)) || value.equals(DensityFunctions.shiftB(data)))
                        return DensityFunctions.constant(0.0);
                    unsupported = true;
                }
                return value;
            }
        }
        var visitor = new RawVisitor();
        DensityFunction mapped = input.mapAll(visitor);
        return visitor.unsupported || visitor.pending != null ? null : DensityFunctionSnapshot.applied(mapped);
    }

    private static DensityFunction shifted(DensityFunction.NoiseHolder noise, DensityFunction shiftX,
                                           DensityFunction shiftZ, double scale) {
        return DensityFunctions.shiftedNoise2d(shiftX, shiftZ, scale, noise.noiseData())
                .mapAll(new DensityFunction.Visitor() {
                    public DensityFunction apply(DensityFunction value) { return value; }
                    public DensityFunction.NoiseHolder visitNoise(DensityFunction.NoiseHolder value) {
                        return value.noiseData() == noise.noiseData() && value.noise() == null ? noise : value;
                    }
                });
    }
}
