package dev.xantha.vss.client.prediction;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;

/** Only the manager under its monitor advances a scan. Readers see the last complete result. */
final class PredictionDetailSampler {
    private final PredictionTileManager owner;

    PredictionDetailSampler(PredictionTileManager owner) {
        this.owner = owner;
    }

    Map<String,Object> latest() {
        var result = lastDetails;
        if (detailNavigation != owner.navigationGeneration || PredictionPerformanceMonitor.active()
                && detailEpoch != PredictionPerformanceMonitor.detailInterval()) return null;
        return result;
    }

    double ageMillis() {
        return (System.nanoTime() - detailCompletedAt) / 1e6;
    }

    /** Sampled diagnostics only; never used to admit, discard or lower the quality of work. */
    Map<String,Object> snapshot() {
        var scan = new DetailScan();
        while (scan.keys.hasNext()) scan.visit(scan.keys.next());
        return scan.finish();
    }

    private DetailScan scanInProgress;
    private volatile Map<String,Object> lastDetails;
    private long detailEpoch = -1, detailNavigation = -1, detailCompletedAt;

    /** Bounded client tick work. Only complete scans become visible to the monitor. */
    void sample(long interval) {
        if (detailEpoch != interval || detailNavigation != owner.navigationGeneration) {
            detailEpoch = interval;
            detailNavigation = owner.navigationGeneration;
            scanInProgress = null;
            lastDetails = null;
        }
        // The monitor publishes once a second. Reuse a completed census between publications.
        if (scanInProgress == null && lastDetails != null && System.nanoTime()-detailCompletedAt < 750_000_000L) return;
        if (scanInProgress == null) scanInProgress = new DetailScan();
        var scan = scanInProgress;
        long start = System.nanoTime();
        for (int i = 0; i < 512 && scan.keys.hasNext(); i++) {
            scan.visit(scan.keys.next());
            if ((i & 15) == 15 && System.nanoTime() - start >= 350_000L) break;
        }
        if (!scan.keys.hasNext()) {
            var result = scan.finish();
            detailCompletedAt = System.nanoTime();
            lastDetails = result;
            scanInProgress = null;
        }
    }

    private final class DetailScan {
        final java.util.Iterator<PredictionTileKey> keys = owner.voxyDetailTargets.iterator();
        final long now = System.nanoTime();
        int remaining;
        final Map<Integer,Map<String,Object>> levels = new java.util.TreeMap<>();
        final java.util.PriorityQueue<Map<String,Object>> oldest = new java.util.PriorityQueue<>(
                java.util.Comparator.comparingDouble(v -> (double)v.get("ageSeconds")));
        final Map<String, Map<String,Object>> probes = new java.util.LinkedHashMap<>();
        final String configuredProbes = PredictionAcceptanceSettings.enabled()
                ? System.getProperty("vss.acceptance.detailTiles", "") : "";
        final List<String> probeTiles = configuredProbes.isBlank() ? List.of()
                : java.util.Arrays.asList(configuredProbes.split(","));

        void visit(PredictionTileKey key) {
            var row=levels.computeIfAbsent(key.lod(),ignored->{
                var counts=new java.util.LinkedHashMap<String,Object>();
                for(String name:List.of("targets","missing","dirty","upgrading","complete","visual","coveredByChildren","pending","visibleRemaining"))counts.put(name,0);
                return counts;
            });
            row.put("targets",(int)row.get("targets")+1);
            var tile=owner.ready.get(key);int axis=tile==null?0:tile.cellAxis(),target=owner.targetCellAxis(key);
            String state = tile == null ? "missing" : owner.dirtyTiles.contains(key) ? "dirty"
                    : tile.data().visualHeld ? "visual"
                    : axis < target || PredictionSurfaceRefinement.pending(tile) ? "upgrading" : "complete";
            if ((state.equals("missing") || state.equals("upgrading")) && owner.coveredByChildren(key)) state = "coveredByChildren";
            row.put(state,(int)row.get(state)+1);
            boolean queued=owner.pending.contains(key);
            if(queued)row.put("pending",(int)row.get("pending")+1);
            if (key.lod() == 0 && !probeTiles.isEmpty()) {
                String coordinate = key.tileX() + "/" + key.tileZ();
                if (probeTiles.contains(coordinate)) {
                    var trace = owner.detailTraces.get(key);
                    probes.put(coordinate, Map.of("axis", axis, "targetAxis", target, "state", state,
                            "pending", queued, "visible", owner.viewWork(key, false),
                            "demandSinceNanos", trace == null ? 0 : trace.demandSince));
                }
            }
            if(state.equals("complete") || state.equals("visual") || state.equals("coveredByChildren"))return;
            remaining++;boolean visible=owner.viewWork(key,false);
            if(visible)row.put("visibleRemaining",(int)row.get("visibleRemaining")+1);
            var trace=owner.detailTraces.get(key);
            double age=trace==null?0:Math.max(0,now-trace.demandSince)/1e9;
            if(oldest.size()<8 || age>(double)oldest.peek().get("ageSeconds")) {
                var detail=new java.util.LinkedHashMap<String,Object>();
                detail.putAll(Map.<String,Object>of("x",key.tileX(),"z",key.tileZ(),"lod",key.lod(),"state",state,
                        "axis",axis,"targetAxis",target,"pending",queued,"visible",visible,"ageSeconds",age,
                        "ageMeaning","demand"));
                if(trace!=null)detail.putAll(trace.snapshot(now,owner.dirtyTiles.contains(key)));
                owner.waits.describe(key, now, detail);
                detail.put("contentRevision",owner.captureEpochs.getOrDefault(key,0L));
                oldest.add(detail);if(oldest.size()>8)oldest.poll();
            }
        }

        Map<String,Object> finish() {
            var samples=new ArrayList<>(oldest);samples.sort(java.util.Comparator.comparingDouble(v->-(double)v.get("ageSeconds")));
            return Map.of("remaining",remaining,"byLod",levels,"oldestIncomplete",samples,"maxQueueWaitSeconds",owner.metrics.maxQueueWaitNanos.get()/1e9,
                    "agedRendererAdmissions",owner.agedRendererAdmissions,"agedParentAdmissions",owner.agedParentAdmissions,"probes",probes);
        }
    }
}
