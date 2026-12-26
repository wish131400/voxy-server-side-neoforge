package dev.xantha.vss.client.prediction;

import com.google.gson.JsonObject;
import java.util.function.Supplier;

/** Only the raw chunk filler consumes this graph. Climate, surface rules and features stay with the source. */
interface PredictionCellSource {
    <T> T bind(Supplier<T> create);

    static boolean supportsRawTerrain(JsonObject generator, JsonObject registries) {
        if (!generator.has("vss_surface_stage") || generator.has("vss_original_stages")
                || !generator.has("settings") || !generator.get("settings").isJsonObject()) return false;
        var settings = generator.getAsJsonObject("settings");
        // Aquifer decisions depend on erosion and depth, even with Java biomes.
        return settings.has("noise_router") && settings.get("noise_router").isJsonObject()
                && PredictionWorldgenCapabilities.cellTerrainSupported(generator, registries);
    }
}
