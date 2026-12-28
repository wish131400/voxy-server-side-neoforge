package dev.xantha.vss.client.prediction;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.util.function.Function;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.BlockColumn;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.blending.Blender;

/** Evaluates the synced Minecraft surface rules against predicted column geometry. */
final class ClientSurfaceResolver {
    static void installDensityWarnings() {
        // The logging backend is optional and may be replaced by a launcher.
        try { PredictionDensityWarnings.install(DensityFunctions.class); }
        catch (LinkageError | RuntimeException unavailable) { /* Keep vanilla logging. */ }
    }

    private static final DensityFunctions.BeardifierOrMarker NO_STRUCTURES = new DensityFunctions.BeardifierOrMarker() {
        @Override public double compute(DensityFunction.FunctionContext context) { return 0; }
        @Override public double minValue() { return 0; }
        @Override public double maxValue() { return 0; }
    };
    private final NoiseBasedChunkGenerator generator;
    private final RandomState randomState;
    private final LevelHeightAccessor heights;
    private final Registry<Biome> biomes;
    private final PredictionBiomeCache biomeCache;
    private final PredictionBiomeCache previewBiomeCache;
    private static final int WORKERS_PER_THREAD = 8;
    private final ThreadLocal<java.util.LinkedHashMap<Long, Worker>> workers =
            ThreadLocal.withInitial(() -> new java.util.LinkedHashMap<>(WORKERS_PER_THREAD, 0.75f, true));
    private final ThreadLocal<java.util.LinkedHashMap<Long, Worker>> previewWorkers =
            ThreadLocal.withInitial(() -> new java.util.LinkedHashMap<>(WORKERS_PER_THREAD, 0.75f, true));
    private final ThreadLocal<java.util.LinkedHashMap<Long, Worker>> stagedWorkers =
            ThreadLocal.withInitial(() -> new java.util.LinkedHashMap<>(WORKERS_PER_THREAD, 0.75f, true));
    private volatile BiomeManager stagedZoom;

    void bindStagedZoom(long seed) {
        if (stagedZoom == null) stagedZoom = new BiomeManager(biomeCache::get, BiomeManager.obfuscateSeed(seed));
    }

    private final ThreadLocal<Boolean> requestActive = new ThreadLocal<>();

    ClientTerrainSampler.SamplingScope request() {
        if (Boolean.TRUE.equals(requestActive.get())) return () -> {};
        requestActive.set(true);
        return () -> {
            // Rules may hold an upstream pooled tile. Retain them only for the
            // current prediction task, never in an idle worker across worlds.
            workers.remove();
            previewWorkers.remove();
            stagedWorkers.remove();
            requestActive.remove();
        };
    }

    // The vanilla preview's synthetic chunk reads heights through the current
    // column and biome lookup. A single request can rebind this context across
    // aligned cells. Custom rules may capture the chunk position during apply().
    private volatile Boolean reusablePreview;

    boolean reusablePreview() {
        Boolean known = reusablePreview;
        if (known != null) return known;
        return checkPreviewRules();
    }

    private synchronized boolean checkPreviewRules() {
        if (reusablePreview != null) return reusablePreview;
        try {
            var codec = SurfaceRules.RuleSource.CODEC;
            var ops = com.mojang.serialization.JsonOps.INSTANCE;
            var expected = codec.encodeStart(ops, net.minecraft.data.worldgen.SurfaceRuleData.overworld()).result();
            var actual = codec.encodeStart(ops, generator.generatorSettings().value().surfaceRule()).result();
            reusablePreview = expected.isPresent() && expected.equals(actual);
        } catch (RuntimeException | LinkageError unsupported) {
            reusablePreview = false;
        }
        return reusablePreview;
    }

    final class PreviewBatch implements ClientTerrainSampler.TerrainFunction {
        private final ClientTerrainSampler.TerrainFunction fallback;
        private Worker worker;
        private int x, z, height;

        PreviewBatch(ClientTerrainSampler.TerrainFunction fallback) { this.fallback = fallback; }

        void column(int x, int z, int height) {
            this.x = x;
            this.z = z;
            this.height = height;
        }

        @Override public int surfaceY(int bx, int bz) {
            return bx == x && bz == z ? height : fallback.surfaceY(bx, bz);
        }
    }

