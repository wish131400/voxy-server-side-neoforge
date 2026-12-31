package dev.xantha.vss.networking.server.session;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import dev.xantha.vss.common.worldgen.DensityFunctionReferences;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CancellationException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DensitySnapshotEntriesTest {
    record Slice(int value) {}
    record Columns(Slice source) {}

    @Test void runtimeWrapperUsesItsOriginalCodecInput() {
        Object source = new Slice(42);
        var encoded = DensitySnapshotEntries.encode(source, true, v -> new Columns((Slice) v),
                v -> new JsonPrimitive(((Slice) v).value()));
        assertEquals(42, encoded.getAsInt());
    }

    @Test void appliedValuesStillTakePriorityAndDirectEncodingSkipsMapping() {
        assertEquals(7, DensitySnapshotEntries.encode(1, true, n -> 7, JsonPrimitive::new).getAsInt());
        assertEquals(1, DensitySnapshotEntries.encode(1, false, n -> fail(), JsonPrimitive::new).getAsInt());
    }

    @Test void cancellationIsNotAnOptionalEntryFailure() {
        assertThrows(CancellationException.class, () -> DensitySnapshotEntries.add(new JsonObject(), "test:id",
                1, true, n -> n, n -> { throw new CancellationException(); }, new DensityFunctionReferences()));
    }

    @Test void brokenEntriesDoNotPoisonSharedRegistries() {
        var root = JsonParser.parseString("""
                {
                  "density_functions": {
                    "test:parent": {"argument":"vss:prediction_density/abc"},
                    "vss:prediction_density/abc": {"nodes":["test:bad"]},
                    "test:safe": {"type":"test:bad","noise":"test:bad"}
                  },
                  "custom_registries": {"minecraft:worldgen/noise_settings": {
                    "test:world":{"noise_router":{"final_density":"test:parent"}},
                    "test:good":{"noise_router":{"final_density":"test:safe"}}
                  }},
                  "registry_tags": {"minecraft:worldgen/density_function":{"test:tag":["test:parent","test:safe"]}}
                }
                """).getAsJsonObject();
        var definitions = root.getAsJsonObject("density_functions");
        var refs = new DensityFunctionReferences();
        for (boolean applied : new boolean[]{true, false}) {
            DensitySnapshotEntries.add(definitions, "test:bad", 1, applied, n -> n + 1,
                    n -> { throw new ClassCastException(); }, refs);
            assertFalse(definitions.has("test:bad"));
        }
        DensitySnapshotEntries.add(definitions, "test:next", 1, true, n -> n, JsonPrimitive::new, refs);
        var tags = root.getAsJsonObject("registry_tags");
        var cached = tags.getAsJsonObject("minecraft:worldgen/density_function");
        DensitySnapshotEntries.prune(root, new HashSet<>(Set.of("test:bad")));
        assertEquals(Set.of("test:safe", "test:next"), definitions.keySet());
        assertEquals(2, cached.getAsJsonArray("test:tag").size());
        assertEquals(1, tags.getAsJsonObject("minecraft:worldgen/density_function").getAsJsonArray("test:tag").size());
        assertEquals(Set.of("test:good"), root.getAsJsonObject("custom_registries")
                .getAsJsonObject("minecraft:worldgen/noise_settings").keySet());
    }
}
