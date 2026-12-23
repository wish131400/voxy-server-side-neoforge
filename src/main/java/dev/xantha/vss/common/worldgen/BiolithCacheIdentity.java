package dev.xantha.vss.common.worldgen;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Cache-only projection. Never change the climate tree or the ordered replacement rules. */
final class BiolithCacheIdentity {
    private static final List<String> AXES = List.of("temperature", "humidity", "continentalness",
            "erosion", "depth", "weirdness", "offset");
    private static final BigDecimal OUT_OF_RANGE = new BigDecimal("3.01");
    private static final BigDecimal QUANTIZED = BigDecimal.valueOf(30100);

    static JsonObject project(JsonObject root) {
        if (!(root.get("vss_biolith") instanceof JsonObject snapshot)) return root;
        boolean packed = snapshot.has("quantized_entries");
        if (packed == snapshot.has("entries")) return root;
        JsonObject container = packed ? snapshot : snapshot.get("entries") instanceof JsonObject e ? e : null;
        String key = packed ? "quantized_entries" : "biomes";
        if (container == null || !(container.get(key) instanceof JsonArray rows) || rows.size() < 2) return root;

        // Biolith appends OUT_OF_RANGE entries for its extra possible biomes in set order.
        // Only the contiguous sentinel suffix is unordered; ordinary climate ties are significant.
        var suffix = new ArrayList<JsonElement>();
        int start = rows.size();
        while (start > 0 && sentinel(rows.get(start - 1), packed)) suffix.add(rows.get(--start));
        if (suffix.size() < 2 || start == 0) return root;
        Set<String> targets = new HashSet<>();
        for (String name : List.of("replacementRequests", "subBiomeRequests")) {
            if (!(snapshot.get(name) instanceof JsonObject requests)) return root;
            for (var request : requests.entrySet()) {
                if (!(request.getValue() instanceof JsonArray list)) return root;
                for (var item : list) {
                    if (!(item instanceof JsonObject choice) || !string(choice.get("biome"))) return root;
                    targets.add(choice.get("biome").getAsString());
                }
            }
        }
        targets.remove("biolith:vanilla");
        for (var row : suffix) if (!targets.contains(id(row, packed))) return root;
        java.util.Collections.reverse(suffix);
        suffix.sort(Comparator.comparing(row -> id(row, packed)));
        var sorted = new JsonArray(rows.size());
        for (int i = 0; i < start; i++) sorted.add(rows.get(i));
        suffix.forEach(sorted::add);
        var stable = replace(container, key, sorted);
        return replace(root, "vss_biolith", packed ? stable : replace(snapshot, "entries", stable));
    }

    private static JsonObject replace(JsonObject source, String key, JsonElement value) {
        var copy = new JsonObject();
        source.entrySet().forEach(e -> copy.add(e.getKey(), e.getValue()));
        copy.add(key, value);
        return copy;
    }

    private static boolean sentinel(JsonElement row, boolean packed) {
        if (packed) {
            if (!(row instanceof JsonArray a) || a.size() != 14 || !string(a.get(0))) return false;
            for (int i = 1; i < 14; i++) if (!equal(a.get(i), QUANTIZED)) return false;
        } else {
            if (!(row instanceof JsonObject o) || o.size() != 2 || !string(o.get("biome"))
                    || !(o.get("parameters") instanceof JsonObject p) || p.size() != AXES.size()) return false;
            for (String axis : AXES) if (!equal(p.get(axis), OUT_OF_RANGE)) return false;
        }
        return true;
    }

    private static String id(JsonElement row, boolean packed) {
        return (packed ? row.getAsJsonArray().get(0) : row.getAsJsonObject().get("biome")).getAsString();
    }

    private static boolean string(JsonElement e) {
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString();
    }

    private static boolean equal(JsonElement e, BigDecimal expected) {
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) return false;
        try { return e.getAsBigDecimal().compareTo(expected) == 0; }
        catch (NumberFormatException invalid) { return false; }
    }

    private BiolithCacheIdentity() { }
}
