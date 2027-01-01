package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.serialization.Lifecycle;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.util.List;
import java.util.zip.ZipFile;
import com.google.gson.*;
import com.mojang.serialization.JsonOps;
import net.minecraft.core.Holder;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.junit.jupiter.api.Test;

class PredictionArboriaTest {
    private static JsonElement read(ZipFile zip, String path) throws Exception {
        try (var stream = zip.getInputStream(zip.getEntry("data/arboria/worldgen/" + path + ".json"))) {
            return JsonParser.parseString(new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        }
    }

    private static void inline(ZipFile zip, JsonElement node) throws Exception {
        if (node.isJsonArray()) {
            for (var child : node.getAsJsonArray()) inline(zip, child);
        } else if (node.isJsonObject()) {
            var obj = node.getAsJsonObject();
            // Pack format 15 wraps integer provider bounds in "value". The 1.21 codec reads them directly.
            if (obj.has("type") && obj.has("value") && obj.get("value").isJsonObject()
                    && obj.getAsJsonObject("value").has("min_inclusive")) {
                obj.remove("value").getAsJsonObject().entrySet().forEach(e -> obj.add(e.getKey(), e.getValue()));
            }
            var blocks = obj.get("blocks");
            if (blocks != null && blocks.isJsonPrimitive() && blocks.getAsString().startsWith("#arboria:")) {
                String tag = blocks.getAsString().substring(9);
                try (var stream = zip.getInputStream(zip.getEntry("data/arboria/tags/blocks/" + tag + ".json"))) {
                    obj.add("blocks", JsonParser.parseReader(new java.io.InputStreamReader(stream,
                            java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject().getAsJsonArray("values"));
                }
            }
            var ref = obj.get("feature");
            if (ref != null && ref.isJsonPrimitive() && ref.getAsString().startsWith("arboria:"))
                obj.add("feature", read(zip, "configured_feature/" + ref.getAsString().substring(8)));
            for (var entry : obj.entrySet()) inline(zip, entry.getValue());
        }
    }

    @Test void forestLayersProduceRepeatableDistantTrees() throws Exception {
        String file = System.getProperty("vss.arboriaPack");
        org.junit.jupiter.api.Assumptions.assumeTrue(file != null);
        TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
        var registry = new MappedRegistry<PlacedFeature>(Registries.PLACED_FEATURE, Lifecycle.stable());
        var settings = new BiomeGenerationSettings.PlainBuilder();
        var ops = net.minecraft.resources.RegistryOps.create(JsonOps.INSTANCE,
                net.minecraft.data.registries.VanillaRegistries.createLookup());
        try (var zip = new ZipFile(file)) {
            for (int i = 1; i <= 10; i++) {
                String name = "forest/trees/layer_" + i;
                var json = read(zip, "placed_feature/" + name);
                inline(zip, json);
                var feature = PlacedFeature.DIRECT_CODEC.parse(ops, json).getOrThrow();
                Registry.register(registry, ResourceLocation.parse("arboria:" + name), feature);
                settings.addFeature(GenerationStep.Decoration.VEGETAL_DECORATION, Holder.direct(feature));
            }
        }
        var access = new RegistryAccess.ImmutableRegistryAccess(List.of(registry.freeze()));
        var biome = Holder.direct(new Biome.BiomeBuilder().hasPrecipitation(true).temperature(.5f).downfall(.5f)
                .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(settings.build()).build());
        var source = new FixedBiomeSource(biome);
        var generator = new NoiseBasedChunkGenerator(source, TerrainPredictionFixtures.noise().generatorSettings());
        var catalog = new PredictionFarDecoration(new ClientTerrainSampler(42,
                new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, "noise", "overworld", 1)) {
            @Override NoiseBasedChunkGenerator generatorContext() { return generator; }
            @Override RegistryAccess decorationAccess() { return access; }
            @Override List<String> cacheBiomes() { return List.of("test:plain"); }
            @Override Holder<Biome> cacheBiomeHolder(int index) { return biome; }
            @Override Holder<Biome> noiseBiome(int x, int y, int z) { return PredictionBiomeCache.sample(source, null, x, y, z); }
        }, true, 8);

        catalog.initialize(() -> true);
        assertEquals(10, catalog.biomeRules.get(0).size());
        var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, 8, 0, 3);
        var soil = new PredictionVoxySource.Run(0, 64, Blocks.GRASS_BLOCK.defaultBlockState());
        var columns = new PredictionVoxySource.Column[64];
        java.util.Arrays.fill(columns, new PredictionVoxySource.Column(List.of(soil), "test:plain"));
        var bare = new PredictionVoxySource.Tile(key, 4096, 0, 512, 8, 64, columns, List.of(), 1024, false, 0);
        var session = catalog.session();
        try (var scope = session.enter(() -> true, c -> false, bare)) {
            session.usePreviewGround();
            var first = session.generate(4096, 0, 512, 16, true);
            assertTrue(first.anchors().stream().anyMatch(a -> a.model().woody()));
            assertEquals(first.anchors(), session.generate(4096, 0, 512, 16, true).anchors());
        }
    }
}
