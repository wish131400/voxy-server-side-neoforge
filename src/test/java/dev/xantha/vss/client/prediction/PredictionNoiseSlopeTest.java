package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import com.mojang.serialization.Lifecycle;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import dev.xantha.vss.testutil.VoxyMixinHarness;
import java.util.*;
import net.minecraft.core.*;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.worldgen.features.TreeFeatures;
import net.minecraft.data.worldgen.placement.PlacementUtils;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.placement.*;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/** Standalone JVM with the released Lithostitched modifier and the production prediction mixin. */
@EnabledIfSystemProperty(named = "vss.lithostitchedJar", matches = ".+")
class PredictionNoiseSlopeTest {
    private static final String SLOPE = "dev.worldgen.lithostitched.worldgen.placementmodifier.NoiseSlopePlacement";
    private static final String FEATURE = "regions_unexplored:tree/group/redwoods_primary";
    private static final long SEED = 20261216L;
    private static final int BX = 8192, BZ = -8192, SPAN = 256, STEP = 4;
    private static ClientTerrainSampler terrain;
    private static PlacedFeature placed;

    @BeforeAll static void setup() throws Exception {
        TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
        var harness = new VoxyMixinHarness(System.getProperty("vss.lithostitchedJar"), """
                {"required":true,"minVersion":"0.8","package":"dev.xantha.vss.mixin","compatibilityLevel":"JAVA_21",
                 "client":["client.LithostitchedNoiseSlopePredictionMixin"],"injectors":{"defaultRequire":1}}
                """);
        harness.initialize();
        Class.forName("com.llamalad7.mixinextras.MixinExtrasBootstrap").getMethod("init").invoke(null);
        // A standalone JVM has no Lithostitched deferred registry. Supply a
        // registered, unsupported type for the old parser's type().getKey()
        // dispatch only. Keep count() and getPositions() from the released jar.
        var node = new org.objectweb.asm.tree.ClassNode();
        new org.objectweb.asm.ClassReader(harness.apply(SLOPE)).accept(node, 0);
        var getter = node.methods.stream().filter(m -> m.name.equals("type")).findFirst().orElseThrow();
        getter.instructions.clear();
        getter.localVariables = null;
        getter.tryCatchBlocks.clear();
        String owner = org.objectweb.asm.Type.getInternalName(PlacementModifierType.class);
        getter.visitFieldInsn(org.objectweb.asm.Opcodes.GETSTATIC, owner, "HEIGHT_RANGE", "L" + owner + ";");
        getter.visitInsn(org.objectweb.asm.Opcodes.ARETURN);
        var writer = new org.objectweb.asm.ClassWriter(org.objectweb.asm.ClassWriter.COMPUTE_MAXS);
        node.accept(writer);
        var type = new ClassLoader(PredictionNoiseSlopeTest.class.getClassLoader()) {
            Class<?> define(byte[] bytes) { return defineClass(SLOPE, bytes, 0, bytes.length); }
        }.define(writer.toByteArray());

        // Regions Unexplored's primary redwood density, modifier order and count. A vanilla
        // giant spruce supplies real tree generation and soil checks without loading RU.
        var vanilla = TerrainPredictionFixtures.access();
        var noises = new MappedRegistry<NormalNoise.NoiseParameters>(Registries.NOISE, Lifecycle.stable());
        vanilla.registryOrThrow(Registries.NOISE).holders().forEach(h ->
                noises.register(h.key(), h.value(), RegistrationInfo.BUILT_IN));
        var key = ResourceKey.create(Registries.NOISE, ResourceLocation.parse("regions_unexplored:tree_density"));
        noises.register(key, new NormalNoise.NoiseParameters(-7, 2.5), RegistrationInfo.BUILT_IN);
        var slope = (PlacementModifier) type.getConstructor(ResourceKey.class, int.class, int.class, double.class, double.class)
                .newInstance(key, 2, 2, 1.0, 0.0);
        var spruce = vanilla.registryOrThrow(Registries.CONFIGURED_FEATURE).getHolderOrThrow(TreeFeatures.MEGA_SPRUCE);
        placed = new PlacedFeature(spruce, List.of(slope, CountPlacement.of(4), InSquarePlacement.spread(),
                SurfaceWaterDepthFilter.forMaxDepth(0), HeightmapPlacement.onHeightmap(Heightmap.Types.OCEAN_FLOOR),
                PlacementUtils.filteredByBlockSurvival(Blocks.SPRUCE_SAPLING), BiomeFilter.biome()));
        var features = new MappedRegistry<PlacedFeature>(Registries.PLACED_FEATURE, Lifecycle.stable());
        Registry.register(features, ResourceLocation.parse(FEATURE), placed);
        var access = new RegistryAccess.ImmutableRegistryAccess(List.of(noises.freeze(), features.freeze()));
        var generation = new BiomeGenerationSettings.PlainBuilder();
        generation.addFeature(GenerationStep.Decoration.VEGETAL_DECORATION, Holder.direct(placed));
        var biome = Holder.direct(new Biome.BiomeBuilder().hasPrecipitation(true).temperature(.7f).downfall(.5f)
                .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(generation.build()).build());
        var source = new FixedBiomeSource(biome);
        var settings = TerrainPredictionFixtures.noise().generatorSettings();
        var generator = new NoiseBasedChunkGenerator(source, settings);
        var state = RandomState.create(settings.value(), access.lookupOrThrow(Registries.NOISE), SEED);
        var profile = new DimensionProfile(Level.OVERWORLD.location(), SEED, -64, 384, "noise", "minecraft:overworld", 1);
        var ground = PredictionVoxelFixtures.sample(64);
        terrain = new ClientTerrainSampler(SEED, profile) {
            @Override public ClientColumnSample sample(int x, int z) { return ground; }
            @Override NoiseBasedChunkGenerator generatorContext() { return generator; }
            @Override RandomState randomStateContext() { return state; }
            @Override RegistryAccess decorationAccess() { return access; }
            @Override BiomeSource biomeSourceContext() { return source; }
            @Override List<String> cacheBiomes() { return List.of("regions_unexplored:redwoods"); }
            @Override Holder<Biome> cacheBiomeHolder(int index) { return biome; }
        };
    }