    private Worker worker(int x, int z, ClientTerrainSampler.TerrainFunction terrain, boolean preview)
            throws ReflectiveOperationException {
        if (preview && terrain instanceof PreviewBatch batch
                && (x & 15) == 0 && (z & 15) == 0) {
            if (batch.worker == null)
                batch.worker = new Worker(true, false, new ChunkPos(x >> 4, z >> 4), x, z, terrain);
            batch.worker.x = x;
            batch.worker.z = z;
            return batch.worker;
        }
        return worker(x, z, terrain, preview, false);
    }

    private Worker worker(int x, int z, ClientTerrainSampler.TerrainFunction terrain, boolean preview, boolean staged)
            throws ReflectiveOperationException {
        var cache = (staged ? stagedWorkers : preview ? previewWorkers : workers).get();
        long key = ChunkPos.asLong(x >> 4, z >> 4);
        Worker worker = cache.get(key);
        if (worker == null || worker.columns >= 4096) {
            worker = new Worker(preview, staged, new ChunkPos(x >> 4, z >> 4), x, z, terrain);
            cache.put(key, worker);
            if (cache.size() > WORKERS_PER_THREAD) cache.remove(cache.keySet().iterator().next());
        }
        worker.columns++;
        worker.x = x;
        worker.z = z;
        worker.terrain = terrain;
        return worker;
    }
    /** Null keeps the raw quart lookup; bound for profiles whose surface follows the seeded zoom. */
    private volatile BiomeZoom zoom;

    private record BiomeZoom(BiomeManager ordinary, BiomeManager preview) { }

    ClientSurfaceResolver(NoiseBasedChunkGenerator generator, RandomState randomState,
                          LevelHeightAccessor heights, Registry<Biome> biomes) {
        this(generator, randomState, heights, biomes,
                new PredictionBiomeCache(generator.getBiomeSource(), randomState.sampler()));
    }

    ClientSurfaceResolver(NoiseBasedChunkGenerator generator, RandomState randomState,
                          LevelHeightAccessor heights, Registry<Biome> biomes, PredictionBiomeCache biomeCache) {
        this.generator = generator;
        this.randomState = randomState;
        this.heights = heights;
        this.biomes = biomes;
        this.biomeCache = biomeCache;
        this.previewBiomeCache = new PredictionBiomeCache(generator.getBiomeSource(), randomState.sampler());
    }

    static boolean seededZoomSurface(com.google.gson.JsonObject generatorRoot) {
        return TwilightSurfaceCompat.seededZoomSurface(generatorRoot);
    }

    /**
     * Surface rules of written terrain read biomes through the region's BiomeManager, which selects a quart per block
     * with a seeded fuzzy offset; the raw quart lookup differs near every biome edge. Workers made afterwards use it.
     */
    void bindBiomeZoom(long seed) {
        long zoomSeed = BiomeManager.obfuscateSeed(seed);
        zoom = new BiomeZoom(new BiomeManager(biomeCache::get, zoomSeed), new BiomeManager(previewBiomeCache::get, zoomSeed));
    }

    ClientColumnSample resolve(ClientColumnSample sample, int x, int z,
                                ClientTerrainSampler.TerrainFunction terrain) {
        return resolve(sample, x, z, terrain, false);
    }

    ClientColumnSample resolvePreview(ClientColumnSample sample, int x, int z,
                                      ClientTerrainSampler.TerrainFunction terrain) {
        return resolve(sample, x, z, terrain, true);
    }

    /** Evaluate every solid run, including cave floors and ceilings, against the synced rules. */
    ClientColumnSample resolveInterior(ClientColumnSample sample, int x, int z,
                                       ClientTerrainSampler.TerrainFunction terrain) {
        return resolveVolume(sample, x, z, terrain, false);
    }

    /** Uses seeded surface biomes and the first non-air height (including fluid) for slope tests.
     * A null result requires the original chunk stage. */
    ClientColumnSample resolveStagedColumn(ClientColumnSample sample, int x, int z,
                                           ClientTerrainSampler.TerrainFunction terrain) {
        if (stagedZoom == null || terrain == null || sample == null) return null;
        return resolveVolume(sample, x, z, terrain, true);
    }

