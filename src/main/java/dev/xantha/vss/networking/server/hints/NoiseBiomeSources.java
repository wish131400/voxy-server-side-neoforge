package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.common.VSSLogger;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;

/**
 * Recognizes a biome source that rests on Minecraft's climate noise. A mod can put a source of its own around the generator's, as
 * Lithostitched does at server start when any mod registers a biome injector. Such a source keeps the one it asks in a field, so
 * the fields are followed and no mod has to be known by name.
 */
final class NoiseBiomeSources {
    /** The instance fields of a biome source class, inherited ones included, that hold another biome source. */
    private static final ClassValue<List<Field>> INNER_SOURCES = new ClassValue<>() {
        @Override protected List<Field> computeValue(Class<?> type) { return innerSources(type); }
    };

    private NoiseBiomeSources() {}

    /** Whether the source is a MultiNoiseBiomeSource or holds one, at any depth. False for one that hides it in anything but a field. */
    static boolean recognizes(BiomeSource source) {
        return source instanceof MultiNoiseBiomeSource
                || reachesNoise(source, Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private static boolean reachesNoise(BiomeSource source, Set<BiomeSource> seen) {
        if (source instanceof MultiNoiseBiomeSource) return true;
        if (source == null || !seen.add(source)) return false;
        for (Field field : INNER_SOURCES.get(source.getClass())) {
            try {
                if (reachesNoise((BiomeSource) field.get(source), seen)) return true;
            } catch (IllegalAccessException impossible) {
                throw new IllegalStateException(field + " was made accessible", impossible);
            }
        }
        return false;
    }

    private static List<Field> innerSources(Class<?> type) {
        var found = new ArrayList<Field>();
        try {
            for (Class<?> owner = type; owner != BiomeSource.class; owner = owner.getSuperclass()) {
                for (Field field : owner.getDeclaredFields()) {
                    if (Modifier.isStatic(field.getModifiers()) || !BiomeSource.class.isAssignableFrom(field.getType())) continue;
                    field.setAccessible(true);
                    found.add(field);
                }
            }
        } catch (RuntimeException | LinkageError unreadable) {
            VSSLogger.warn("The fields of the biome source " + type.getName() + " cannot be read (" + unreadable
                    + "); terrain hints are not predicted in its world unless the readable ones lead to climate noise");
        }
        return List.copyOf(found);
    }
}
