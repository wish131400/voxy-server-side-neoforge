package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.util.List;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class TerraBlenderRequiredRoutingTest {
    @BeforeAll static void bootstrap() { TerrainPredictionFixtures.bootstrap(); }
    @Test void requiredInvalidRegionRoutingCannotBecomePlainVanillaBiomes() {
        var source = new JsonObject(); source.addProperty("type", "minecraft:fixed"); source.addProperty("biome", "minecraft:plains");
        var generator = new JsonObject(); generator.add("biome_source", source); generator.add("vss_terrablender", new JsonObject());
        var profile = new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, "noise", "minecraft:overworld", 0);
        var registries = ClientWorldgenRegistries.decode(TerrainPredictionFixtures.emptyRegistries(), TerrainPredictionFixtures.access());
        assertThrows(RuntimeException.class, () -> ClientWorldgenProfileDecoder.decodeJavaSampler(
                profile, generator, registries, TerrainPredictionFixtures.access()));
    }
    @Test void possibleBiomesKeepTheOrderOfTheRegions() {
        var expected = List.of("minecraft:plains", "minecraft:desert", "minecraft:taiga", "minecraft:swamp", "minecraft:jungle",
                "minecraft:savanna", "minecraft:badlands", "minecraft:beach");
        var groups = new JsonArray();
        for (String biome : expected.subList(1, expected.size())) {
            var point = new JsonArray();
            for (int coordinate = 0; coordinate < 13; coordinate++) point.add(0);
            var points = new JsonArray(); points.add(point);
            var group = new JsonObject(); group.addProperty("biome", biome); group.add("points", points); groups.add(group);
        }
        var region = new JsonObject();
        region.addProperty("base", false); region.addProperty("weight", 1); region.addProperty("weighted", true); region.add("groups", groups);
        var regions = new JsonArray(); regions.add(region);
        var section = new JsonObject(); section.addProperty("region_size", 4); section.add("regions", regions);
        var access = TerrainPredictionFixtures.access();
        var source = TerraBlenderBackend.buildRoutingSource(section, TerrainPredictionFixtures.noise().getBiomeSource(), 42,
                ClientWorldgenRegistries.decode(TerrainPredictionFixtures.emptyRegistries(), access));
        assertEquals(expected, source.possibleBiomes().stream().map(net.minecraft.core.Holder::getRegisteredName).toList());
    }

    @Test void endRoutingCannotAttachToAnUnrelatedBiomeCodec() {
        var source = new JsonObject(); source.addProperty("type", "minecraft:fixed"); source.addProperty("biome", "minecraft:plains");
        var generator = new JsonObject(); generator.add("biome_source", source); generator.add("vss_terrablender_end", new JsonObject());
        var profile = new DimensionProfile(Level.OVERWORLD.location(), 42, -64, 384, "noise", "minecraft:overworld", 0);
        var registries = ClientWorldgenRegistries.decode(TerrainPredictionFixtures.emptyRegistries(), TerrainPredictionFixtures.access());
        var failure = assertThrows(IllegalArgumentException.class, () -> ClientWorldgenProfileDecoder.decodeJavaSampler(
                profile, generator, registries, TerrainPredictionFixtures.access()));
        assertTrue(failure.getMessage().contains("requires the End biome source"));
    }
}
