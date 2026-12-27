package dev.xantha.vss.client.prediction;

import java.util.HashMap;

import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.BiConsumer;
import java.util.function.IntUnaryOperator;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.levelgen.blending.Blender;

/** Runs transformed surface hooks on isolated chunks and retains compact column results. */
final class PredictionSurfaceStage implements AutoCloseable {
    private final PredictionBiomePages biomePages;
    private final java.util.concurrent.atomic.LongAdder reusedGridColumns = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder sharedVolumes = new java.util.concurrent.atomic.LongAdder();
    private static final long MAX_BYTES = 64L << 20, BIOME_BYTES = 8L << 20;
    private final ClientTerrainSampler context;
    PredictionStagedColumns columns;

    void enableColumns(PredictionStagedColumns.Source raw, ClientTerrainSampler.TerrainFunction wet) {
        int sea = context.generatorContext().generatorSettings().value().seaLevel();
        columns = new PredictionStagedColumns(sea, (x, z) -> {
            var terrain = raw.sample(x, z);
            if (!terrain.hasSurface() || !PredictionColumnAdmission.inland(terrain.surfaceY(), sea)) return null;
            var resolved = context.resolveStagedColumn(terrain, x, z, wet);
            return resolved == null || resolved.volume() == null ? null
                    : sample(resolved.volume(), UNRESOLVED_BIOME, false, x, z, null);
        });
    }

    private final FreeTerraForgedSurfaceStage freeTerraForged;
    private final BiConsumer<ChunkPos,ProtoChunk> terrain;
    private final LevelHeightAccessor heights;
    private final PredictionSurfaceAnchors anchors = new PredictionSurfaceAnchors(PredictionSurfaceAnchors.BUDGET);
    private final java.util.concurrent.atomic.LongAdder anchorHits = new java.util.concurrent.atomic.LongAdder();
    private final PredictionSurfaceCache<Result> completed = new PredictionSurfaceCache<>(
            MAX_BYTES - BIOME_BYTES - PredictionSurfaceAnchors.BUDGET, 4096,
            (key, result) -> anchors.retain(key, result.columns, result.biomes, result.ice));
    private final HashMap<Long,CompletableFuture<Result>> pending=new HashMap<>();
    private final long biomeSeed;
    private final int minQuartY, maxQuartY;

    private volatile boolean closed;
    private final java.util.concurrent.atomic.AtomicBoolean warned=new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.LongAdder failures=new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder builds=new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder hits = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder terrainNanos = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder chunkNanos = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder biomeFillNanos = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder rulesNanos = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder extractNanos = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder hitNanos = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder waitNanos = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder waits = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder chunkAllocations = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder biomeHits = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder biomeFallbacks = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder biomeSampleHits = new java.util.concurrent.atomic.LongAdder();

