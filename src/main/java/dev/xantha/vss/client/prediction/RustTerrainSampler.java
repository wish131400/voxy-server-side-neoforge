package dev.xantha.vss.client.prediction;

import com.google.gson.*;
import com.mojang.serialization.JsonOps;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.nio.*;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.state.BlockState;

/** Source-built Rust terrain, surface and tint backend. Work runs on prediction builders. */
final class RustTerrainSampler extends ClientTerrainSampler implements PredictionExteriorGrid, AutoCloseable {
    @Override boolean supportsFarDecorations() { return !context.interiorTerrain() || context.supportsFarDecorations(); }
    static final String ALGORITHM = "vanilla-rust-abi6-chunk-surface-r5";
    private volatile long world;
    private volatile boolean cancelled;
    private final ClientTerrainSampler context;
    private boolean javaSurface;
    private boolean javaBiomes;
    private PredictionSurfaceStage surfaceStage;
    private final java.util.concurrent.atomic.LongAdder javaSurfaceColumns = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder javaSurfaceNanos = new java.util.concurrent.atomic.LongAdder();
    private volatile boolean javaSurfaceFailed;
    private final ThreadLocal<ByteBuffer> terrainHeightInput = ThreadLocal.withInitial(() -> ByteBuffer.allocateDirect(8).order(ByteOrder.LITTLE_ENDIAN));
    private final ThreadLocal<ByteBuffer> terrainHeightOutput = ThreadLocal.withInitial(() -> ByteBuffer.allocateDirect(40).order(ByteOrder.LITTLE_ENDIAN));
    // JNI rows use the noise generator's bounds, which may differ from the dimension.
    private final int nativeMinY, nativeHeight;
    private final boolean terrablenderRouting;
    private final boolean regionalDisplay;
    private final boolean signedSqrt;
    private final BlockState[] states;
    private final int[] blocks;
    private final int[] nativeBiomeMapping;
    private volatile boolean legacyBiomeIndices;
    private final java.util.concurrent.atomic.LongAdder biomeNativeBatches = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder biomeNativePoints = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder biomeJavaFallbacks = new java.util.concurrent.atomic.LongAdder();
    private final ThreadLocal<ByteBuffer> biomePositions = ThreadLocal.withInitial(() ->
            ByteBuffer.allocateDirect(256 * 12).order(ByteOrder.LITTLE_ENDIAN));
    private final ThreadLocal<ByteBuffer> biomeResults = ThreadLocal.withInitial(() ->
            ByteBuffer.allocateDirect(256 * 4).order(ByteOrder.LITTLE_ENDIAN));
    private final String[][] featureOrder;
    private final Map<BlockState,Integer> stateIds = new IdentityHashMap<>();
    private final Map<String,Boolean> support = new ConcurrentHashMap<>();
    private final RustVegetationDescriptors.Cache featureDescriptors = new RustVegetationDescriptors.Cache();
    private final PredictionPreviewRows previewRows = new PredictionPreviewRows();
    private final PredictionTintCache tints = new PredictionTintCache(65536);
    private final java.util.concurrent.atomic.LongAdder tintNativeCalls = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder tintSeeded = new java.util.concurrent.atomic.LongAdder();
    private volatile long colorFingerprint = Long.MIN_VALUE;
    private final java.util.concurrent.atomic.LongAdder nativeFeatures = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder javaFeatures = new java.util.concurrent.atomic.LongAdder();
    enum JavaFeatureReason { TREE_MODEL, ORDER_MISMATCH, UNSUPPORTED, TRANSACTION, PROXY, UNREGISTERED }
    private final java.util.concurrent.atomic.LongAdder[] javaFeatureReasons =
            java.util.Arrays.stream(JavaFeatureReason.values()).map(ignored -> new java.util.concurrent.atomic.LongAdder())
                    .toArray(java.util.concurrent.atomic.LongAdder[]::new);
    private final java.util.concurrent.atomic.LongAdder javaWithoutWrites = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder javaFailed = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder javaFeatureNanos = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder gridCacheHits = new java.util.concurrent.atomic.LongAdder();
    final java.util.concurrent.atomic.LongAdder gridComputedPoints = new java.util.concurrent.atomic.LongAdder();
    private final it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap<int[]> points =
            new it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap<>(1024);
    private final ThreadLocal<ByteBuffer> scratch = ThreadLocal.withInitial(() -> ByteBuffer.allocateDirect(256 * 40).order(ByteOrder.LITTLE_ENDIAN));
    private final ThreadLocal<ByteBuffer> positions = ThreadLocal.withInitial(() -> ByteBuffer.allocateDirect(64 * 12).order(ByteOrder.LITTLE_ENDIAN));
    private final ThreadLocal<int[]> missingScratch = ThreadLocal.withInitial(() -> new int[64]);
    // Native ABI stays at ten ints; the Java cache appends the mapped biome identity.
    private final ThreadLocal<int[]> decodedScratch = ThreadLocal.withInitial(() -> new int[11]);
    private final ThreadLocal<int[]> surfaceBiomePositions = ThreadLocal.withInitial(() -> new int[64*3]);
    private final ThreadLocal<int[]> surfaceBiomes = ThreadLocal.withInitial(() -> new int[64]);
    private final ThreadLocal<ByteBuffer> wallColumn;

    static boolean available() { return RustWorldgenBackend.available(); }

    static ClientTerrainSampler open(DimensionProfile profile, JsonObject generator, JsonObject registries, ClientTerrainSampler context) {
        try (var shared = new RustWorldgenDocument.SharedInputs()) {
            return open(profile, generator, registries, context, shared);
        }
    }

    static ClientTerrainSampler open(DimensionProfile profile, JsonObject generator, JsonObject registries,
            ClientTerrainSampler context, RustWorldgenDocument.SharedInputs shared) {
        return open(profile, generator, registries, context, shared, null);
    }

    static ClientTerrainSampler openCellTerrain(DimensionProfile profile, JsonObject generator, JsonObject registries,
            ClientTerrainSampler context, RustWorldgenDocument.SharedInputs shared) {
        var cells = context.nativeCells();
        if (cells == null || !PredictionCellSource.supportsRawTerrain(generator, registries)) return null;
        return open(profile, generator, registries, context, shared, cells);
    }

    private static ClientTerrainSampler open(DimensionProfile profile, JsonObject generator, JsonObject registries,
            ClientTerrainSampler context, RustWorldgenDocument.SharedInputs shared, PredictionCellSource cells) {
        if (!available() || context == null) return null;
        var timing = new PredictionInitializationTiming(profile.dimension() + " native");
        long handle = 0;
        try {
            JsonObject document = RustWorldgenDocument.create(generator, registries, context, shared);
            // The callback capability is local to this world, never accepted from the wire.
            if (cells == null) document.remove("vss_ftf_cell");
            else document.addProperty("vss_ftf_cell", true);
            timing.mark("sharedInputsAndDocument");
            String serialized = document.toString();
            timing.mark("serialize");
            if (VSSClientConfig.CONFIG.debugLogging) VSSLogger.debug("VSS native document for "
                    + profile.dimension() + ": chars=" + serialized.length());
            java.util.function.Supplier<Long> create = () -> RustWorldgenBackend.create(
                    profile.seed(), BiomeManager.obfuscateSeed(profile.seed()), serialized);
            handle = cells == null ? create.get() : cells.bind(create);
            timing.mark("nativeCreate");
            RustTerrainSampler sampler = new RustTerrainSampler(handle, profile, context, shared.canonicalStates());
            if (cells != null) {
                if (sampler.nativeMinY != profile.minY() || sampler.nativeHeight != profile.height())
                    throw new IllegalStateException("Cell terrain vertical bounds mismatch");
                var result = new PredictionSurfaceTerrainSampler(context, sampler);
                timing.finish();
                handle = 0;
                return result;
            }
            sampler.configureRuntimeStages(generator,registries);
            if ((generator.has("vss_terrablender") || generator.has("vss_terrablender_end")
                    || generator.has("vss_blueprint")
                    && generator.getAsJsonObject("vss_blueprint").has("original_terrablender"))
                    && !sampler.terrablenderRouting())
                throw new IllegalStateException("Native library lacks required TerraBlender routing");
            timing.mark("stateMapping");
            sampler.colorFingerprint = colormapFingerprint(document);
            context.bindHorizontalClimate(handle, document);
            handle = 0;
            timing.finish();
            if (VSSClientConfig.CONFIG.debugLogging) VSSLogger.debug("VSS prediction backend=" + ALGORITHM + ", dimension=" + profile.dimension());
            return sampler;
        } catch (java.util.concurrent.CancellationException cancelled) {
            throw cancelled;
        } catch (Exception | LinkageError failure) {
            VSSLogger.warn("VSS native terrain snapshot rejected for " + profile.dimension()
                    + "; prediction keeps the Java sampler: " + failure);
            return null;
        } finally {
            if (handle != 0) RustWorldgenBackend.close(handle);
        }
    }

