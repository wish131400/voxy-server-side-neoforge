package dev.xantha.vss.client.prediction;

import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTile;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;

/** Session-only visual sufficiency. Never changes a sample, the disk quality or native mesh readiness. */
final class PredictionVisualQuality {
    private final LongAdder holds = new LongAdder(), denseHolds = new LongAdder(), wakes = new LongAdder();
    private final LongAdder controls = new LongAdder(), denseStarts = new LongAdder(), denseNative = new LongAdder();
    private final PredictionVisualAudit audit = new PredictionVisualAudit();

    // Do not infer confidence from a low resolution or a flat silhouette alone.
    static boolean supported(ClientTerrainSampler sampler) {
        // Independent native display columns already include material rules.
        // They can supply visual evidence without a Java surface stage.
        return (sampler.stagedSurface() || sampler instanceof RustTerrainSampler rust && rust.independentDisplayPoints())
                && PredictionPreviewPlanner.hintBackend(sampler)
                && sampler.profile().generatorSettings().equals("minecraft:overworld");
    }

    // A raw preview cannot certify itself. At most one intermediate display
    // pass may establish evidence before a speculative 64-cell upgrade.
    static int trialAxis(int resident, int full, int ordinary, double projected, VssLodLayout layout) {
        int trial = full / 2;
        if (resident >= trial || ordinary > trial || !(projected > 0) || !Double.isFinite(projected)) return 0;
        return PredictionScreenDetail.targetAxis(projected / .85, layout) <= trial ? trial : 0;
    }

    static double scale(PredictionWorkView view, PredictionTileKey key, VssLodLayout layout,
                        double minY, double maxY, double pixels) {
        if (view == null || !view.hasProjection() || key.lod() < 0 || key.lod() >= layout.levelCount()) return 0;
        return view.projectedSize(key,layout,minY,maxY,pixels) / layout.tileBlocks(key.lod());
    }

    // Counts are admission checks, not unique tiles. Snapshot only on diagnostic requests.
    enum Reason { FIRST, EDIT, DERIVED, NATIVE, COVERAGE, NEAR, SURFACE, BACKEND, HINT, STRUCTURE, GEOMETRY, PROJECTION, FULL, CONTROL, REFINE, SATISFIED }
    private final LongAdder[] decisions = java.util.Arrays.stream(Reason.values()).map(r -> new LongAdder()).toArray(LongAdder[]::new);
    int bypass(Reason reason, boolean record) {
        if (record) decisions[reason.ordinal()].increment();
        return 0;
    }

    static boolean near(PredictionTileKey key, VssLodLayout layout, double x, double z, PredictionNearPreload preload) {
        int guard = Math.max(PredictionFarPolicy.DIRECT_BLOCKS, (preload.radius() + 2) * 16);
        return PredictionWorkOrder.distanceSquared(key,layout,x,z) <= (double)guard * guard;
    }

    // Zero means full fidelity, including runtime surface rules. A positive axis is a
    // display goal, not a certification of sample quality. Never subdivide just to pass a test.
    static int projectedAxis(PredictionRelief relief, double scale, VssLodLayout layout, int lod, boolean held) {
        if (relief == null || !relief.visualSafe() || !(scale > 0) || !Double.isFinite(scale)) return 0;
        double projected = scale * layout.tileBlocks(lod) / (held ? 1 : .85);
        int axis = PredictionScreenDetail.targetAxis(projected,layout);
        // A shore or a ridge gets one extra step relative to the screen goal, not to the
        // current resident (which would keep doubling on every pass).
        if (relief.coast() || relief.maxStep() > Math.max(4,relief.spacing())) axis *= 2;
        return axis >= layout.cellAxis(lod) ? 0 : axis;
    }

    // The material pass sees the resident's actual elevation range rather than the entire
    // dimension. Keep a halo for unsampled relief. Geometry still uses the conservative box.
    static double materialScale(PredictionWorkView view, PredictionTile tile, VssLodLayout layout,
                                double minY, double maxY, double pixels) {
        var bounds = tile.depthBound();
        if (bounds != null && bounds.maxY() >= bounds.minY()) {
            int pad = Math.max(16,tile.spacingBlocks() * 2);
            minY = Math.max(minY,(double)bounds.minY() - pad);
            maxY = Math.min(maxY,(double)bounds.maxY() + pad);
            if (minY > maxY) return 0;
        }
        return scale(view,tile.key(),layout,minY,maxY,pixels);
    }

