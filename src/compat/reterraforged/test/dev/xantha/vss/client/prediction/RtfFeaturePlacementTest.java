package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import dev.xantha.vss.testutil.VoxyMixinHarness;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.zip.ZipFile;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.configurations.FeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.TreeConfiguration;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;

/**
 * Features as VSS predicts them under ReTerraForged's own mixins and VSS's shipped adaptation of them, with
 * -PvssReTerraForgedJar. Mixin allows one transformer per JVM, so run this class on its own.
 */
@EnabledIfSystemProperty(named = "vss.reTerraForgedJar", matches = ".+")
class RtfFeaturePlacementTest {
    private static final String LEVELGEN = "net.minecraft.world.level.levelgen.";
    private static final String RTF_MIXINS = "raccoonman.reterraforged.mixin.";
    private static final String CHANCES = "raccoonman.reterraforged.world.worldgen.feature.chance.";
    private static final List<String> HOOKS = List.of("MixinConfiguredFeature", "MixinWaterPlantFeature");
    private static final List<String> HOOKED_FEATURES = List.of("ConfiguredFeature", "SeagrassFeature", "KelpFeature");
    private static final Set<String> FEATURE_MIXINS = Set.of("client.FreeTerraForgedPredictionDecorationMixin",
            "client.ReTerraForgedPredictionFeatureMixin");
    private static final Map<String, byte[]> MIXED = new HashMap<>();
    private static VoxyMixinHarness mixins;

    @BeforeAll static void applyRtfsMixins() throws Exception {
        var own = new ArrayList<>(List.of("MixinRandomState"));
        for (String hook : HOOKS) if (released(RTF_MIXINS + hook)) own.add(hook);
        mixins = new VoxyMixinHarness(System.getProperty("vss.reTerraForgedJar"), """
                {"required": true, "package": "raccoonman.reterraforged.mixin", "compatibilityLevel": "JAVA_17",
                 "mixins": %s, "injectors": {"defaultRequire": 1}}""".formatted(new Gson().toJson(own)));
        mixins.addConfiguration("vss.compat.test.mixins.json", shippedFeatureMixins());
        mixins.initialize();
        Class.forName("com.llamalad7.mixinextras.MixinExtrasBootstrap").getMethod("init").invoke(null);
        var targets = new ArrayList<>(List.of(LEVELGEN + "RandomState", CHANCES + "ElevationChanceModifier", CHANCES + "BiomeEdgeChanceModifier"));
        for (String feature : HOOKED_FEATURES) targets.add(LEVELGEN + "feature." + feature);
        for (String target : targets) MIXED.put(target, mixins.apply(target));
    }

    private static boolean released(String type) throws IOException {
        try (var jar = new ZipFile(System.getProperty("vss.reTerraForgedJar"))) {
            return jar.getEntry(type.replace('.', '/') + ".class") != null;
        }
    }

    /** The shipped configuration with only the mixins that adapt RTF's features. */
    private static String shippedFeatureMixins() throws IOException {
        var shipped = JsonParser.parseString(Files.readString(Path.of("src/main/resources/vss.compat.mixins.json"))).getAsJsonObject();
        shipped.remove("mixins");
        shipped.remove("refmap");
        var client = new JsonArray();
        for (var name : shipped.getAsJsonArray("client")) if (FEATURE_MIXINS.contains(name.getAsString())) client.add(name);
        shipped.add("client", client);
        return shipped.toString();
    }

    @Test void onlyReleasesWithHooksHaveTheGamesFeaturesAdapted() throws Exception {
        for (String feature : HOOKED_FEATURES) {
            var node = new ClassNode();
            new ClassReader(MIXED.get(LEVELGEN + "feature." + feature)).accept(node, 0);
            var calls = new TreeSet<String>();
            for (var method : node.methods) for (var instruction : method.instructions)
                if (instruction instanceof MethodInsnNode call && (call.name.equals("positionState") || call.name.equals("getLevel"))) calls.add(call.name);
            assertEquals(released(RTF_MIXINS + HOOKS.getFirst()) ? Set.of("positionState") : Set.of(), calls, feature);
        }
    }

