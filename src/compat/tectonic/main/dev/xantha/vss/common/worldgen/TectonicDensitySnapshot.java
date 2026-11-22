package dev.xantha.vss.common.worldgen;

import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;

final class TectonicDensitySnapshot {
    private TectonicDensitySnapshot() { }

    private static final String PACKAGE = "dev.worldgen.tectonic.worldgen.densityfunction.";

    static boolean owns(DensityFunction function) {
        return function.getClass().getName().startsWith(PACKAGE);
    }

    static DensityFunction capture(DensityFunction function) {
        String name = function.getClass().getName();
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
                var shifted = DensityFunctions.shiftedNoise2d(shiftX, shiftZ, scale, noise.noiseData())
                        .mapAll(new DensityFunction.Visitor() {
                            public DensityFunction apply(DensityFunction value) { return value; }
                            public DensityFunction.NoiseHolder visitNoise(DensityFunction.NoiseHolder value) {
                                return value.noiseData() == noise.noiseData() && value.noise() == null ? noise : value;
                            }
                        });
                return DensityFunctions.add(DensityFunctions.mul(shifted, DensityFunctions.constant(multiplier)),
                        DensityFunctions.constant(offset));
            }
            return function;
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Cannot capture applied Tectonic density function " + name, failure);
        }
    }
}
