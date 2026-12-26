package dev.xantha.vss.client.prediction;

import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ProtoChunk;

/** Keeps full surface hooks when native density is unavailable or a custom density requires Java. */
final class PredictionSurfaceTerrainSampler extends ClientTerrainSampler implements PredictionExteriorGrid {
    private final ClientTerrainSampler source;
    private final PredictionSurfaceStage surfaces;
    private final PredictionChunkTerrain terrain;
    private final RustTerrainSampler nativeTerrain;
    private enum Cells { UNCHECKED, CHECKING, VERIFIED, DISABLED }
    private final AtomicReference<Cells> cells = new AtomicReference<>(Cells.UNCHECKED);
    private final java.util.concurrent.atomic.LongAdder nativeChunks = new java.util.concurrent.atomic.LongAdder();
    PredictionSurfaceTerrainSampler(ClientTerrainSampler source) {
        this(source,null);
    }
    PredictionSurfaceTerrainSampler(ClientTerrainSampler source, RustTerrainSampler nativeTerrain) {
        super(source,null);this.source=source;
        this.nativeTerrain=nativeTerrain;
        terrain=new PredictionChunkTerrain(source);
        surfaces=new PredictionSurfaceStage(source,nativeTerrain == null ? terrain::fill : this::fillCells);
    }
    boolean usesNativeCells() { return nativeTerrain != null && cells.get() != Cells.DISABLED; }
    void cancelNativeCells() { if (nativeTerrain != null) nativeTerrain.cancelWork(); }
    private void fillCells(ChunkPos pos, ProtoChunk chunk) {
        // A mod can replace the aquifer independently of the serialized density graph.
        // Verify one real chunk per world. Other workers continue in Java without waiting.
        boolean check = cells.compareAndSet(Cells.UNCHECKED, Cells.CHECKING);
        try {
            if (check || cells.get() != Cells.VERIFIED) {
                terrain.fill(pos,chunk);
                if (!check) return;
            }
            try {
                if (check) {
                    var candidate = surfaces.newChunk(pos);
                    nativeTerrain.fillNativeChunk(pos,candidate);
                    if (sameTerrain(chunk,candidate)) cells.set(Cells.VERIFIED);
                    else disableCells("first chunk differs at " + pos);
                } else {
                    nativeTerrain.fillNativeChunk(pos,chunk);
                    nativeChunks.increment();
                }
            } catch (PredictionWorkDeferred | PredictionBiomeCache.LookupFailure | CancellationException retry) {
                throw retry;
            } catch (RuntimeException | LinkageError failure) {
                // Cancellation may race a JNI call after it acquired the world handle.
                // Recheck lifecycle before interpreting that exception as incompatibility.
                nativeTerrain.handle();
                disableCells(failure.toString());
                // The candidate is isolated during validation. Later errors must discard
                // the entire in-flight chunk before retrying through the Java filler.
                if (!check) throw new PredictionWorkDeferred();
            }
        } finally {
            if (check) cells.compareAndSet(Cells.CHECKING, Cells.UNCHECKED);
        }
    }
    private void disableCells(String reason) {
        if (cells.getAndSet(Cells.DISABLED) != Cells.DISABLED)
            dev.xantha.vss.common.VSSLogger.warn("VSS using Java terrain for this world: " + reason);
    }
    private static boolean sameTerrain(ProtoChunk reference, ProtoChunk candidate) {
        var a = reference.getSections();
        var b = candidate.getSections();
        if (a.length != b.length) return false;
        for (int i=0;i<a.length;i++) {
            if (a[i].hasOnlyAir() && b[i].hasOnlyAir()) continue;
            for (int x=0;x<16;x++) for (int z=0;z<16;z++) for (int y=0;y<16;y++)
                if (a[i].getBlockState(x,y,z) != b[i].getBlockState(x,y,z)) return false;
        }
        return true;
    }
    @Override public ClientColumnSample sample(int x,int z){return surfaces.sample(x,z);}
    @Override public ClientColumnSample sampleSurface(int x,int z){return sample(x,z);}
    @Override public ClientColumnSample samplePreview(int x,int z){return PredictionSurfaceRefinement.basic(source.samplePreview(x,z));}
    @Override public ClientColumnSample samplePreview(int x,int z,int step){return PredictionSurfaceRefinement.basic(source.samplePreview(x,z,step));}
    @Override ClientColumnSample sampleInterior(int x,int z){return sample(x,z);}
    PredictionSurfaceStage.VolumePage volumePage(int x,int z){return surfaces.volumePage(x,z);}
    @Override PredictionColumnVolume exteriorColumn(int x,int z){return surfaces.column(x,z);}
    @Override public int surfaceY(int x,int z){return sample(x,z).surfaceY();}
    @Override public int groundY(int x,int z){return surfaceY(x,z);}
    @Override int previewSurfaceY(int x,int z){return surfaceY(x,z);}
    @Override public ClientColumnSample sampleForLod(int x,int z,int step){return PredictionSurfaceRefinement.basic(source.sampleForLod(x,z,step));}
    @Override ClientColumnSample sampleDisplay(int x,int z){return PredictionSurfaceRefinement.basic(source.sampleDisplay(x,z));}
    @Override boolean supportsLodGrid(){return source.supportsLodGrid();}
    @Override boolean sampleLodGridRequest(int x,int z,int step,int size,ClientColumnSample[] target,
            boolean preview,java.util.function.BooleanSupplier valid) {
        // A withdrawn backend can already have written a partial grid. Mark those points
        // before handing the array back for resumption, without downgrading prior hooks.
        var before = occupied(target, 0, size, size, size);
        try {
            return source.sampleLodGridRequest(x,z,step,size,target,preview,valid);
        } finally {
            markBasic(target,before,0,size,size,size);
        }
    }
    @Override boolean sampleLodGrid(int x,int z,int step,int width,int height,ClientColumnSample[] target,
            int offset,int stride,boolean preview) {
        var before = occupied(target, offset, stride, width, height);
        try {
            return source.sampleLodGrid(x,z,step,width,height,target,offset,stride,preview);
        } finally {
            markBasic(target,before,offset,stride,width,height);
        }
    }
    // Snapshot just the requested patch, not the entire tile for every 8x8 call.
    private static boolean[] occupied(ClientColumnSample[] target, int offset, int stride, int width, int height) {
        boolean[] before = new boolean[width * height];
        for (int z = 0; z < height; z++) for (int x = 0; x < width; x++)
            before[z * width + x] = target[offset + z * stride + x] != null;
        return before;
    }
    private static void markBasic(ClientColumnSample[] target, boolean[] before,
            int offset,int stride,int width,int height) {
        for(int z=0;z<height;z++)for(int x=0;x<width;x++) {
            int i=offset+z*stride+x;
            if(!before[z*width+x] && target[i]!=null)target[i]=PredictionSurfaceRefinement.basic(target[i]);
        }
    }
    @Override int initialTerrainCellAxis(int lod){return PredictionWorkOrder.initialCellAxis(lod);}
    @Override boolean stagedSurface(){return true;}
    @Override void reuseSurfaceGrid(int baseX, int baseZ, int step, int grid, ClientColumnSample[] samples,
                                    java.util.function.BooleanSupplier current) {
        surfaces.reuseGrid(baseX, baseZ, step, grid, samples, current);
    }
    @Override boolean preferChunkSurfaceGrid(int stepBlocks) {
        return stepBlocks == 1 && surfaces.hasFreeTerraForgedPlan();
    }
    @Override boolean supportsFarDecorations(){return source.supportsFarDecorations();}
    @Override void refineSurfaceChunk(int baseX,int baseZ,int step,int grid,ClientColumnSample[] samples,
            int fromX,int toX,int fromZ,int toZ,java.util.function.BooleanSupplier current) {
        surfaces.refineChunk(baseX,baseZ,step,grid,samples,fromX,toX,fromZ,toZ,current);
    }
    private final java.util.concurrent.Semaphore exteriorSlots = new java.util.concurrent.Semaphore(2);
    private final java.util.concurrent.atomic.LongAdder exteriorRegions = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder exteriorSkipped = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder exteriorAir = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder exteriorFallbacks = new java.util.concurrent.atomic.LongAdder();
    private volatile boolean exteriorDisabled;
    // A small patch pays a larger boundary cost. Throttle nearby requests
    // when less than a fifth was sealed, then periodically probe again.
    private final java.util.concurrent.atomic.AtomicLongArray exteriorHistory = new java.util.concurrent.atomic.AtomicLongArray(64);

