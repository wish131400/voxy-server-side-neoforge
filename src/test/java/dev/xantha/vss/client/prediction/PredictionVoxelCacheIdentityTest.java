package dev.xantha.vss.client.prediction;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.xantha.vss.common.worldgen.WorldgenRegistryTags;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PredictionVoxelCacheIdentityTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    private static final String GENERATOR = "{\"settings\":{},\"biome_source\":{\"type\":\"minecraft:fixed\"}}";

    private static byte[] identity(String generator, long fingerprint, JsonObject registry, String suffix) {
        byte[] bytes = generator.getBytes(StandardCharsets.UTF_8);
        var profile = new DimensionProfile(null, 42L, -64, 384, "noise", "test", fingerprint, 0, bytes.length, bytes);
        try (var sampler = new ClientTerrainSampler(42, profile)) {
            PredictionBackendSelection.bind(sampler, JsonParser.parseString(generator).getAsJsonObject(),
                    WorldgenRegistryTags.cacheView(registry));
            if (!suffix.isEmpty()) sampler.bindPredictionBackend("test", sampler.predictionCacheNamespace() + suffix);
            return PredictionVoxelCache.identity(sampler);
        }
    }

    @Test void cacheProjectionDoesNotMutateTransportOrSortOtherArrays() {
        var a = JsonParser.parseString("""
                {"registry_tags":{"test:r":{"test:t":["test:b","test:a","test:a"]}},"steps":[2,1]}
                """).getAsJsonObject();
        var original = a.deepCopy();
        var b = WorldgenRegistryTags.cacheView(a);
        assertEquals(original, a);
        assertEquals(a.get("steps"), b.get("steps"));
        var members = b.getAsJsonObject("registry_tags").getAsJsonObject("test:r").getAsJsonArray("test:t");
        assertEquals(JsonParser.parseString("[\"test:a\",\"test:a\",\"test:b\"]"), members);
        var first = identity(GENERATOR, 1, a, "");
        assertArrayEquals(first, identity("{ \"biome_source\":{\"type\":\"minecraft:fixed\"},\"settings\":{} }", 2, b, ""));
        members.remove(0);
        assertFalse(Arrays.equals(first, identity(GENERATOR, 1, b, "")));
        assertEquals(original, a);
        members.add(5);
        assertSame(b, WorldgenRegistryTags.cacheView(b));
    }

    @Test void reTerraForgedRecordsAreFoundAgainByContent() {
        String world = "{\"vss_original_stages\":{},\"vss_freeterraforged_variant\":\"reterraforged\"," + GENERATOR.substring(1);
        var registries = new JsonObject();
        registries.add("registry_tags", new JsonObject());
        assertArrayEquals(identity(world, 1, registries, ""), identity(world, 2, registries, ""));
    }

    @Test void incompleteOrFallbackNamespacesRetainTransportFingerprint() {
        var legacy = new JsonObject();
        assertFalse(Arrays.equals(identity(GENERATOR, 1, legacy, ""), identity(GENERATOR, 2, legacy, "")));
        legacy.add("registry_tags", new JsonObject());
        String suffix = ":initialization-fallback";
        assertFalse(Arrays.equals(identity(GENERATOR, 1, legacy, suffix), identity(GENERATOR, 2, legacy, suffix)));
    }
}
