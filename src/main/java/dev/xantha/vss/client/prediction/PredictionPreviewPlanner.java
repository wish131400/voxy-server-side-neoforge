package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTerrainHints.Gate;
import static dev.xantha.vss.client.prediction.PredictionTileResidencyPolicy.coveredByAncestor;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTile;
import dev.xantha.vss.client.prediction.PredictionTileManager.Admission;

/** Owns speculative region offers, grid tickets and retries for one manager.
 * Scheduling and worker handoffs use the manager monitor, never a separate planner lock. */
final class PredictionPreviewPlanner {
    private final PredictionTileManager owner;

    PredictionPreviewPlanner(PredictionTileManager owner) {
        this.owner = owner;
        previewDemand = new PredictionClientPreparation<>(demand -> {
                if (owner.closed || owner.paused || owner.navigationGeneration != demand.navigation()) { Gate.SUPERSEDED.hit(); return null; }
                var ticket = demand.submit();
                return ticket == null ? null : new PreviewLease(demand, ticket);
            });
    }

    void abandonView() {
        previewLeases.values().removeIf(lease -> !lease.ticket.region);
        previewRetry.clear();
        previewCursor = flightCursor = 0;
        nextPreviewDemand = 0;
    }

    void admitted(PredictionTileKey key) {
        regionOwners.admitted(key);
    }

    void pause() {
        regionOwners.clear();
        clearPreviewLeases();
    }

    void close() {
        regionOwners.clear();
        rearCursor = 0;
        nextRearOffer = 0;
        previewDemand.clear();
        clearPreviewLeases();
    }

    // Never wait for the optional transport (including its tick lock) from tickWork or a sampler.
    final PredictionRegionOwnership regionOwners = new PredictionRegionOwnership();

    private int rearCursor;
    private long nextRearOffer;

    private boolean rearTerrain(PredictionTileKey key) {
        return owner.workView != null && owner.outsideCurrentView(key) && !owner.liveViewDependency(key)
                && !owner.transitionTargets.containsKey(key) && !owner.mediumCoverage.paths().contains(key)
                && !PredictionWorkOrder.scoped(key,owner.layout(),owner.buildFocus);
    }

    private int baseCursor;
    private boolean preferBase;

    // Walk concentric square perimeters in tile space, interleaving native preview LODs.
    // No dependency on renderer demand or on a resident parent. Never probe disk synchronously.
    private PredictionTileKey baseCandidate(int cursor) {
        int levels = Math.min(3, owner.layout().levelCount()-2);
        if (levels <= 0) return null;
        int lod = 2 + cursor % levels;
        int span = owner.layout().tileBlocks(lod);
        int radius = Math.min(32, 1 + VSSClientConfig.CONFIG.predictionDistanceBlocks / span);
        int index = (cursor / levels) % (4 * radius * (radius + 1));
        int ring = (int)((1 + Math.sqrt(1 + index)) / 2);
        int offset = index - 4 * ring * (ring - 1);
        // Interleave the four sides so each bounded scan sees all directions.
        int t = offset / 4 - ring;
        int dx = switch (offset % 4) { case 0 -> t; case 1 -> ring; case 2 -> -t; default -> -ring; };
        int dz = switch (offset % 4) { case 0 -> -ring; case 1 -> t; case 2 -> ring; default -> -t; };
        return new PredictionTileKey(owner.dimension, (int)Math.floor(owner.cameraBlockX/span)+dx,
                (int)Math.floor(owner.cameraBlockZ/span)+dz, lod);
    }

    private void prepareRearTerrain(long now) {
        synchronized (owner) {
            prepareRearTerrainLocked(now);
        }
    }

