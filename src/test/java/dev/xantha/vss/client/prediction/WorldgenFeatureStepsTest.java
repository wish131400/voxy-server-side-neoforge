package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import dev.xantha.vss.common.worldgen.WorldgenFeatureSteps;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTile;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.networking.server.session.WorldgenRegistrySnapshotTestBridge;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import dev.xantha.vss.testutil.VssLogLines;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.worldgen.features.TreeFeatures;
import net.minecraft.data.worldgen.placement.VegetationPlacements;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.CheckerboardColumnBiomeSource;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.placement.BiomeFilter;
import net.minecraft.world.level.levelgen.placement.InSquarePlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.neoforged.neoforge.common.world.BiomeModifier;
import net.neoforged.neoforge.common.world.BiomeModifiers;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A client numbers features as its server does, whatever order it lists the biomes in and whatever sorter it runs. */
class WorldgenFeatureStepsTest {
    private static final long SEED = 42;
    private static final int PLANTS = GenerationStep.Decoration.VEGETAL_DECORATION.ordinal();
    private static final List<ResourceKey<Biome>> SERVER_ORDER = List.of(Biomes.TAIGA, Biomes.PLAINS, Biomes.SWAMP, Biomes.JUNGLE, Biomes.DESERT);
    private static final List<ResourceKey<Biome>> CLIENT_ORDER = SERVER_ORDER.reversed();

    @BeforeAll static void bootstrap() { TerrainPredictionFixtures.bootstrap(); }

    @AfterEach void closeCaches() throws Exception { PredictionResources.awaitRetired(); PredictionCacheTestFiles.awaitBackgroundClose(); }

    /** One server's registries and generator, and what it sends. A biome modifier gives its desert one plant more. */
    private static final class Server {
        final RegistryAccess access = TerrainPredictionFixtures.loadServerAccess();
        NoiseBasedChunkGenerator generator = generator(access, source(access, SERVER_ORDER));

        Server() { this(true); }

        Server(boolean modified) { if (modified) add(Biomes.DESERT, List.of(feature(VegetationPlacements.BAMBOO))); }

        Holder<PlacedFeature> feature(ResourceKey<PlacedFeature> key) { return access.registryOrThrow(Registries.PLACED_FEATURE).getHolderOrThrow(key); }

        void add(ResourceKey<Biome> biome, List<Holder<PlacedFeature>> features) { add(biome, features, GenerationStep.Decoration.VEGETAL_DECORATION); }

        void add(ResourceKey<Biome> biome, List<Holder<PlacedFeature>> features, GenerationStep.Decoration step) {
            var target = access.registryOrThrow(Registries.BIOME).getHolderOrThrow(biome);
            target.value().modifiableBiomeInfo().applyBiomeModifiers(target, List.<BiomeModifier>of(new BiomeModifiers.AddFeaturesBiomeModifier(
                    HolderSet.direct(target), HolderSet.direct(features), step)), access);
        }

        JsonObject snapshot() throws Exception { return WorldgenRegistrySnapshotTestBridge.encodeGenerator(generator, access); }

        JsonObject registries() throws Exception { return WorldgenRegistrySnapshotTestBridge.encode(access); }

        /** As a mod's sorter would, which can number more than the biomes list. */
        void number(List<FeatureSorter.StepFeatureData> steps) throws Exception {
            var field = ChunkGenerator.class.getDeclaredField("featuresPerStep");
            field.setAccessible(true);
            field.set(generator, net.neoforged.neoforge.common.util.Lazy.of(() -> steps));
        }

        /** What the game itself syncs: the biomes without their features, and no feature registry. */
        RegistryAccess connection() {
            var biomes = new MappedRegistry<>(Registries.BIOME, com.mojang.serialization.Lifecycle.stable());
            var ops = access.createSerializationContext(com.mojang.serialization.JsonOps.INSTANCE);
            access.registryOrThrow(Registries.BIOME).holders().forEach(biome -> biomes.register(biome.key(), Biome.NETWORK_CODEC.parse(ops,
                    Biome.NETWORK_CODEC.encodeStart(ops, biome.value()).getOrThrow()).getOrThrow(), RegistrationInfo.BUILT_IN));
            return new RegistryAccess.ImmutableRegistryAccess(List.of(biomes.freeze()));
        }

