package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonElement;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.MapCodec;
import dev.xantha.vss.networking.server.session.WorldgenRegistrySnapshotTestBridge;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import dev.xantha.vss.testutil.VssLogLines;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.worldgen.Carvers;
import net.minecraft.data.worldgen.placement.VegetationPlacements;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.neoforged.neoforge.common.world.BiomeModifier;
import net.neoforged.neoforge.common.world.BiomeModifiers;
import net.neoforged.neoforge.common.world.ModifiableBiomeInfo;
import net.neoforged.neoforge.registries.holdersets.OrHolderSet;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** The biomes a client rebuilds from the snapshot are the ones the server plays once its biome modifiers have run. */
class ModifiedBiomeSnapshotTest {
    private static final GenerationStep.Decoration PLANTS = GenerationStep.Decoration.VEGETAL_DECORATION;

    @BeforeAll static void bootstrap() { TerrainPredictionFixtures.bootstrap(); }

    @Test void clientBiomesHaveTheServersModifiedState() throws Exception {
        var server = TerrainPredictionFixtures.loadServerAccess();
        var biomes = server.registryOrThrow(Registries.BIOME);
        var features = server.registryOrThrow(Registries.PLACED_FEATURE);
        var birch = features.getHolderOrThrow(VegetationPlacements.TREES_BIRCH);
        var taigaTrees = features.getHolderOrThrow(VegetationPlacements.TREES_TAIGA);
        var taiga = biomes.getHolderOrThrow(Biomes.TAIGA);
        var plains = biomes.getHolderOrThrow(Biomes.PLAINS);
        var carver = server.registryOrThrow(Registries.CONFIGURED_CARVER).getHolderOrThrow(Carvers.NETHER_CAVE);
        var modifiers = List.<BiomeModifier>of(
                new BiomeModifiers.AddFeaturesBiomeModifier(new OrHolderSet<>(List.of(HolderSet.direct(taiga), HolderSet.direct(plains))),
                        HolderSet.direct(birch), PLANTS),
                new BiomeModifiers.RemoveFeaturesBiomeModifier(HolderSet.direct(taiga), HolderSet.direct(taigaTrees), Set.of(PLANTS)),
                new BiomeModifiers.AddCarversBiomeModifier(HolderSet.direct(plains), HolderSet.direct(carver), GenerationStep.Carving.AIR),
                new Frost(plains));
        for (var biome : biomes.holders().toList())
            biome.value().modifiableBiomeInfo().applyBiomeModifiers(biome, modifiers, server);

        var client = ClientWorldgenRegistries.decode(WorldgenRegistrySnapshotTestBridge.encode(server),
                RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY), List.of())
                .access().registryOrThrow(Registries.BIOME);

        assertEquals(biomes.size(), client.size());
        for (var biome : biomes.holders().toList()) {
            var expected = biome.value();
            var actual = client.getOrThrow(biome.key());
            String name = biome.key().location().toString();
            assertEquals(featureNames(expected), featureNames(actual), name);
            assertEquals(carverNames(expected), carverNames(actual), name);
            assertEquals(expected.getModifiedClimateSettings(), actual.getModifiedClimateSettings(), name);
            assertEquals(json(expected.getModifiedSpecialEffects()), json(actual.getModifiedSpecialEffects()), name);
        }
        var taigaPlants = featureNames(client.getOrThrow(Biomes.TAIGA)).get(PLANTS.ordinal());
        assertEquals("minecraft:trees_birch", taigaPlants.getLast(), "an added feature comes last, as on the server");
        assertFalse(taigaPlants.contains("minecraft:trees_taiga"));
        assertTrue(client.getOrThrow(Biomes.PLAINS).coldEnoughToSnow(net.minecraft.core.BlockPos.ZERO));
    }

    /** Caches are keyed by this text, so a server without biome modifiers must keep sending the same one. */
    @Test void biomesNoModifierChangedAreSentAsBefore() throws Exception {
        var server = TerrainPredictionFixtures.loadServerAccess();
        var biomes = server.registryOrThrow(Registries.BIOME);
        var ops = server.createSerializationContext(JsonOps.INSTANCE);
        // Read back like the snapshot, which is written with sorted keys.
        var before = new com.google.gson.JsonObject();
        for (var biome : biomes.holders().toList())
            before.add(biome.getRegisteredName(), com.google.gson.JsonParser.parseString(
                    Biome.DIRECT_CODEC.encodeStart(ops, biome.value()).getOrThrow().toString()));
        for (var biome : biomes.holders().toList()) biome.value().modifiableBiomeInfo().applyBiomeModifiers(biome, List.of(), server);

        assertEquals(before, WorldgenRegistrySnapshotTestBridge.encode(server).getAsJsonObject("biomes"));
    }

    @Test void entriesWithoutAnIdAreReportedOnceForAllBiomes() throws Exception {
        var server = TerrainPredictionFixtures.loadServerAccess();
        var biomes = server.registryOrThrow(Registries.BIOME);
        var birch = server.registryOrThrow(Registries.PLACED_FEATURE).getHolderOrThrow(VegetationPlacements.TREES_BIRCH);
        var unnamed = Holder.direct(new net.minecraft.world.level.levelgen.placement.PlacedFeature(birch.value().feature(), List.of()));
        for (var key : List.of(Biomes.TAIGA, Biomes.PLAINS, Biomes.SWAMP)) {
            var biome = biomes.getHolderOrThrow(key);
            biome.value().modifiableBiomeInfo().applyBiomeModifiers(biome, List.<BiomeModifier>of(new BiomeModifiers.AddFeaturesBiomeModifier(
                    HolderSet.direct(biome), HolderSet.direct(unnamed), PLANTS)), server);
        }
        try (var log = new VssLogLines()) {
            WorldgenRegistrySnapshotTestBridge.encode(server);
            var lines = log.containing("without an id");
            assertEquals(1, lines.size(), lines.toString());
            assertTrue(lines.getFirst().contains("3 worldgen entries"), lines.getFirst());
        }
    }

    private record Frost(Holder<Biome> biome) implements BiomeModifier {
        @Override public void modify(Holder<Biome> target, Phase phase, ModifiableBiomeInfo.BiomeInfo.Builder builder) {
            if (phase != Phase.MODIFY || target != biome) return;
            builder.getClimateSettings().setTemperature(-.5F);
            builder.getClimateSettings().setDownfall(.9F);
            builder.getSpecialEffects().waterColor(0x123456);
        }
        @Override public MapCodec<? extends BiomeModifier> codec() { return MapCodec.unit(this); }
    }

    private static List<List<String>> featureNames(Biome biome) {
        var steps = new ArrayList<List<String>>();
        for (var step : biome.getGenerationSettings().features()) steps.add(step.stream().map(Holder::getRegisteredName).toList());
        // Empty steps at the end mean nothing and need not travel.
        while (!steps.isEmpty() && steps.getLast().isEmpty()) steps.removeLast();
        return steps;
    }

    private static List<String> carverNames(Biome biome) {
        var names = new ArrayList<String>();
        for (var step : GenerationStep.Carving.values())
            for (var carver : biome.getGenerationSettings().getCarvers(step)) names.add(step + " " + carver.getRegisteredName());
        return names;
    }

    private static JsonElement json(BiomeSpecialEffects effects) {
        return BiomeSpecialEffects.CODEC.encodeStart(JsonOps.INSTANCE, effects).getOrThrow();
    }
}
