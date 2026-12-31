package dev.xantha.vss.networking.server.session;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.common.worldgen.DensityFunctionReferences;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.Function;
import java.util.function.UnaryOperator;

/** Keep a runtime-only density wrapper from breaking unrelated dimension profiles. */
final class DensitySnapshotEntries {
    private DensitySnapshotEntries() {}

    static <T> JsonElement encode(T source, boolean applied, UnaryOperator<T> map, Function<T, JsonElement> codec) {
        if (!applied) return codec.apply(source);
        T mapped = map.apply(source);
        try {
            return codec.apply(mapped);
        } catch (ClassCastException incompatible) {
            // mapAll can compile a runtime wrapper that still advertises the source codec.
            if (mapped == source) throw incompatible;
            return codec.apply(source);
        }
    }

    static <T> void add(JsonObject entries, String id, T source, boolean applied, UnaryOperator<T> map,
                        Function<T, JsonElement> codec, DensityFunctionReferences references) {
        try {
            JsonElement value = encode(source, applied, map, codec);
            entries.add(id, applied ? references.compact(value) : value);
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException | LinkageError failure) {
            VSSLogger.warn("VSS omitted prediction density " + id + ": " + failure);
        }
    }

    // Run only on incomplete snapshots, after merging compact definitions and replaying cached sections.
    // A dangling holder anywhere in the shared registry prevents the client from freezing it.
    static void prune(JsonObject root, Set<String> missing) {
        JsonObject densities = root.getAsJsonObject("density_functions");
        boolean changed;
        do {
            changed = densities.entrySet().removeIf(entry -> {
                if (!dependsOn(entry.getValue(), missing)) return false;
                missing.add(entry.getKey());
                return true;
            });
        } while (changed);
        dropTagMembers(root, "minecraft:worldgen/density_function", missing);
        var settings = root.getAsJsonObject("custom_registries").getAsJsonObject("minecraft:worldgen/noise_settings");
        if (settings != null) {
            var removed = new java.util.HashSet<String>();
            settings.entrySet().removeIf(entry -> dependsOn(entry.getValue().getAsJsonObject().get("noise_router"), missing)
                    && removed.add(entry.getKey()));
            dropTagMembers(root, "minecraft:worldgen/noise_settings", removed);
        }
    }

    private static void dropTagMembers(JsonObject root, String registry, Set<String> missing) {
        var tags = root.getAsJsonObject("registry_tags").getAsJsonObject(registry);
        if (tags == null) return;
        // Section cache copies are shallow. Never edit shared tag arrays.
        tags = tags.deepCopy();
        root.getAsJsonObject("registry_tags").add(registry, tags);
        for (var tag : tags.entrySet()) {
            var members = tag.getValue().getAsJsonArray().iterator();
            while (members.hasNext()) if (missing.contains(members.next().getAsString())) members.remove();
        }
    }

    private static boolean dependsOn(JsonElement value, Set<String> missing) {
        if (value == null) return false;
        if (value.isJsonObject()) {
            for (var field : value.getAsJsonObject().entrySet()) {
                if (!field.getKey().equals("type") && !field.getKey().equals("noise")
                        && dependsOn(field.getValue(), missing)) return true;
            }
        } else if (value.isJsonArray()) {
            for (var item : value.getAsJsonArray()) if (dependsOn(item, missing)) return true;
        } else if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
            String id = value.getAsString();
            return missing.contains(id.indexOf(':') < 0 ? "minecraft:" + id : id);
        }
        return false;
    }
}
