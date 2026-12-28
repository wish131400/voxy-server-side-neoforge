package dev.xantha.vss.client.prediction;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import static dev.xantha.vss.client.prediction.GpuTerrainKernel.REGION;

/** Worker-owned regions. Workers consume other regions while the render
 * thread has the request and take back unfinished work without waiting. */
final class GpuDisplayQueue {
    private static final int AREA = REGION * REGION;
    private final GpuDisplayPolicy policy = new GpuDisplayPolicy();
    private final LinkedHashSet<Request> waiting = new LinkedHashSet<>();
    private final Set<Request> active = new HashSet<>();
    private long consumed, returned, stale;
    private volatile String disabled;

    static final class Request {
        final int x, z, step;
        final long epoch;
        private int[] heights;
        private long nanos;
        Request(int x, int z, int step, long epoch) {
            this.x=x; this.z=z; this.step=step; this.epoch=epoch;
        }
    }

    synchronized boolean pending() { return !waiting.isEmpty(); }
    synchronized void clear() { waiting.clear(); active.clear(); }
    synchronized void disable(String reason) { disabled = reason; clear(); }
    synchronized Map<String,Object> snapshot() {
        return Map.of("regions",policy.snapshot(),"consumed",consumed,"returned",returned,"stale",stale,
                "queued",waiting.size(),"disabled",disabled == null ? "" : disabled);
    }

    synchronized Request offer(int x, int z, int step, long epoch) {
        if (disabled != null || active.size() >= 12) return null;
        var job = new Request(x,z,step,epoch);
        waiting.add(job);
        active.add(job);
        return job;
    }

    synchronized List<Request> take(int limit, long epoch) {
        var result = new ArrayList<Request>();
        var it = waiting.iterator();
        while (it.hasNext() && result.size() < limit) {
            var job = it.next();
            it.remove();
            if (job.epoch == epoch) result.add(job);
            else active.remove(job);
        }
        return result;
    }

    synchronized void finish(List<Request> batch, int[] output, long epoch, long nanos) {
        for (int i=0;i<batch.size();i++) {
            var job = batch.get(i);
            if (job.epoch != epoch || !active.contains(job)) { stale++; continue; }
            boolean valid = false;
            for (int j=i*AREA; j<(i+1)*AREA; j++) {
                int h = output[j];
                if (h == GpuTerrainKernel.DEFER) continue;
                if (h < -64 || h > 320) { disable("invalid display height"); return; }
                valid = true;
            }
            if (!valid) continue;
            job.heights = Arrays.copyOfRange(output,i*AREA,(i+1)*AREA);
            job.nanos = nanos / batch.size();
        }
    }

    synchronized int[] claim(Request job, long epoch) {
        waiting.remove(job);
        if (!active.remove(job) || job.epoch != epoch || job.heights == null) {
            returned++;
            return null;
        }
        consumed++;
        return job.heights;
    }

    private record Region(int x, int z, int cold, GpuDisplayPolicy.Trial trial, Request job) {}

    boolean fill(PredictionTileManager owner, RustTerrainSampler rust, int baseX, int baseZ,
                 int step, int size, ClientColumnSample[] samples, BooleanSupplier current) {
        if (disabled != null || size < 2 * REGION || step < 8 || ((baseX|baseZ|step)&3) != 0
                || !rust.independentDisplayPoints() || !owner.gpuPreviews.accepting()) return false;
        long epoch = owner.meshRevision.get();
        var pending = new ArrayDeque<Region>();
        try {
            for (int z=0;z<size;z+=REGION) for (int x=0;x<size;x+=REGION) {
                int cold = 0;
                if (x+REGION <= size && z+REGION <= size) {
                    for (int j=z;j<z+REGION;j++) for (int i=x;i<x+REGION;i++) {
                        var sample = samples[j*size+i];
                        if (sample == null || !sample.reusableForDisplay()) cold++;
                    }
                }
                var trial = policy.begin(step, cold >= GpuDisplayPolicy.MIN_COLD_COLUMNS);
                var job = trial.gpu() ? offer(baseX+(x-1)*step,baseZ+(z-1)*step,step,epoch) : null;
                var region = new Region(x,z,cold,trial,job);
                if (job != null) pending.add(region);
                else sample(owner,rust,baseX,baseZ,step,size,samples,current,epoch,region);
            }
            while (!pending.isEmpty())
                sample(owner,rust,baseX,baseZ,step,size,samples,current,epoch,pending.remove());
            return true;
        } finally {
            for (var region : pending) {
                claim(region.job,epoch);
                policy.finish(region.trial,0,0,false,false,false);
            }
        }
    }

    private void sample(PredictionTileManager owner, RustTerrainSampler rust, int baseX, int baseZ,
                        int step, int size, ClientColumnSample[] samples, BooleanSupplier current,
                        long epoch, Region region) {
        Request job = region.job;
        int[] hints = job == null ? null : claim(job,owner.meshRevision.get());
        long start = System.nanoTime();
        boolean complete = false;
        try {
            for (int z=region.z;z<Math.min(size,region.z+REGION);z+=8)
                for (int x=region.x;x<Math.min(size,region.x+REGION);x+=8) {
                    if (!current.getAsBoolean() || owner.closed || owner.paused || owner.sampler()!=rust
                            || epoch != owner.meshRevision.get() || Thread.currentThread().isInterrupted())
                        throw new CancellationException();
                    int bx=baseX+(x-1)*step, bz=baseZ+(z-1)*step;
                    if (hints != null) {
                        try {
                            rust.sampleDisplayHeights(bx,bz,step,samples,z*size+x,size,hints,
                                    (z-region.z)*REGION+x-region.x);
                            continue;
                        } catch (UnsatisfiedLinkError oldLibrary) {
                            disable("missing displayHeightPoints");
                            hints = null;
                        }
                    }
                    rust.sampleDisplayGridInPlace(bx,bz,step,Math.min(8,size-x),Math.min(8,size-z),
                            samples,z*size+x,size);
                }
            complete = true;
        } finally {
            // Exclude time spent doing other CPU regions in parallel.
            long cost = System.nanoTime()-start + (hints == null ? 0 : job.nanos);
            policy.finish(region.trial,cost,region.cold,job != null,hints != null,complete);
        }
    }
}

