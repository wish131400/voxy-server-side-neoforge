package dev.xantha.vss.client.prediction;

import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/** One in-flight, read-only crosshair query per dimension. Never generate terrain on the tick thread. */
final class PredictionZoomFocus {
    private PredictionViewObservation.Snapshot aim;
    private CompletableFuture<VssLodFocus> pending;
    private VssLodFocus focus;
    private long nextPick;

    // Compare angles at the SAME viewport height: dynamic resolution is not a zoom.
    static boolean magnified(double scale, double base, boolean active) {
        return base > 0 && Double.isFinite(scale) && scale >= base * (active ? 1.5 : 1.8);
    }

    VssLodFocus update(PredictionViewObservation.Snapshot frame, boolean usingSpyglass,
                       boolean enabled, long now, Supplier<PredictionTileManager.RenderSnapshot> tiles) {
        if (!enabled || frame == null || !frame.fresh(now) || !frame.zoomed()
                || usingSpyglass != frame.scoping() || !frame.view().hasProjection()) {
            aim = null;
            focus = null;
            nextPick = 0;
            if (pending != null) pending.cancel(false);
            pending = null;
            return null;
        }
        boolean moved = aim == null || frame.view().changedFrom(aim.view());
        if (moved) focus = null;
        if (pending != null) {
            if (!pending.isDone()) return focus;
            if (!moved) focus = VssLodFocus.stabilize(focus, pending.join());
            pending = null;
        }
        // Recheck an empty ray as coverage arrives, and a hit as finer heights replace previews.
        if (moved || now - nextPick >= 0) {
            aim = frame;
            nextPick = now + 200_000_000L;
            var snapshot = tiles.get();
            pending = CompletableFuture.supplyAsync(() -> pick(snapshot, frame));
        }
        return focus;
    }

    static VssLodFocus pick(PredictionTileManager.RenderSnapshot snapshot,
                            PredictionViewObservation.Snapshot frame) {
        var ray = frame.ray();
        var hit = ClientPredictionState.pickResidentViewFocus(snapshot, ray.origin(), ray.direction(),
                snapshot.layout().maxDistanceBlocks(), frame.tanHalfFov(), frame.scale());
        if (hit == null) return null;
        // The old broad telescope patch could pin a kilometre of terrain. Keep only
        // the central part of the field, with a hard cap even for a very distant hit.
        double distance = Math.hypot(hit.x() - ray.origin().x, hit.z() - ray.origin().z);
        double radius = Math.max(32, Math.min(96, distance * frame.tanHalfFov() * .5));
        return new VssLodFocus(hit.x(), hit.z(), radius, frame.scale());
    }
}
