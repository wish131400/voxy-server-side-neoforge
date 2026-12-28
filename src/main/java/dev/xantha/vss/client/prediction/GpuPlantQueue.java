package dev.xantha.vss.client.prediction;

import java.util.*;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;

/** The 1024-block tile plus the canopy halo has exactly 216 x 216 sites.
 * A result contains only the two offsets, chunk-corner and range bits.
 * Captures, soil, biome rules and the decision to plant remain CPU-owned. */
final class GpuPlantQueue {
    static final int SPAN = 1024, SIDE = 216;
    static final int CORNER = 32, OUTSIDE = 64;
    record Job(int x,int z,long seed,PredictionDecorationRange range,long epoch) {
        int minX() { return Math.floorDiv(x-26,5); }
        int minZ() { return Math.floorDiv(z-26,5); }
        int[] input() { return new int[]{minX(),minZ(),0,SIDE}; }
    }
    private final PredictionTileManager owner;
    private final Map<Job,int[]> ready = new LinkedHashMap<>();
    private final LinkedHashSet<Job> waiting = new LinkedHashSet<>();
    private Job submitted;
    private long used, misses, stale;
    private String disabled;

    GpuPlantQueue(PredictionTileManager owner) { this.owner=owner; }

    void anticipate(Iterable<PredictionTileKey> keys) {
        if (!owner.layout().trees() || !owner.gpuPreviews.accepting()) return;
        var range = owner.decorationRange;
        if (!range.enabled()) return;
        long seed = PredictionFarGround.seed(owner.sampler());
        int left=32;
        for (var key : keys) {
            if (left-- == 0) break;
            if (owner.layout().tileBlocks(key.lod()) != SPAN || owner.pending.contains(key)) continue;
            offer(new Job(key.tileX()*SPAN,key.tileZ()*SPAN,seed,range,owner.meshRevision.get()));
        }
    }

    synchronized void offer(Job job) {
        if (disabled != null || ready.containsKey(job) || job.equals(submitted)) return;
        if (waiting.size()<4) waiting.add(job);
    }

    synchronized boolean pending() { return !waiting.isEmpty(); }
    synchronized Job take() {
        var it=waiting.iterator();
        while (it.hasNext()) {
            var job=it.next();
            it.remove();
            if (job.epoch == owner.meshRevision.get() && job.range.equals(owner.decorationRange))
                return submitted=job;
        }
        return null;
    }

    synchronized void retry(Job job) {
        if (job != submitted) return;
        submitted=null;
        offer(job);
    }

    synchronized void finish(Job job,int[] sites) {
        if (submitted != job) { stale++; return; }
        submitted=null;
        if (job.epoch != owner.meshRevision.get() || !job.range.equals(owner.decorationRange)) { stale++; return; }
        if (ready.size() >= 4) ready.remove(ready.keySet().iterator().next());
        ready.put(job,sites);
    }

    int[] consume(PredictionVoxySource.Tile tile,PredictionFarGround ground) {
        if (tile.span()!=SPAN || !owner.gpuPreviews.enabled()) return null;
        return claim(new Job(tile.baseX(),tile.baseZ(),ground.seed,PredictionDecorationRange.current(),
                owner.meshRevision.get()),ground);
    }

    synchronized int[] claim(Job job, PredictionFarGround ground) {
        waiting.remove(job);
        if (job.equals(submitted)) submitted=null;
        int[] sites=ready.remove(job);
        if (sites == null || job.epoch != owner.meshRevision.get()) { misses++; return null; }
        if (sites.length != SIDE*SIDE) { disable("invalid site count"); return null; }
        for (int i=0;i<sites.length;i+=997) {
            int gx=job.minX()+i%SIDE,gz=job.minZ()+i/SIDE;
            long root=ground.root(gx,gz);
            int x=ground.x(gx,root),z=ground.z(gz,root);
            if (sites[i] != encode(gx,gz,x,z)) { disable("site mismatch"); return null; }
        }
        used++;
        return sites;
    }

    static int encode(int gx,int gz,int x,int z) {
        boolean corner=((gx*5+2)&15)<=4 && ((gz*5+2)&15)<=4;
        return (x-gx*5+2)+(z-gz*5+2)*5+(corner?CORNER:0)
                +(PredictionDecorationRange.placementPoint(x,z)?0:OUTSIDE);
    }

    synchronized void disable(String message) { disabled=message; clear(); }
    synchronized void clear() { waiting.clear(); submitted=null; ready.clear(); }
    synchronized Map<String,Object> snapshot() {
        return Map.of("hits",used,"misses",misses,"stale",stale,"queued",waiting.size(),
                "ready",ready.size(),"disabled",disabled==null?"":disabled);
    }
}
