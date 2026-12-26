package dev.xantha.vss.client.prediction;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/** A successful codec decode is required; approximate noise is never a compatibility adapter. */
final class PredictionWorldgenCapabilities {
    private static final java.util.Set<String> NATIVE_MOD_CODECS = java.util.Set.of(
            // Blueprint's biome source wrapper. The native backend only accepts
            // it when the server also shipped a `vss_blueprint` snapshot, so a
            // client that sees the wrapper without one still fails closed.
            "blueprint:modded",
            // Alex's Caves' simplex-noise surface condition. The native backend
            // ports the exact table and f32 arithmetic; without it every
            // dimension whose surface rules use it (including the overworld)
            // stays on the Java sampler.
            "alexscaves:ac_simplex",
            // Positional/config-dependent predicate is delegated to the installed mod.
            // Native initialization verifies that adapter before publishing its world.
            "alexscaves:ac_biome",
            // TerraBlender's namespace-dispatching surface rule and
            // Youkaishomecoming's four-corner noise condition. A live capture of
            // the overworld reported exactly these two as the last blockers.
            "terrablender:merged",
            // Implemented by the native surface plan, including positional RNG
            // and ordered references resolved from the registry snapshot.
            "biomeswevegone:state_provider", "biomeswevegone:between_repeating_noise_range",
            "biomeswevegone:bands", "lithostitched:reference",
            "youkaishomecoming:noise",
            "tectonic:invert",
            "lithostitched:axis", "lithostitched:ceil", "lithostitched:floor", "lithostitched:sin",
            "lithostitched:cos", "lithostitched:sqrt", "lithostitched:mix", "lithostitched:select",
            "lithostitched:shift", "lithostitched:fast_noise", "lithostitched:perlin",
            "lithostitched:simplex", "lithostitched:cellular",
            "reterraforged:noise", "reterraforged:clamp_to_nearest_unit", "reterraforged:linear_spline",
            "reterraforged:constant", "reterraforged:perlin", "reterraforged:perlin2",
            "reterraforged:simplex", "reterraforged:simplex2", "reterraforged:white",
            "reterraforged:shift", "reterraforged:frequency", "reterraforged:add", "reterraforged:multiply",
            "reterraforged:min", "reterraforged:max", "reterraforged:abs", "reterraforged:invert",
            "reterraforged:power", "reterraforged:clamp", "reterraforged:map", "reterraforged:alpha",
            "reterraforged:threshold");
    static String rejection(JsonObject generator) {
        var plan = dev.xantha.vss.common.worldgen.TerrainPredictionPlan.read(generator);
        if (plan.kind() == dev.xantha.vss.common.worldgen.TerrainPredictionPlan.Kind.UNAVAILABLE) return plan.reason();
        if (plan.kind() != dev.xantha.vss.common.worldgen.TerrainPredictionPlan.Kind.NOISE_GRAPH)
            return "terrain requires " + plan.kind() + " executor";
        if (generator.has("vss_unsupported_reason")) return generator.get("vss_unsupported_reason").getAsString();
        if (!generator.has("settings") || !generator.has("biome_source")) return "missing noise settings/biome source";
        if (generator.get("biome_source").isJsonObject()
                && generator.getAsJsonObject("biome_source").has("type")
                && "blueprint:modded".equals(generator.getAsJsonObject("biome_source").get("type").getAsString())
                && !generator.has("vss_blueprint")) return "missing Blueprint biome slice snapshot";
        return null;
    }

    /** {@link #rejection(JsonObject)}, and what only the registries of the snapshot tell about this level. */
    static String rejection(JsonObject generator, JsonObject registries, boolean overworld) {
        String reason = rejection(generator);
        return reason != null || !overworld ? reason : rtfHydrologyRejection(generator, registries);
    }

    /**
     * FLAT is the mode whose rivers are part of the generator a client rebuilds. In REALISTIC a running world decides them
     * landmass by landmass, and a client drawing its terrain without them would show land where there is water.
     */
    private static String rtfHydrologyRejection(JsonObject generator, JsonObject registries) {
        if (!generator.has("vss_freeterraforged_variant") || !dev.xantha.vss.common.worldgen.FreeTerraForgedVariant.LEGACY.namespace
                .equals(generator.get("vss_freeterraforged_variant").getAsString())) return null;
        JsonElement value = registries;
        for (String key : new String[]{"custom_registries", LegacyRtfRuntime.PRESETS.location().toString(),
                LegacyRtfRuntime.PRESET.location().toString(), "rivers", "hydrologyMode"}) {
            if (value == null || !value.isJsonObject()) return null;
            value = value.getAsJsonObject().get(key);
        }
        if (value == null || !value.isJsonPrimitive() || value.getAsString().equals("FLAT")) return null;
        return "ReTerraForged's hydrologyMode " + value.getAsString() + " is not supported yet, only FLAT is";
    }

    static boolean nativeSafe(JsonElement element) {
        return nativeRejection(element, "worldgen") == null;
    }

    /** Decoration codecs run in Java and are not dependencies of the Rust terrain graph. */
    static String nativeTerrainRejection(JsonObject generator, JsonObject registries) {
        return nativeTerrainRejection(generator, registries, false);
    }

    static boolean cellTerrainSupported(JsonObject generator, JsonObject registries) {
        return nativeTerrainRejection(generator, registries, true) == null;
    }