    void configureRuntimeStages(JsonObject generator,JsonObject registries) {
            javaSurface = PredictionExecutionPlan.resolve(generator, registries).javaSurface();
            javaBiomes=generator.has("vss_java_biomes");
            if (generator.has("vss_surface_stage")) {
                surfaceStage = new PredictionSurfaceStage(context, this::fillNativeChunk);
                if (!generator.has("vss_freeterraforged") && !generator.has("vss_freeterraforged_runtime"))
                    surfaceStage.enableColumns(this::rawInteriorColumn, this::wetHeight);
            }
    }

    RustTerrainSampler(long world, DimensionProfile profile, ClientTerrainSampler context) {
        this(world, profile, context, Map.of(), null);
    }

    RustTerrainSampler(long world, DimensionProfile profile, ClientTerrainSampler context,
            Map<JsonElement, BlockState> stateLookup) {
        this(world, profile, context, stateLookup, null);
    }
    RustTerrainSampler(long world, DimensionProfile profile, ClientTerrainSampler context, BlockState[] canonical) {
        this(world, profile, context, Map.of(), canonical);
    }
    private RustTerrainSampler(long world, DimensionProfile profile, ClientTerrainSampler context,
            Map<JsonElement, BlockState> stateLookup, BlockState[] canonical) {
        super(profile.seed(), profile);
        this.world = world; this.context = context;
        var timing = new PredictionInitializationTiming(profile.dimension() + " stateMapping");
        String encoded = canonical == null ? RustWorldgenBackend.describe(world) : RustWorldgenBackend.describeCompact(world);
        timing.mark("nativeDescribe");
        JsonObject described = JsonParser.parseString(encoded).getAsJsonObject();
        nativeMinY = described.get("min_y").getAsInt();
        nativeHeight = described.get("height").getAsInt();
        wallColumn = ThreadLocal.withInitial(() ->
                ByteBuffer.allocateDirect(16 + nativeHeight * 4).order(ByteOrder.LITTLE_ENDIAN));
        footprintResults = ThreadLocal.withInitial(() ->
                ByteBuffer.allocateDirect(8 * (4 + nativeHeight)).order(ByteOrder.LITTLE_ENDIAN));
        var biomeNames = described.getAsJsonArray("biome_names");
        nativeBiomeMapping = biomeNames == null ? null : new int[biomeNames.size()];
        if (biomeNames != null) {
            var palette = cacheBiomeIndices();
            for (int i=0;i<nativeBiomeMapping.length;i++)
                nativeBiomeMapping[i] = palette.getOrDefault(biomeNames.get(i).getAsString(), -1);
        }
        timing.mark("parse");
        this.signedSqrt = described.has("signed_sqrt") && described.get("signed_sqrt").getAsBoolean();
        // The native reports whether it actually replayed the TerraBlender
        // region routing; older native libraries silently ignore the section,
        // so the backend must not trust their surface materials.
        this.regionalDisplay = described.has("regional_display") && described.get("regional_display").getAsBoolean();
        this.terrablenderRouting = described.has("terrablender_routing")
                && described.get("terrablender_routing").getAsBoolean();
        var table = described.getAsJsonArray(canonical == null ? "states" : "state_sources");
        states = new BlockState[table.size()]; blocks = new int[states.length];
        if (canonical != null) {
            for (int i = 0; i < states.length; i++) {
                int source = table.get(i).getAsInt();
                if (source < -1 || source >= canonical.length) throw new IllegalArgumentException("Invalid native state source");
                if (source >= 0) states[i] = canonical[source];
            }
            for (var entry : described.getAsJsonArray("extra_states")) {
                var row = entry.getAsJsonArray(); int index = row.get(0).getAsInt();
                if (index < 0 || index >= states.length || states[index] != null)
                    throw new IllegalArgumentException("Invalid native extra state");
                states[index] = decodeState(row.get(1));
            }
        }
        for (int i = 0; i < states.length; i++) {
            if (canonical == null) {
                states[i] = stateLookup.get(table.get(i));
                if (states[i] == null) states[i] = decodeState(table.get(i));
            }
            if (states[i] == null) throw new IllegalArgumentException("Missing native state mapping");
            blocks[i] = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getId(states[i].getBlock());
            stateIds.put(states[i], i);
        }
        timing.mark("resolve");
        featureOrder = new Gson().fromJson(RustWorldgenBackend.schedule(world), String[][].class);
        timing.mark("schedule"); timing.finish();
    }
    private static BlockState decodeState(JsonElement state) {
        return BlockState.CODEC.parse(JsonOps.INSTANCE, state).getOrThrow();
    }
    long handle() { long id = world; if (id == 0 || cancelled || Thread.currentThread().isInterrupted()) throw new CancellationException("Native sampler closed/cancelled"); return id; }
    /** Whether this native context replays TerraBlender positional region routing. */
    boolean terrablenderRouting() { return terrablenderRouting; }
    BlockState[] states() { return states; }
    String[][] featureOrder() { return featureOrder; }
    RustVegetationDescriptors featureDescriptors(List<net.minecraft.world.level.levelgen.placement.PlacedFeature> features, int step) {
        handle();
        var registry = context.decorationAccess().registryOrThrow(net.minecraft.core.registries.Registries.PLACED_FEATURE);
        return featureDescriptors.get(features, step, registry, featureOrder, this::supports);
    }
    int stateId(BlockState state) { return stateIds.getOrDefault(state,-1); }
    boolean supports(String name) {
        return support.computeIfAbsent(name,key -> JsonParser.parseString(
                RustWorldgenBackend.support(handle(),new Gson().toJson(key),1))
                .getAsJsonObject().get("transactional").getAsBoolean());
    }
    /** Same immutable surface proxy used by the Rust vegetation volume. */
    BlockState proxyBlock(int x,int y,int z) {
        return proxyBlock(point(x,z), y);
    }
    /** Read-only native record; a bounded decoration job may retain it across shared-cache eviction. */
    int[] surfaceRecord(int x, int z) {
        handle();
        long key = (long)x << 32 | z & 0xffffffffL;
        synchronized(points) { var row=points.getAndMoveToLast(key); if(row!=null)return row; }
        return exactSurfacePage(x,z,1)[0];
    }
    /** Stable exact view, shared by neighboring placement attempts. No display metadata is prepared. */
    int[][] exactSurfacePage(int x,int z,int side) {
        handle();
        if(side!=1 && side!=4)throw new IllegalArgumentException("Decoration page dimensions");
        int count=side*side, pending=0;
        int[][] rows=new int[count][];
        int[] missing=missingScratch.get();
        ByteBuffer input=positions.get(),output=scratch.get();input.clear();
        synchronized(points) {
            for(int i=0;i<count;i++) {
                int xx=x+i/side,zz=z+i%side;
                rows[i]=points.getAndMoveToLast((long)xx<<32|zz&0xffffffffL);
                if(rows[i]==null) { missing[pending++]=i; input.putInt(xx).putInt(zz); }
            }
        }
        if(pending==0)return rows;
        if(timers.surfacePoints(handle(),input,output,pending)!=pending)
            throw new IllegalStateException("Incomplete exact decoration page");
        for(int n=0;n<pending;n++) {
            int i=missing[n];int[] row=rows[i]=new int[10];
            for(int j=0;j<10;j++)row[j]=output.getInt((n*10+j)*4);
            applyJavaSurface(row, x+i/side, z+i%side);
            if (javaSurface) rememberPoint((long)(x+i/side)<<32|(z+i%side)&0xffffffffL,row);
        }
        // Java surface rules may read earlier columns. Publish pure native rows in one lock.
        if (!javaSurface) synchronized (points) {
            for (int n = 0; n < pending; n++) {
                int i = missing[n];
                rememberPointLocked((long)(x+i/side)<<32|(z+i%side)&0xffffffffL, rows[i]);
            }
        }
        return rows;
    }
    /** One aligned 4x4 page in x-major order, shared with native display queries.
     * Never insert these records in the exact Java point cache. */
    int[][] decorationDisplayPage(int x, int z) {
        long id = handle();
        ByteBuffer input = positions.get(), output = scratch.get(); input.clear();
        for (int i=0;i<16;i++) input.putInt(x+i/4).putInt(z+i%4);
        if (timers.decorationPoints(id,input,output,16)!=16)
            throw new IllegalStateException("Incomplete display decoration page");
        int[][] rows = new int[16][10];
        var anchors = previewAnchors(16);
        for (int i=0;i<16;i++) {
            for (int j=0;j<10;j++) rows[i][j]=output.getInt((i*10+j)*4);
            applyJavaSurface(rows[i], x+i/4, z+i%4, SurfacePass.DISPLAY, anchors);
        }
        return rows;
    }
    // A small working set keeps neighbouring 8x8 patches in the same native chunk jobs.
    int displayRegionSize(int size) {
        return independentDisplayPoints() ? Math.min(size, 32) : size;
    }
    boolean independentDisplayPoints() {
        return regionalDisplay && !terrablenderRouting && nativeDecorationCompatible();
    }
    boolean nativeDecorationCompatible() { return !javaSurface && !javaBiomes; }

