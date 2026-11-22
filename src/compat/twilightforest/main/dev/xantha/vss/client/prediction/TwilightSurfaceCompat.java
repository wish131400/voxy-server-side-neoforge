package dev.xantha.vss.client.prediction;

final class TwilightSurfaceCompat {
    private TwilightSurfaceCompat() { }

    /** Twilight Forest's biome source; its written surface was measured against the seeded zoom below. */
    private static final String TWILIGHT_BIOME_SOURCE = "twilightforest:twilight_biomes";

    /** True for a generator whose surface was measured against vanilla's seeded biome zoom: Twilight Forest's source. */
    static boolean seededZoomSurface(com.google.gson.JsonObject generatorRoot) {
        if (generatorRoot == null || !(generatorRoot.get("biome_source") instanceof com.google.gson.JsonObject source)) return false;
        var type = source.get("type");
        return type != null && type.isJsonPrimitive() && type.getAsJsonPrimitive().isString()
                && TWILIGHT_BIOME_SOURCE.equals(type.getAsString());
    }
}