    private void prepareRearTerrainLocked(long now) {
        if (owner.closed || owner.paused || owner.workView == null || !owner.generationReady() || !hintBackend(owner.sampler())
                || owner.startupCacheActive() || now < nextRearOffer) return;
        if (regionOwners.next(now) != null || !regionOwners.canOffer()) { Gate.BASE_NO_SLOT.hit(); return; }
        nextRearOffer = now + 100_000_000L;
        int size = owner.scheduledPlan.size() + owner.rendererTurns.size();
        PredictionTileKey best = null;
        boolean independent = false;
        double score = Double.POSITIVE_INFINITY;
        // Keep known rear holes as a fast path, but reserve alternate turns for the independent sweep.
        for (int i=-Math.min(size,8);i<24;i++) {
            PredictionTileKey key;
            if (i < 0) {
                if (rearCursor >= size) rearCursor = 0;
                int index = rearCursor++;
                key = index < owner.scheduledPlan.size() ? owner.scheduledPlan.get(index)
                        : owner.rendererTurns.get(index-owner.scheduledPlan.size()).key();
                if (!rearTerrain(key)) continue;
            } else {
                key = baseCandidate(baseCursor++);
                if (baseCursor < 0) baseCursor = 0;
                if (key == null) break;
            }
            Gate.BASE_SCAN.hit();
            if (owner.ready.containsKey(key) || owner.voxyOwnedTiles.contains(key)) { Gate.BASE_COVERED.hit(); continue; }
            if (owner.pending.contains(key) || regionOwners.contains(key)) { Gate.BASE_BUSY.hit(); continue; }
            if (owner.dirtyTiles.contains(key) || owner.fallbackKeys.contains(key) || owner.previewOnly(key) || !owner.retryReady(key)) {
                Gate.BASE_INVALID.hit(); continue;
            }
            int span = owner.layout().tileBlocks(key.lod()), x = key.tileX()*span, z = key.tileZ()*span;
            double distance = PredictionWorkOrder.distanceSquared(key,owner.layout(),owner.cameraBlockX,owner.cameraBlockZ);
            double radius = VSSClientConfig.CONFIG.predictionDistanceBlocks;
            if (distance > radius*radius) { Gate.BASE_RANGE.hit(); continue; }
            int axis = owner.terrainCellAxis(key,null,owner.targetCellAxis(key));
            if ((axis != 8 && axis != 16) || axis >= owner.layout().cellAxis(key.lod()) || span/axis < 4
                    || !PredictionTerrainHints.supportedStep(span/axis,axis) || owner.sampler().preferChunkSurfaceGrid(span/axis)) {
                Gate.BASE_AXIS.hit(); continue;
            }
            if (!PredictionTerrainHints.regionFits(key.dimension().location(),x,z,span/axis,axis)) {
                Gate.BASE_WINDOW.hit(); continue;
            }
            if (PredictionTerrainHints.hasRegion(key.dimension().location(),x,z,span/axis,axis,now)) {
                Gate.BASE_PRESENT.hit(); continue;
            }
            if (owner.cachedUpgrade(key) || owner.diskCache() != null && owner.diskCache().terrainProbePending(owner.diskKey(key))) {
                Gate.BASE_CACHE.hit(); continue;
            }
            if (owner.flight.approaching(owner.cameraBlockX,owner.cameraBlockZ,x,z,span,
                    VSSClientConfig.CONFIG.predictionExactDistanceBlocks,now)) distance *= .25;
            if (owner.viewBand(key) == PredictionWorkView.RECENT || !owner.outsideCurrentView(key)) distance *= .5;
            if (owner.effectivelyDesired(key)) distance *= .25;
            if (best == null || (i >= 0) != independent && preferBase
                    || (i >= 0) == independent && distance < score) {
                best = key; score = distance; independent = i >= 0;
            }
        }
        if (best == null) return;
        int axis = owner.terrainCellAxis(best,null,owner.targetCellAxis(best));
        if (regionOwners.claim(best,owner.layout().tileBlocks(best.lod())/axis,axis,now)) {
            regionOwners.offered(best);
            preferBase = !independent;
            if (independent) Gate.BASE_OFFER.hit();
            Gate.REAR_OFFER.hit();
        }
    }

    /** Foreground work never waits for the server. Only defer voxelization when a parent covers the rear. */
    boolean remoteTerrain(PredictionTileKey key, boolean scoped, PredictionTile resident, long now) {
        boolean owned = regionOwners.contains(key);
        if (!owned && !PredictionTerrainHints.regionMode()) return false;
        boolean eligible = PredictionTerrainHints.regionMode() && !scoped && resident == null
                && !owner.fallbackKeys.contains(key) && !owner.previewOnly(key) && !owner.dirtyTiles.contains(key)
                && !key.equals(owner.reclaimTargetForAdmission()) && owner.effectivelyDesired(key) && hintBackend(owner.sampler());
        int axis = eligible ? owner.terrainCellAxis(key, null, owner.targetCellAxis(key)) : 0;
        int span = owner.layout().tileBlocks(key.lod());
        int step = axis == 0 ? 0 : span / axis;
        if (eligible) {
            eligible = (axis == 8 || axis == 16) && axis < owner.layout().cellAxis(key.lod()) && step >= 4 && step <= 128
                    && !owner.sampler().preferChunkSurfaceGrid(step)
                    && PredictionTerrainHints.regionFits(key.dimension().location(), key.tileX()*span, key.tileZ()*span, step, axis);
        }
        // Never make a visible hole wait for a network round trip. Native rear demand may
        // use the spare lane, but immediately returns to local admission on entering view.
        if (eligible && owner.workView != null && !rearTerrain(key)) {
            if (owned) Gate.REAR_TAKEOVER.hit();
            eligible = false;
        }
        if (eligible && owner.workView != null && coveredByAncestor(owner.ready.keySet(),owner.layout(),key)
                && regionOwners.park(key,step,axis,now)) return true;
        if (eligible && !coveredByAncestor(owner.ready.keySet(), owner.layout(), key)) {
            eligible = owner.voxyDetail(key) && owner.workView != null && owner.outsideCurrentView(key) && !owner.liveViewDependency(key);
        }
        if (owned) return regionOwners.holds(key, axis, eligible, now);
        if (!eligible || key.lod() > 0 && owner.parentInput(key, axis, owner.layout()) != null) return false;
        return regionOwners.claim(key, step, axis, now);
    }

