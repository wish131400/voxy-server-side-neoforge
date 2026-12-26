package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import dev.xantha.vss.client.prediction.feature.FeatureStampLevel;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import dev.xantha.vss.testutil.VoxyMixinHarness;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.Noises;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/**
 * The production mixins woven into the installed Lithostitched NoiseSlopePlacement and PlacementCondition.Context:
 * on a prediction level they read the predicted generator's random state instead of a server level, so Regions
 * Unexplored's noise-sloped tree counts and noise conditions equal real generation's with the same seed. Real levels
 * keep the server's random state, and a prediction level without a generator keeps failing as before.
 */
@EnabledIfSystemProperty(named = "vss.lithostitchedJar", matches = ".+")
class LithostitchedPredictionNoiseTest {
    private static final String SLOPE = "dev.worldgen.lithostitched.worldgen.placementmodifier.NoiseSlopePlacement";
    private static final String CONTEXT = "dev.worldgen.lithostitched.api.worldgen.placementcondition.PlacementCondition$Context";
    private static final long SEED = 20261216L;
    private static final long OTHER_SEED = -4172144997902289642L;
    private static Class<?> wovenSlope, shippedSlope, wovenContext, shippedContext;
    private static RegistryAccess access;
    private static NoiseBasedChunkGenerator generator;

    @BeforeAll
    static void weave() throws Exception {
        TerrainPredictionFixtures.bootstrap();
        access = TerrainPredictionFixtures.access();
        generator = TerrainPredictionFixtures.noise();
        String jar = System.getProperty("vss.lithostitchedJar");
        var harness = new VoxyMixinHarness(jar, """
                {"required":true,"minVersion":"0.8","package":"dev.xantha.vss.mixin","compatibilityLevel":"JAVA_21",
                 "client":["client.LithostitchedNoiseSlopePredictionMixin","client.LithostitchedPlacementConditionPredictionMixin"],
                 "injectors":{"defaultRequire":1}}
                """);
        harness.initialize();
        Class.forName("com.llamalad7.mixinextras.MixinExtrasBootstrap").getMethod("init").invoke(null);
        byte[] slope = harness.apply(SLOPE);
        byte[] context = harness.apply(CONTEXT);
        assertEquals(3, hooks(slope), "getLevel, getChunkSource and randomState in count are wrapped");
        assertEquals(3, hooks(context), "getLevel, getChunkSource and randomState in create(PlacementContext) are wrapped");
        var woven = new Loader(jar);
        wovenContext = woven.define(CONTEXT, context);
        wovenSlope = woven.define(SLOPE, slope);
        var shipped = new Loader(jar);
        shippedContext = shipped.loadClass(CONTEXT);
        shippedSlope = shipped.loadClass(SLOPE);
    }

    private static int hooks(byte[] transformed) {
        int hooks = 0;
        var node = new org.objectweb.asm.tree.ClassNode();
        new org.objectweb.asm.ClassReader(transformed).accept(node, 0);
        for (var method : node.methods)
            for (var instruction : method.instructions)
                if (instruction instanceof org.objectweb.asm.tree.MethodInsnNode call && call.name.contains("vss$")) hooks++;
        return hooks;
    }

    private static final class Loader extends java.net.URLClassLoader {
        Loader(String jar) throws Exception {
            super(new java.net.URL[]{Path.of(jar).toUri().toURL()}, LithostitchedPredictionNoiseTest.class.getClassLoader());
        }
        Class<?> define(String name, byte[] bytes) { return defineClass(name, bytes, 0, bytes.length); }
    }

    private static RandomState state(long seed) {
        return RandomState.create(generator.generatorSettings().value(), access.lookupOrThrow(Registries.NOISE), seed);
    }

    private static PredictionDecorationLevel prediction(long seed) {
        var settings = generator.generatorSettings().value();
        var profile = new DimensionProfile(Level.OVERWORLD.location(), seed, -64, 384, "noise", "minecraft:overworld", 1);
        var sampler = new ClientTerrainSampler(seed, profile, generator, state(seed), LevelHeightAccessor.create(-64, 384),
                settings.seaLevel(), null, access);
        return new PredictionDecorationLevel(sampler, sampler, access, 0, 0);
    }

    private record Real(WorldGenRegion region, ServerLevel server, ServerChunkCache chunks) { }

    private static Real real(long seed) {
        var chunks = mock(ServerChunkCache.class);
        when(chunks.randomState()).thenReturn(state(seed));
        var server = mock(ServerLevel.class);
        when(server.getChunkSource()).thenReturn(chunks);
        var region = mock(WorldGenRegion.class);
        when(region.getLevel()).thenReturn(server);
        when(region.registryAccess()).thenReturn(access);
        when(region.getSeed()).thenReturn(seed);
        return new Real(region, server, chunks);
    }

    private static Object slope(Class<?> type, ResourceKey<NormalNoise.NoiseParameters> noise, int slope, int offset,
                                double xzScale, double yScale) throws Exception {
        return type.getConstructor(ResourceKey.class, int.class, int.class, double.class, double.class)
                .newInstance(noise, slope, offset, xzScale, yScale);
    }

