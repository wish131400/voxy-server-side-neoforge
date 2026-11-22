package dev.xantha.vss.common.worldgen;

import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;

/** Captures the applied graph rather than a modifier's replay/source codec. */
public final class DensityFunctionSnapshot {
    private static final DensityFunction.Visitor UNWRAP = function -> {
        while (function instanceof DensityFunctions.HolderHolder holder) {
            function = holder.function().value();
        }
        return TectonicDensitySnapshot.capture(normalizeUnvisitedChildren(function));
    };

    private DensityFunctionSnapshot() { }

    private record RecordInputs(java.lang.reflect.Method[] accessors,
                                java.lang.reflect.Constructor<?> constructor) { }

    private static final ClassValue<RecordInputs> RECORD_INPUTS = new ClassValue<>() {
        protected RecordInputs computeValue(Class<?> type) {
            if (!type.isRecord() || !type.getName().startsWith(DensityFunctions.class.getName() + "$")) return null;
            try {
                var components = type.getRecordComponents();
                var parameters = new Class<?>[components.length];
                var accessors = new java.lang.reflect.Method[components.length];
                for (int i = 0; i < components.length; i++) {
                    parameters[i] = components[i].getType();
                    accessors[i] = components[i].getAccessor();
                    accessors[i].setAccessible(true);
                }
                var constructor = type.getDeclaredConstructor(parameters);
                constructor.setAccessible(true);
                return new RecordInputs(accessors, constructor);
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Cannot inspect density snapshot inputs: " + type.getName(), failure);
            }
        }
    };

    private static DensityFunction normalizeUnvisitedChildren(DensityFunction function) {
        // Catch direct children of vanilla records as well as holder-wrapped
        // inputs. ConfigNoise's smoother branch can bypass the visitor entirely.
        // Rebuild only when such a child changed; retain other fields and bounds.
        var inputs = RECORD_INPUTS.get(function.getClass());
        if (inputs == null) return function;
        try {
            Object[] values = new Object[inputs.accessors().length];
            boolean changed = false;
            for (int i = 0; i < values.length; i++) {
                values[i] = inputs.accessors()[i].invoke(function);
                if (values[i] instanceof DensityFunction child && TectonicDensitySnapshot.owns(child)) {
                    DensityFunction replacement = TectonicDensitySnapshot.capture(child);
                    changed |= replacement != child;
                    values[i] = replacement;
                }
            }
            return changed ? (DensityFunction) inputs.constructor().newInstance(values) : function;
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Cannot normalize density snapshot inputs", failure);
        }
    }

    public static DensityFunction applied(DensityFunction function) {
        // mapAll visits the effective graph of Lithostitched's merged functions.
        // HolderHolder.mapAll creates direct holders, which must be unwrapped
        // before a nested DIRECT_CODEC attempts to call HolderHolder.codec().
        return UNWRAP.apply(function.mapAll(UNWRAP));
    }

    public static NoiseGeneratorSettings applied(NoiseGeneratorSettings settings) {
        var r = settings.noiseRouter();
        // Visit router roots explicitly: an unwrapped ConfigNoise root can also
        // skip Visitor.apply. Keep all fifteen router channels and settings.
        var router = new NoiseRouter(applied(r.barrierNoise()), applied(r.fluidLevelFloodednessNoise()),
                applied(r.fluidLevelSpreadNoise()), applied(r.lavaNoise()), applied(r.temperature()),
                applied(r.vegetation()), applied(r.continents()), applied(r.erosion()), applied(r.depth()),
                applied(r.ridges()), applied(r.initialDensityWithoutJaggedness()), applied(r.finalDensity()),
                applied(r.veinToggle()), applied(r.veinRidged()), applied(r.veinGap()));
        return new NoiseGeneratorSettings(settings.noiseSettings(), settings.defaultBlock(),
                settings.defaultFluid(), router,
                settings.surfaceRule(), settings.spawnTarget(), settings.seaLevel(),
                settings.disableMobGeneration(), settings.aquifersEnabled(),
                settings.oreVeinsEnabled(), settings.useLegacyRandomSource());
    }
}