    void resumeRegions(int cx, int cz, long until) {
        var key = regionOwners.next(System.nanoTime());
        if (key == null || System.nanoTime() >= until) return;
        if (regionOwners.speculative(key)) {
            long now = System.nanoTime();
            if (regionOwners.finishOffer(key,now)) nextRearOffer = now + 1_000_000_000L;
            return;
        }
        if (rearTerrain(key) && !owner.dirtyTiles.contains(key) && !owner.fallbackKeys.contains(key)
                && !owner.previewOnly(key) && coveredByAncestor(owner.ready.keySet(),owner.layout(),key)) {
            int axis = owner.terrainCellAxis(key,null,owner.targetCellAxis(key));
            if (axis > 0 && regionOwners.park(key,owner.layout().tileBlocks(key.lod())/axis,axis,System.nanoTime())) return;
        }
        if (owner.enqueue(key, cx, cz, false) != Admission.QUEUED) regionOwners.rotate(key);
    }

    private record PreviewLease(PreviewDemand demand, PredictionTerrainHints.GridTicket ticket) {}
    private final Map<PredictionTileKey, PreviewLease> previewLeases = new java.util.HashMap<>();
    private final PredictionClientPreparation<PreviewDemand, PreviewLease> previewDemand;
    private int previewCursor, flightCursor;
    private void clearPreviewLeases() {
        previewLeases.values().forEach(lease -> lease.ticket.cancelRegion());
        previewLeases.clear();
    }
    private boolean currentPreview(PreviewLease lease) {
        var demand = lease.demand;
        if (!lease.ticket.region) return demand.navigation == owner.navigationGeneration;
        var key = demand.key;
        return !owner.dirtyTiles.contains(key) && !owner.ready.containsKey(key) && !owner.voxyOwnedTiles.contains(key)
                && (owner.desiredKeys.contains(key) || owner.voxyDetail(key));
    }
    private long nextPreviewDemand;
    // One grid per 50 ms, retained for ten passes so a slow queue head cannot monopolize planning.
    private final Map<PreviewDemand, Long> previewRetry = new java.util.HashMap<>();

    private record PreviewDemand(PredictionTileKey key, int step, int axis, long navigation) {
        PredictionTerrainHints.GridTicket submit() {
            int span = step * axis;
            return PredictionTerrainHints.anticipateLegacyGrid(key.dimension().location(), key.tileX() * span, key.tileZ() * span, step, axis, System.nanoTime());
        }
    }

    static boolean hintBackend(ClientTerrainSampler sampler) {
        return !sampler.floatingTerrain() && !sampler.supportsLodGrid()
                && !(sampler.stagedSurface() ? sampler.basicInteriorTerrain() : sampler.interiorTerrain());
    }