    private enum SurfacePass { EXACT, PREVIEW, DISPLAY }
    private final Runnable checkPreviewActive = this::handle;
    private final TerrainFunction probePreviewHeight = this::previewTerrainHeight;

    private PredictionPreviewAnchor previewAnchors(int count) {
        return count > 1 && surfaceStage == null && javaSurface && !javaSurfaceFailed
                ? new PredictionPreviewAnchor(checkPreviewActive, probePreviewHeight) : null;
    }

    private void applyJavaSurface(int[] row, int x, int z) { applyJavaSurface(row,x,z, SurfacePass.EXACT, null); }
    private void applyJavaSurface(int[] row, int x, int z, SurfacePass pass, PredictionPreviewAnchor anchors) {
        // Even a no-surface preview carries the native height. Display rows never seed it.
        if (anchors != null && pass == SurfacePass.PREVIEW) anchors.rememberPreview(x, z, row[0]);
        boolean complete = pass == SurfacePass.EXACT;
        if (surfaceStage != null && !complete) {
            // Full runtime rules build a NoiseChunk per sampled chunk. Sparse previews
            // paint the basic biome material; the staged pass runs the original hooks.
            row[3] |= ClientColumnSample.FLAG_SURFACE_PENDING;
            if ((row[3] & ClientColumnSample.FLAG_NO_SURFACE) == 0 && row[2] == 0) {
                int block = context.previewGroundBlock(x, row[0], z);
                if (block == ClientColumnSample.NO_BLOCK) {
                    // nativeGenerator projects Java surface rules to default stone.
                    // Only replace that placeholder, never a resolved custom material.
                    if (blocks[row[4]] != PredictionMaterialPalette.stoneIndex()) return;
                    block = PredictionMaterialPalette.grassBlockIndex();
                }
                Integer state = stateIds.get(net.minecraft.core.registries.BuiltInRegistries.BLOCK.byId(block).defaultBlockState());
                if (state != null) row[4] = state;
            }
            return;
        }
        if (!javaSurface || javaSurfaceFailed || (surfaceStage==null && (row[3] & ClientColumnSample.FLAG_NO_SURFACE) != 0)) return;
        long started = System.nanoTime();
        try {
            if(surfaceStage!=null && complete) {
                var resolved=surfaceStage.sample(x,z);
                row[0]=resolved.surfaceY();row[1]=resolved.fluidY();row[2]=resolved.fluid();row[3]=resolved.flags();
                row[4]=surfaceState(resolved.topBlockIndex());row[5]=surfaceState(resolved.underBlockIndex());row[6]=surfaceState(resolved.deepBlockIndex());
                if(row.length>10)row[10]=resolved.biomeIndex();
                javaSurfaceColumns.increment();return;
            }
            var sample = sampleRecord(row, 0);
            // Sparse previews must not trigger full native columns via Java surface height probes.
            var resolved = complete ? context.resolveSurface(sample, x, z, this::terrainHeight)
                    : context.resolvePreviewSurface(sample, x, z, new PredictionPreviewHeight(
                            checkPreviewActive, anchors != null ? anchors : probePreviewHeight,
                            pass == SurfacePass.PREVIEW, x, z, row[0]));
            int top = surfaceState(resolved.topBlockIndex()), under = surfaceState(resolved.underBlockIndex()),
                    deep = surfaceState(resolved.deepBlockIndex());
            row[4] = top; row[5] = under; row[6] = deep; row[3] = resolved.flags();
            javaSurfaceColumns.increment();
        } catch (CancellationException cancelled) { throw cancelled; }
        catch (RuntimeException failure) {
            synchronized (this) {
                if (!javaSurfaceFailed) VSSLogger.warn("VSS Java surface stage failed for " + profile().dimension()
                        + "; keeping completed Rust terrain; authoritative LOD remains preferred", failure);
                javaSurfaceFailed = true;
            }
        } finally { javaSurfaceNanos.add(System.nanoTime() - started); }
    }
    private int surfaceState(int block) {
        var state = block<0 ? Blocks.AIR.defaultBlockState() : net.minecraft.core.registries.BuiltInRegistries.BLOCK.byId(block).defaultBlockState();
        Integer index = stateIds.get(state);
        if (index == null) throw new IllegalArgumentException("Java surface state absent from native palette: " + state);
        return index;
    }
    // Height neighbours for Java rules must never recurse into the surface stage.
    private int terrainHeight(int x, int z) {
        if(surfaceStage==null) synchronized (points) {
            int[] cached = points.get((long)x<<32|z&0xffffffffL);
            if (cached != null) return cached[0];
        }
        ByteBuffer input = terrainHeightInput.get(), output = terrainHeightOutput.get();
        input.putInt(0,x).putInt(4,z);
        if (timers.surfacePoints(handle(),input,output,1)!=1) throw new IllegalStateException("Incomplete terrain height");
        return output.getInt(0);
    }
    private int previewTerrainHeight(int x, int z) {
        ByteBuffer input = terrainHeightInput.get(), output = terrainHeightOutput.get();
        input.putInt(0, x).putInt(4, z);
        handle();
        long epoch = tints.generation();
        if (previewRows.readOne(input, output, epoch)) return output.getInt(0);
        if (timers.previewPoints(handle(), input, output, 1) != 1)
            throw new IllegalStateException("Incomplete preview terrain height");
        handle();
        previewRows.scatter(input, output, 1, 0, epoch);
        return output.getInt(0);
    }