    // A 64-cell leaf is a geometry requirement, not a request for every surface hook.
    // Keep the full grid when required. Only defer one-block material detail when it
    // projects to at most 1.5 pixels (one pixel on slopes and shores), with hysteresis.
    static int displayAxis(PredictionRelief relief, double scale, double materialScale, VssLodLayout layout, int lod,
                           boolean held, int floor) {
        if (relief == null || !relief.materialSafe() || relief.structure() || !(scale > 0) || !Double.isFinite(scale)) return 0;
        int geometry = projectedAxis(relief,scale,layout,lod,held);
        int full = layout.cellAxis(lod);
        if (geometry > 0 && floor < full) return Math.max(geometry,floor);
        double limit = relief.coast() || relief.maxStep() > Math.max(4,relief.spacing()) ? 1 : 1.5;
        return floor <= full && materialScale > 0 && materialScale <= limit * (held ? 1 : .85) ? full : 0;
    }

    // An async snapshot may only discard a guess already accepted by live admission.
    static boolean stillSatisfied(PredictionTile tile, PredictionWorkView view, VssLodLayout layout,
                                  double minY, double maxY, double pixels, double x, double z, PredictionNearPreload preload) {
        if (tile == null || tile.data() == null || !tile.data().visualHeld || near(tile.key(),layout,x,z,preload)) return false;
        int goal = displayAxis(tile.data().visualEvidence,scale(view,tile.key(),layout,minY,maxY,pixels),
                materialScale(view,tile,layout,minY,maxY,pixels),layout,tile.key().lod(),true,0);
        return goal > 0 && tile.cellAxis() >= goal;
    }

    // Keep a deterministic control group on the original path. No duplicate generation for measurement.
    static boolean control(PredictionTileKey key) {
        int hash = key.tileX()*0x9e3779b9 + key.tileZ()*0x85ebca6b + key.lod();
        return ((hash ^ (hash >>> 16)) & 15) == 0;
    }

    boolean evaluate(PredictionTile tile, int goal, VssLodLayout layout, int target) {
        var data = tile.data();
        boolean old = data.visualHeld;
        boolean suitable = goal > 0 && tile.cellAxis() >= goal;
        boolean shadow = suitable && control(tile.key());
        if (goal > 0) decisions[(shadow ? Reason.CONTROL : suitable ? Reason.SATISFIED : Reason.REFINE).ordinal()].increment();
        if (shadow && !data.visualControl) controls.increment();
        data.visualControl = shadow;
        boolean hold = suitable && !shadow;
        if (hold != old) {
            data.visualHeld = hold;
            if (hold) {
                holds.increment();
                if (goal == layout.cellAxis(tile.key().lod())) fullGridHolds.increment();
                if (target == layout.tileBlocks(tile.key().lod())) denseHolds.increment();
            } else wakes.increment();
        }
        return hold;
    }

    private final LongAdder fullGridHolds = new LongAdder(), basicUpgrades = new LongAdder();
    private final java.util.concurrent.ConcurrentMap<String,LongAdder> starts = new java.util.concurrent.ConcurrentHashMap<>();

    void basicUpgrade() { basicUpgrades.increment(); }

    // Bounded buckets, recorded on the first slice only. Never emit per-tile log lines.
    void denseStart(boolean nativeRequest, Reason reason, int lod, double distance, double scale) {
        String bucket = reason.name() + ":L" + lod + ":" + (distance <= 256 ? "0-256" : distance <= 384 ? "256-384"
                : distance <= 512 ? "384-512" : distance <= 768 ? "512-768" : "768+")
                + ":" + (!(scale > 0) ? "unknown" : scale <= 1 ? "<=1px" : scale <= 1.5 ? "<=1.5px" : ">1.5px");
        starts.computeIfAbsent(bucket, ignored -> new LongAdder()).increment();
        denseStarts.increment();
        if (nativeRequest) denseNative.increment();
    }

    void compare(PredictionTile old, PredictionTile next, double scale) {
        if (old != null && old.data().visualControl && !PredictionSurfaceRefinement.pending(next))
            audit.compare(old,next,scale);
    }

    Map<String, Object> snapshot() {
        var reasons = new java.util.LinkedHashMap<String,Long>();
        for (var reason : Reason.values()) reasons.put(reason.name(), decisions[reason.ordinal()].sum());
        var dense = new java.util.TreeMap<String,Long>();
        starts.forEach((key,value) -> dense.put(key,value.sum()));
        return Map.of("surfaceWork",Map.of("fullGridHolds",fullGridHolds.sum(),"basicUpgrades",basicUpgrades.sum(),"starts",dense),
                "decisions", reasons, "holds", holds.sum(), "denseHolds", denseHolds.sum(), "wakes", wakes.sum(),
                "controls", controls.sum(), "denseStarts", denseStarts.sum(), "denseNative", denseNative.sum(),
                "controlAudit", audit.snapshot());
    }
}
