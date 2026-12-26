package dev.xantha.vss.common.worldgen;

import com.mojang.serialization.Codec;
import dev.xantha.vss.common.VSSLogger;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;

/**
 * Biomes as the server plays them. The game's own codec writes a biome as its data pack defined it and leaves out what
 * biome modifiers added, removed or changed; a client without those features plants the wrong things. A biome that no
 * modifier changed is written exactly as before, and reading is unchanged.
 */
public final class AppliedBiomeCodec {
    public static final Codec<Biome> CODEC = Biome.DIRECT_CODEC.xmap(Function.identity(), AppliedBiomeCodec::applied);

    private AppliedBiomeCodec() { }

    /** Server: one line for all the entries the codec leaves out of these biomes. Nothing when it leaves out none. */
    public static void reportOmitted(Iterable<Biome> biomes) {
        int entries = 0, affected = 0;
        for (var biome : biomes) {
            var modified = biome.modifiableBiomeInfo().getModifiedBiomeInfo();
            if (modified == null) continue;
            int before = entries;
            for (var features : modified.generationSettings().features()) entries += omitted(features);
            for (var step : GenerationStep.Carving.values()) entries += omitted(modified.generationSettings().getCarvers(step));
            if (entries > before) affected++;
        }
        if (entries > 0) VSSLogger.warn("VSS cannot send " + entries + " worldgen entries that biome modifiers added without an id to "
                + affected + " biomes");
    }

    private static <T> int omitted(Iterable<Holder<T>> entries) {
        return list(entries).size() - encodable(entries).size();
    }

    /** The biome itself while no modifier has run; otherwise a detached biome in the modified state. Never changes its argument. */
    static Biome applied(Biome biome) {
        var info = biome.modifiableBiomeInfo();
        var modified = info.getModifiedBiomeInfo();
        if (modified == null) return biome;
        var climate = modified.climateSettings();
        return new Biome.BiomeBuilder()
                .hasPrecipitation(climate.hasPrecipitation())
                .temperature(climate.temperature())
                .temperatureAdjustment(climate.temperatureModifier())
                .downfall(climate.downfall())
                .specialEffects(modified.effects())
                // A copy would lose trailing empty steps and tag references, and with them the caches keyed by this text.
                .generationSettings(changesGeneration(biome) ? encodable(modified.generationSettings())
                        : info.getOriginalBiomeInfo().generationSettings())
                // Prediction never spawns anything, and modifiers add far more spawns than features.
                .mobSpawnSettings(info.getOriginalBiomeInfo().mobSpawnSettings())
                .build();
    }

    /** Either side: whether a modifier left the biome with other features or carvers than its data pack gave it, or another order. */
    static boolean changesGeneration(Biome biome) {
        var info = biome.modifiableBiomeInfo();
        if (info.getModifiedBiomeInfo() == null) return false;
        var before = info.getOriginalBiomeInfo().generationSettings();
        var after = info.getModifiedBiomeInfo().generationSettings();
        int steps = Math.max(before.features().size(), after.features().size());
        for (int step = 0; step < steps; step++)
            if (!entries(before, step).equals(entries(after, step))) return true;
        for (var step : GenerationStep.Carving.values())
            if (!list(before.getCarvers(step)).equals(list(after.getCarvers(step)))) return true;
        return false;
    }

    private static List<Holder<PlacedFeature>> entries(BiomeGenerationSettings settings, int step) {
        return step < settings.features().size() ? list(settings.features().get(step)) : List.of();
    }

    private static <T> List<Holder<T>> list(Iterable<Holder<T>> entries) {
        var all = new ArrayList<Holder<T>>();
        entries.forEach(all::add);
        return all;
    }

    private static BiomeGenerationSettings encodable(BiomeGenerationSettings settings) {
        var result = new BiomeGenerationSettings.PlainBuilder();
        for (int step = 0; step < settings.features().size(); step++)
            for (var feature : encodable(settings.features().get(step))) result.addFeature(step, feature);
        for (var step : GenerationStep.Carving.values())
            for (var carver : encodable(settings.getCarvers(step))) result.addCarver(step, carver);
        return result.build();
    }

    /**
     * The game's codec refuses a list that mixes entries with and without an id, and the client would lose the whole
     * biome. A modifier can add such an entry; it is left out where the list has others.
     */
    private static <T> List<Holder<T>> encodable(Iterable<Holder<T>> entries) {
        var all = list(entries);
        var named = all.stream().filter(entry -> entry.kind() == Holder.Kind.REFERENCE).toList();
        return named.isEmpty() ? all : named;
    }
}