    @Test void aForestGrowsNearAndFar() throws Exception { inGame("forest"); }

    @Test void chanceForestsAskThePlaceTheyStandOnAsOnTheServer() throws Exception { inGame("chances"); }

    /** Runs a static method of the scene with Minecraft, VSS and RTF loaded once more around the mixed classes. */
    private static void inGame(String method) throws Exception {
        var path = new ArrayList<URL>();
        path.add(Path.of(System.getProperty("vss.reTerraForgedJar")).toUri().toURL());
        for (String entry : System.getProperty("java.class.path").split(File.pathSeparator)) path.add(Path.of(entry).toUri().toURL());
        var thread = Thread.currentThread();
        var outer = thread.getContextClassLoader();
        var out = System.out;
        var err = System.err;
        try (var loader = new URLClassLoader(path.toArray(URL[]::new), ClassLoader.getPlatformClassLoader()) {
            @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
                byte[] bytes = MIXED.get(name);
                if (bytes == null && name.startsWith(LEVELGEN + "RandomState$")) bytes = mixins.generate(name);
                return bytes == null ? super.findClass(name) : defineClass(name, bytes, 0, bytes.length);
            }
        }) {
            thread.setContextClassLoader(loader);
            var run = loader.loadClass(Scene.class.getName()).getDeclaredMethod(method);
            run.setAccessible(true);
            run.invoke(null);
        } catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof Error error) throw error;
            throw (Exception) failure.getCause();
        } finally {
            thread.setContextClassLoader(outer);
            System.setOut(out);
            System.setErr(err);
        }
    }

    static final class Scene {
        private static final long SEED = 918273645123L;
        private static final int SEA = 63, MIN_Y = -64, HEIGHT = 384, GROUND = 85;

        private record World(NoiseBasedChunkGenerator generator, RandomState state, ClientTerrainSampler sampler) { }

        /** A birch and oak forest on level grass over the state RTF's own mixin made. */
        private static World open() throws Exception {
            TerrainPredictionFixtures.bootstrap();
            FarVanillaTags.bootstrap();
            var loader = Scene.class.getClassLoader();
            Object preset = loader.loadClass("raccoonman.reterraforged.data.worldgen.preset.settings.Presets").getMethod("makeRTFDefault").invoke(null);
            var rtf = LegacyRtfRuntimeTest.snapshot(loader, preset);
            var vanilla = TerrainPredictionFixtures.access();
            var base = TerrainPredictionFixtures.noise().generatorSettings().value();
            var settings = new NoiseGeneratorSettings(base.noiseSettings(), base.defaultBlock(), base.defaultFluid(), LegacyRtfRuntimeTest.markedRouter(loader),
                    base.surfaceRule(), base.spawnTarget(), SEA, base.disableMobGeneration(), base.isAquifersEnabled(), base.oreVeinsEnabled(),
                    base.useLegacyRandomSource());
            var state = FreeTerraForgedCompat.create(true, true, rtf, "reterraforged", settings, true,
                    () -> RandomState.create(settings, vanilla.lookupOrThrow(Registries.NOISE), SEED));
            assertNotNull(Class.forName(LegacyRtfRuntime.STATE).getMethod("generatorContext").invoke(state));
            var generator = new NoiseBasedChunkGenerator(new FixedBiomeSource(vanilla.registryOrThrow(Registries.BIOME).getHolderOrThrow(Biomes.FOREST)),
                    Holder.direct(settings));
            var profile = new DimensionProfile(ResourceLocation.withDefaultNamespace("overworld"), MIN_Y, HEIGHT, "noise", "minecraft:overworld", SEED);
            return new World(generator, state, new ClientTerrainSampler(SEED, profile, generator, state, LevelHeightAccessor.create(MIN_Y, HEIGHT), SEA, null, vanilla) {
                @Override public ClientColumnSample sampleSurface(int x, int z) { return PredictionVoxelFixtures.sample(GROUND); }
            });
        }

        /** Exact placement of one chunk, a reused tree model, then the templates of every distant tree. */
        static void forest() throws Exception {
            var world = open();
            var sampler = world.sampler;
            var access = TerrainPredictionFixtures.access();
            var vegetation = new PredictionVegetation(sampler);
            assertTrue(vegetation.chunk(0, 0).entrySet().stream().anyMatch(e -> e.getKey().getY() == GROUND && e.getValue().is(BlockTags.LOGS)),
                    vegetation::diagnostics);
            assertEquals(0, vegetation.performanceSnapshot().get("unsupportedFeatures"), vegetation::diagnostics);

            var models = new PredictionTreeModels(access, world.generator);
            var level = new PredictionDecorationLevel(sampler, sampler, access, 0, 0);
            models.place(new PlacedFeature(Holder.direct(feature("oak")), List.of()), level, RandomSource.create(1), new BlockPos(8, GROUND, 8));
            assertTrue(level.getBlockState(new BlockPos(8, GROUND, 8)).is(BlockTags.LOGS), models::diagnostics);
            assertTrue(models.diagnostics().contains("built=1,hits=0,fallback=0,placed=1"), models::diagnostics);

            var far = new PredictionFarDecoration(sampler, false, 4);
            far.initialize(() -> true);
            var templates = new TreeMap<String, Integer>();
            far.templates.forEach((feature, shapes) -> {
                if (feature.config() instanceof TreeConfiguration) templates.put(features().getKey(feature).getPath(), shapes.size());
            });
            assertEquals(Map.of("birch_bees_0002", 3, "fancy_oak_bees_0002", 3, "oak_bees_0002", 3), templates);
        }

        /** The chance of a tree on a predicted level is the one its place has on the server. A stamp's origin is no place. */
        static void chances() throws Exception {
            var world = open();
            var access = TerrainPredictionFixtures.access();
            var chunks = mock(ServerChunkCache.class);
            when(chunks.randomState()).thenReturn(world.state);
            var server = mock(ServerLevel.class);
            when(server.getChunkSource()).thenReturn(chunks);
            var region = mock(WorldGenLevel.class);
            when(region.getLevel()).thenReturn(server);
            for (String type : List.of("ElevationChanceModifier", "BiomeEdgeChanceModifier")) {
                var constructor = Class.forName(CHANCES + type).getDeclaredConstructor(float.class, float.class, boolean.class);
                constructor.setAccessible(true);
                Object modifier = constructor.newInstance(0.0F, 1.0F, false);
                var values = new HashSet<Float>();
                for (int i = 0; i < 32; i++) {
                    var pos = new BlockPos(i * 613 - 9000, GROUND, i * -431 + 5000);
                    float expected = chance(modifier, region, world.generator, pos);
                    values.add(expected);
                    assertEquals(expected, chance(modifier, new PredictionDecorationLevel(world.sampler, world.sampler, access, pos.getX() >> 4, pos.getZ() >> 4),
                            world.generator, pos), type + " at " + pos);
                }
                assertTrue(values.size() > 2, type + " differs between places: " + values);
                assertThrows(UnsupportedOperationException.class, () -> chance(modifier, new PredictionTemplateStampLevel(SEED, world.sampler,
                        Blocks.GRASS_BLOCK.defaultBlockState(), false), world.generator, new BlockPos(0, 64, 0)), type);
            }
        }

        private static float chance(Object modifier, WorldGenLevel level, NoiseBasedChunkGenerator generator, BlockPos pos) throws Exception {
            Class<?> chance = Class.forName(CHANCES + "ChanceContext");
            var ask = Class.forName(CHANCES + "ChanceModifier").getMethod("getChance", chance, FeaturePlaceContext.class);
            try {
                return (float) ask.invoke(modifier, chance.getMethod("make", int.class).invoke(null, 1),
                        new FeaturePlaceContext<>(Optional.empty(), level, generator, RandomSource.create(1), pos, FeatureConfiguration.NONE));
            } catch (InvocationTargetException failure) {
                throw (Exception) failure.getCause();
            }
        }

        private static Registry<ConfiguredFeature<?, ?>> features() {
            return TerrainPredictionFixtures.access().registryOrThrow(Registries.CONFIGURED_FEATURE);
        }

        private static ConfiguredFeature<?, ?> feature(String name) {
            return features().getOptional(ResourceLocation.withDefaultNamespace(name)).orElseThrow();
        }
    }
}
