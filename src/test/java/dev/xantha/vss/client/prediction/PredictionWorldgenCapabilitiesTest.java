package dev.xantha.vss.client.prediction;

import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PredictionWorldgenCapabilitiesTest {
    @Test void ultraUsesItsOriginalJavaFiltersEvenWhenItsRouterContainsOnlyVanillaCodecs() {
        var root = JsonParser.parseString("{\"settings\":{},\"biome_source\":{},\"vss_freeterraforged_variant\":\"ultraterraforged\"}").getAsJsonObject();
        assertTrue(PredictionWorldgenCapabilities.nativeTerrainRejection(root, new com.google.gson.JsonObject()).contains("UltraTerraForged"));
    }

    @Test void reTerraForgedIsPredictedWithFlatRiversOnlyAndNoOtherLevelOrVariantIsRefused() {
        var root = JsonParser.parseString("{\"settings\":{},\"biome_source\":{},\"vss_freeterraforged_variant\":\"reterraforged\"}").getAsJsonObject();
        String preset = "{\"custom_registries\":{\"%s:worldgen/preset\":{\"%s:preset\":{\"rivers\":{%s}}}}}";
        var realistic = JsonParser.parseString(preset.formatted("reterraforged", "reterraforged", "\"hydrologyMode\":\"REALISTIC\"")).getAsJsonObject();
        assertEquals("ReTerraForged's hydrologyMode REALISTIC is not supported yet, only FLAT is",
                PredictionWorldgenCapabilities.rejection(root, realistic, true));
        assertNull(PredictionWorldgenCapabilities.rejection(root, realistic, false), "the Nether has no rivers of ReTerraForged");
        for (String rivers : new String[]{"\"hydrologyMode\":\"FLAT\"", ""}) assertNull(PredictionWorldgenCapabilities.rejection(root,
                JsonParser.parseString(preset.formatted("reterraforged", "reterraforged", rivers)).getAsJsonObject(), true), rivers);
        assertNull(PredictionWorldgenCapabilities.rejection(root, new com.google.gson.JsonObject(), true));
        root.addProperty("vss_freeterraforged_variant", "freeterraforged");
        assertNull(PredictionWorldgenCapabilities.rejection(root, realistic, true));
        root.addProperty("vss_unsupported_reason", "region context");
        assertEquals("region context", PredictionWorldgenCapabilities.rejection(root, realistic, true));
    }

    @Test void sourceAndJavaOnlyPlansCannotAccidentallyUseTheRustGraph() {
        var root = JsonParser.parseString("{\"settings\":{},\"biome_source\":{\"type\":\"minecraft:fixed\"}}").getAsJsonObject();
        var plan = dev.xantha.vss.common.worldgen.TerrainPredictionPlan.noise("example:java_context", 1, false);
        root.add(dev.xantha.vss.common.worldgen.TerrainPredictionPlan.FIELD, plan.encode());
        assertNull(PredictionWorldgenCapabilities.rejection(root));
        assertTrue(PredictionWorldgenCapabilities.nativeTerrainRejection(root, new com.google.gson.JsonObject()).contains("original Java"));
        root.add(dev.xantha.vss.common.worldgen.TerrainPredictionPlan.FIELD,
                dev.xantha.vss.common.worldgen.TerrainPredictionPlan.unavailable("needs neighbor state").encode());
        assertEquals("needs neighbor state", PredictionWorldgenCapabilities.rejection(root));
    }

    @Test void blueprintCodecCannotSilentlyDiscardMissingRoutingSnapshot() {
        var generator = JsonParser.parseString("""
                {"settings":{},"biome_source":{"type":"blueprint:modded","original_biome_source":{}}}
                """).getAsJsonObject();
        assertEquals("missing Blueprint biome slice snapshot", PredictionWorldgenCapabilities.rejection(generator));
        generator.add("vss_blueprint", new com.google.gson.JsonObject());
        assertNull(PredictionWorldgenCapabilities.rejection(generator));
    }

    @Test void customDecorationDoesNotDisableNativeTerrainOrMutateJavaSnapshot() {
        var generator = JsonParser.parseString("""
                {"settings":{"noise_router":{"final_density":"example:height"}},"biome_source":{"type":"minecraft:multi_noise"}}
                """).getAsJsonObject();
        var registries = JsonParser.parseString("""
                {"configured_features":{"create:ore":{"type":"create:layered_ore"}},
                 "structures":{"example:building":{"type":"example:jigsaw"}},
                 "configured_carvers":{"example:cave":{"type":"example:carver"}},
                 "biomes":{"example:plain":{"features":[[{"type":"example:placement"}]],"carvers":{}}},
                 "density_functions":{"example:height":{"type":"minecraft:constant","argument":0}}}
                """).getAsJsonObject();
        String original = registries.toString();
        assertNull(PredictionWorldgenCapabilities.nativeTerrainRejection(generator, registries));
        assertEquals(original, registries.toString(), "Java must retain the full feature snapshot");
        registries.getAsJsonObject("density_functions").getAsJsonObject("example:height")
                .addProperty("type", "tectonic:config_noise");
        assertTrue(PredictionWorldgenCapabilities.nativeTerrainRejection(generator, registries)
                .contains("tectonic:config_noise"));
    }

    @Test void biomeCodecsAndExplicitJavaRequestsStillRejectNative() {
        var generator = JsonParser.parseString("""
                {"settings":{},"biome_source":{"type":"example:biome_source"}}
                """).getAsJsonObject();
        var registries = new com.google.gson.JsonObject();
        assertTrue(PredictionWorldgenCapabilities.nativeTerrainRejection(generator, registries).contains("biome_source"));
        generator.getAsJsonObject("biome_source").addProperty("type", "minecraft:fixed");
        generator.addProperty("vss_force_java", true);
        assertTrue(PredictionWorldgenCapabilities.nativeTerrainRejection(generator, registries).contains("vss_force_java"));
        generator.remove("vss_force_java");
        registries.addProperty("vss_force_java", true);
        assertNotNull(PredictionWorldgenCapabilities.nativeTerrainRejection(generator, registries));
    }

    @Test void unusedCustomDensityDoesNotDisableOtherDimensionsAndCyclesTerminate() {
        var generator = JsonParser.parseString("{\"settings\":{\"noise_router\":{\"final_density\":\"vss:a\"}},\"biome_source\":{\"type\":\"minecraft:fixed\"}}").getAsJsonObject();
        var registries = JsonParser.parseString("{\"density_functions\":{\"vss:a\":\"vss:b\",\"vss:b\":\"vss:a\",\"rtf:unused\":{\"type\":\"reterraforged:cell\"}}}").getAsJsonObject();
        assertNull(PredictionWorldgenCapabilities.nativeTerrainRejection(generator, registries));
        var root = PredictionWorldgenCapabilities.terrainDocument(generator, registries);
        assertEquals(2, root.getAsJsonObject("density_functions").size());
        generator.getAsJsonObject("settings").getAsJsonObject("noise_router").addProperty("final_density", "rtf:unused");
        assertTrue(PredictionWorldgenCapabilities.nativeTerrainRejection(generator, registries).contains("reterraforged:cell"));
    }

    @Test void knownLithostitchedCodecsAreNativeButUnknownExtensionsRemainExplicit() {
        for (String name : new String[]{"axis", "ceil", "floor", "sin", "cos", "sqrt", "mix", "select", "shift", "fast_noise"})
            assertTrue(PredictionWorldgenCapabilities.nativeSafe(JsonParser.parseString("{\"type\":\"lithostitched:" + name + "\"}")));
        assertFalse(PredictionWorldgenCapabilities.nativeSafe(JsonParser.parseString("{\"type\":\"lithostitched:future_noise\"}")));
    }

    @Test void freeTerraForgedNamespaceMigrationPreservesNativeBoundaries() {
        for (String namespace : new String[]{"reterraforged", "freeterraforged"}) {
            for (String name : new String[]{"noise", "perlin", "simplex2", "white", "shift", "map",
                    "clamp_to_nearest_unit", "linear_spline"}) {
                var node = new com.google.gson.JsonObject();
                node.addProperty("type", namespace + ":" + name);
                assertTrue(PredictionWorldgenCapabilities.nativeSafe(node));
            }
            for (String name : new String[]{"cell", "future_noise"}) {
                var node = new com.google.gson.JsonObject();
                node.addProperty("type", namespace + ":" + name);
                assertFalse(PredictionWorldgenCapabilities.nativeSafe(node));
            }
        }
    }

    @Test void dataPackIdentifiersDoNotDisableVanillaNoiseButCustomCodecsSelectJava() {
        assertTrue(PredictionWorldgenCapabilities.nativeSafe(JsonParser.parseString("""
                {"tectonic:mountains":{"type":"minecraft:add","argument1":"terralith:height","argument2":1}}
                """)));
        assertFalse(PredictionWorldgenCapabilities.nativeSafe(JsonParser.parseString("""
                {"density_functions":{"x":{"type":"tectonic:config_noise"}}}
                """)));
    }

    @Test void serverRuntimeDependencyAndMissingSnapshotCannotBecomeFallbackTerrain() {
        assertNotNull(PredictionWorldgenCapabilities.rejection(JsonParser.parseString("{}").getAsJsonObject()));
        assertEquals("region context", PredictionWorldgenCapabilities.rejection(JsonParser.parseString("""
                {"settings":{},"biome_source":{},"vss_unsupported_reason":"region context"}
                """).getAsJsonObject()));
    }

    @Test void biomeSpawnersDoNotDisableNativeTerrainButSurfaceRulesStillDo() {
        // Regression: a biome's spawn list names entities (for example
        // alexscaves:tripodfish). Entities never participate in the terrain
        // density graph, but they sit inside the same `type`-bearing JSON the
        // capability scan walks, so an unfiltered scan rejected every
        // dimension whose biomes listed a modded creature.
        var generator = JsonParser.parseString("""
                {"settings":{"noise_router":{"final_density":"example:height"}},
                 "biome_source":{"type":"minecraft:multi_noise"}}
                """).getAsJsonObject();
        var registries = JsonParser.parseString("""
                {"density_functions":{"example:height":{"type":"minecraft:constant","argument":0}},
                 "biomes":{"example:plain":{
                     "spawners":{"example:creatures":[{"type":"alexscaves:tripodfish"}]},
                     "features":[[{"type":"example:placement"}]],
                     "carvers":{}}}}
                """).getAsJsonObject();
        assertNull(PredictionWorldgenCapabilities.nativeTerrainRejection(generator, registries),
                "spawners carry entity ids and must not disable native terrain");

        // A surface rule does shape the surface, so an unknown codec there must
        // still force the Java sampler. `alexscaves:ac_simplex` used to serve as
        // this probe until the native backend implemented it, so this uses a
        // name deliberately absent from the whitelist.
        generator.getAsJsonObject("settings").add("surface_rule", JsonParser.parseString("""
                {"type":"minecraft:sequence",
                 "sequence":[{"type":"example:unknown_rule"}]}
                """));
        assertNull(PredictionWorldgenCapabilities.nativeTerrainRejection(generator, registries));
        assertTrue(PredictionExecutionPlan.resolve(generator, registries).javaSurface());
    }

    @Test void blueprintPayloadSectionIsNotReadAsCodecTypes() {
        // The vss_blueprint snapshot carries provider dispatch entries whose
        // `type` names Blueprint's own providers. Those are replayed by the
        // native backend rather than decoded as worldgen codecs, so scanning
        // them would reject every Blueprint-wrapped dimension. Regression for
        // exactly that: the section used to be walked like any other object.
        var generator = JsonParser.parseString("""
                {"settings":{"noise_router":{"final_density":"example:height"}},
                 "biome_source":{"type":"blueprint:modded",
                     "original_biome_source":{"type":"minecraft:multi_noise","biomes":[]}},
                 "vss_blueprint":{
                     "original_biome_source":{"type":"minecraft:multi_noise","biomes":[]},
                     "slices":[{"name":"test:slice","slice":{"weight":100,
                         "provider":{"type":"blueprint:overlay","overlays":[]}}}],
                     "size":8,"slices_seed":1,"slices_zoom_seed":2}}
                """).getAsJsonObject();
        var registries = JsonParser.parseString("""
                {"density_functions":{"example:height":{"type":"minecraft:constant","argument":0}}}
                """).getAsJsonObject();
        assertNull(PredictionWorldgenCapabilities.nativeTerrainRejection(generator, registries),
                "vss_ payload sections must not be scanned for codec types");
    }
    @Test void lithostitchedDelegateIsProjectedWithoutChangingJavaOrUnknownContracts() {
        var generator=JsonParser.parseString("""
                {"settings":{},"biome_source":{"type":"lithostitched:injector","delegate":
                  {"type":"lithostitched:injector","delegate":{"type":"minecraft:multi_noise","biomes":[]}}}}
                """).getAsJsonObject();
        String original=generator.toString();
        var projected=RustBiomeSourceProjection.generator(generator);
        assertEquals("minecraft:multi_noise",projected.getAsJsonObject("biome_source").get("type").getAsString());
        assertNull(PredictionWorldgenCapabilities.nativeTerrainRejection(generator,new com.google.gson.JsonObject()));
        assertEquals(original,generator.toString());
        generator.getAsJsonObject("biome_source").addProperty("unknown_injection",true);
        assertSame(generator,RustBiomeSourceProjection.generator(generator));
        assertNotNull(PredictionWorldgenCapabilities.nativeTerrainRejection(generator,new com.google.gson.JsonObject()));
    }
    @Test void malformedAndOverdeepLithostitchedWrappersRemainRejected() {
        for(String delegate:new String[]{"null","17","[]"}) {
            var generator=JsonParser.parseString("{\"settings\":{},\"biome_source\":{\"type\":\"lithostitched:injector\",\"delegate\":"+delegate+"}}").getAsJsonObject();
            assertSame(generator,RustBiomeSourceProjection.generator(generator));
            assertNotNull(PredictionWorldgenCapabilities.nativeTerrainRejection(generator,new com.google.gson.JsonObject()));
        }
        var generator=JsonParser.parseString("{\"settings\":{},\"biome_source\":{\"type\":\"minecraft:fixed\"}}").getAsJsonObject();
        for(int i=0;i<17;i++) {
            var wrapper=new com.google.gson.JsonObject();wrapper.addProperty("type","lithostitched:injector");
            wrapper.add("delegate",generator.get("biome_source"));generator.add("biome_source",wrapper);
        }
        assertSame(generator,RustBiomeSourceProjection.generator(generator));
        assertNotNull(PredictionWorldgenCapabilities.nativeTerrainRejection(generator,new com.google.gson.JsonObject()));
    }
}