    private ClientColumnSample resolveVolume(ClientColumnSample sample, int x, int z,
                                             ClientTerrainSampler.TerrainFunction terrain, boolean staged) {
        var volume = sample.volume();
        if (volume == null || volume.size() == 0) return staged ? null : sample;
        try {
            Worker worker = worker(x, z, terrain, false, staged);
            int rawTop = volume.maxY();
            Biome frozen = null;
            BlockPos.MutableBlockPos at = null;
            if (staged) {
                int y = generator.generatorSettings().value().useLegacyRandomSource() ? 0 : rawTop;
                at = new BlockPos.MutableBlockPos(x, y, z);
                var biome = worker.biomeAt(at);
                if (biome.is(Biomes.FROZEN_OCEAN) || biome.is(Biomes.DEEP_FROZEN_OCEAN)) {
                    if (Extensions.OCEAN == null || Extensions.MIN == null) return null;
                    frozen = biome.value();
                } else if (biome.is(Biomes.ERODED_BADLANDS)) {
                    if (Extensions.BADLANDS == null) return null;
                    int base = heights.getMinBuildHeight();
                    int[] rock = new int[heights.getHeight()];
                    java.util.Arrays.fill(rock, -1);
                    for (int i = 0; i < volume.size(); i++)
                        java.util.Arrays.fill(rock, volume.bottom(i) - base, volume.top(i) - base, volume.block(i));
                    BlockColumn view = new ColumnView(base, rock);
                    Extensions.BADLANDS.invokeExact(randomState.surfaceSystem(), view, x, z, rawTop, heights);
                    volume = resample(base, rock);
                }
            }
            Access.UPDATE_XZ.invokeExact(worker.context, x, z);
            int min = frozen != null ? heights.getMinBuildHeight() : volume.minY();
            int height = frozen != null ? heights.getHeight() : volume.maxY() - min;
            int[] blocks = new int[height];
            java.util.Arrays.fill(blocks, -1); // Volume sampling uses negative IDs for implicit air.
            int defaultBlock = BuiltInRegistries.BLOCK.getId(generator.generatorSettings().value().defaultBlock().getBlock());
            int water = Integer.MIN_VALUE, above = 0;
            for (int i = volume.size() - 1; i >= 0; i--) {
                if (i + 1 < volume.size() && volume.top(i) < volume.bottom(i + 1)) {
                    water = Integer.MIN_VALUE; above = 0;
                }
                int bottom = volume.bottom(i), top = volume.top(i);
                if (volume.fluid(i) != 0) {
                    if (water == Integer.MIN_VALUE) water = top;
                    java.util.Arrays.fill(blocks, bottom - min, top - min, volume.block(i));
                    continue;
                }
                int solidBottom = bottom;
                for (int j = i - 1; j >= 0 && volume.top(j) == solidBottom && volume.fluid(j) == 0; j--)
                    solidBottom = volume.bottom(j);
                for (int y = top - 1; y >= bottom; y--) {
                    if ((y & 15) == 0 && Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
                    int block = volume.block(i);
                    above++;
                    if (staged || block == defaultBlock)
                        Access.UPDATE_Y.invokeExact(worker.context, above, y - solidBottom + 1, water, x, y, z);
                    if (block == defaultBlock) {
                        BlockState state = (BlockState) Access.APPLY.invokeExact(worker.rule, x, y, z);
                        if (state != null) block = state.isAir() ? -1
                                : BuiltInRegistries.BLOCK.getId(state.getBlock());
                    }
                    blocks[y - min] = block;
                }
            }
            if (frozen != null) {
                int bottom = (int) Extensions.MIN.invokeExact(worker.context);
                BlockColumn view = new ColumnView(min, blocks);
                Extensions.OCEAN.invokeExact(randomState.surfaceSystem(), bottom, frozen, view, at, x, z, rawTop);
            }
            return resample(min, blocks).asSample();
        } catch (RuntimeException | Error failure) { throw failure; }
        catch (Throwable failure) { throw new IllegalStateException("Minecraft interior surface rules failed", failure); }
    }

    private record ColumnView(int base,int[] data) implements BlockColumn {
        public BlockState getBlock(int y) {
            int i=y-base;
            return i<0 || i>=data.length || data[i]<0 ? Blocks.AIR.defaultBlockState()
                    : BuiltInRegistries.BLOCK.byId(data[i]).defaultBlockState();
        }
        public void setBlock(int y, BlockState state) {
            int i=y-base;
            if (i>=0 && i<data.length)
                data[i] = state.isAir() ? -1 : BuiltInRegistries.BLOCK.getId(state.getBlock());
        }
    }
    private static PredictionColumnVolume resample(int min, int[] blocks) {
        return PredictionColumnVolume.sample(min, blocks.length, y -> blocks[y - min], block -> {
            var state = BuiltInRegistries.BLOCK.byId(block).defaultBlockState();
            return state.getFluidState().isEmpty() ? 0 : state.is(Blocks.LAVA) ? 2 : 1;
        });
    }
    private static final class Extensions {
        static final MethodHandle BADLANDS = find(SurfaceSystem.class, "erodedBadlandsExtension", void.class,
                BlockColumn.class, int.class, int.class, int.class, LevelHeightAccessor.class);
        static final MethodHandle OCEAN = find(SurfaceSystem.class, "frozenOceanExtension", void.class,
                int.class, Biome.class, BlockColumn.class, BlockPos.MutableBlockPos.class, int.class, int.class, int.class);
        static final MethodHandle MIN = find(Access.CONSTRUCTOR.getDeclaringClass(), "getMinSurfaceLevel", int.class);

        private static MethodHandle find(Class<?> owner, String name, Class<?> result, Class<?>... params) {
            try {
                var method = owner.getDeclaredMethod(name, params);
                if (java.lang.reflect.Modifier.isStatic(method.getModifiers()) || method.getReturnType() != result
                        || !method.trySetAccessible()) return null;
                var handle = MethodHandles.lookup().unreflect(method);
                return result == int.class ? handle.asType(MethodType.methodType(int.class, Object.class)) : handle;
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                return null;
            }
        }
    }

    private ClientColumnSample resolve(ClientColumnSample sample, int x, int z,
                                ClientTerrainSampler.TerrainFunction terrain, boolean preview) {
        try {
            Worker worker = worker(x, z, terrain, preview);
            Access.UPDATE_XZ.invokeExact(worker.context, x, z);
            int top = worker.material(sample, 0);
            int under = worker.material(sample, 1);
            int deep = worker.material(sample, 6);
            Biome biome = worker.biomeAt(new BlockPos(x, sample.hasFluid() ? sample.fluidY() : sample.surfaceY(), z)).value();
            int flags = sample.flags() & ~(ClientColumnSample.FLAG_SNOW | ClientColumnSample.FLAG_ICE);
            int weatherY = sample.hasFluid() ? sample.fluidY() - 1 : sample.surfaceY();
            if (weatherY >= heights.getMinBuildHeight() && weatherY < heights.getMaxBuildHeight()
                    && biome.coldEnoughToSnow(new BlockPos(x, weatherY, z))) {
                if (sample.hasFluid()) {
                    if (sample.fluid() == 1) flags |= ClientColumnSample.FLAG_ICE;
                } else if (sample.hasSurface() && PredictionMaterialPalette.supportsSnow(top)) {
                    // SurfaceRules produce the ground block. SnowAndFreezeFeature
                    // adds the covering layer later; expose it before decoration.
                    flags |= ClientColumnSample.FLAG_SNOW;
                }
            }
            return new ClientColumnSample(sample.surfaceY(), sample.fluidY(), sample.biomeIndex(),
                    top, sample.structureIndex(), sample.treeKind(), sample.treeDensity(), sample.treeHeight(),
                    sample.fluid(), flags, sample.groundFeatureKind(), under, deep,
                    sample.surfaceBottom(), sample.lowerTop(), sample.lowerBottom(), sample.spanFloor());
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("Minecraft surface rule evaluation failed", failure);
        }
    }

    private final class Worker {
        private final Object context;
        private final Object rule;
        private ClientTerrainSampler.TerrainFunction terrain;
        private int x;
        private int z;
        private int columns;
        private final boolean preview;
        private final BiomeManager stagedBiomes;
        private final BiomeManager zoom;

        @SuppressWarnings("unchecked")
        private Worker(boolean preview, boolean staged, ChunkPos position, int blockX, int blockZ,
                       ClientTerrainSampler.TerrainFunction initialTerrain) throws ReflectiveOperationException {
            this.stagedBiomes = staged ? stagedZoom : null;
            this.preview = preview;
            this.x = blockX;
            this.z = blockZ;
            this.terrain = initialTerrain;
            BiomeZoom bound = ClientSurfaceResolver.this.zoom;
            this.zoom = bound == null ? null : preview ? bound.preview() : bound.ordinary();
            NoiseGeneratorSettings settings = generator.generatorSettings().value();
            // Modded rules may bind terrain cells during apply(context), before
            // updateXZ. The chunk and NoiseChunk must share the queried position.
            ProtoChunk chunk = new ProtoChunk(position, UpgradeData.EMPTY, heights, biomes, null) {
                @Override public int getHeight(Heightmap.Types type, int localX, int localZ) {
                    return preview ? terrain.surfaceY(x,z) - 1
                            : terrain.surfaceY((x & ~15) + (localX & 15), (z & ~15) + (localZ & 15)) - 1;
                }
            };
            Aquifer.FluidStatus fluid = new Aquifer.FluidStatus(settings.seaLevel(), settings.defaultFluid());
            NoiseChunk noise = preview
                    ? new NoiseChunk(1, randomState, position.getMinBlockX(), position.getMinBlockZ(), settings.noiseSettings(), NO_STRUCTURES,
                            settings, (bx,by,bz) -> fluid, Blender.empty()) {
                        @Override public int preliminarySurfaceLevel(int bx, int bz) {
                            // One stable anchor per surface cell replaces four
                            // preliminary columns. Context caches these four values
                            // by 16x16 cell, so the anchor must not depend on point
                            // order within that cell. Exact workers remain unchanged.
                            return terrain.surfaceY(x & ~15,z & ~15);
                        }
                    }
                    : FreeTerraForgedCompat.withSurfaceChunk(randomState, chunk,
                        () -> NoiseChunk.forChunk(chunk, randomState, NO_STRUCTURES,
                                settings, (bx, by, bz) -> fluid, Blender.empty()));
            context = Access.CONSTRUCTOR.newInstance(randomState.surfaceSystem(), randomState, chunk, noise,
                    (Function<BlockPos, Holder<Biome>>) this::biomeAt, biomes,
                    new WorldGenerationContext(generator, heights));
            rule = ((Function<Object, Object>) (Object) settings.surfaceRule()).apply(context);
        }

        private Holder<Biome> biomeAt(BlockPos pos) {
            if (stagedBiomes != null) return stagedBiomes.getBiome(pos);
            if (zoom != null) return zoom.getBiome(pos);
            return (preview ? previewBiomeCache : biomeCache).get(pos.getX() >> 2, pos.getY() >> 2, pos.getZ() >> 2);
        }

        private int material(ClientColumnSample sample, int depth) throws Throwable {
            int y = Math.max(heights.getMinBuildHeight(), sample.surfaceY() - 1 - depth);
            int floor = sample.floating() ? sample.surfaceBottom() : heights.getMinBuildHeight();
            int water = sample.hasFluid() ? sample.fluidY() : Integer.MIN_VALUE;
            Access.UPDATE_Y.invokeExact(context, depth + 1, Math.max(1, y - floor + 1), water, x, y, z);
            BlockState state = (BlockState) Access.APPLY.invokeExact(rule, x, y, z);
            if (state == null) state = generator.generatorSettings().value().defaultBlock();
            return BuiltInRegistries.BLOCK.getId(state.getBlock());
        }
    }

    // The rule context is protected vanilla API. Resolve its signatures once;
    // workers reuse compiled rules and method handles, with no per-column lookup.
    private static final class Access {
        private static final Constructor<?> CONSTRUCTOR;
        private static final MethodHandle UPDATE_XZ;
        private static final MethodHandle UPDATE_Y;
        private static final MethodHandle APPLY;

        static {
            try {
                Class<?> contextType = Class.forName("net.minecraft.world.level.levelgen.SurfaceRules$Context");
                Class<?> ruleType = Class.forName("net.minecraft.world.level.levelgen.SurfaceRules$SurfaceRule");
                CONSTRUCTOR = contextType.getDeclaredConstructor(SurfaceSystem.class, RandomState.class,
                        ChunkAccess.class, NoiseChunk.class, Function.class, Registry.class, WorldGenerationContext.class);
                CONSTRUCTOR.setAccessible(true);
                UPDATE_XZ = method(contextType, void.class, 2);
                UPDATE_Y = method(contextType, void.class, 6);
                APPLY = method(ruleType, BlockState.class, 3);
            } catch (ReflectiveOperationException failure) {
                throw new ExceptionInInitializerError(failure);
            }
        }

        private static MethodHandle method(Class<?> owner, Class<?> result, int integers)
                throws ReflectiveOperationException {
            Class<?>[] parameters = new Class<?>[integers];
            java.util.Arrays.fill(parameters, int.class);
            for (var method : owner.getDeclaredMethods()) {
                if (method.getReturnType() == result && java.util.Arrays.equals(method.getParameterTypes(), parameters)) {
                    method.setAccessible(true);
                    return MethodHandles.lookup().unreflect(method)
                            .asType(MethodType.methodType(result, Object.class, parameters));
                }
            }
            throw new NoSuchMethodException(owner.getName() + " with " + integers + " integer arguments");
        }
    }
}