    private PreviewDemand previewDemand(PredictionTileKey key) {
        Gate.CANDIDATES.hit();
        if ((!owner.desiredKeys.contains(key) && !owner.voxyDetail(key)) || owner.voxyOwnedTiles.contains(key)
                || key.lod() < 0 || key.lod() >= owner.layout().levelCount()) {
            Gate.UNDESIRED.hit(); return null;
        }
        if (owner.dirtyTiles.contains(key) && owner.ready.containsKey(key)) { Gate.DIRTY.hit(); return null; }
        // Pending also includes cache probes and work waiting for executor admission. It is not coverage.
        var resident = owner.ready.get(key);
        if (resident != null && owner.sampler().stagedSurface()) { Gate.RESIDENT.hit(); return null; }
        int axis = owner.terrainCellAxis(key, resident, owner.targetCellAxis(key));
        int span = owner.layout().tileBlocks(key.lod());
        if (resident != null && resident.cellAxis() >= axis) { Gate.RESIDENT.hit(); return null; }
        if (axis < 8 || axis > 16 || axis >= owner.layout().cellAxis(key.lod()) || Integer.bitCount(axis) != 1
                || span / axis < 4 || span / axis > 64) { Gate.RESOLUTION.hit(); return null; }
        if (!PredictionTerrainHints.intersects(key.dimension().location(), (long) key.tileX() * span,
                (long) key.tileZ() * span, span / axis, axis)) { Gate.OUTSIDE.hit(); return null; }
        return new PreviewDemand(key, span / axis, axis, owner.navigationGeneration);
    }

    private void collectPreview(List<PreviewDemand> batch, PredictionTileKey key) {
        var demand = previewDemand(key);
        if (demand != null && !previewRetry.containsKey(demand) && !batch.contains(demand)) batch.add(demand);
    }

    // Read the just-published work queues before admission, including Voxy-only targets outside
    // the ordinary plan. Reject out-of-window tiles BEFORE spending a grid slot.
    void anticipatePreviews(long now) {
        synchronized (owner) {
            regionOwners.prune(key -> regionOwners.speculative(key) || owner.effectivelyDesired(key) && !owner.ready.containsKey(key) && !owner.pending.contains(key));
            regionOwners.expedite(key -> !regionOwners.speculative(key) && (owner.dirtyTiles.contains(key) || owner.previewOnly(key) || owner.fallbackKeys.contains(key)
                    || owner.workView != null && !rearTerrain(key)
                    || (!coveredByAncestor(owner.ready.keySet(), owner.layout(), key)
                        && (!owner.voxyDetail(key) || owner.workView == null || !owner.outsideCurrentView(key) || owner.liveViewDependency(key)))));
        }
        var submitted = previewDemand.poll();
        if (PredictionTerrainHints.regionMode()) {
            if (submitted != null) submitted.ticket.cancelRegion();
            if (!previewLeases.isEmpty()) clearPreviewLeases();
            PredictionTerrainHints.backend(owner.generationReady() && hintBackend(owner.sampler()));
            prepareRearTerrain(now);
            return;
        }
        if (!PredictionTerrainHints.demandEnabled()) { clearPreviewLeases(); return; }
        previewLeases.values().removeIf(lease -> {
            if (lease.ticket.complete()) { Gate.LEASE_RELEASE.hit(); return true; }
            if (lease.ticket.region && !currentPreview(lease)) { lease.ticket.cancelRegion(); return true; }
            if (now - lease.ticket.deadline < 0) return false;
            lease.ticket.cancelRegion();
            Gate.LEASE_TIMEOUT.hit();
            return true;
        });
        if (submitted != null && !submitted.ticket.complete() && currentPreview(submitted)
                && now - submitted.ticket.deadline < 0 && previewLeases.size() < 4) {
            var key = submitted.demand.key;
            if ((!owner.pending.contains(key) || owner.cachePending.contains(key)) && !owner.ready.containsKey(key) && !previewLeases.containsKey(key)) {
                previewLeases.put(key, submitted);
                Gate.LEASE_GRANTED.hit();
            }
        }
        if (submitted != null && previewLeases.get(submitted.demand.key) != submitted) submitted.ticket.cancelRegion();
        if (PredictionTerrainHints.gridBusy() || previewDemand.pending() || nextPreviewDemand != 0 && now - nextPreviewDemand < 0) return;
        nextPreviewDemand = now + 50_000_000L;
        boolean eligible = owner.generationReady() && hintBackend(owner.sampler());
        PredictionTerrainHints.backend(eligible);
        if (!eligible) { (owner.generationReady() ? Gate.BACKEND : Gate.NOT_READY).hit(); return; }
        previewRetry.values().removeIf(deadline -> now - deadline >= 0);
        var batch = new ArrayList<PreviewDemand>(2);
        // Reserve the first slot for upcoming work. Skip the immediate executor front;
        // it usually finishes before a network round trip. Never wait for a reply.
        for (int i = 0; i < Math.min(8, owner.flightWork.size()) && batch.isEmpty(); i++) {
            if (flightCursor >= owner.flightWork.size()) flightCursor = 0;
            var key = owner.flightWork.get(flightCursor++);
            if (!owner.pending.contains(key)) collectPreview(batch, key);
        }
        int checked = 0;
        for (var request : owner.preparedWork) {
            if (!batch.isEmpty() || ++checked > 32) break;
            if (checked > 6 && !request.surface() && !owner.pending.contains(request.key())) collectPreview(batch, request.key());
        }
        // The scheduler may already have drained preparedWork. Look ahead in the published
        // plan itself instead of waiting for a worker or counting a pending cache probe.
        for (int i = 0; i < Math.min(48, owner.scheduledPlan.size()) && batch.isEmpty(); i++) {
            if (previewCursor >= owner.scheduledPlan.size()) previewCursor = 0;
            var key = owner.scheduledPlan.get(previewCursor++);
            if (!owner.pending.contains(key)) collectPreview(batch, key);
        }
        // Native-only demand is often the only populated lane in unified mode.
        // Leave the immediate front to local workers; cache probes are not CPU builds.
        checked = 0;
        for (var key : owner.voxyDetailWork) {
            if (!batch.isEmpty() || ++checked > 48) break;
            if (checked <= 4 || owner.pending.contains(key) && !owner.cachePending.contains(key)) continue;
            collectPreview(batch, key);
            if (!batch.isEmpty()) Gate.RENDERER_LOOKAHEAD.hit();
        }
        if (!batch.isEmpty()) Gate.LOOKAHEAD.hit();
        checked = 0;
        int rendererLimit = 1;
        for (var key : owner.voxyDetailWork) {
            if (checked++ == 12 || batch.size() >= rendererLimit) break;
            collectPreview(batch, key);
        }
        checked = 0;
        for (var request : owner.preparedWork) {
            if (checked++ == 16 || !batch.isEmpty()) break;
            if (!request.surface()) collectPreview(batch, request.key());
        }
        for (int i = 0; i < Math.min(24, owner.scheduledPlan.size()) && batch.isEmpty(); i++) {
            if (previewCursor >= owner.scheduledPlan.size()) previewCursor = 0;
            collectPreview(batch, owner.scheduledPlan.get(previewCursor++));
        }
        if (!batch.isEmpty() && previewDemand.request(batch.getFirst())) {
            for (var demand : batch) previewRetry.put(demand, now + 500_000_000L);
            Gate.SUBMITTED.hit();
        }
    }