    @Override public boolean fillExterior(int x, int z, int chunks, ClientColumnSample[] samples,
                                           int offset, int stride, java.util.function.BooleanSupplier current) {
        if (nativeTerrain == null || cells.get() != Cells.VERIFIED || exteriorDisabled
                || !surfaces.hasFreeTerraForgedPlan() || !"minecraft:overworld".equals(profile().dimension().toString()))
            return false;
        long area = ((long)(x >> 8) << 32) | ((z >> 8) & 0xffffffffL);
        int bucket = Long.hashCode(area) & 63;
        long key = area << 4;
        long recent = exteriorHistory.get(bucket);
        if ((recent & ~15L) == key && (recent & 15L) != 0) {
            exteriorHistory.compareAndSet(bucket, recent, recent - 1);
            return false;
        }
        if (!exteriorSlots.tryAcquire()) return false;
        try {
            if (!current.getAsBoolean()) throw new CancellationException();
            var region = surfaces.prepareExterior(nativeTerrain, x, z, chunks, current);
            if (region == null) {
                if (!current.getAsBoolean()) throw new CancellationException();
                exteriorDisabled = true;
                return false;
            }
            int side = chunks * 16;
            var patch = new ClientColumnSample[side * side];
            if (!surfaces.exteriorPatch(region, x, z, chunks, patch, current)) {
                exteriorFallbacks.increment();
                exteriorHistory.set(bucket, key | 8);
                return false;
            }
            if (!current.getAsBoolean()) throw new CancellationException();
            if (cells.get() != Cells.VERIFIED) return false;
            for (int dz = 0; dz < side; dz++) for (int dx = 0; dx < side; dx++) {
                int index = offset + dz * stride + dx;
                if (PredictionSurfaceRefinement.required(samples[index])) samples[index] = patch[dz * side + dx];
            }
            exteriorRegions.increment();
            exteriorSkipped.add(region.skipped);
            exteriorAir.add(region.air);
            nativeChunks.add(chunks * chunks);
            int total = side * side * profile().height() / 128;
            exteriorHistory.set(bucket, key | (region.skipped * 5 < total ? 15 : 0));
            return true;
        } catch (PredictionWorkDeferred | PredictionBiomeCache.LookupFailure | CancellationException retry) {
            throw retry;
        } catch (RuntimeException | LinkageError failure) {
            nativeTerrain.handle();
            if (!current.getAsBoolean()) throw new CancellationException();
            exteriorDisabled = true;
            exteriorFallbacks.increment();
            dev.xantha.vss.common.VSSLogger.warn("VSS retaining full terrain for exterior requests: " + failure);
            return false;
        } finally {
            exteriorSlots.release();
        }
    }


