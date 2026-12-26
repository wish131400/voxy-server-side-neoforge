package dev.xantha.vss.common.worldgen;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.xantha.vss.common.VSSLogger;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Supplier;
import net.minecraft.Util;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.CheckerboardColumnBiomeSource;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.TheEndBiomeSource;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.configurations.FeatureConfiguration;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.neoforged.neoforge.common.util.Lazy;

/**
 * The number a feature has within its generation step. The number seeds every placement of the feature, so a client that
 * numbers the same features differently plants all of them somewhere else. It follows from the order in which the server
 * lists its biomes and from its sorter, which mods replace. Wherever a client could arrive at another result, the server's
 * own travels.
 */
public final class WorldgenFeatureSteps {
    /** Generator snapshot: per generation step, the server's features by number. */
    public static final String FIELD = "vss_feature_steps";
    private static final int NAMES_IN_LOG = 20;
    private static final Field STEPS;
    /** Their codecs carry the biomes in the order the game sorts them in. */
    private static final Set<Class<?>> ORDERED_SOURCES = Set.of(MultiNoiseBiomeSource.class, TheEndBiomeSource.class,
            FixedBiomeSource.class, CheckerboardColumnBiomeSource.class);
    /** Generators whose order could not be sent. Their snapshot is built again for later players. */
    private static final Set<ChunkGenerator> REPORTED = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    static {
        try {
            STEPS = ChunkGenerator.class.getDeclaredField("featuresPerStep");
            STEPS.setAccessible(true);
        } catch (NoSuchFieldException changed) { throw new ExceptionInInitializerError(changed); }
    }

    private WorldgenFeatureSteps() { }

    /**
     * Either side: the numbering this generator places with, sorted on first use.
     * @throws IllegalStateException when the installed sorter cannot order the biomes' lists
     */
    @SuppressWarnings("unchecked")
    public static List<FeatureSorter.StepFeatureData> of(ChunkGenerator generator) {
        try {
            return ((Supplier<List<FeatureSorter.StepFeatureData>>) STEPS.get(generator)).get();
        } catch (IllegalAccessException impossible) { throw new AssertionError(impossible); }
    }

    /**
     * Server: records the numbering. Leaves root as it is when every client arrives at the same one from the biomes alone,
     * or when there is none to send.
     */
    public static void write(JsonObject root, ChunkGenerator generator, RegistryAccess access) {
        try {
            if (!plain(generator)) root.add(FIELD, names(generator, access));
        } catch (RuntimeException unordered) {
            if (REPORTED.add(generator))
                VSSLogger.warn("VSS cannot send this server's feature order; clients sort the features themselves", unordered);
        }
    }

    /** Nothing but the game itself decided the order: no biome modifier, no mod in the way, and the game's sorter agrees. */
    private static boolean plain(ChunkGenerator generator) {
        var source = generator.getBiomeSource();
        if (generator.getClass() != NoiseBasedChunkGenerator.class || !ORDERED_SOURCES.contains(source.getClass())
                || WorldgenRuntimeHooks.changed(source.getClass()) || WorldgenRuntimeHooks.changed(FeatureSorter.class)) return false;
        for (var biome : source.possibleBiomes()) if (AppliedBiomeCodec.changesGeneration(biome.value())) return false;
        var steps = of(generator);
        var sorted = FeatureSorter.buildFeaturesPerStep(List.copyOf(source.possibleBiomes()),
                biome -> generator.getBiomeGenerationSettings(biome).features(), true);
        if (steps.size() != sorted.size()) return false;
        for (int step = 0; step < steps.size(); step++) {
            var used = steps.get(step).features();
            var own = sorted.get(step).features();
            if (used.size() != own.size()) return false;
            for (int number = 0; number < used.size(); number++) if (used.get(number) != own.get(number)) return false;
        }
        return true;
    }

    private static JsonArray names(ChunkGenerator generator, RegistryAccess access) {
        var steps = of(generator);
        var placed = access.registryOrThrow(Registries.PLACED_FEATURE);
        var result = new JsonArray();
        for (int step = 0; step < steps.size(); step++) {
            var names = new JsonArray();
            for (var feature : steps.get(step).features()) {
                var id = placed.getKey(feature);
                names.add(id != null ? id.toString() : inlineName(generator, step, feature, names.size()));
            }
            result.add(names);
        }
        return result;
    }