    private static String nativeTerrainRejection(JsonObject generator, JsonObject registries, boolean cells) {
        if (generator.has("vss_freeterraforged_variant")
                && "ultraterraforged".equals(generator.get("vss_freeterraforged_variant").getAsString()))
            return "UltraTerraForged requires its original Java terrain and tile filters";
        generator = RustBiomeSourceProjection.generator(generator);
        var plan = dev.xantha.vss.common.worldgen.TerrainPredictionPlan.read(generator);
        if (!plan.nativeCompatible()) return "terrain plan requires its original Java/source evaluator: " + plan.backend();
        if (generator.has("vss_force_java") && generator.get("vss_force_java").getAsBoolean()) return "generator.vss_force_java";
        String reason = nativeRejection(terrainInputs(generator), "generator", cells);
        if (reason != null) return reason;
        if (registries.has("vss_force_java") && registries.get("vss_force_java").getAsBoolean()) {
            return "registries.vss_force_java";
        }
        return nativeRejection(terrainDocument(generator, registries), "terrain", cells);
    }

    /** Only terrain dependencies participate in terrain codec compatibility checks. */
    static JsonObject terrainDocument(JsonObject generator, JsonObject registries) {
        JsonObject root = new JsonObject();
        terrainInputs(generator).entrySet().forEach(entry -> root.add(entry.getKey(), entry.getValue()));
        for (String name : new String[]{"noises", "biomes"})
            if (registries.has(name)) root.add(name, registries.get(name).deepCopy());
        JsonObject densities = new JsonObject();
        if (registries.has("density_functions")) {
            var definitions = registries.getAsJsonObject("density_functions");
            collectDensityDependencies(terrainInputs(generator), definitions, densities);
        }
        root.add("density_functions", densities);
        if (root.has("biomes")) for (JsonElement value : root.getAsJsonObject("biomes").asMap().values()) {
            if (!value.isJsonObject()) continue;
            // Entities, features and carvers are decoration. They carry `type`
            // fields naming other mods' content (for example
            // alexscaves:tripodfish under spawners) and never participate in
            // the terrain density graph, so leaving them in makes the native
            // sampler reject dimensions whose terrain is entirely vanilla.
            value.getAsJsonObject().remove("features");
            value.getAsJsonObject().remove("carvers");
            value.getAsJsonObject().remove("spawners");
            // Biome `effects` carry particle/sound/sky identifiers; a live run
            // showed `alexscaves:sugar_flake` under effects.particle rejecting
            // twelve dimensions. They are pure client presentation and never
            // reach the terrain graph.
            value.getAsJsonObject().remove("effects");
        }
        return root;
    }

    private static JsonObject terrainInputs(JsonObject generator) {
        var result = new JsonObject();
        if (generator.has("biome_source")) result.add("biome_source", generator.get("biome_source"));
        if (generator.has("settings")) {
            var settings = generator.getAsJsonObject("settings").deepCopy();
            settings.remove("surface_rule");
            settings.remove("material_rule");
            result.add("settings", settings);
        }
        return result;
    }

    private static void collectDensityDependencies(JsonElement value, JsonObject definitions, JsonObject result) {
        var pending = new java.util.ArrayDeque<JsonElement>();
        pending.add(value);
        while (!pending.isEmpty()) {
            var element = pending.removeLast();
            if (element.isJsonArray()) element.getAsJsonArray().forEach(pending::add);
            else if (element.isJsonObject()) element.getAsJsonObject().asMap().values().forEach(pending::add);
            else if (element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()) {
                String key = element.getAsString();
                if (definitions.has(key) && !result.has(key)) {
                    result.add(key, definitions.get(key)); pending.add(definitions.get(key));
                }
            }
        }
    }

    private static String nativeRejection(JsonElement element, String path) {
        return nativeRejection(element, path, false);
    }

    private static String nativeRejection(JsonElement element, String path, boolean cells) {
        if (element == null || element.isJsonNull()) return null;
        if (element.isJsonArray()) {
            int index = 0;
            for (JsonElement child : element.getAsJsonArray()) {
                String reason = nativeRejection(child, path + "[" + index++ + "]", cells);
                if (reason != null) return reason;
            }
        } else if (element.isJsonObject()) {
            if (element.getAsJsonObject().has("vss_force_java")
                    && element.getAsJsonObject().get("vss_force_java").getAsBoolean()) return path + ".vss_force_java";
            for (var entry : element.getAsJsonObject().entrySet()) {
                // VSS's own payload sections (vss_terrablender, vss_blueprint,
                // ...) are replayed by the native backends rather than by
                // worldgen codecs, so their bookkeeping fields must not be read
                // as codec type names. TerraBlender's section happens to carry
                // no `type` key, but Blueprint's provider dispatch does, and
                // scanning it would reject every wrapped dimension.
                if (entry.getKey().startsWith("vss_")) continue;
                if (entry.getKey().equals("type") && entry.getValue().isJsonPrimitive()) {
                    String type = entry.getValue().getAsString();
                    if (cells && (type.equals("freeterraforged:cell") || type.equals("freeterraforged:climate_depth"))) continue;
                    String supported = type.startsWith("freeterraforged:")
                            ? "reterraforged:" + type.substring("freeterraforged:".length()) : type;
                    if (type.contains(":") && !type.startsWith("minecraft:") && !NATIVE_MOD_CODECS.contains(supported)) return path + ".type=" + type;
                }
                String reason = nativeRejection(entry.getValue(), path + "." + entry.getKey(), cells);
                if (reason != null) return reason;
            }
        }
        return null;
    }

    private PredictionWorldgenCapabilities() { }
}