    @Override SamplingScope terrainRequest() { return context.terrainRequest(); }
    ClientColumnSample surfaceSample(int[] record) { return sampleRecord(record, 0); }
    BlockState proxyBlock(int[] c, int y) {
        if(y>=c[0]) {
            if(c[2]==0||y>=c[1]) return Blocks.AIR.defaultBlockState();
            if((c[3]&2)!=0&&y==c[1]-1) return Blocks.ICE.defaultBlockState();
            return (c[2]==2?Blocks.LAVA:Blocks.WATER).defaultBlockState();
        }
        if((c[3]&(1<<29))!=0) return Blocks.AIR.defaultBlockState();
        return states[c[y==c[0]-1?4:c[0]-1-y<4?5:6]];
    }
    /** Same proxy states as proxyBlock, searched once per constant material band. */
    int proxyHeight(int[] c, net.minecraft.world.level.levelgen.Heightmap.Types type) {
        int floor = c[0], fluid = c[1], min = profile().minY();
        int y = Math.min(Math.max(floor, fluid) - 1, min + profile().height() - 1);
        var opaque = type.isOpaque();
        while (y >= min) {
            if (opaque.test(proxyBlock(c, y))) return y + 1;
            if (y >= floor) {
                if (c[2] == 0 || y >= fluid) y = floor - 1;
                else if ((c[3] & 2) != 0 && y == fluid - 1) y--;
                else y = floor - 1;
            } else if ((c[3] & (1 << 29)) != 0) break;
            else if (y == floor - 1) y--;
            else if ((long) floor - 1 - y < 4) y = floor - 5;
            else break;
        }
        return min;
    }
    private int[] colors(int x,int y,int z) {
        if(javaBiomes)return new int[]{context.surfaceColor(x,y,z),context.foliageColor(x,y,z),context.waterTint(x,y,z)};
        handle();
        long generation = tints.generation();
        long key = BlockPos.asLong(x,y,z);
        int[] cached = tints.get(key);
        if (cached != null) return cached;
        ByteBuffer out = scratch.get();
        tintNativeCalls.increment();
        if(timers.tints(handle(),x,y,z,out)!=3) throw new IllegalStateException("Incomplete native tint");
        int[] value={out.getInt(0),out.getInt(4),out.getInt(8)};
        tints.put(key, value, generation);
        return value;
    }
    /** Native record colors belong to fluidY-1 on wet columns, surfaceY otherwise.
     * Seed only that exact position: surface/foliage below water and water at fluidY
     * must still query their own biome. Never alias those two heights. */
    void rememberColors(int x, int z, int[] data, long generation) {
        // Display grids may interpolate interior height/color; those records must
        // never populate the exact-position tint cache used by fine terrain.
        if (javaBiomes || (data[3] & ClientColumnSample.FLAG_APPROXIMATE) != 0) return;
        int y = data[2] != 0 ? data[1] - 1 : data[0];
        if (tints.put(BlockPos.asLong(x,y,z), new int[]{data[7],data[8],data[9]}, generation)) tintSeeded.increment();
    }
    long tintGeneration() { return tints.generation(); }
    long tintNativeCalls() { return tintNativeCalls.sum(); }
    private static void surfaceBiomePosition(int[] queries,int at,int x,int z,int floor,int water,int fluid) {
        queries[at*3]=x>>2;
        queries[at*3+1]=((fluid!=0?water:floor)-1)>>2;
        queries[at*3+2]=z>>2;
    }
    private final PredictionSamplingTimers timers = new PredictionSamplingTimers();
    private final ThreadLocal<PredictionBiomeBatch> biomeBatch = ThreadLocal.withInitial(PredictionBiomeBatch::new);

    @Override java.util.Map<String, ?> samplingPerformance() {
        var stats = timers.snapshot();
        stats.put("compiledClimate", context.compiledClimateStats());
        stats.put("previewRowHits", previewRows.hits());
        stats.put("javaSurfaceNanos", javaSurfaceNanos.sum());
        if (surfaceStage != null) exterior.describe(stats);
        if (surfaceStage != null) stats.put("surfaceChunks", surfaceStage.performanceSnapshot());
        return stats;
    }

    private void javaBiomeIndices(int[] xyz, int count, int[] indices) {
        long start = System.nanoTime();
        try { context.sampleBiomeIndices(xyz, count, indices); }
        finally { timers.javaBiome.add(System.nanoTime() - start); }
    }

    private void surfaceBiomeIndices(int[] queries, int count, int[] indices, boolean dense) {
        if (!javaBiomes && (nativeBiomeMapping == null || legacyBiomeIndices)) {
            Arrays.fill(indices, 0, count, -1); // Preserve deferred Java resolution for older libraries.
            return;
        }
        PredictionBiomeBatch batch = dense && count > 1 ? biomeBatch.get() : null;
        int unique = batch == null ? count : batch.compact(queries, count);
        if (javaBiomes) javaBiomeIndices(queries, unique, indices);
        else sampleBiomeIndices(queries, unique, indices);
        if (unique < count) {
            batch.expand(indices, count);
            timers.biomeReused.add(count - unique);
        }
    }
    @Override void sampleBiomeIndices(int[] quartPositions, int count, int[] indices) {
        handle();
        if (javaBiomes || nativeBiomeMapping == null || legacyBiomeIndices) {
            biomeJavaFallbacks.add(count);
            javaBiomeIndices(quartPositions, count, indices);
            return;
        }
        ByteBuffer input=biomePositions.get(), output=biomeResults.get();
        for (int start=0;start<count;start+=256) {
            int batch=Math.min(256,count-start);
            input.clear();
            for (int i=0;i<batch*3;i++) input.putInt(quartPositions[start*3+i]);
            try {
                if (timers.biomeIndices(handle(),input,output,batch)!=batch)
                    throw new IllegalStateException("Incomplete native biome batch");
            } catch (UnsatisfiedLinkError olderLibrary) {
                legacyBiomeIndices=true;
                biomeJavaFallbacks.add(count);
                javaBiomeIndices(quartPositions,count,indices);
                return;
            }
            biomeNativeBatches.increment(); biomeNativePoints.add(batch);
            for (int i=0;i<batch;i++) {
                int nativeIndex=output.getInt(i*4);
                if (nativeIndex<0 || nativeIndex>=nativeBiomeMapping.length)
                    throw new IllegalStateException("Invalid native biome index");
                indices[start+i]=nativeBiomeMapping[nativeIndex];
            }
        }
        // A valid native biome may be absent from an external/legacy persisted palette.
        // Resolve only those entries through the compatibility context.
        for (int i=0;i<count;i++) if (indices[i]<0) {
            int[] point={quartPositions[i*3],quartPositions[i*3+1],quartPositions[i*3+2]};
            int[] fallback=new int[1];
            biomeJavaFallbacks.increment();
            javaBiomeIndices(point,1,fallback); indices[i]=fallback[0];
        }
    }
    @Override long colorCacheFingerprint() { return colorFingerprint; }
    private volatile boolean legacyPossibleBiomes;
    private final ThreadLocal<ByteBuffer> possibleBiomeResults = new ThreadLocal<>();
    java.util.BitSet possibleBiomes(int minX, int minZ, int maxX, int maxZ) {
        long id = handle();
        if (javaBiomes || legacyPossibleBiomes || nativeBiomeMapping == null || legacyBiomeIndices) return null;
        long nx = (long) maxX - minX + 1, nz = (long) maxZ - minZ + 1;
        if (nx <= 0 || nz <= 0 || nx > 32 || nz > 32
                || minX < -7_500_000 || maxX > 7_500_000 || minZ < -7_500_000 || maxZ > 7_500_000)
            return null;
        ByteBuffer output = possibleBiomeResults.get();
        if (output == null) {
            output = ByteBuffer.allocateDirect(Math.max(1, nativeBiomeMapping.length) * Integer.BYTES)
                    .order(ByteOrder.LITTLE_ENDIAN);
            possibleBiomeResults.set(output);
        }
        int count;
        try { count = timers.possibleBiomes(id,minX,minZ,maxX,maxZ,output); }
        catch (UnsatisfiedLinkError olderLibrary) { legacyPossibleBiomes = true; return null; }
        if (count < 0) return null;
        if (count > nativeBiomeMapping.length) throw new IllegalStateException("Invalid biome certificate count");
        var found = new java.util.BitSet();
        for (int i=0;i<count;i++) {
            int nativeIndex = output.getInt(i*4);
            if (nativeIndex < 0 || nativeIndex >= nativeBiomeMapping.length)
                throw new IllegalStateException("Invalid biome certificate index");
            int mapped = nativeBiomeMapping[nativeIndex];
            if (mapped < 0) return null;
            found.set(mapped);
        }
        return found;
    }
    private static long colormapFingerprint(JsonObject maps) {
        return ((long) maps.get("grass_colormap").hashCode() << 32)
                ^ Integer.toUnsignedLong(maps.get("foliage_colormap").hashCode());
    }
    synchronized void reloadColormaps() throws java.io.IOException {
        replaceColormaps(RustWorldgenDocument.colormaps());
    }
    synchronized void replaceColormaps(JsonObject maps) {
        RustWorldgenBackend.colormaps(handle(),maps.toString());
        colorFingerprint=colormapFingerprint(maps);tints.clear();
        previewRows.clear(tints.generation());
        synchronized(points) {points.clear();}
    }
    void nativeFeatureCompleted() {nativeFeatures.increment();}
    void javaFeatureCompleted(JavaFeatureReason reason, int writes, boolean success, long nanos) {
        javaFeatures.increment();
        javaFeatureReasons[reason.ordinal()].increment();
        if (writes == 0) javaWithoutWrites.increment();
        if (!success) javaFailed.increment();
        javaFeatureNanos.add(nanos);
    }