    /**
     * Client: gives a rebuilt generator the server's numbering. The biomes in access must be the snapshot's.
     * A numbering that does not fit them leaves the generator to sort for itself, as without the field.
     * @return the identity of the numbering now in use, for records that contain plants; null when the generator sorts for itself
     */
    public static String restore(JsonObject root, ChunkGenerator generator, RegistryAccess access) {
        if (!root.has(FIELD)) return null;
        Numbering numbering;
        try {
            numbering = read(root.get(FIELD), generator.getBiomeSource(), access);
        } catch (RuntimeException unusable) {
            VSSLogger.warn("VSS cannot use the server's feature order; this client sorts the features itself,"
                    + " so distant plants can differ from the server's: " + unusable);
            return null;
        }
        var unknown = numbering.unknown();
        var missing = new ArrayList<String>();
        if (numbering.unnumbered() > 0)
            missing.add("no number for " + numbering.unnumbered() + " unnamed features of its biomes; distant terrain cannot place them as the server does");
        if (!unknown.isEmpty()) {
            int more = unknown.size() - NAMES_IN_LOG;
            missing.add("no entry for " + unknown.size() + " features this server numbers; distant terrain shows none of them: "
                    + String.join(", ", unknown.subList(0, Math.min(unknown.size(), NAMES_IN_LOG))) + (more > 0 ? " and " + more + " more" : ""));
        }
        if (!missing.isEmpty()) VSSLogger.info("VSS has " + String.join(". VSS has ", missing));
        var steps = numbering.steps();
        try {
            // ChunkGenerator.refreshFeaturesPerStep expects a Lazy.
            STEPS.set(generator, Lazy.of(() -> steps));
        } catch (IllegalAccessException impossible) { throw new AssertionError(impossible); }
        return WorldgenJson.sha256(root.get(FIELD));
    }

    /** Client: what restore will return for a generator with these biomes, before that generator exists. */
    public static String identity(JsonObject root, BiomeSource source, RegistryAccess access) {
        if (!root.has(FIELD)) return null;
        try {
            read(root.get(FIELD), source, access);
            return WorldgenJson.sha256(root.get(FIELD));
        } catch (RuntimeException reportedByRestore) { return null; }
    }

    /**
     * What a client makes of the names a server sent.
     * @param unknown the names that have no feature here
     * @param unnumbered how many unnamed features these biomes list for which there is no number
     */
    private record Numbering(List<FeatureSorter.StepFeatureData> steps, List<String> unknown, int unnumbered) { }

    /** @throws RuntimeException when the text is damaged or a registered feature of these biomes would be left without a number */
    private static Numbering read(JsonElement sent, BiomeSource source, RegistryAccess access) {
        var placed = access.registryOrThrow(Registries.PLACED_FEATURE);
        var biomes = access.registryOrThrow(Registries.BIOME);
        var steps = new ArrayList<FeatureSorter.StepFeatureData>();
        var unknown = new ArrayList<String>();
        for (var names : sent.getAsJsonArray()) {
            var features = new ArrayList<PlacedFeature>();
            for (var name : names.getAsJsonArray()) {
                var feature = resolve(name.getAsString(), steps.size(), placed, biomes);
                if (feature == null) {
                    // Keeps the number taken. No biome holds this feature, so nothing is planted for it.
                    feature = new PlacedFeature(Holder.direct(new ConfiguredFeature<>(Feature.NO_OP, FeatureConfiguration.NONE)), List.of());
                    unknown.add(name.getAsString());
                }
                features.add(feature);
            }
            steps.add(new FeatureSorter.StepFeatureData(List.copyOf(features), Util.createIndexIdentityLookup(features)));
        }
        int unnumbered = 0;
        for (var biome : source.possibleBiomes()) {
            var lists = biome.value().getGenerationSettings().features();
            for (int step = 0; step < lists.size(); step++) for (var feature : lists.get(step)) {
                if (step < steps.size() && steps.get(step).indexMapping().applyAsInt(feature.value()) >= 0) continue;
                // One feature written into several biomes is a separate copy in each here; only the first has the number.
                if (feature.unwrapKey().isEmpty()) { unnumbered++; continue; }
                throw new IllegalArgumentException("no number for " + feature.getRegisteredName() + " of "
                        + biome.getRegisteredName() + " in generation step " + step);
            }
        }
        return new Numbering(List.copyOf(steps), List.copyOf(unknown), unnumbered);
    }

    /** A feature written directly into a biome has no id: name it by its first place, or by its number when no biome lists it. */
    private static String inlineName(ChunkGenerator generator, int step, PlacedFeature feature, int number) {
        for (var biome : generator.getBiomeSource().possibleBiomes()) {
            var lists = generator.getBiomeGenerationSettings(biome).features();
            if (biome.unwrapKey().isEmpty() || step >= lists.size()) continue;
            var list = lists.get(step);
            for (int slot = 0; slot < list.size(); slot++)
                if (list.get(slot).value() == feature) return biome.getRegisteredName() + '#' + slot;
        }
        return "unnamed#" + number;
    }

    private static PlacedFeature resolve(String name, int step, Registry<PlacedFeature> placed, Registry<Biome> biomes) {
        int mark = name.indexOf('#');
        if (mark < 0) return placed.get(ResourceLocation.tryParse(name));
        var biome = biomes.get(ResourceLocation.tryParse(name.substring(0, mark)));
        if (biome == null || step >= biome.getGenerationSettings().features().size()) return null;
        var list = biome.getGenerationSettings().features().get(step);
        int slot = Integer.parseInt(name.substring(mark + 1));
        // AppliedBiomeCodec can leave such a feature out; its place then holds one that has a number of its own.
        return slot < list.size() && list.get(slot).unwrapKey().isEmpty() ? list.get(slot).value() : null;
    }
}
