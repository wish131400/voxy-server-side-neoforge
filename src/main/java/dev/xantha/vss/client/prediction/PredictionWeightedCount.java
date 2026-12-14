package dev.xantha.vss.client.prediction;

import java.lang.reflect.Modifier;
import java.util.function.Predicate;
import net.minecraft.util.random.SimpleWeightedRandomList;
import net.minecraft.util.random.WeightedEntry;
import net.minecraft.util.valueproviders.ConstantInt;
import net.minecraft.util.valueproviders.UniformInt;
import net.minecraft.util.valueproviders.WeightedListInt;

/** Audit the actual count providers once. An opaque child can execute mod callbacks even if its biome is absent. */
final class PredictionWeightedCount {
    private PredictionWeightedCount() { }

    static boolean known(Object provider, Predicate<Class<?>> pristine) throws ReflectiveOperationException {
        if (provider.getClass() != WeightedListInt.class || !pristine.test(WeightedListInt.class)
                || !pristine.test(SimpleWeightedRandomList.class) || !pristine.test(WeightedEntry.Wrapper.class)) return false;
        for (var field : WeightedListInt.class.getDeclaredFields()) {
            if (Modifier.isStatic(field.getModifiers()) || field.getType() != SimpleWeightedRandomList.class) continue;
            if (!field.trySetAccessible()) return false;
            var weights = (SimpleWeightedRandomList<?>) field.get(provider);
            if (weights.getClass() != SimpleWeightedRandomList.class || weights.unwrap().isEmpty()) return false;
            for (var entry : weights.unwrap()) {
                if (entry.getClass() != WeightedEntry.Wrapper.class) return false;
                Class<?> type = entry.data().getClass();
                if ((type != ConstantInt.class && type != UniformInt.class) || !pristine.test(type)) return false;
            }
            return true;
        }
        return false;
    }
}