    private String javaFeatureDiagnostics() {
        var out = new StringBuilder("javaPlacement={ms=").append(javaFeatureNanos.sum()/1_000_000)
                .append(",withoutWrites=").append(javaWithoutWrites.sum()).append(",failed=").append(javaFailed.sum());
        for (var reason : JavaFeatureReason.values())
            out.append(',').append(reason.name()).append('=').append(javaFeatureReasons[reason.ordinal()].sum());
        return out.append('}').toString();
    }
    boolean signedSqrt() { return signedSqrt; }

    String diagnostics() {return "backend="+ALGORITHM+",nativeFeatures="+nativeFeatures.sum()+",compatibilityFeatures="+javaFeatures.sum()
            +","+javaFeatureDiagnostics()
            +",surfaceStage={java="+javaSurface+",runtime="+(surfaceStage!=null)+",runtimeChunks="+runtimeSurfaceChunks()+",runtimeFailures="+(surfaceStage==null?0:surfaceStage.failures())+",failed="+javaSurfaceFailed+",columns="+javaSurfaceColumns.sum()+",ms="+javaSurfaceNanos.sum()/1_000_000+"}"
            +",tintCache={"+tints.diagnostics()+",nativeCalls="+tintNativeCalls.sum()+",seeded="+tintSeeded.sum()+"}"
            +",gridCacheHits="+gridCacheHits.sum()+",gridSubmittedPoints="+gridComputedPoints.sum()
            +",biomeIdentity={nativeBatches="+biomeNativeBatches.sum()+",nativePoints="+biomeNativePoints.sum()
            +",javaFallbacks="+biomeJavaFallbacks.sum()+"}"
            +","+RustVegetationStage.diagnostics()+","+featureDescriptors.diagnostics()+",groundQueries="+groundDiagnostics();}
    private String groundDiagnostics() {
        long id=world;
        if(id==0 || cancelled) return "closed";
        try { return RustWorldgenBackend.decorationQueryStats(id); }
        catch (IllegalArgumentException closed) { return "closed"; }
    }

    private int[] point(int x, int z) {
        int[] raw=surfaceRecord(x,z);
        if(raw.length==11)return raw;
        long generation=tints.generation();
        int[] data=Arrays.copyOf(raw,11);
        int[] queries=surfaceBiomePositions.get(),indices=surfaceBiomes.get();
        surfaceBiomePosition(queries,0,x,z,data[0],data[1],data[2]);
        surfaceBiomeIndices(queries,1,indices,false);data[10]=indices[0];
        rememberColors(x,z,data,generation);
        rememberPoint((long)x<<32|z&0xffffffffL,data);
        return data;
    }
    private void rememberPoint(long key,int[] data) {
        synchronized (points) { rememberPointLocked(key, data); }
    }
    private void rememberPointLocked(long key, int[] data) {
        // An in-flight raw page must not downgrade a concurrently completed record.
        int[] old=points.get(key);
        if(old==null || old.length<=data.length)points.putAndMoveToLast(key,data);
        // Retain a 258x258 grid plus decoration neighbors without growing the
        // 131072-slot table (0.75 load factor, one transient insert before eviction).
        while(points.size()>98303)points.removeFirst();
    }
    ClientColumnSample[] sampleGrid(int x,int z,int spacing,int axis) {
        return sampleGrid(x, z, spacing, axis, axis, new ClientColumnSample[axis * axis], false, false, false);
    }
    ClientColumnSample[] sampleGrid(int x,int z,int spacing,int width,int height) {
        return sampleGrid(x,z,spacing,width,height,new ClientColumnSample[width * height], false, false, false);
    }
    ClientColumnSample[] sampleGrid(int x,int z,int spacing,int width,int height,ClientColumnSample[] retained) {
        return sampleGrid(x,z,spacing,width,height,retained,false,false,true);
    }
    ClientColumnSample[] sampleGrid(int x,int z,int spacing,int width,int height,ClientColumnSample[] retained,boolean preview) {
        return sampleGrid(x,z,spacing,width,height,retained,preview,false,true);
    }
    ClientColumnSample[] sampleDisplayGrid(int x,int z,int spacing,int width,int height,ClientColumnSample[] retained) {
        return sampleGrid(x,z,spacing,width,height,retained,false,true,true);
    }
    /** Fills one window of the tile builder's task-owned grid without copying its references. */
    ClientColumnSample[] sampleGridInPlace(int x,int z,int spacing,int width,int height,
                                           ClientColumnSample[] retained,int offset,int rowStride,boolean preview) {
        return sampleGrid(x,z,spacing,width,height,retained,offset,rowStride,preview,false);
    }
    // Only a staged basic preview may combine interpolated display misses with server hints.
    ClientColumnSample[] sampleBasicPreviewGridInPlace(int x,int z,int spacing,int width,int height,
                                                       ClientColumnSample[] retained,int offset,int rowStride) {
        return sampleGrid(x,z,spacing,width,height,retained,offset,rowStride,true,true);
    }
    ClientColumnSample[] sampleDisplayGridInPlace(int x,int z,int spacing,int width,int height,
                                                  ClientColumnSample[] retained,int offset,int rowStride) {
        return sampleGrid(x,z,spacing,width,height,retained,offset,rowStride,false,true);
    }
    private ClientColumnSample[] sampleGrid(int x,int z,int spacing,int width,int height,
                                            ClientColumnSample[] retained,boolean preview,boolean display,
                                            boolean copyRetained) {
        if(width<1||width>8||height<1||height>8||spacing<1) throw new IllegalArgumentException("Native grid dimensions");
        if(retained.length!=width*height) throw new IllegalArgumentException("Retained grid dimensions");
        return sampleGrid(x,z,spacing,width,height,copyRetained ? retained.clone() : retained,0,width,preview,display);
    }
    private ClientColumnSample[] sampleGrid(int x,int z,int spacing,int width,int height,
                                            ClientColumnSample[] result,int offset,int rowStride,
                                            boolean preview,boolean display) {
        return sampleGrid(x,z,spacing,width,height,result,offset,rowStride,preview,display,null,0);
    }

    /** Speculative heights never populate the normal preview rows, points or tint caches. */
    void sampleHeightGrid(GpuPreviewQueue.Grid grid, int[] heights, ClientColumnSample[] draft,
                          java.util.function.BooleanSupplier current) {
        int side = GpuTerrainKernel.SIDE;
        if (heights.length != side * side || draft.length != heights.length)
            throw new IllegalArgumentException("Preview grid dimensions");
        for (int row = 0; row < side; row += 64 / side) {
            if (!current.getAsBoolean()) throw new CancellationException();
            int offset = row * side;
            sampleGrid(grid.blockX(offset), grid.blockZ(offset), grid.step(), side, Math.min(64 / side, side - row),
                    draft, offset, side, true, false, heights, offset);
        }
    }

