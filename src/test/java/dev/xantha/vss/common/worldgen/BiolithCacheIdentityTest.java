package dev.xantha.vss.common.worldgen;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BiolithCacheIdentityTest {
    private static JsonObject snapshot(boolean packed, String... suffix) {
        var root = JsonParser.parseString("""
                {"vss_biolith":{"replacementRequests":{"test:base":[{"biome":"test:b"},{"biome":"test:a"}]},
                "subBiomeRequests":{}}}
                """).getAsJsonObject();
        var context = root.getAsJsonObject("vss_biolith");
        var rows = new JsonArray();
        var ids = new java.util.ArrayList<>(List.of("test:base"));
        ids.addAll(List.of(suffix));
        for (var id : ids) {
            if (packed) {
                var row = new JsonArray(); row.add(id);
                for (int i = 0; i < 13; i++) row.add(id.equals("test:base") ? 0 : 30100);
                rows.add(row);
            } else {
                var row = new JsonObject(); row.addProperty("biome", id);
                var params = new JsonObject();
                for (var axis : List.of("temperature", "humidity", "continentalness", "erosion", "depth", "weirdness", "offset"))
                    params.addProperty(axis, id.equals("test:base") ? 0 : 3.01);
                row.add("parameters", params); rows.add(row);
            }
        }
        if (packed) context.add("quantized_entries", rows);
        else { var entries = new JsonObject(); entries.add("biomes", rows); context.add("entries", entries); }
        return root;
    }

    @Test void onlyProjectKnownSentinelsWithoutTouchingWireOrder() {
        for (boolean packed : List.of(true, false)) {
            var a = snapshot(packed, "test:a", "test:b");
            var b = snapshot(packed, "test:b", "test:a");
            var original = b.deepCopy();
            assertNotEquals(WorldgenJson.sha256(a), WorldgenJson.sha256(b));
            assertEquals(WorldgenJson.sha256(a), WorldgenJson.cacheSha256(b));
            assertEquals(original, b);
            assertNotEquals(WorldgenJson.cacheSha256(a), WorldgenJson.cacheSha256(snapshot(packed, "test:b", "test:b", "test:a")));
            var rules = b.getAsJsonObject("vss_biolith").getAsJsonObject("replacementRequests").getAsJsonArray("test:base");
            rules.add(rules.remove(0));
            assertNotEquals(WorldgenJson.cacheSha256(a), WorldgenJson.cacheSha256(b));
            var unknown = snapshot(packed, "test:z", "test:a");
            assertEquals(WorldgenJson.sha256(unknown), WorldgenJson.cacheSha256(unknown));
        }
    }

    @Test void ordinaryTiesAndNearSentinelsRemainOrdered() {
        var a = snapshot(false, "test:b", "test:a");
        var rows = a.getAsJsonObject("vss_biolith").getAsJsonObject("entries").getAsJsonArray("biomes");
        for (double offset : new double[]{0, 3.01001}) {
            for (var row : rows) row.getAsJsonObject().getAsJsonObject("parameters").addProperty("offset", offset);
            var hash = WorldgenJson.cacheSha256(a);
            rows.add(rows.remove(1));
            assertNotEquals(hash, WorldgenJson.cacheSha256(a));
        }
    }

    @Test void canonicalObjectKeysDoNotChangeArraySemantics() {
        var a = JsonParser.parseString("{\"y\":[1,2],\"x\":true}");
        assertEquals("{\"x\":true,\"y\":[1,2]}", new String(WorldgenJson.bytes(a), java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(WorldgenJson.sha256(a), WorldgenJson.cacheSha256(a));
    }
}