    @Test void farAnchorsUsePredictedNoiseSlope() {
        var model = new PredictionFarDecoration(terrain, true, 8);
        model.initialize(() -> true);
        assertTrue(model.replaced.contains(placed), () -> "noise_slope left on full placement " + model.initialization());
        var actual = model.session().generate(BX, BZ, SPAN, STEP, true).anchors();
        // Independently run the original placement on a decoration level at each chunk origin.
        var level = new PredictionDecorationLevel(terrain, terrain, terrain.decorationAccess(), 0, 0);
        var placement = new PlacementContext(level, terrain.generatorContext(), Optional.of(placed));
        var random = RandomSource.create(SEED);
        var counts = new HashMap<BlockPos, Integer>();
        var expected = new ArrayList<Long>();
        var grid = model.anchorGround;
        for (int gz = Math.floorDiv(BZ - 26, 5); gz <= Math.floorDiv(BZ + SPAN + 25, 5); gz++) {
            for (int gx = Math.floorDiv(BX - 26, 5); gx <= Math.floorDiv(BX + SPAN + 25, 5); gx++) {
                long root = grid.root(gx, gz);
                var origin = new BlockPos(grid.x(gx, root) & ~15, terrain.profile().minY(), grid.z(gz, root) & ~15);
                int count = counts.computeIfAbsent(origin, pos -> {
                    try (var sites = placed.placement().getFirst().getPositions(placement, random, pos)) {
                        return Math.toIntExact(sites.count()) * 4;
                    }
                });
                long hash = PredictionFarDecoration.mix(root ^ PredictionFarDecoration.stringHash(FEATURE));
                int sites = PredictionFarDecoration.densityPlacements(count * 25.0 / 256, hash);
                for (int i = 0; i < sites; i++)
                    expected.add(i == 0 ? hash : PredictionFarDecoration.mix(hash ^ i * 0x632be59bd9b4e019L));
            }
        }
        assertTrue(new HashSet<>(counts.values()).size() > 2, "the slope must vary across the tile");
        assertEquals(expected.size(), actual.size(), "spatial noise count times the downstream count");
        assertEquals(expected, actual.stream().map(PredictionFarDecoration.Anchor::id).toList());
    }
}