    // Only yield within a normal generation turn. A failed scan retries the same
    // key immediately, without occupying a CPU slot or installing a wait/backoff.
    private boolean selectingAlternative;
    private PredictionTileKey yieldedPreview;
    boolean serviceGenerationTurn(int cx, int cz, long until) {
        selectingAlternative = !previewLeases.isEmpty();
        yieldedPreview = null;
        try {
            if (owner.selectGenerationWork(cx, cz, until)) return true;
        } finally { selectingAlternative = false; }
        if (yieldedPreview == null || System.nanoTime() >= until) return false;
        Gate.LEASE_IDLE.hit();
        var lease = previewLeases.get(yieldedPreview);
        if (lease != null && lease.ticket.region && lease.ticket.outstanding(System.nanoTime())
                && coveredByAncestor(owner.ready.keySet(), owner.layout(), yieldedPreview)) return false;
        if (lease != null) lease.ticket.cancelRegion();
        previewLeases.remove(yieldedPreview);
        return owner.enqueue(yieldedPreview, cx, cz, false) == Admission.QUEUED;
    }

    boolean deferToPreview(PredictionTileKey key, boolean scoped) {
        var lease = previewLeases.get(key);
        if (lease == null) return false;
        var demand = lease.demand;
        long now = System.nanoTime();
        boolean coveredRegion = lease.ticket.region && lease.ticket.outstanding(now)
                && coveredByAncestor(owner.ready.keySet(), owner.layout(), key);
        boolean urgent = (!selectingAlternative && !coveredRegion) || scoped || owner.nearbyDetail(key) || owner.previewOnly(key)
                || owner.fallbackKeys.contains(key) || owner.dirtyTiles.contains(key) || owner.ready.containsKey(key);
        if (!urgent && lease.ticket.outstanding(now) && currentPreview(lease)
                && hintBackend(owner.sampler()) && (lease.ticket.region ? demand.axis == owner.terrainCellAxis(key, null, owner.targetCellAxis(key)) : demand.equals(previewDemand(key)))) {
            if (yieldedPreview == null) yieldedPreview = key;
            Gate.LEASE_YIELD.hit();
            return true;
        }
        lease.ticket.cancelRegion();
        previewLeases.remove(key);
        (urgent ? Gate.LEASE_URGENT : Gate.LEASE_RELEASE).hit();
        return false;
    }
}