    private ClientColumnSample[] sampleGrid(int x,int z,int spacing,int width,int height,
                                            ClientColumnSample[] result,int offset,int rowStride,
                                            boolean preview,boolean display,int[] heights,int hintOffset) {
        boolean gpuBatch = heights != null && !display;
        if(width<1 || width>(preview && !display ? GpuTerrainKernel.SIDE : 8) || height<1 || height>8 || width*height>64 || spacing<1)
            throw new IllegalArgumentException("Native grid dimensions");
        if(offset<0||rowStride<width||(long)offset+(long)(height-1)*rowStride+width>result.length)
            throw new IllegalArgumentException("Retained grid window");
        handle(); // Cached requests must still honor world cancellation.
        ByteBuffer input=positions.get(),output=scratch.get();input.clear();
        int[] missing=missingScratch.get();
        int count=0;
        for(int i=0;i<width*height;i++) {
            int target=offset+i/width*rowStride+i%width;
            if (gpuBatch) {
                if (result[target] == null) missing[count++] = i;
                continue;
            }
            if (preview && display && result[target] != null && result[target].terrainHint()
                    && result[target].surfacePending()) continue;
            if(result[target]!=null && !(display ? result[target].reusableForDisplay() : result[target].reusableFor(preview))) result[target]=null;
            if(result[target]!=null) continue;
            int xx=x+i%width*spacing,zz=z+i/width*spacing;
            long key=(long)xx<<32|zz&0xffffffffL;
            int[] cached;
            // Display observations never depend on which exact columns decoration prefetched.
            if (display) cached = null;
            else synchronized (points) { cached = points.getAndMoveToLast(key); }
            if (cached != null && (!preview || cached.length != 10)) {
                result[target] = sampleRecord(cached.length == 10 ? point(xx, zz) : cached, 0);
                continue;
            }
            missing[count++]=i;
        }
        // Refinement grids share aligned columns with their parents. Only
        // submit cache misses; previously every stage recomputed those columns.
        gridCacheHits.add(width*height-count);
        if(count==0) return result;
        // Surface refinement computes only requested columns. The native
        // batch shares noise/aquifer context without generating a full chunk.
        for(int n=0;n<count;n++) {
            int i=missing[n],xx=x+i%width*spacing,zz=z+i/width*spacing;
            input.putInt(xx).putInt(zz);
            if (heights != null) {
                int stride = display ? GpuTerrainKernel.REGION : rowStride;
                int h = heights[hintOffset + i / width * stride + i % width];
                input.putInt(GpuPreviewQueue.needsCpu(h) ? Integer.MIN_VALUE : h);
            }
        }
        long tintGeneration = tints.generation();
        boolean gridResult = false;
        int written;
        if (display && width == 8 && height == 8 && spacing <= 4 && count < 64
                && count > (spacing >= 4 ? 36 : 32) && !legacyDisplayGrid) {
            long mask = 0;
            for (int n = 0; n < count; n++) mask |= 1L << missing[n];
            try {
                written = timers.displayGrid(handle(), x, z, spacing, mask, output);
                if (written != 64) throw new IllegalStateException("Incomplete native display grid");
                gridResult = true;
            } catch (UnsatisfiedLinkError olderLibrary) {
                legacyDisplayGrid = true;
            }
        }
        long reused = preview && !display && !gpuBatch ? previewRows.gather(input, output, count, tintGeneration) : 0;
        int requested = count - Long.bitCount(reused);
        written=gridResult ? count : display ? timers.displayPoints(handle(),input,output,count,heights != null)
                : preview ? (requested == 0 ? 0 : timers.previewPoints(handle(),input,output,requested,gpuBatch))
                : timers.surfacePoints(handle(),input,output,count);
        if(written!=requested) throw new IllegalStateException("Incomplete native grid");
        if (preview && !display && !gpuBatch) {
            handle();
            previewRows.scatter(input, output, count, reused, tintGeneration);
            gridCacheHits.add(count - requested);
        }
        int[] queries=surfaceBiomePositions.get(), indices=surfaceBiomes.get();
        for (int n=0;n<count;n++) {
            int i=missing[n],record=(gridResult?i:n)*40;
            surfaceBiomePosition(queries,n,x+i%width*spacing,z+i/width*spacing,
                    output.getInt(record),output.getInt(record+4),output.getInt(record+8));
        }
        surfaceBiomeIndices(queries,count,indices,spacing < 4);
        int[] decoded=decodedScratch.get();
        gridComputedPoints.add(requested);
        // With spacing >= 16 no two grid positions share a preliminary cell.
        var anchors = (preview || display) && spacing < 16 ? previewAnchors(count) : null;
        for(int n=0;n<count;n++) {
            int i=missing[n];
            for(int j=0;j<10;j++) decoded[j]=output.getInt(((gridResult ? i : n)*10+j)*4);
            decoded[10]=indices[n];
            int xx=x+i%width*spacing,zz=z+i/width*spacing;
            applyJavaSurface(decoded,xx,zz, display ? SurfacePass.DISPLAY : preview ? SurfacePass.PREVIEW : SurfacePass.EXACT, anchors);
            if (gpuBatch) decoded[3] |= ClientColumnSample.FLAG_SPARSE_PREVIEW;
            else rememberColors(xx,zz,decoded,tintGeneration);
            boolean cache = !preview && !display && (decoded[3] & ClientColumnSample.FLAG_APPROXIMATE)==0;
            int[] data = cache ? java.util.Arrays.copyOf(decoded, decoded.length) : decoded;
            if(cache) rememberPoint((long)xx<<32|zz&0xffffffffL,data);
            result[offset+i/width*rowStride+i%width]=sampleRecord(data,0);
        }
        // Column lookups use native scratch buffers. Finish decoding the entire batch first.
        if (!gpuBatch && (preview || display) && surfaceStage != null && surfaceStage.columns != null)
            surfaceStage.columns.preview(x, z, spacing, width, missing, count, result, offset, rowStride);
        return result;
    }
    void sampleDisplayHeights(int x,int z,int step,ClientColumnSample[] out,int offset,int stride,
                              int[] heights,int hintOffset) {
        if (step < 8 || heights.length != GpuTerrainKernel.REGION * GpuTerrainKernel.REGION)
            throw new IllegalArgumentException("Display height grid");
        sampleGrid(x,z,step,8,8,out,offset,stride,false,true,heights,hintOffset);
    }