        WorldgenProfileS2CPayload payload(JsonObject registries, Map<String, JsonObject> generators) {
            byte[] sent = registries.toString().getBytes(StandardCharsets.UTF_8);
            var dimensions = new ArrayList<DimensionProfile>();
            generators.forEach((dimension, generator) -> {
                byte[] data = generator.toString().getBytes(StandardCharsets.UTF_8);
                dimensions.add(new DimensionProfile(ResourceLocation.parse(dimension), SEED, -64, 384, "noise", "minecraft:overworld", 0L,
                        0, data.length, data));
            });
            return new WorldgenProfileS2CPayload(WorldgenProfileS2CPayload.FORMAT_VERSION, SEED, 1, 0, sent.length, sent, dimensions);
        }

        /** The dimensions a client can predict after this login. */
        Map<String, ClientTerrainSampler> join(JsonObject registries, Map<String, JsonObject> generators) throws Exception {
            var result = new LinkedHashMap<String, ClientTerrainSampler>();
            ClientWorldgenProfileDecoder.decode(payload(registries, generators), connection())
                    .forEach((dimension, sampler) -> result.put(dimension.location().toString(), sampler));
            return result;
        }
    }

    private static NoiseBasedChunkGenerator generator(RegistryAccess access, CheckerboardColumnBiomeSource source) {
        return new NoiseBasedChunkGenerator(source, access.registryOrThrow(Registries.NOISE_SETTINGS).getHolderOrThrow(NoiseGeneratorSettings.OVERWORLD));
    }

    /** The same dimension as its client rebuilds it from those bytes. */
    private static final class Client implements AutoCloseable {
        final JsonObject snapshot;
        final JsonObject registrySnapshot;
        final RegistryAccess access;
        final DimensionProfile profile = new DimensionProfile(Level.OVERWORLD.location(), SEED, -64, 384, "noise", "minecraft:overworld", 0L);
        final ClientTerrainSampler sampler;

        Client(Server server, JsonObject snapshot) throws Exception { this(server, snapshot, CLIENT_ORDER); }

        Client(Server server, JsonObject snapshot, List<ResourceKey<Biome>> order) throws Exception {
            this.snapshot = snapshot;
            registrySnapshot = WorldgenRegistrySnapshotTestBridge.encode(server.access);
            var registries = ClientWorldgenRegistries.decode(registrySnapshot, RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY), List.of());
            access = registries.access();
            sampler = ClientWorldgenProfileDecoder.decodeJavaSampler(profile, snapshot, registries, access, source(access, order));
        }

        NoiseBasedChunkGenerator generator() { return (NoiseBasedChunkGenerator) sampler.decorationContext().generatorContext(); }