    @Override java.util.Map<String, ?> samplingPerformance() {
        var statistics = new java.util.LinkedHashMap<String, Object>(source.samplingPerformance());
        statistics.put("surfaceChunks", surfaces.performanceSnapshot());
        if (nativeTerrain != null) {
            statistics.put("exteriorRegions", exteriorRegions.sum());
            statistics.put("exteriorSkippedCells", exteriorSkipped.sum());
            statistics.put("exteriorAirCells", exteriorAir.sum());
            statistics.put("exteriorFallbacks", exteriorFallbacks.sum());
            statistics.put("nativeCellChunks",nativeChunks.sum());
            statistics.put("nativeCellStatus",cells.get().name());
        }
        if (terrain.air != null) statistics.put("ftfAir", terrain.air.snapshot());
        return statistics;
    }
    @Override String densityCompilerDiagnostics(){
        return source.densityCompilerDiagnostics()+",surfaceChunks={"+surfaces.diagnostics()+"},surfaceTerrain={"
                +terrain.diagnostics()+(nativeTerrain == null ? "" : ",nativeCells="+cells.get()+",nativeChunks="+nativeChunks.sum())+"}";
    }
    @Override boolean basicInteriorTerrain(){return source.interiorTerrain();}
    @Override ClientColumnSample sampleBasicInterior(int x,int z){return PredictionSurfaceRefinement.basic(source.sampleInterior(x,z));}
    @Override SamplingScope terrainRequest(){return source.terrainRequest();}
    @Override boolean interiorTerrain(){return true;}
    @Override ClientTerrainSampler decorationContext(){return source;}
    @Override public void close(){
        surfaces.close();
        if (nativeTerrain != null) nativeTerrain.close();
        else source.close();
    }
}