    Map<String, Long> performanceSnapshot() {
        synchronized (completed) { return snapshotLocked(); }
    }
    private Map<String, Long> snapshotLocked() {
        return Map.ofEntries(Map.entry("builds", builds.sum()),
                Map.entry("columnChecks", columns == null ? 0L : columns.checks.sum()),
                Map.entry("columnMatched", columns == null ? 0L : columns.matches.sum()),
                Map.entry("columnRejected", columns == null ? 0L : columns.rejected.sum()),
                Map.entry("columnCoastal", columns == null ? 0L : columns.coastal.sum()),
                Map.entry("columnHints", columns == null ? 0L : columns.hints.sum()),
                Map.entry("columnPreviews", columns == null ? 0L : columns.previews.sum()),
                Map.entry("columnPainted", columns == null ? 0L : columns.painted.sum()),
                Map.entry("columnErrors", columns == null ? 0L : columns.errors.sum()), Map.entry("hits", hits.sum()),
                Map.entry("recentRebuilds", completed.rebuilds()), Map.entry("sharedVolumes", sharedVolumes.sum()),
                Map.entry("hotChunks", (long) completed.hotSize()), Map.entry("residentChunks", (long) completed.size()),
                Map.entry("promotions", completed.promotions()), Map.entry("surfaceBytes", completed.bytes() + anchors.bytes()),
                Map.entry("anchorBytes", anchors.bytes()), Map.entry("anchorHits", anchorHits.sum()),
                Map.entry("anchorEvictions", anchors.evictions()),
                Map.entry("biomePageBytes", biomePages.bytes()), Map.entry("biomePageRestores", biomePages.restores.sum()),
                Map.entry("neighborBiomeHits", biomePages.neighborHits.sum()),
                Map.entry("reusedGridColumns", reusedGridColumns.sum()),
                Map.entry("evictions", completed.evictions()), Map.entry("terrainNanos", terrainNanos.sum()),
                Map.entry("rulesNanos", rulesNanos.sum()), Map.entry("waitNanos", waitNanos.sum()),
                Map.entry("chunkNanos", chunkNanos.sum()), Map.entry("biomeFillNanos", biomeFillNanos.sum()),
                Map.entry("extractNanos", extractNanos.sum()), Map.entry("waits", waits.sum()),
                Map.entry("hitNanos", hitNanos.sum()),
                Map.entry("chunkAllocations", chunkAllocations.sum()), Map.entry("biomeHits", biomeHits.sum()),
                Map.entry("biomeFallbacks", biomeFallbacks.sum()), Map.entry("biomeSampleHits", biomeSampleHits.sum()));
    }

    long builds(){return builds.sum();}
    boolean hasFreeTerraForgedPlan() { return freeTerraForged != null; }
    private static final int UNRESOLVED_BIOME = Integer.MIN_VALUE;
    private static final int WATER_ID = BuiltInRegistries.BLOCK.getId(Blocks.WATER);
    // Expose only an immutable block lookup. The volume page stays private to its
    // stage and a decoration job can pin it without resolving 256 surface biomes.
    interface VolumePage { int block(int x,int y,int z); }
    private record Result(PredictionColumnVolume[] columns, int[] biomes, java.util.BitSet ice, long bytes)
            implements PredictionSurfaceCache.Sized, VolumePage {
        @Override public int block(int x,int y,int z) {
            return columns[(z & 15)*16+(x & 15)].blockAt(y);
        }
    }
    VolumePage volumePage(int x,int z) { return chunk(x,z); }
    private final BiomeManager blockBiomes;