        @Override public void close() { PredictionResources.releaseSampler(sampler); }
    }

    private static CheckerboardColumnBiomeSource source(RegistryAccess access, List<ResourceKey<Biome>> order) {
        return new CheckerboardColumnBiomeSource(holders(access, order), 2);
    }

    private static HolderSet<Biome> holders(RegistryAccess access, List<ResourceKey<Biome>> order) {
        return HolderSet.direct(order.stream().map(access.registryOrThrow(Registries.BIOME)::getHolderOrThrow).toList());
    }

    private static List<List<String>> names(RegistryAccess access, List<List<PlacedFeature>> steps) {
        var registry = access.registryOrThrow(Registries.PLACED_FEATURE);
        return steps.stream().map(step -> step.stream().map(feature -> String.valueOf(registry.getKey(feature))).toList()).toList();
    }

    private static List<List<PlacedFeature>> features(List<FeatureSorter.StepFeatureData> steps) {
        return steps.stream().map(FeatureSorter.StepFeatureData::features).toList();
    }

    private static List<List<PlacedFeature>> ownSort(NoiseBasedChunkGenerator generator) {
        return features(FeatureSorter.buildFeaturesPerStep(List.copyOf(generator.getBiomeSource().possibleBiomes()),
                biome -> generator.getBiomeGenerationSettings(biome).features(), true));
    }

    /** Where the client is sure to arrive at the same numbers, the snapshot is what it was before there was a field for them. */
    @Test void onlyAServerThatCanNumberDifferentlySendsItsNumbers() throws Exception {
        var plain = new Server(false);
        assertFalse(plain.snapshot().has(WorldgenFeatureSteps.FIELD));
        // The game applies its modifiers to every biome, also when there are none for it.
        plain.add(Biomes.TAIGA, List.of());
        assertFalse(plain.snapshot().has(WorldgenFeatureSteps.FIELD));
        try (var client = new Client(plain, plain.snapshot(), SERVER_ORDER)) {
            assertEquals(names(plain.access, features(WorldgenFeatureSteps.of(plain.generator))),
                    names(client.access, features(WorldgenFeatureSteps.of(client.generator()))));
        }
        plain.number(new ArrayList<>(WorldgenFeatureSteps.of(plain.generator)).reversed());
        assertTrue(plain.snapshot().has(WorldgenFeatureSteps.FIELD), "a mod sorts in another way");

        var unknown = new Server(false);
        unknown.generator = generator(unknown.access, new CheckerboardColumnBiomeSource(holders(unknown.access, SERVER_ORDER), 2) { });
        assertTrue(unknown.snapshot().has(WorldgenFeatureSteps.FIELD), "a mod's source can list its biomes in another way");
        assertTrue(new Server().snapshot().has(WorldgenFeatureSteps.FIELD), "a modifier added a feature");
    }

    @Test @SuppressWarnings("unchecked") void plantingUsesTheServersNumbers() throws Exception {
        var server = new Server();
        server.add(Biomes.TAIGA, List.of(server.feature(VegetationPlacements.BAMBOO)));
        var expected = names(server.access, features(WorldgenFeatureSteps.of(server.generator)));
        try (var client = new Client(server, server.snapshot())) {
            assertNotEquals(expected, names(client.access, ownSort(client.generator())), "the fixture's own sort must differ, or it proves nothing");

            var planted = PredictionVegetation.class.getDeclaredField("featureSteps");
            planted.setAccessible(true);
            assertEquals(expected, names(client.access, (List<List<PlacedFeature>>) planted.get(new PredictionVegetation(client.sampler))));
        }
    }

    @Test void featuresWithoutAnIdKeepTheirNumbers() throws Exception {
        var server = new Server();
        var oak = server.access.registryOrThrow(Registries.CONFIGURED_FEATURE).getHolderOrThrow(TreeFeatures.OAK);
        var alone = new PlacedFeature(oak, List.of(BiomeFilter.biome()));
        var amongOthers = new PlacedFeature(oak, List.of(InSquarePlacement.spread()));
        server.add(Biomes.PLAINS, List.of(Holder.direct(alone)), GenerationStep.Decoration.RAW_GENERATION);
        server.add(Biomes.SWAMP, List.of(Holder.direct(amongOthers), server.feature(VegetationPlacements.BAMBOO)));
        var steps = WorldgenFeatureSteps.of(server.generator);
        var numbers = names(server.access, features(steps));
        var snapshot = server.snapshot();
        // A feature of a mod this client does not have. None of the biomes the client knows can list it.
        order(snapshot).get(PLANTS).getAsJsonArray().asList().add(0, new JsonPrimitive("missing_mod:tree"));

        try (var client = new Client(server, snapshot)) {
            var restored = WorldgenFeatureSteps.of(client.generator());
            var expected = new ArrayList<>(numbers.get(PLANTS));
            expected.add(0, "null");
            assertEquals(expected, names(client.access, features(restored)).get(PLANTS));
            for (int unsent : new int[] {0, 1 + steps.get(PLANTS).features().indexOf(amongOthers)})
                assertEquals(Feature.NO_OP, restored.get(PLANTS).features().get(unsent).feature().value().feature());

            int raw = GenerationStep.Decoration.RAW_GENERATION.ordinal();
            var planted = restored.get(raw).features().get(steps.get(raw).indexMapping().applyAsInt(alone));
            var plains = client.access.registryOrThrow(Registries.BIOME).getOrThrow(Biomes.PLAINS).getGenerationSettings();
            assertTrue(plains.hasFeature(planted), "the number belongs to the client biome's own feature");
            assertEquals(Feature.TREE, planted.feature().value().feature());
        }
    }

    /** One feature that a rule writes into three biomes is one object on the server. Here each biome has its own copy, and one number is not enough. */
    @Test void copiesOfAnUnnamedFeatureAreCounted() throws Exception {
        var server = new Server();
        var oak = server.access.registryOrThrow(Registries.CONFIGURED_FEATURE).getHolderOrThrow(TreeFeatures.OAK);
        Holder<PlacedFeature> shared = Holder.direct(new PlacedFeature(oak, List.of(BiomeFilter.biome())));
        for (var biome : List.of(Biomes.PLAINS, Biomes.SWAMP, Biomes.JUNGLE)) server.add(biome, List.of(shared), GenerationStep.Decoration.RAW_GENERATION);
        var numbers = names(server.access, features(WorldgenFeatureSteps.of(server.generator)));
        try (var log = new VssLogLines(); var client = new Client(server, server.snapshot())) {
            assertEquals(numbers, names(client.access, features(WorldgenFeatureSteps.of(client.generator()))));
            assertEquals(1, log.containing("no number for 2 unnamed features").size(), () -> log.containing("").toString());
        }
    }

    @Test void aNumberedFeatureThatNoBiomeListsKeepsItsNumber() throws Exception {
        var server = new Server();
        var steps = new ArrayList<>(WorldgenFeatureSteps.of(server.generator));
        var plants = new ArrayList<>(steps.get(PLANTS).features());
        plants.add(1, new PlacedFeature(server.feature(VegetationPlacements.BAMBOO).value().feature(), List.of()));
        steps.set(PLANTS, new FeatureSorter.StepFeatureData(plants, net.minecraft.Util.createIndexIdentityLookup(plants)));
        server.number(steps);
        var snapshot = server.snapshot();
        assertEquals("unnamed#1", snapshot.getAsJsonArray(WorldgenFeatureSteps.FIELD).get(PLANTS).getAsJsonArray().get(1).getAsString());
        try (var client = new Client(server, snapshot)) {
            var restored = WorldgenFeatureSteps.of(client.generator());
            assertEquals(names(server.access, features(steps)), names(client.access, features(restored)));
            assertEquals(Feature.NO_OP, restored.get(PLANTS).features().get(1).feature().value().feature());
        }
    }

    /** The order is only a help. Whatever is wrong with it, the client sorts the features itself and says so once. */
    @Test void anUnusableOrderCostsNeitherTheDimensionNorTheClientsOwnNumbers() throws Exception {
        var server = new Server();
        var snapshot = server.snapshot();
        Collections.reverse(snapshot.getAsJsonObject("biome_source").getAsJsonArray("biomes").asList());
        var broken = new LinkedHashMap<String, JsonObject>();
        broken.put("test:text", withOrder(snapshot, new JsonPrimitive("corrupt")));
        broken.put("test:empty", withOrder(snapshot, new JsonArray()));
        broken.put("test:flat", withOrder(snapshot, new JsonArray()));
        broken.get("test:flat").getAsJsonArray(WorldgenFeatureSteps.FIELD).add("minecraft:trees_taiga");
        broken.put("test:last_step_lost", snapshot.deepCopy());
        order(broken.get("test:last_step_lost")).remove(order(snapshot).size() - 1);
        broken.put("test:feature_lost", snapshot.deepCopy());
        var plants = order(broken.get("test:feature_lost")).get(PLANTS).getAsJsonArray();
        plants.remove(new JsonPrimitive("minecraft:trees_taiga"));
        broken.put("test:slot_lost", snapshot.deepCopy());
        order(broken.get("test:slot_lost")).get(PLANTS).getAsJsonArray().set(0, new JsonPrimitive("minecraft:taiga#x"));

        try (var log = new VssLogLines()) {
            var dimensions = server.join(server.registries(), broken);
            try {
                assertEquals(broken.keySet(), dimensions.keySet());
                dimensions.forEach((dimension, sampler) -> {
                    var generator = sampler.decorationContext().generatorContext();
                    assertEquals(ownSort(generator), features(WorldgenFeatureSteps.of(generator)), dimension);
                });
                assertEquals(broken.size(), log.containing("feature order").size(), () -> log.containing("feature order").toString());
            } finally { dimensions.values().forEach(PredictionResources::releaseSampler); }
        }
    }

    /** One feature this client cannot read takes the whole feature registry with it, but never the terrain. */
    @Test void aFeatureTheClientCannotReadLeavesTheTerrain() throws Exception {
        var server = new Server();
        var older = server.snapshot();
        older.remove(WorldgenFeatureSteps.FIELD);
        var generators = Map.of("minecraft:overworld", server.snapshot(), "test:older_server", older);
        var unknownType = server.registries();
        unknownType.getAsJsonObject("configured_features").getAsJsonObject("minecraft:oak").addProperty("type", "missing_mod:tree");
        var notSent = server.registries();
        assertNotNull(notSent.getAsJsonObject("placed_features").remove("minecraft:trees_taiga"));
        for (var registries : List.of(unknownType, notSent)) {
            var dimensions = server.join(registries, generators);
            try {
                var sampler = dimensions.get("minecraft:overworld");
                assertNotNull(sampler);
                var expected = dimensions.get("test:older_server");
                assertEquals(expected.cacheBiomes(), sampler.cacheBiomes());
                for (int x = 0; x < 512; x += 64) assertEquals(expected.surfaceY(x, -x), sampler.surfaceY(x, -x));
                assertDoesNotThrow(() -> new PredictionFarDecoration(sampler, true, 8).initialize(() -> true));
            } finally { dimensions.values().forEach(PredictionResources::releaseSampler); }
        }
    }

    private static JsonObject withOrder(JsonObject snapshot, com.google.gson.JsonElement order) {
        var result = snapshot.deepCopy();
        result.add(WorldgenFeatureSteps.FIELD, order);
        return result;
    }

    private static JsonArray order(JsonObject snapshot) { return snapshot.getAsJsonArray(WorldgenFeatureSteps.FIELD); }

    private static final PredictionTileKey TILE = new PredictionTileKey(Level.OVERWORLD, -2, 3, 0);
    private static final int AXIS = 16;

    private static Map<BlockPos, net.minecraft.world.level.block.state.BlockState> planted() {
        return Map.of(new BlockPos(1, 72, 2), Blocks.SPRUCE_LEAVES.defaultBlockState());
    }

    private static int settings() {
        return 3 | PredictionVoxelCache.SURFACE_PREVIEW_VERSION | PredictionVegetation.runtimeSettings(Level.OVERWORLD.location());
    }

    /** A tile with all of its plants, and with the finished samples around it. */
    private static PredictionTile plantedTile() {
        var tile = PredictionVoxelCacheTest.tile(TILE, AXIS, true);
        var refinement = new ClientColumnSample[(AXIS + 2) * (AXIS + 2)];
        Arrays.fill(refinement, tile.samples()[0]);
        tile.data().surfaceRefinement = refinement;
        return tile;
    }

    /** Saves what play saves. The terrain is only in the voxel record, beside the plants. */
    private static void save(PredictionCacheStorage storage, ClientTerrainSampler sampler) throws Exception {
        try (var disk = storage.open(sampler)) {
            try (var lease = disk.lease(PredictionDiskCache.Key.surface(-2, 3, 1))) { assertTrue(disk.writeSurface(lease, planted())); }
            assertTrue(write(disk, sampler));
        }
        PredictionCacheTestFiles.awaitBackgroundClose();
    }

    private static boolean write(PredictionDiskCache disk, ClientTerrainSampler sampler) throws Exception {
        try (var lease = disk.lease(PredictionDiskCache.Key.voxels(-2, 3, 0))) {
            return disk.writeVoxelsLater(lease, plantedTile(), settings(), PredictionVoxelCache.identity(sampler)).get(10, TimeUnit.SECONDS);
        }
    }

    /** What this sampler may reuse of the records written by save. */
    private static List<String> reusable(PredictionDiskCache disk, ClientTerrainSampler sampler) {
        var found = new ArrayList<String>();
        try (var lease = disk.lease(PredictionDiskCache.Key.surface(-2, 3, 1))) {
            if (planted().equals(disk.readSurface(lease))) found.add("plants");
        }
        try (var lease = disk.lease(PredictionDiskCache.Key.voxels(-2, 3, 0))) {
            var saved = disk.readVoxels(lease, TILE, settings(), PredictionVoxelCache.identity(sampler));
            if (saved != null) found.add(saved.voxels().surfaceComplete() ? "planted voxels" : "terrain");
        }
        return found;
    }

    /** The tile this sampler's manager shows from the cache alone, or null. */
    @SuppressWarnings("unchecked") private static PredictionTile shown(PredictionCacheStorage storage, ClientTerrainSampler sampler) throws Exception {
        var budget = new PredictionMemoryBudget(512L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1);
        try (var disk = storage.open(sampler);
             var manager = new PredictionTileManager(Level.OVERWORLD, sampler, budget, disk, new PredictionCpuBudget(() -> 1, System::nanoTime))) {
            managerField("unifiedVoxy").setBoolean(manager, true);
            for (String name : List.of("desiredKeys", "terrainLeaves")) ((java.util.Set<PredictionTileKey>) managerField(name).get(manager)).add(TILE);
            for (String name : List.of("terrainTargets", "ordinaryTargets")) managerField(name).set(manager, Map.of(TILE, AXIS));
            disk.probeTerrain(List.of(PredictionDiskCache.Key.terrain(-2, 3, 0)));
            disk.flush();
            var enqueue = PredictionTileManager.class.getDeclaredMethod("enqueue", PredictionTileKey.class, int.class, int.class, boolean.class, boolean.class);
            enqueue.setAccessible(true);
            enqueue.invoke(manager, TILE, 0, 0, false, true);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (manager.pendingCount() > 0 && System.nanoTime() < deadline) Thread.sleep(5);
            assertEquals(0, manager.pendingCount());
            assertEquals(0, manager.failedTileCount(), manager.surfaceDiagnostics());
            var tiles = manager.readyTiles().iterator();
            return tiles.hasNext() ? tiles.next() : null;
        } finally { PredictionCacheTestFiles.awaitBackgroundClose(); }
    }

    private static java.lang.reflect.Field managerField(String name) throws Exception {
        var field = PredictionTileManager.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    /** A server may list its biomes in another order each time it starts, as Twilight Forest does, and then numbers other features first. */
    @Test void aNewOrderKeepsTheTerrainCacheAndOnlyReplacesPlants(@TempDir Path game) throws Exception {
        boolean remember = VSSClientConfig.CONFIG.rememberTerrain;
        VSSClientConfig.CONFIG.rememberTerrain = true;
        var samplers = new ArrayList<ClientTerrainSampler>();
        try {
            var server = new Server();
            var registries = server.registries();
            var first = server.snapshot();
            var restarted = first.deepCopy();
            Collections.swap(order(restarted).get(PLANTS).getAsJsonArray().asList(), 0, 5);
            for (var snapshot : List.of(first, restarted, first))
                samplers.addAll(server.join(registries, Map.of("minecraft:overworld", snapshot)).values());
            var storage = new PredictionCacheStorage(game, null);
            save(storage, samplers.get(0));
            assertEquals(storage.directory(samplers.get(0)), storage.directory(samplers.get(1)));

            var saved = plantedTile();
            PredictionTile terrain;
            try (var log = new VssLogLines()) {
                terrain = shown(storage, samplers.get(1));
                assertNotNull(terrain, "the terrain does not depend on the numbers");
                assertEquals(1, log.containing("the numbers of the server's features changed").size());
                assertEquals(List.of(), log.containing("mismatch"));
            }
            assertArrayEquals(saved.heights(), terrain.heights());
            assertArrayEquals(saved.groundHeights(), terrain.groundHeights());
            assertArrayEquals(saved.data().voxyTile.columns(), terrain.data().voxyTile.columns());
            assertEquals(saved.data().voxyTile.features().subList(0, 1), terrain.data().voxyTile.features(), "the building stays, the tree does not");
            assertFalse(terrain.data().voxyTile.surfaceComplete(), "the tile still waits for its plants");
            assertArrayEquals(saved.samples(), terrain.samples());
            assertArrayEquals(saved.data().surfaceRefinement, terrain.data().surfaceRefinement);

            var same = shown(storage, samplers.get(2));
            assertEquals(saved.data().voxyTile.features(), same.data().voxyTile.features());
            assertTrue(same.data().voxyTile.surfaceComplete());
            assertArrayEquals(saved.samples(), same.samples());

            try (var disk = storage.open(samplers.get(1))) {
                assertEquals(List.of("terrain"), reusable(disk, samplers.get(1)));
                assertTrue(write(disk, samplers.get(1)), "the tile with its new plants replaces the record");
                assertEquals(List.of("planted voxels"), reusable(disk, samplers.get(1)));
            }
        } finally {
            samplers.forEach(PredictionResources::releaseSampler);
            VSSClientConfig.CONFIG.rememberTerrain = remember;
        }
    }

    /** The cache is shown before the generator exists. It must expect the numbers the generator will have, also when that sorts for itself. */
    @Test void theEarlyCacheExpectsTheSameNumbersAsTheGenerator(@TempDir Path game) throws Exception {
        boolean remember = VSSClientConfig.CONFIG.rememberTerrain;
        VSSClientConfig.CONFIG.rememberTerrain = true;
        var owned = new ArrayList<ClientTerrainSampler>();
        try {
            var server = new Server();
            var snapshot = server.snapshot();
            var generators = Map.of("test:sent", snapshot, "test:broken", withOrder(snapshot, new JsonArray()));
            try (var session = ClientWorldgenProfileDecoder.prepare(server.payload(server.registries(), generators), server.connection(), () -> true)) {
                for (String dimension : generators.keySet()) {
                    owned.clear();
                    session.decode(ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(dimension)), () -> true,
                            (key, full) -> owned.add(full), (key, early) -> owned.add(early));
                    assertEquals(2, owned.size(), dimension);
                    var early = assertInstanceOf(PredictionCacheSampler.class, owned.get(0));
                    assertEquals(owned.get(1).decorationContext().featureNumbering(), early.featureNumbering(), dimension);
                    var storage = new PredictionCacheStorage(game.resolve(dimension.replace(':', '-')), null);
                    save(storage, owned.get(1));
                    try (var disk = storage.openExisting(early)) { assertEquals(List.of("plants", "planted voxels"), reusable(disk, early), dimension); }
                    owned.forEach(PredictionResources::releaseSampler);
                }
            }
        } finally { VSSClientConfig.CONFIG.rememberTerrain = remember; }
    }

    @Test void anOrderTooLongForTheSnapshotIsLeftOutBeforeAnythingElse() throws Exception {
        var server = new Server();
        var steps = new ArrayList<>(WorldgenFeatureSteps.of(server.generator));
        var nothing = server.feature(VegetationPlacements.BAMBOO).value().feature();
        var many = Stream.generate(() -> new PlacedFeature(nothing, List.of())).limit(500_000).toList();
        steps.add(new FeatureSorter.StepFeatureData(many, feature -> -1));
        var expected = server.snapshot();
        assertNotNull(expected.remove(WorldgenFeatureSteps.FIELD));
        server.number(steps);
        assertEquals(expected, server.snapshot());
    }

    @Test void clientsOfAnOlderServerSortForThemselves() throws Exception {
        var server = new Server();
        var snapshot = server.snapshot();
        assertNotNull(snapshot.remove(WorldgenFeatureSteps.FIELD));
        try (var client = new Client(server, snapshot)) {
            assertEquals(ownSort(client.generator()), features(WorldgenFeatureSteps.of(client.generator())));
        }
    }

    /** Mods replace the sorter so that such a server still runs. The game's own sorter and the native core both refuse these lists. */
    @Test void theNativeCoreNumbersFeaturesLikeJavaEvenWhenTheListsFormACycle() throws Exception {
        assertTrue(RustTerrainSampler.available());
        var server = new Server();
        var birch = server.feature(VegetationPlacements.TREES_BIRCH);
        var savanna = server.feature(VegetationPlacements.TREES_SAVANNA);
        server.add(Biomes.PLAINS, List.of(birch, savanna));
        server.add(Biomes.SWAMP, List.of(savanna, birch));
        assertThrows(IllegalStateException.class, () -> WorldgenFeatureSteps.of(server.generator));
        JsonObject snapshot;
        try (var log = new VssLogLines()) {
            server.snapshot();
            snapshot = server.snapshot();
            assertEquals(1, log.containing("feature order").size(), "one server says it once, not for every player");
        }
        assertFalse(snapshot.has(WorldgenFeatureSteps.FIELD), "a server that cannot number its features says so by sending none");

        var order = new ArrayList<LinkedHashSet<String>>();
        for (var biome : server.generator.getBiomeSource().possibleBiomes()) {
            var lists = biome.value().getGenerationSettings().features();
            for (int step = 0; step < lists.size(); step++) {
                if (step == order.size()) order.add(new LinkedHashSet<>());
                for (var feature : lists.get(step)) order.get(step).add(feature.getRegisteredName());
            }
        }
        var sent = new JsonArray();
        for (var step : order) { var list = new JsonArray(); step.forEach(list::add); sent.add(list); }
        snapshot.add(WorldgenFeatureSteps.FIELD, sent);

        try (var client = new Client(server, snapshot)) {
            var document = RustWorldgenDocument.snapshot(client.snapshot, client.registrySnapshot, client.sampler);
            for (String color : List.of("grass", "foliage")) document.add(color + "_colormap", JsonParser.parseString(Files.readString(
                    Path.of("tools/rust/vss-native-core/tests/fixtures/worldgen/" + color + ".json"))));
            long world = RustWorldgenBackend.create(SEED, BiomeManager.obfuscateSeed(SEED), document.toString());
            try (var rust = new RustTerrainSampler(world, client.profile, client.sampler)) {
                assertEquals(order.stream().map(List::copyOf).toList(), Arrays.stream(rust.featureOrder()).map(List::of).toList());
                var birches = client.access.registryOrThrow(Registries.PLACED_FEATURE).getOrThrow(VegetationPlacements.TREES_BIRCH);
                var plants = WorldgenFeatureSteps.of(client.generator()).get(PLANTS);
                assertEquals("minecraft:trees_birch", rust.featureOrder()[PLANTS][plants.indexMapping().applyAsInt(birches)]);
            }
            assertFalse(client.registrySnapshot.getAsJsonObject("biomes").has(RustWorldgenDocument.NUMBERING_BIOME), "the shared snapshot stays as received");
        }
    }
}
