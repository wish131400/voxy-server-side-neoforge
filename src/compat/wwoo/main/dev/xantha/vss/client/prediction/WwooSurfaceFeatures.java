package dev.xantha.vss.client.prediction;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.placement.HeightmapPlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;

final class WwooSurfaceFeatures {
    private static final String WINDSWEPT_GRAVEL = "terrain/extended/base_windswept_gravelly_hills";

    private WwooSurfaceFeatures() { }

    static boolean gravelPreview(BiomeGenerationSettings settings) {
        return settings.features().stream().anyMatch(features -> features.stream().anyMatch(holder ->
                holder.unwrapKey().map(key -> key.location().getNamespace().equals("wythers")
                        && key.location().getPath().equals(WINDSWEPT_GRAVEL)).orElse(false)));
    }

    /** WWOO puts the windswept hills' surface edits in the strongholds decoration step. */
    static boolean windsweptTerrain(PlacedFeature feature, ResourceLocation id) {
        if (id == null || !id.getNamespace().equals("wythers")) return false;
        return switch (id.getPath()) {
            case "terrain/local/volcanic_basalt_cliffs",
                 "terrain/extended/volcanic_fallout",
                 WINDSWEPT_GRAVEL -> true;
            case "terrain/extended/volcanic_fallout_ore" -> feature.feature().value().feature() == Feature.ORE
                    && feature.placement().stream().anyMatch(HeightmapPlacement.class::isInstance);
            default -> false;
        };
    }
}