    private static Object call(Class<?> type, String name, Object receiver, Object... arguments) throws Throwable {
        Method method = null;
        for (var candidate : type.getDeclaredMethods())
            if (candidate.getName().equals(name) && candidate.getParameterCount() == arguments.length
                    && candidate.getParameterTypes()[0] == PlacementContext.class) method = candidate;
        assertNotNull(method, name);
        method.setAccessible(true);
        try {
            return method.invoke(receiver, arguments);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    private static List<BlockPos> positions() {
        var positions = new ArrayList<BlockPos>();
        for (int x = -2048; x < 2048; x += 97)
            for (int z = -2048; z < 2048; z += 89) positions.add(new BlockPos(x, 64 + Math.floorMod(x + z, 120), z));
        return positions;
    }

    private static List<Integer> counts(Object modifier, WorldGenLevel level) throws Throwable {
        var context = new PlacementContext(level, generator, Optional.empty());
        var counts = new ArrayList<Integer>();
        for (var pos : positions()) counts.add((Integer) call(modifier.getClass(), "count", modifier, context, pos));
        return counts;
    }

    @Test
    void shippedPlacementsFailOnAPredictionLevel() throws Exception {
        var level = prediction(SEED);
        var context = new PlacementContext(level, generator, Optional.empty());
        var slope = slope(shippedSlope, Noises.SURFACE, 3, 2, 1.0, 0.0);
        var failure = assertThrows(UnsupportedOperationException.class, () -> call(shippedSlope, "count", slope, context, BlockPos.ZERO));
        assertTrue(failure.getMessage().contains("getLevel"), failure.getMessage());
        failure = assertThrows(UnsupportedOperationException.class, () -> call(shippedContext, "create", null, context));
        assertTrue(failure.getMessage().contains("getLevel"), failure.getMessage());
    }

    @Test
    void predictionCountsEqualRealGenerationCountsWithTheSameSeed() throws Throwable {
        for (var parameters : new Object[][]{{Noises.SURFACE, 2, 2, 1.0, 0.0}, {Noises.SURFACE, -2, 6, 1.0, 0.0},
                {Noises.TEMPERATURE, 4, 1, 4.0, 1.0}}) {
            @SuppressWarnings("unchecked") var noise = (ResourceKey<NormalNoise.NoiseParameters>) parameters[0];
            int slope = (int) parameters[1], offset = (int) parameters[2];
            double xz = (double) parameters[3], y = (double) parameters[4];
            var real = counts(slope(shippedSlope, noise, slope, offset, xz, y), real(SEED).region());
            assertTrue(real.stream().distinct().count() > 2, "the fixture noise varies the count: " + real);
            var predicted = counts(slope(wovenSlope, noise, slope, offset, xz, y), prediction(SEED));
            assertEquals(real, predicted, noise.location() + " slope " + slope);
            assertNotEquals(real, counts(slope(wovenSlope, noise, slope, offset, xz, y), prediction(OTHER_SEED)),
                    "the prediction level's own generator state is read");
        }
    }

    @Test
    void realLevelsKeepTheServerRandomState() throws Throwable {
        var real = real(SEED);
        var expected = counts(slope(shippedSlope, Noises.SURFACE, 3, 2, 1.0, 0.0), real(SEED).region());
        assertEquals(expected, counts(slope(wovenSlope, Noises.SURFACE, 3, 2, 1.0, 0.0), real.region()));
        verify(real.region(), atLeastOnce()).getLevel();
        verify(real.chunks(), atLeastOnce()).randomState();

        var context = new PlacementContext(real.region(), generator, Optional.empty());
        Object created = call(wovenContext, "create", null, context);
        assertSame(real.chunks().randomState(), wovenContext.getMethod("randomState").invoke(created));
    }

    @Test
    void predictionLevelsWithoutAGeneratorKeepFailing() throws Exception {
        var level = new FeatureStampLevel(SEED, access, Blocks.GRASS_BLOCK.defaultBlockState());
        var context = new PlacementContext(level, generator, Optional.empty());
        var slope = slope(wovenSlope, Noises.SURFACE, 3, 2, 1.0, 0.0);
        assertThrows(UnsupportedOperationException.class, () -> call(wovenSlope, "count", slope, context, BlockPos.ZERO));
        assertThrows(UnsupportedOperationException.class, () -> call(wovenContext, "create", null, context));
    }

    @Test
    void placementConditionContextDescribesThePredictedGenerator() throws Throwable {
        var level = prediction(SEED);
        var context = new PlacementContext(level, generator, Optional.empty());
        Object created = call(wovenContext, "create", null, context);
        var randomState = (RandomState) wovenContext.getMethod("randomState").invoke(created);
        assertSame(level.predictionContext().randomStateContext(), randomState);
        assertSame(access, wovenContext.getMethod("registries").invoke(created));
        assertSame(generator, wovenContext.getMethod("generator").invoke(created));
        assertSame(level, wovenContext.getMethod("heightAccessor").invoke(created));
        assertSame(generator.getBiomeSource(), wovenContext.getMethod("biomeSource").invoke(created));
        assertEquals(SEED, wovenContext.getMethod("seed").invoke(created));
        // Noise conditions read the router through this state; the same seed gives real generation's answer.
        var real = real(SEED);
        Object realContext = call(shippedContext, "create", null, new PlacementContext(real.region(), generator, Optional.empty()));
        var realState = (RandomState) shippedContext.getMethod("randomState").invoke(realContext);
        for (var pos : positions()) {
            var point = new net.minecraft.world.level.levelgen.DensityFunction.SinglePointContext(pos.getX(), pos.getY(), pos.getZ());
            assertEquals(realState.router().temperature().compute(point), randomState.router().temperature().compute(point), pos.toString());
        }
    }
}