    /** Arbitrary stable display anchors, batched without regular-grid interpolation. */
    void sampleDisplayPoints(int[] xz, int count, ClientColumnSample[] result) {
        if(count<1 || count>64 || xz.length<count*2 || result.length<count)
            throw new IllegalArgumentException("Native display points");
        ByteBuffer input=positions.get(),output=scratch.get();input.clear();
        for(int i=0;i<count*2;i++)input.putInt(xz[i]);
        long tintGeneration=tints.generation();
        if(timers.displayPoints(handle(),input,output,count)!=count)
            throw new IllegalStateException("Incomplete native display points");
        int[] queries=surfaceBiomePositions.get(),indices=surfaceBiomes.get();
        for(int i=0;i<count;i++)surfaceBiomePosition(queries,i,xz[i*2],xz[i*2+1],
                output.getInt(i*40),output.getInt(i*40+4),output.getInt(i*40+8));
        surfaceBiomeIndices(queries,count,indices,true);
        int[] decoded=decodedScratch.get();
        gridComputedPoints.add(count);
        var anchors = previewAnchors(count);
        for(int i=0;i<count;i++) {
            for(int j=0;j<10;j++)decoded[j]=output.getInt((i*10+j)*4);
            decoded[10]=indices[i];
            applyJavaSurface(decoded,xz[i*2],xz[i*2+1], SurfacePass.DISPLAY, anchors);
            rememberColors(xz[i*2],xz[i*2+1],decoded,tintGeneration);
            result[i]=sampleRecord(decoded,0);
        }
    }
    private volatile boolean legacyDisplayGrid;
    @Override public ClientColumnSample sample(int x, int z) {
        return sampleRecord(point(x,z),0);
    }
    private ClientColumnSample sampleRecord(int[] data,int i) {
        return new ClientColumnSample(data[i], data[i+1], data.length>i+10?data[i+10]:-1, blocks[data[i+4]], 0, 0, 0, 0,
                data[i+2], data[i+3], 0, blocks[data[i+5]], blocks[data[i+6]],
                ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN);
    }
    @Override public ClientColumnSample sampleSurface(int x, int z) { return sample(x, z); }
    @Override public ClientColumnSample samplePreview(int x, int z) { return samplePreview(x, z, 1); }
    @Override public ClientColumnSample samplePreview(int x, int z, int step) {
        return sampleGrid(x, z, step, 1, 1, new ClientColumnSample[1], true, false, false)[0];
    }
    @Override PredictionColumnVolume exteriorColumn(int x, int z) {
        if(surfaceStage!=null)return surfaceStage.column(x,z);
        // Occupancy needs no biome/surface-rule pass or four neighboring surface queries.
        ByteBuffer input = positions.get(), output = wallColumn.get();
        input.putInt(0, x).putInt(4, z);
        if (timers.columns(handle(), input, output, 1) != 1)
            throw new IllegalStateException("Incomplete native exterior column");
        int min = nativeMinY, height = output.getInt(12);
        if (height != nativeHeight) throw new IllegalStateException("Exterior column height mismatch");
        int rock = PredictionMaterialPalette.stoneIndex();
        return PredictionColumnVolume.sample(min, height,
                y -> states[output.getInt(16 + (y - min) * 4)].isAir() ? -1 : rock, ignored -> 0);
    }
    private volatile boolean legacyExteriorBackend;
    private volatile boolean legacyExteriorBatch;
    private final ThreadLocal<ByteBuffer> footprintRequests = ThreadLocal.withInitial(() ->
            ByteBuffer.allocateDirect(8 * 20).order(ByteOrder.LITTLE_ENDIAN));
    private final ThreadLocal<ByteBuffer> footprintResults;
    @Override boolean[][] exteriorFootprints(int[] x, int[] z, int step, int[] bottom, int[] top, int count,
                                               java.util.function.BooleanSupplier valid) {
        if (surfaceStage!=null || count < 2 || legacyExteriorBatch || legacyExteriorBackend)
            return super.exteriorFootprints(x, z, step, bottom, top, count, valid);
        if (!valid.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new CancellationException();
        ByteBuffer input = footprintRequests.get(), output = footprintResults.get();
        for (int index = 0; index < count; index++) {
            int offset = index * 20;
            input.putInt(offset, x[index]).putInt(offset + 4, z[index]).putInt(offset + 8, step)
                    .putInt(offset + 12, bottom[index]).putInt(offset + 16, top[index]);
        }
        final int result;
        try { result = timers.exteriorFootprints(handle(), input, output, count); }
        catch (UnsatisfiedLinkError olderLibrary) {
            legacyExteriorBatch = true;
            return super.exteriorFootprints(x, z, step, bottom, top, count, valid);
        }
        if (!valid.getAsBoolean() || Thread.currentThread().isInterrupted()) throw new CancellationException();
        if (result == -2) return super.exteriorFootprints(x, z, step, bottom, top, count, valid);
        if (result != count) throw new IllegalStateException("Incomplete native exterior batch");
        boolean[][] footprints = new boolean[count][];
        int stride = 4 + nativeHeight;
        for (int index = 0; index < count; index++) {
            int start = index * stride, length = output.getInt(start);
            if (length == 0) continue;
            if (length != top[index] - bottom[index]) throw new IllegalStateException("Exterior batch height mismatch");
            footprints[index] = new boolean[length];
            for (int height = 0; height < length; height++) footprints[index][height] = output.get(start + 4 + height) != 0;
        }
        return footprints;
    }
    @Override boolean[] exteriorFootprint(int x, int z, int step, int bottom, int top,
                                          java.util.function.BooleanSupplier valid) {
        if (top <= bottom) return null;
        if (!valid.getAsBoolean() || Thread.currentThread().isInterrupted())
            throw new java.util.concurrent.CancellationException();
        if (surfaceStage!=null || legacyExteriorBackend) return super.exteriorFootprint(x, z, step, bottom, top, valid);
        ByteBuffer output = wallColumn.get();
        final int count;
        try { count = timers.exteriorFootprint(handle(), x, z, step, bottom, top, output); }
        catch (UnsatisfiedLinkError oldLibrary) {
            legacyExteriorBackend = true;
            return super.exteriorFootprint(x, z, step, bottom, top, valid);
        }
        if (!valid.getAsBoolean() || Thread.currentThread().isInterrupted())
            throw new java.util.concurrent.CancellationException();
        if (count == -2) {
            legacyExteriorBackend = true;
            return super.exteriorFootprint(x, z, step, bottom, top, valid);
        }
        if (count == 0) return null;
        if (count != top - bottom) throw new IllegalStateException("Exterior footprint height mismatch");
        boolean[] occupied = new boolean[count];
        for (int i = 0; i < count; i++) occupied[i] = output.get(i) != 0;
        return occupied;
    }
    @Override void refineSurfaceChunk(int baseX,int baseZ,int step,int grid,ClientColumnSample[] samples,
            int fromX,int toX,int fromZ,int toZ,java.util.function.BooleanSupplier current) {
        if(surfaceStage!=null)surfaceStage.refineChunk(baseX,baseZ,step,grid,samples,fromX,toX,fromZ,toZ,current);
        else super.refineSurfaceChunk(baseX,baseZ,step,grid,samples,fromX,toX,fromZ,toZ,current);
    }
    @Override ClientColumnSample sampleInterior(int x, int z) {
        if(surfaceStage!=null)return surfaceStage.sample(x,z);
        ByteBuffer input = positions.get(), output = wallColumn.get();
        input.putInt(0, x).putInt(4, z);
        if (timers.interiorColumns(handle(), input, output, 1) != 1)
            throw new IllegalStateException("Incomplete native interior column");
        int min = nativeMinY, height = output.getInt(12);
        if (height != nativeHeight) throw new IllegalStateException("Interior column height mismatch");
        var result = PredictionColumnVolume.sample(min, height, y -> {
            int state = output.getInt(16 + (y - min) * 4);
            return states[state].isAir() ? -1 : blocks[state];
        }, block -> {
            var state = net.minecraft.core.registries.BuiltInRegistries.BLOCK.byId(block).defaultBlockState();
            return state.getFluidState().isEmpty() ? 0 : state.is(Blocks.LAVA) ? 2 : 1;
        }).asSample();
        return javaSurface && !javaSurfaceFailed ? context.resolveInterior(result,x,z,this::terrainHeight) : result;
    }
    @Override ClientColumnSample wallEvidence(int x, int z, ClientColumnSample sample) {
        if (surfaceStage!=null || cancelled || world == 0) return sample;
        ByteBuffer input = positions.get();
        ByteBuffer output = wallColumn.get();
        input.putInt(0, x).putInt(4, z);
        if (timers.columns(world, input, output, 1) != 1) return sample;
        return PredictionWallEvidence.inspect(sample, nativeMinY, y -> {
            if (y < nativeMinY || y >= nativeMinY + nativeHeight) return false;
            var state = states[output.getInt(16 + (y - nativeMinY) * 4)];
            return !state.isAir() && state.getFluidState().isEmpty();
        });
    }
    @Override public ClientColumnSample sampleForLod(int x, int z, int step) { return sample(x, z); }
    @Override ClientColumnSample sampleDisplay(int x, int z) {
        // Additional hashed placement candidates use the same terrain view as the batched anchors.
        if (surfaceStage == null) return super.sampleDisplay(x, z);
        return sampleDisplayGridInPlace(x, z, 1, 1, 1, new ClientColumnSample[1], 0, 1)[0];
    }
    // Sparse points compute full-height density and surface neighbours. Publish
    // initial horizon coverage before paying for a complete 4,356-point grid.
    @Override int initialTerrainCellAxis(int lod) { return PredictionWorkOrder.initialCellAxis(lod); }
    @Override public int surfaceY(int x, int z) { return point(x,z)[0]; }
    @Override public int groundY(int x, int z) { return surfaceY(x,z); }
    @Override public int surfaceColor(int x, int y, int z) { return colors(x,y,z)[0]; }
    @Override public int foliageColor(int x, int y, int z) { return 0xff000000 | colors(x,y,z)[1]; }
    @Override public int waterTint(int x, int y, int z) { return 0xb2000000 | colors(x,y,z)[2]; }
    @Override public boolean exactWorldgen() { return true; }
    @Override boolean stagedSurface() { return surfaceStage != null; }

    @Override boolean preferChunkSurfaceGrid(int stepBlocks) {
        // Dense requests need the entire chunk. Skip the approximate grid and run the surface hooks once.
        return surfaceStage != null && stepBlocks == 1;
    }
    @Override boolean basicInteriorTerrain() { return context.interiorTerrain(); }
    @Override ClientColumnSample sampleBasicInterior(int x,int z) {
        return PredictionSurfaceRefinement.basic(context.resolveInterior(rawInteriorColumn(x, z), x, z, this::terrainHeight));
    }

    void bindColumnHistory(java.nio.file.Path world) {
        if (surfaceStage != null && surfaceStage.columns != null) surfaceStage.columns.bind(world, this);
    }

    private int wetHeight(int x, int z) {
        // Staged terrainHeight always refreshes both native height fields.
        return Math.max(terrainHeight(x, z), terrainHeightOutput.get().getInt(4));
    }

    private ClientColumnSample rawInteriorColumn(int x, int z) {
        // Full occupancy is still required for ceiling worlds and floating islands.
        ByteBuffer input=positions.get(),output=wallColumn.get();input.putInt(0,x).putInt(4,z);
        if(timers.columns(handle(),input,output,1)!=1)throw new IllegalStateException("Incomplete basic column");
        if(output.getInt(12)!=nativeHeight)throw new IllegalStateException("Basic column height mismatch");
        return PredictionColumnVolume.sample(nativeMinY,nativeHeight,y->{
            int state=output.getInt(16+(y-nativeMinY)*4);return states[state].isAir()?-1:blocks[state];
        },block->{var state=net.minecraft.core.registries.BuiltInRegistries.BLOCK.byId(block).defaultBlockState();
            return state.getFluidState().isEmpty()?0:state.is(Blocks.LAVA)?2:1;}).asSample();
    }
    @Override boolean interiorTerrain() { return surfaceStage!=null || context.interiorTerrain(); }
    long runtimeSurfaceChunks() { return surfaceStage==null?0:surfaceStage.builds(); }
    private final ThreadLocal<ByteBuffer[]> surfaceChunkBuffers=new ThreadLocal<>();
    @Override void reuseSurfaceGrid(int baseX, int baseZ, int step, int grid, ClientColumnSample[] samples,
                          java.util.function.BooleanSupplier current) {
        if (surfaceStage != null) surfaceStage.reuseGrid(baseX, baseZ, step, grid, samples, current);
    }
    private final PredictionExteriorBatch exterior = new PredictionExteriorBatch();

    @Override public boolean fillExterior(int x, int z, int chunks, ClientColumnSample[] samples,
            int offset, int stride, java.util.function.BooleanSupplier current) {
        return exterior.fill(this, surfaceStage, () -> true, x, z, chunks, samples, offset, stride, current);
    }

    ExteriorRegion exteriorRegion(int x, int z, int chunks, java.util.function.BooleanSupplier current) {
        var data = RustWorldgenBackend.exteriorRegion(handle(), x, z, chunks, current);
        return data == null ? null : new ExteriorRegion(data, chunks, nativeHeight, nativeMinY, states);
    }

    private volatile boolean legacyRawChunk;
    private final ThreadLocal<ByteBuffer> rawChunkBuffer=new ThreadLocal<>();
    void fillNativeChunk(net.minecraft.world.level.ChunkPos pos,net.minecraft.world.level.chunk.ProtoChunk chunk) {
        // PredictionSurfaceStage owns this fresh chunk until terrain fill completes. EMPTY
        // already maintains both WG maps, but has no light-engine callbacks yet.
        var status=chunk.getPersistedStatus();
        var surfaceType=net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE_WG;
        var floorType=net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR_WG;
        boolean direct=chunk.getClass()==net.minecraft.world.level.chunk.ProtoChunk.class
                && status==net.minecraft.world.level.chunk.status.ChunkStatus.EMPTY
                && status.heightmapsAfter().size()==2 && status.heightmapsAfter().contains(surfaceType)
                && status.heightmapsAfter().contains(floorType);
        int minY=chunk.getMinBuildHeight(),maxY=chunk.getMaxBuildHeight();
        class Writer {
            final BlockPos.MutableBlockPos cursor=new BlockPos.MutableBlockPos();
            net.minecraft.world.level.levelgen.Heightmap surface,floor;
            net.minecraft.world.level.chunk.LevelChunkSection section;
            int sectionY = Integer.MIN_VALUE;

            void put(int x,int y,int z,BlockState state) {
                if(state.isAir())return;
                if(direct && (y<minY || y>=maxY))return;
                if(!direct || surface==null) {
                    // Let vanilla prime on the first in-bounds write, never for an empty chunk.
                    chunk.setBlockState(cursor.set(pos.getMinBlockX()+x,y,pos.getMinBlockZ()+z),state,false);
                    if(direct) {
                        surface=chunk.getOrCreateHeightmapUnprimed(surfaceType);
                        floor=chunk.getOrCreateHeightmapUnprimed(floorType);
                    }
                    return;
                }
                // Both native layouts visit a column vertically. Air gaps can skip section boundaries.
                int sy = y >> 4;
                if (sy != sectionY) {
                    section = chunk.getSection(chunk.getSectionIndex(y));
                    sectionY = sy;
                }
                section.setBlockState(x,y&15,z,state);
                surface.update(x,y,z,state);
                floor.update(x,y,z,state);
            }
        }
        var writer=new Writer();
        if(!legacyRawChunk) {
            ByteBuffer raw=rawChunkBuffer.get();
            if(raw==null){raw=ByteBuffer.allocateDirect(256*nativeHeight*4).order(ByteOrder.LITTLE_ENDIAN);rawChunkBuffer.set(raw);}
            try {
                if(timers.rawChunk(handle(),pos.getMinBlockX()>>4,pos.getMinBlockZ()>>4,raw)!=256)
                    throw new IllegalStateException("Incomplete native raw chunk");
                for(int x=0;x<16;x++)for(int z=0;z<16;z++)for(int y=0;y<nativeHeight;y++) {
                    BlockState state=states[raw.getInt(((x*16+z)*nativeHeight+y)*4)];
                    writer.put(x,nativeMinY+y,z,state);
                }
                return;
            } catch(UnsatisfiedLinkError olderLibrary){legacyRawChunk=true;}
        }

        ByteBuffer[] buffers=surfaceChunkBuffers.get();
        if(buffers==null) {
            buffers=new ByteBuffer[]{ByteBuffer.allocateDirect(64*8).order(ByteOrder.LITTLE_ENDIAN),
                    ByteBuffer.allocateDirect(64*(16+nativeHeight*4)).order(ByteOrder.LITTLE_ENDIAN)};
            surfaceChunkBuffers.set(buffers);
        }
        ByteBuffer input=buffers[0],output=buffers[1];
        int stride=16+nativeHeight*4;
        for(int first=0;first<256;first+=64) {
            handle();input.clear();
            for(int i=first;i<first+64;i++)input.putInt(pos.getMinBlockX()+(i&15)).putInt(pos.getMinBlockZ()+(i>>4));
            if(timers.columns(handle(),input,output,64)!=64)throw new IllegalStateException("Incomplete native surface chunk");
            for(int i=0;i<64;i++) {
                int at=first+i,x=at&15,z=at>>4;
                if(output.getInt(i*stride+12)!=nativeHeight)throw new IllegalStateException("Native surface height mismatch");
                for(int y=0;y<nativeHeight;y++) {
                    BlockState state=states[output.getInt(i*stride+16+y*4)];
                    writer.put(x,nativeMinY+y,z,state);
                }
            }
        }
    }
    @Override boolean floatingTerrain() { return context.floatingTerrain(); }
    @Override public int seaLevel() { return context.seaLevel(); }
    @Override public int fluidColor() { return context.fluidColor(); }
    @Override ClientTerrainSampler decorationContext() { return context; }
    synchronized void cancelWork() {
        cancelled=true;
        context.detachHorizontalClimate();
        if(world!=0) RustWorldgenBackend.cancel(world);
    }
    @Override public synchronized void close() {
        context.detachHorizontalClimate();
        long id = world; world = 0; cancelled=true;
        if(surfaceStage!=null)surfaceStage.close();
        if (id == 0) return;
        try {
            try { RustWorldgenBackend.cancel(id); } finally { RustWorldgenBackend.close(id); }
        } finally {
            featureDescriptors.clear();
            synchronized(points) { points.clear(); } synchronized(tints) { tints.clear(); }
            context.close();
        }
    }
}