    PredictionSurfaceStage(ClientTerrainSampler context,BiConsumer<ChunkPos,ProtoChunk> terrain) {
        this.context=context;this.terrain=terrain;
        this.freeTerraForged = FreeTerraForgedSurfaceStage.create(context.generatorContext());
        heights=LevelHeightAccessor.create(context.profile().minY(),context.profile().height());
        biomeSeed = BiomeManager.obfuscateSeed(context.profile().seed());
        blockBiomes = PredictionSeaIce.blockBiomes(context, false);
        minQuartY = context.profile().minY() >> 2;
        maxQuartY = (context.profile().minY() + context.profile().height() - 1) >> 2;
        biomePages = new PredictionBiomePages(minQuartY, maxQuartY, BIOME_BYTES);
    }
    private void active() {
        if(closed || Thread.currentThread().isInterrupted())throw new CancellationException("Surface context closed");
    }
    PredictionColumnVolume column(int x,int z) {
        return chunk(x,z).columns[(z&15)*16+(x&15)];
    }
    private Result chunk(int x,int z) { return chunk(x,z,false); }
    private Result chunk(int x,int z,boolean grid) {
        active();long key=(long)(x>>4)<<32 | (z>>4)&0xffffffffL;
        long started = System.nanoTime();
        CompletableFuture<Result> future;
        boolean owner;
        synchronized (completed) {
            active();
            Result existing = completed.get(key, grid);
            if (existing != null) {
                hits.increment();
                hitNanos.add(System.nanoTime() - started);
                return existing;
            }
            future = pending.get(key);
            owner = future == null;
            if (owner) {
                future = new CompletableFuture<>();
                pending.put(key, future);
            }
        }
        if (!owner) return await(future);
        try {
            var result = generate(new ChunkPos(x >> 4, z >> 4));
            synchronized (completed) {
                active();
                anchors.remove(key);
                completed.put(key, result);
                future.complete(result);
                pending.remove(key);
            }
            return result;
        } catch (Throwable failure) {
            synchronized (completed) {
                future.completeExceptionally(failure);
                pending.remove(key, future);
            }
            throw failure;
        }
    }
    private Result await(CompletableFuture<Result> future) {
        long started = System.nanoTime();
        waits.increment();
        try {
            Result result = future.get();
            active();
            return result;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("Surface wait interrupted");
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof RuntimeException runtime) throw runtime;
            if (failure.getCause() instanceof Error error) throw error;
            throw new IllegalStateException(failure.getCause());
        } finally {
            waitNanos.add(System.nanoTime() - started);
        }
    }
    /** Reuse only published chunks. A preview must never wait for a surface hook or start one. */
    void reuseGrid(int baseX, int baseZ, int step, int grid, ClientColumnSample[] samples,
                   java.util.function.BooleanSupplier current) {
        int reused = 0;
        for (int z = 0; z < grid;) {
            int endZ = PredictionSurfaceRefinement.end(baseZ, z, step, grid);
            int firstZ = baseZ + (z - VssLodLayout.SAMPLE_MARGIN) * step;
            for (int x = 0; x < grid;) {
                int endX = PredictionSurfaceRefinement.end(baseX, x, step, grid);
                int firstX = baseX + (x - VssLodLayout.SAMPLE_MARGIN) * step;
                Result result = null;
                PredictionSurfaceAnchors.Page page = null;
                ClientColumnSample last = null;
                columns: for (int zz = z; zz < endZ; zz++) for (int xx = x; xx < endX; xx++) {
                    int i = zz * grid + xx;
                    var prior = samples[i];
                    if (prior != null && (!prior.surfacePending() || prior.cityGround()
                            || (prior.flags() & (ClientColumnSample.FLAG_CAPTURE_MIP | ClientColumnSample.FLAG_PARENT_LOD)) != 0))
                        continue;
                    if (result == null && page == null) {
                        active();
                        if (!current.getAsBoolean()) throw new CancellationException();
                        long key = (long) (firstX >> 4) << 32 | (firstZ >> 4) & 0xffffffffL;
                        synchronized (completed) {
                            result = completed.get(key, step <= 4);
                            if (result == null && step >= 8) page = anchors.get(key);
                        }
                        if (result == null ? page == null : result.biomes == null) break columns;
                    }
                    int bx = firstX + (xx - x) * step, bz = firstZ + (zz - z) * step;
                    if (page != null) {
                        int slot = PredictionSurfaceAnchors.Page.slot(bx, bz);
                        if (slot < 0 || page.biomes()[slot] == UNRESOLVED_BIOME) continue;
                        last = sample(page.columns()[slot], page.biomes()[slot], page.ice().get(slot), bx, bz, last);
                        anchorHits.increment();
                    } else {
                        if (result.biomes[(bz & 15) * 16 + (bx & 15)] == UNRESOLVED_BIOME) continue;
                        last = sample(result, bx, bz, last);
                    }
                    samples[i] = last;
                    reused++;
                }
                x = endX;
            }
            z = endZ;
        }
        if (reused != 0) reusedGridColumns.add(reused);
    }
    ClientColumnSample sample(int x,int z) {
        return sample(chunk(x,z),x,z,null);
    }
    private ClientColumnSample sample(Result result,int x,int z,ClientColumnSample last) {
        int slot = (z & 15) * 16 + (x & 15);
        var volume = result.columns[slot];
        int index = result.biomes == null ? UNRESOLVED_BIOME : result.biomes[slot];
        return sample(volume, index, result.ice.get(slot), x, z, last);
    }
    private ClientColumnSample sample(PredictionColumnVolume volume, int index, boolean ice, int x, int z, ClientColumnSample last) {
        // Share only identical post-hook geometry, ice and resolved biome. Fallback is coordinate-dependent.
        if (index != UNRESOLVED_BIOME && last != null && last.volume() == volume && last.biomeIndex() == index
                && last.ice() == ice) {
            biomeSampleHits.increment();
            return last;
        }
        int solid = volume.highestSolid();
        int block = solid < 0 ? ClientColumnSample.NO_BLOCK : volume.block(solid);
        boolean bare = block == ClientColumnSample.NO_BLOCK;
        int floor = bare ? heights.getMinBuildHeight() : volume.top(solid);
        int water=floor,fluid=0;
        for(int i=volume.size()-1;i>(bare ? -1 : solid);i--)if(volume.fluid(i)!=0 && volume.top(i)>water) {
            water=volume.top(i);fluid=volume.fluid(i);break;
        }
        if (index == UNRESOLVED_BIOME) {
            biomeFallbacks.increment();
            index = context.captureBiomeIndex(context.noiseBiome(x>>2,(Math.max(floor,water)-1)>>2,z>>2),-1);
        } else {
            biomeSampleHits.increment();
        }
        int flags = (bare ? ClientColumnSample.FLAG_NO_SURFACE : 0) | (ice ? ClientColumnSample.FLAG_ICE : 0);
        return new ClientColumnSample(floor,water,index,block,0,0,0,0,fluid,flags,0,
                volume.blockAt(floor-2),volume.blockAt(floor-7),ClientColumnSample.NO_SPAN,ClientColumnSample.NO_SPAN,
                ClientColumnSample.NO_SPAN,ClientColumnSample.NO_SPAN,volume);
    }
    /**
     * Whether the game's freeze step, which runs after the surface, covers the column's open water with ice. Like that step
     * it reads the biome of the block above the water.
     */
    private static boolean freezes(BiomeManager biomes, PredictionColumnVolume volume, int x, int z) {
        int top = volume.size() - 1;
        if (top < 0 || volume.block(top) != WATER_ID) return false;
        var water = new BlockPos(x, volume.top(top) - 1, z);
        return biomes.getBiome(water.above()).value().coldEnoughToSnow(water);
    }
    /** Hold the current chunk's result across columns, even if another worker evicts its entry. */
    void refineChunk(int baseX,int baseZ,int step,int grid,ClientColumnSample[] samples,
            int fromX,int toX,int fromZ,int toZ,java.util.function.BooleanSupplier current) {
        Result result=null;
        ClientColumnSample last=null;
        int chunkX = 0, chunkZ = 0;
        int firstX = baseX + (fromX - VssLodLayout.SAMPLE_MARGIN) * step;
        int bz = baseZ + (fromZ - VssLodLayout.SAMPLE_MARGIN) * step;
        for (int z = fromZ; z < toZ; z++, bz += step) {
            int row = z * grid;
            int cz = bz >> 4;
            for (int x = fromX, bx = firstX; x < toX; x++, bx += step) {
                int i = row + x;
                if (!PredictionSurfaceRefinement.required(samples[i])) continue;
                active();
                if (!current.getAsBoolean()) throw new CancellationException();
                int cx = bx >> 4;
                if (result == null || cx != chunkX || cz != chunkZ) {
                    result = chunk(bx, bz, true);
                    // Generation or waiting on another worker can outlive this request.
                    active();
                    if (!current.getAsBoolean()) throw new CancellationException();
                    chunkX = cx;
                    chunkZ = cz;
                }
                samples[i] = last = sample(result, bx, bz, last);
                if (columns != null && result.biomes != null && result.biomes[(bz & 15) * 16 + (bx & 15)] >= 0)
                    // A single column cannot know its ice, which depends on the whole chunk.
                    columns.compare(bx, bz, step, last.withFlags(last.flags() & ~ClientColumnSample.FLAG_ICE));
            }
        }
    }
    String diagnostics() {
        synchronized(completed){return "builds="+builds.sum()+",hits="+hits.sum()+",evictions="+completed.evictions()
                +",entries="+completed.size()+",bytes="+completed.bytes()+",failures="+failures.sum();}
    }
    ExteriorRegion prepareExterior(RustTerrainSampler nativeTerrain, int x, int z, int chunks,
                                   java.util.function.BooleanSupplier current) {
        long start = System.nanoTime();
        try { return nativeTerrain.exteriorRegion(x, z, chunks, current); }
        finally { terrainNanos.add(System.nanoTime() - start); }
    }

    // This private path never enters completed/pending, decoration pages or anchors.
    boolean exteriorPatch(ExteriorRegion region, int x, int z, int chunks, ClientColumnSample[] patch,
                           java.util.function.BooleanSupplier current) {
        int stride = chunks * 16;
        for (int cz = 0; cz < chunks; cz++) for (int cx = 0; cx < chunks; cx++) {
            active();
            if (!current.getAsBoolean()) throw new CancellationException();
            var chunk = newChunk(new ChunkPos((x >> 4) + cx, (z >> 4) + cz));
            builds.increment();
            long start = System.nanoTime();
            try { region.fill(chunk, cx, cz); }
            finally { terrainNanos.add(System.nanoTime() - start); }
            fillBiomes(chunk);
            applyTimed(chunk);
            var result = extract(chunk, false);
            ClientColumnSample last = null;
            for (int dz = 0; dz < 16; dz++) for (int dx = 0; dx < 16; dx++) {
                int rx = cx * 16 + dx, rz = cz * 16 + dz;
                var column = sample(result, x + rx, z + rz, last);
                if (region.skipped != 0 && column != last) column = column.forExterior();
                patch[rz * stride + rx] = last = column;
            }
        }
        active();
        return region.sealed(patch);
    }


    private Result generate(ChunkPos pos) {
        active();builds.increment();
        var chunk = newChunk(pos);
        fillTerrain(pos, chunk);
        fillBiomes(chunk);
        try { applyTimed(chunk); }
        catch(PredictionWorkDeferred | PredictionBiomeCache.LookupFailure | CancellationException cancelled){throw cancelled;}
        catch(RuntimeException failure) {
            failures.increment();
            if(warned.compareAndSet(false,true))dev.xantha.vss.common.VSSLogger.warn(
                    "VSS isolated surface hook requires additional world state; retaining native terrain and Java rules for affected chunks",failure);
            // Discard partially changed geometry before applying the rule-only fallback.
            chunk = newChunk(pos);
            fillTerrain(pos, chunk);
            return extract(chunk,true);
        }
        active();return extract(chunk,false);
    }

    ProtoChunk newChunk(ChunkPos pos) {
        long started = System.nanoTime();
        try {
            chunkAllocations.increment();
            return new ProtoChunk(pos, UpgradeData.EMPTY, heights,
                    context.decorationAccess().registryOrThrow(Registries.BIOME), null);
        } finally {
            chunkNanos.add(System.nanoTime() - started);
        }
    }
    private void fillBiomes(ProtoChunk chunk) {
        long started = System.nanoTime();
        try {
            var page = biomePages.begin(chunk.getPos().getMinBlockX() >> 4, chunk.getPos().getMinBlockZ() >> 4);
            chunk.fillBiomesFromNoise((x,y,z,sampler) -> page.resolve(context,x,y,z), context.randomStateContext().sampler());
            biomePages.publish(page);
            // Publish the completed palette to transformed surface hooks, including hooks
            // that consult the chunk directly instead of the supplied BiomeManager.
            chunk.setPersistedStatus(net.minecraft.world.level.chunk.status.ChunkStatus.BIOMES);
        } finally {
            biomeFillNanos.add(System.nanoTime() - started);
        }
    }

    private void applyTimed(ProtoChunk chunk) {
        long started = System.nanoTime();
        try { apply(chunk, biomeManager(chunk)); }
        finally { rulesNanos.add(System.nanoTime() - started); }
    }

    private void fillTerrain(ChunkPos pos, ProtoChunk chunk) {
        long started = System.nanoTime();
        try { terrain.accept(pos, chunk); }
        finally { terrainNanos.add(System.nanoTime() - started); }
    }
    private Result extract(ProtoChunk chunk,boolean fallback) {
        long started = System.nanoTime();
        try { return extractColumns(chunk, fallback); }
        finally { extractNanos.add(System.nanoTime() - started); }
    }
    // Only valid during extraction of one finished chunk. Hooks may have changed
    // the section palettes, so read the chunk, never the pre-hook noise page.
    static final class SurfaceBiomes {
        private final int[] lastY = new int[16], indices = new int[16];
        SurfaceBiomes() { java.util.Arrays.fill(lastY, Integer.MIN_VALUE); }

        int capture(ClientTerrainSampler context, ProtoChunk chunk, int x, int y, int z) {
            int slot = (z & 3) * 4 + (x & 3);
            if (lastY[slot] != y) {
                indices[slot] = context.captureBiomeIndex(chunk.getNoiseBiome(x, y, z), -1);
                lastY[slot] = y;
            }
            return indices[slot];
        }
    }

    private Result extractColumns(ProtoChunk chunk,boolean fallback) {
        var result=new PredictionColumnVolume[256];long bytes=48+256*8;
        var unique = new HashMap<PredictionColumnVolume,PredictionColumnVolume>();
        int[] biomes = fallback ? null : new int[256];
        var surfaceBiomes = fallback ? null : new SurfaceBiomes();
        if (biomes != null) bytes += 16 + 256 * 4;
        // Decided while the chunk's terrain and biomes are at hand: a preview that reuses it must not wait for them.
        var ice = new java.util.BitSet(256);
        bytes += 72;
        BiomeManager zoomed = fallback ? blockBiomes : biomeManager(chunk);
        int minY = heights.getMinBuildHeight();
        // ProtoChunk reads hasOnlyAir sections as air. Trim after hooks, preserving interior gaps.
        int low = minY, high = heights.getMaxBuildHeight();
        while (low < high && chunk.getSection(chunk.getSectionIndex(low)).hasOnlyAir())
            low = Math.min(high, (low & ~15) + 16);
        while (high > low && chunk.getSection(chunk.getSectionIndex(high - 1)).hasOnlyAir())
            high = Math.max(low, (high - 1) & ~15);
        int baseX = chunk.getPos().getMinBlockX(), baseZ = chunk.getPos().getMinBlockZ();
        var cursor = new BlockPos.MutableBlockPos();
        var registry = BuiltInRegistries.BLOCK;
        // Extraction-local only: repeated strata share a registry lookup, never
        // a world read. Air remains a state property even for the same block.
        IntUnaryOperator blockAt = new IntUnaryOperator() {
            private net.minecraft.world.level.block.Block last;
            private int lastId;
            @Override public int applyAsInt(int y) {
                var state = chunk.getBlockState(cursor.setY(y));
                if (state.isAir()) return -1;
                var block = state.getBlock();
                if (block != last) {
                    lastId = registry.getId(block);
                    last = block;
                }
                return lastId;
            }
        };
        IntUnaryOperator fluidOf = id -> {
            var state = registry.byId(id).defaultBlockState();
            return state.getFluidState().isEmpty() ? 0 : state.is(Blocks.LAVA) ? 2 : 1;
        };
        ClientTerrainSampler.TerrainFunction floor = fallback
                ? (x,z) -> chunk.getHeight(Heightmap.Types.OCEAN_FLOOR_WG,x&15,z&15)+1 : null;
        for(int z=0;z<16;z++)for(int x=0;x<16;x++) {
            active();
            int bx = baseX + x, bz = baseZ + z;
            cursor.set(bx,minY,bz);
            int slot = z*16+x;
            var previous = fallback || slot == 0 ? null : result[slot - 1];
            var column = low == high ? PredictionColumnVolume.empty()
                    : PredictionColumnVolume.sample(low, high - low, blockAt, fluidOf, previous);
            if (fallback && column.size() != 0) column = context.resolveInterior(column.asSample(),bx,bz,floor).volume();
            var shared = column == previous ? previous : unique.putIfAbsent(column, column);
            result[slot] = shared == null ? column : shared;
            if (shared == null) bytes += column.bytes();
            if (biomes != null) {
                int y = ((column.size() == 0 ? minY : column.top(column.size()-1)) - 1) >> 2;
                biomes[slot] = y >= minQuartY && y <= maxQuartY
                        ? surfaceBiomes.capture(context, chunk, bx >> 2, y, bz >> 2)
                        : UNRESOLVED_BIOME;
            }
            if (freezes(zoomed, column, bx, bz)) ice.set(slot);
        }
        if (!ice.isEmpty() && !PredictionSeaIce.freezeStep(context, blockBiomes, baseX >> 4, baseZ >> 4)) ice.clear();
        sharedVolumes.add(result.length - unique.size());
        return new Result(result,biomes,ice,bytes);
    }
    BiomeManager biomeManager(ProtoChunk chunk) {
        int cx = chunk.getPos().getMinBlockX() >> 4, cz = chunk.getPos().getMinBlockZ() >> 4;
        var neighbors = biomePages.neighbors(cx, cz);
        return new BiomeManager((x,y,z) -> surfaceBiome(chunk, neighbors, cx, cz, x,y,z), biomeSeed);
    }
    private Holder<Biome> surfaceBiome(ProtoChunk chunk, PredictionBiomePages.Page[] neighbors,
                                       int cx, int cz, int x, int y, int z) {
        int dx = (x >> 2) - cx, dz = (z >> 2) - cz;
        if (dx == 0 && dz == 0 && y >= minQuartY && y <= maxQuartY) {
            biomeHits.increment();
            return chunk.getNoiseBiome(x,y,z);
        }
        var adjacent = biomePages.neighbor(neighbors, dx, dz, x, y, z);
        if (adjacent != null) return adjacent;
        biomeFallbacks.increment();
        return context.noiseBiome(x,y,z);
    }
    private static final DensityFunctions.BeardifierOrMarker NO_STRUCTURES=new DensityFunctions.BeardifierOrMarker() {
        @Override public double compute(DensityFunction.FunctionContext position){return 0;}
        @Override public double minValue(){return 0;}
        @Override public double maxValue(){return 0;}
    };
    private void apply(ProtoChunk chunk, BiomeManager biomeManager) {
        var generator=context.generatorContext();var random=context.randomStateContext();
        var settings = freeTerraForged == null ? generator.generatorSettings().value() : freeTerraForged.settings();
        var fluid = new Aquifer.FluidStatus(settings.seaLevel(), settings.defaultFluid());
        var noise = FreeTerraForgedCompat.withSurfaceChunk(random, chunk,
                () -> NoiseChunk.forChunk(chunk, random, NO_STRUCTURES, settings, (x, y, z) -> fluid, Blender.empty()));
        random.surfaceSystem().buildSurface(random, biomeManager,
                context.decorationAccess().registryOrThrow(Registries.BIOME), settings.useLegacyRandomSource(),
                new WorldGenerationContext(generator, heights), chunk, noise,
                freeTerraForged == null ? settings.surfaceRule() : freeTerraForged.rules());
        if (freeTerraForged != null) freeTerraForged.applyColumns(context, chunk, biomeManager);
    }
    long failures(){return failures.sum();}
    @Override public void close() {
        synchronized (completed) {
            closed = true;
            completed.clear();
            anchors.clear();
            biomePages.close();
            pending.values().forEach(future -> future.completeExceptionally(new CancellationException("Surface context closed")));
            pending.clear();
        }
    }
}
