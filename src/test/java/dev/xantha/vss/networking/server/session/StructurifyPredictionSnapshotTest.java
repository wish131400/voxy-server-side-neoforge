package dev.xantha.vss.networking.server.session;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.neoforged.fml.ModList;
import org.junit.jupiter.api.Test;

class StructurifyPredictionSnapshotTest {
    @Test void absentModDoesNotPublishPolicyOrTouchOptionalClasses() {
        try (var list = mockStatic(ModList.class)) {
            ModList mods = mock(ModList.class);
            list.when(ModList::get).thenReturn(mods);
            when(mods.isLoaded("structurify")).thenReturn(false);
            assertNull(StructurifyPredictionSnapshot.capture());
            verify(mods).isLoaded("structurify");
            verifyNoMoreInteractions(mods);
        }
    }

    @Test void installedPolicyTracksLiveConfigWithoutMutatingIt() throws Exception {
        String owner = FakeOwner.class.getName(), serializer = FakeSerializer.class.getName();
        FakeOwner.config = new JsonObject();
        FakeOwner.config.addProperty("global_spacing_and_separation_modifier", 1.5);
        FakeOwner.config.addProperty("config_datetime", "first");
        var original = FakeOwner.config.deepCopy();
        var first = StructurifyPredictionSnapshot.captureFrom(owner, serializer);
        assertFalse(first.get("prediction_supported").getAsBoolean());
        assertEquals("structurify", first.get("provider").getAsString());
        assertEquals(original, FakeOwner.config);
        FakeOwner.config.addProperty("config_datetime", "later");
        assertEquals(first.get("config_sha256"), StructurifyPredictionSnapshot.captureFrom(owner, serializer).get("config_sha256"));
        FakeOwner.config.addProperty("global_spacing_and_separation_modifier", 2.0);
        assertNotEquals(first.get("config_sha256"), StructurifyPredictionSnapshot.captureFrom(owner, serializer).get("config_sha256"));
    }

    private static JsonObject spacingOnly() {
        return JsonParser.parseString("""
                {
                  "general": {},
                  "structures": [],
                  "structure_namespaces": [],
                  "structure_template_pools": [],
                  "structure_sets": [{"id":"minecraft:villages","spacing":48,"separation":8}]
                }
                """).getAsJsonObject();
    }

    private static JsonObject capture(JsonObject config) throws Exception {
        var previous = FakeOwner.config;
        try {
            FakeOwner.config = config;
            return StructurifyPredictionSnapshot.captureFrom(FakeOwner.class.getName(), FakeSerializer.class.getName());
        } finally {
            FakeOwner.config = previous;
        }
    }

    private static void assertUnsupported(JsonObject config) throws Exception {
        var policy = capture(config);
        assertFalse(policy.get("prediction_supported").getAsBoolean());
        assertEquals("Structurify runtime placement checks are not replayed", policy.get("reason").getAsString());
    }

    @Test void structureSetSpacingChangesOnlyTheFingerprint() throws Exception {
        var config = spacingOnly();
        var policy = capture(config);
        assertTrue(policy.get("prediction_supported").getAsBoolean());
        assertEquals("structurify", policy.get("provider").getAsString());
        assertFalse(policy.has("reason"));
        assertEquals(64, policy.get("config_sha256").getAsString().length());
        config.getAsJsonArray("structure_sets").get(0).getAsJsonObject().addProperty("spacing", 64);
        var changed = capture(config);
        assertTrue(changed.get("prediction_supported").getAsBoolean());
        assertNotEquals(policy.get("config_sha256"), changed.get("config_sha256"));
    }

    @Test void overlapChecksRequireRuntimeClaims() throws Exception {
        var config = spacingOnly();
        config.getAsJsonObject("general").addProperty("prevent_structure_overlap", true);
        assertUnsupported(config);
    }

    @Test void individualStructureRulesDisablePrediction() throws Exception {
        var config = spacingOnly();
        config.getAsJsonArray("structures").add(new JsonObject());
        assertUnsupported(config);
    }

    @Test void namespaceRulesDisablePrediction() throws Exception {
        var config = spacingOnly();
        config.getAsJsonArray("structure_namespaces").add(new JsonObject());
        assertUnsupported(config);
    }

    @Test void templatePoolOverridesDisablePredictionButAnOmittedListDoesNot() throws Exception {
        var config = spacingOnly();
        config.getAsJsonArray("structure_template_pools").add(new JsonObject());
        assertUnsupported(config);
        config.remove("structure_template_pools");
        assertTrue(capture(config).get("prediction_supported").getAsBoolean());
    }

    @Test void missingOrMalformedRulesDoNotEnablePrediction() throws Exception {
        for (String field : new String[]{"general", "structures", "structure_namespaces"}) {
            var config = spacingOnly();
            config.remove(field);
            assertUnsupported(config);
            config.addProperty(field, false);
            assertUnsupported(config);
        }
        var config = spacingOnly();
        config.getAsJsonObject("general").addProperty("prevent_structure_overlap", "false");
        assertUnsupported(config);
    }

    public static final class FakeOwner {
        static JsonObject config;
        public static JsonObject getConfig() { return config; }
    }
    public static final class FakeSerializer {
        public static JsonObject save(JsonObject config, boolean changesOnly) {
            if (changesOnly) return config;
            var full = config.deepCopy();
            for (String field : new String[]{"structures", "structure_namespaces", "structure_template_pools"}) {
                if (!full.has(field)) full.add(field, new com.google.gson.JsonArray());
                full.getAsJsonArray(field).add(new JsonObject());
            }
            return full;
        }
    }
}
