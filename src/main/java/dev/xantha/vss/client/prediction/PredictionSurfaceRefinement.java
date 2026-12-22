package dev.xantha.vss.client.prediction;

import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Quality of terrain before runtime surface hooks; independent of the grid resolution. */
final class PredictionSurfaceRefinement {
    static final int QUALITY_STRIDE = 66 * 66 + 1;

    private PredictionSurfaceRefinement() { }

    static boolean pending(ClientColumnSample[] samples) {
        for (var sample : samples) if (sample != null && sample.surfacePending()) return true;
        return false;
    }

    static boolean pending(PredictionTileManager.PredictionTile tile) {
        var data = tile.data();
        if (data.surfacePending != null) return data.surfacePending;
        return pending(data.surfaceRefinement == null ? tile.samples() : data.surfaceRefinement);
    }

    static ClientColumnSample basic(ClientColumnSample sample) {
        if (sample == null || sample.captured() || sample.surfacePending()) return sample;
        return new ClientColumnSample(sample.surfaceY(), sample.fluidY(), sample.biomeIndex(),
                sample.topBlockIndex(), sample.structureIndex(), sample.treeKind(), sample.treeDensity(),
                sample.treeHeight(), sample.fluid(), sample.flags() | ClientColumnSample.FLAG_SURFACE_PENDING,
                sample.groundFeatureKind(), sample.underBlockIndex(), sample.deepBlockIndex(),
                sample.surfaceBottom(), sample.lowerTop(), sample.lowerBottom(), sample.spanFloor(), sample.volume());
    }

    /** Resolution is primary; within one grid, completed surface columns must never regress on disk. */
    static int quality(ClientColumnSample[] samples) {
        int complete = 0;
        for (var sample : samples) if (sample != null && !sample.surfacePending()) complete++;
        return samples.length * QUALITY_STRIDE + complete;
    }

    /** Same-grid publication must make progress even when decoration is already complete. */
    static boolean advances(PredictionTileManager.PredictionTile current, PredictionTileManager.PredictionTile candidate) {
        var previous = current.data().surfaceRefinement;
        var next = candidate.data().surfaceRefinement;
        if (!pending(current)) return false;
        if (!pending(candidate)) return true;
        if (previous == null || next == null) {
            previous = current.samples();
            next = candidate.samples();
        }
        if (next.length != previous.length || next == previous) return false;
        // Slices retain most column references. Count the net change only on replaced columns.
        int delta = 0;
        for (int i = 0; i < next.length; i++) {
            if (next[i] == previous[i]) continue;
            if (next[i] != null && !next[i].surfacePending()) delta++;
            if (previous[i] != null && !previous[i].surfacePending()) delta--;
        }
        return delta > 0;
    }

    /** A full snapshot at each resolution and roughly every 1/32 of the grid. */
    static int checkpointColumns(int gridColumns) {
        return Math.max(8, gridColumns / 32);
    }

    static boolean basicPass(boolean staged, ClientColumnSample[] resident, int axis, int target) {
        return staged && (resident == null || axis < target && pending(resident));
    }

    /** Consume all requested columns of a chunk before another chunk can evict its cached result. */
    static void completeGrid(ClientTerrainSampler sampler, int baseX, int baseZ, int step, int grid,
                             ClientColumnSample[] samples, BooleanSupplier current) {
        completeChunks(sampler,baseX,baseZ,step,grid,samples,current,System::nanoTime,Long.MAX_VALUE,Integer.MAX_VALUE);
    }

    /** Commit a bounded slice, including every requested column in each admitted chunk. */
    static void completeGridSlice(ClientTerrainSampler sampler, int baseX, int baseZ, int step, int grid,
                                  ClientColumnSample[] samples, BooleanSupplier current) {
        completeChunks(sampler,baseX,baseZ,step,grid,samples,current,System::nanoTime,32_000_000L,8);
    }

    // False means another *needed* chunk remains. Merely reaching the budget
    // on the last useful chunk must not force a second worker admission.
    static boolean completeChunks(ClientTerrainSampler sampler, int baseX, int baseZ, int step, int grid,
                               ClientColumnSample[] samples, BooleanSupplier current, LongSupplier clock,
                               long budgetNanos, int maxChunks) {
        long started=clock.getAsLong();
        int completed=0;
        for(int z=0;z<grid;) {
          int endZ=end(baseZ,z,step,grid);
          for(int x=0;x<grid;) {
            int endX=end(baseX,x,step,grid);
            boolean needed=false;
            for(int zz=z;zz<endZ && !needed;zz++)for(int xx=x;xx<endX;xx++)
                if(required(samples[zz*grid+xx])){needed=true;break;}
            if(!needed){x=endX;continue;}
            if(completed>0 && (completed>=maxChunks || clock.getAsLong()-started>=budgetNanos))return false;
            // Third-party samplers may not poll until after generating a whole chunk.
            if (!current.getAsBoolean()) throw new java.util.concurrent.CancellationException();
            sampler.refineSurfaceChunk(baseX,baseZ,step,grid,samples,x,endX,z,endZ,current);
            completed++;
            x=endX;
          }
          z=endZ;
        }
        return true;
    }
    static boolean required(ClientColumnSample sample) {
        return sample==null || !sample.captured() && !(sample.reusableFor(false) && sample.volume()!=null);
    }
    static int end(int base,int start,int step,int grid) {
        int world=base+(start-VssLodLayout.SAMPLE_MARGIN)*step;
        return Math.min(grid,start+(16-Math.floorMod(world,16)-1)/step+1);
    }
}
