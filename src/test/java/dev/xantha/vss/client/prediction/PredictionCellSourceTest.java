package dev.xantha.vss.client.prediction;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PredictionCellSourceTest {
    private final JsonObject generator = JsonParser.parseString("""
            {"vss_surface_stage":true,"biome_source":{"type":"minecraft:fixed"},
             "settings":{"noise_router":{"final_density":"test:height",
             "depth":{"type":"freeterraforged:climate_depth"}}}}
            """).getAsJsonObject();
    private final JsonObject registries = JsonParser.parseString("""
            {"density_functions":{"test:height":{"type":"freeterraforged:cell","field":"height"}}}
            """).getAsJsonObject();

    @Test void onlyBoundCellSourceCanAdmitBothCodecs() {
        var original = generator.deepCopy();
        var inputs = registries.deepCopy();
        assertNotNull(PredictionWorldgenCapabilities.nativeTerrainRejection(generator, registries));
        assertTrue(PredictionCellSource.supportsRawTerrain(generator, registries));
        assertEquals(original, generator);
        assertEquals(inputs, registries);
        registries.getAsJsonObject("density_functions").getAsJsonObject("test:height")
                .addProperty("type", "freeterraforged:unknown");
        assertFalse(PredictionCellSource.supportsRawTerrain(generator, registries));
    }

    @Test void originalStageOrExplicitJavaSelectionWins() {
        for (String key : new String[]{"vss_force_java", "vss_original_stages"}) {
            generator.addProperty(key, true);
            assertFalse(PredictionCellSource.supportsRawTerrain(generator, registries));
            generator.remove(key);
        }
        registries.addProperty("vss_force_java", true);
        assertFalse(PredictionCellSource.supportsRawTerrain(generator, registries));
        registries.remove("vss_force_java");
        generator.addProperty("vss_freeterraforged_variant","ultraterraforged");
        assertFalse(PredictionCellSource.supportsRawTerrain(generator, registries));
        generator.remove("vss_freeterraforged_variant");
        generator.remove("vss_surface_stage");
        assertFalse(PredictionCellSource.supportsRawTerrain(generator, registries));
    }
}
