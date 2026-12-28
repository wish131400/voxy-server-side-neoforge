package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionDispatch.Stage;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTile;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionDemandChanged;
import dev.xantha.vss.client.prediction.PredictionTileManager.SurfaceCacheAttempt;

/** One admitted build. The executor owns this object after submission. Only run() releases
 * acquired resources. A task removed before execution releases its two queue reservations. */
final class PredictionTileBuild implements Runnable {
    private final PredictionTileManager owner;
    private final PredictionBuildMetrics metrics;
    private final PredictionTileKey key;
    private final VssLodLayout tileLayout;
    private final boolean surface, cacheOnly, idle, scoped, scopePromoted, finishedCacheOnly;
    private final long revision, navigation, enqueueNanos;
    private final int buildSurfaceSettings;
    private final PredictionCpuBudget.Reservation cpuReservation;
    private final PredictionBuildLifecycle.Slots buildSlots;

    PredictionTileBuild(PredictionTileManager owner, PredictionTileKey key, Stage stage,
                        boolean idle, boolean scoped,
                        PredictionCpuBudget.Reservation cpuReservation, PredictionBuildLifecycle.Slots buildSlots) {
        this.owner = owner;
        this.metrics = owner.metrics;
        this.key = key;
        this.tileLayout = owner.layout();
        this.surface = stage == Stage.SURFACE || stage == Stage.SURFACE_CACHE;
        this.cacheOnly = stage == Stage.CACHE || stage == Stage.SURFACE_CACHE;
        this.idle = idle;
        this.scoped = scoped;
        this.scopePromoted = PredictionWorkOrder.scoped(key, tileLayout, owner.buildFocus)
                && PredictionWorkOrder.distanceSquared(key, tileLayout, owner.cameraBlockX, owner.cameraBlockZ)
                >= Math.pow(PredictionDetailBands.fineRadius(tileLayout.maxDistanceBlocks(), owner.dimension), 2);
        this.finishedCacheOnly = !owner.generationReady();
        this.cpuReservation = cpuReservation;
        this.buildSlots = buildSlots;
        this.revision = owner.meshRevision.get();
        this.navigation = owner.navigationGeneration;
        this.buildSurfaceSettings = owner.surfaceSettings;
        this.enqueueNanos = System.nanoTime();
    }

    private long buildStartedNanos, captureEpoch;
    private boolean retainSurface, localEdit;
    private String exitStage = "prepare";
    private byte[] voxelIdentity;
    private PredictionTile previousTerrain;
    private PredictionMemoryBudget.Reservation reservation;
    private PredictionCpuBudget.Lease cpuLease;
    private PredictionDiskCache.Lease diskLease;
    private ClientTerrainSampler.SamplingScope terrainRequest;
    private PredictionDecorationRange.Scope decorationRequest;
    private boolean continueSurface;
    private boolean buildAdmitted;
    private ClientColumnSample[] resumableGrid;
    private PredictionSuspendedSamples.Identity resumeIdentity;
    private int seedSamples, pendingSeeds;
    private boolean resumedGrid;

    @Override
    public void run() {
        buildStartedNanos = System.nanoTime();
        long buildCpuStart = PredictionTileManager.currentCpuNanos();
        boolean visibleBuild = owner.viewWork(key, surface);
        long waitNanos = buildStartedNanos - enqueueNanos;
        metrics.queueWaitNanos.add(waitNanos);
        metrics.maxQueueWaitNanos.accumulateAndGet(waitNanos, Math::max);
        var buildOutcome = PredictionMemoryBudget.BuildOutcome.CANCELLED;
        boolean captureDeferred = false;
        PredictionDenseAdmission.Run denseRun = null;
        if (owner.dirtyTiles.contains(key) && owner.ready.containsKey(key)) {
            synchronized (owner) {
                captureDeferred = owner.captureRefresh.defer(key, System.nanoTime());
            }
        }
        // Read content validity and its epoch together; terrain generation stays outside the lock.
        synchronized (owner) {
            captureEpoch = owner.captureEpochs.getOrDefault(key, 0L);
            if (!surface && !cacheOnly)
                denseRun = owner.denseAdmission.begin(key, Thread.currentThread().getId(), buildCpuStart);
            retainSurface = !owner.invalidatedSurfaces.contains(key);
            localEdit = owner.localSurfaceEdits.contains(key);
        }
        owner.detailEvent(key,cacheOnly?"cache-running":"generation-running");
        owner.activeBuildThreads.add(Thread.currentThread());
        try {
            if (captureDeferred) { metrics.captureRefreshDeferrals.increment(); return; }
            execute();
        } catch (PredictionDemandChanged changed) {
            // Grace can expire between planning turns. First observation is the fallback split.
            if (denseRun != null && changed.reason.equals("no-demand"))
                owner.denseAdmission.lostDemand(key, PredictionTileManager.CPU_TIMES::getThreadCpuTime);
            // A turn/zoom is immediately retryable. Preserve the old tile,
            // release all leases in finally, and never create failure backoff.
            owner.detailEvent(key, "superseded");
            metrics.supersededBuilds.increment();
            metrics.withdrawnBuilds.computeIfAbsent((surface ? "surface/" : "terrain/") + changed.reason,
                    ignored -> new java.util.concurrent.atomic.LongAdder()).increment();
            long cost = Math.max(0, PredictionTileManager.currentCpuNanos() - buildCpuStart);
            metrics.withdrawnCpuNanos.add(cost);
            // Total cost of the cancelled build, grouped by exit site (not exclusive stage CPU).
            metrics.withdrawalCosts.computeIfAbsent((surface ? "surface/" : "terrain/") + changed.reason + "/" + exitStage,
                    ignored -> new java.util.concurrent.atomic.LongAdder()).add(cost);
            if (resumableGrid != null && navigation == owner.navigationGeneration
                    && !changed.reason.equals("no-demand") && !changed.reason.equals("real-coverage")
                    && (owner.desiredKeys.contains(key) || owner.voxyDetail(key) || resumedGrid)
                    && !owner.dirtyTiles.contains(key) && !owner.voxyOwnedTiles.contains(key)
                    && owner.captureContentCurrent(key, captureEpoch, revision)) {
                boolean passing = changed.reason.equals("transit") || changed.reason.equals("near-preload")
                        || owner.nearPreload.transit() != null;
                owner.suspendedSamples.keep(key, resumeIdentity, resumableGrid, seedSamples, pendingSeeds, passing && !resumedGrid);
                // Capture invalidation can race the volume accounting above.
                if (navigation != owner.navigationGeneration || !owner.captureContentCurrent(key, captureEpoch, revision)
                        || owner.dirtyTiles.contains(key) || owner.voxyOwnedTiles.contains(key))
                    owner.suspendedSamples.discard(key);
            }
        } catch (PredictionGridWait wait) {
            // Save progress only for the original demand. The usual finally releases CPU,
            // build memory and pending flags; the producer is never cancelled by a follower.
            if (resumableGrid != null && navigation == owner.navigationGeneration && !owner.dirtyTiles.contains(key)
                    && owner.captureCurrent(key, captureEpoch, revision)) {
                owner.suspendedSamples.keep(key, resumeIdentity, resumableGrid, seedSamples, pendingSeeds, false);
                owner.gridWaits.defer(key, wait.ready, System.nanoTime(), captureEpoch, revision, navigation);
                if (navigation != owner.navigationGeneration || !owner.captureContentCurrent(key, captureEpoch, revision)
                        || owner.dirtyTiles.contains(key) || owner.voxyOwnedTiles.contains(key)) owner.suspendedSamples.discard(key);
            }
        } catch (PredictionWorkDeferred deferred) {
            owner.detailEvent(key,"contention");metrics.contentionDeferrals.incrementAndGet();
            // The owning chunk build will populate the shared cache. Give
            // this worker back to other terrain instead of parking it.
            if (!owner.closed && !owner.paused && revision == owner.meshRevision.get() && owner.effectivelyDesired(key))
                owner.deferredUntil.put(key, System.nanoTime() + PredictionTileManager.CONTENTION_RETRY_NANOS);
        } catch (java.util.concurrent.CancellationException cancelled) {
            // Lifecycle cancellation is immediately retryable after resume.
            // A backend declining a still-current tile needs backoff so it
            // cannot monopolize the first execution slot every replan.
            if (!owner.closed && !owner.paused && revision == owner.meshRevision.get()
                    && navigation == owner.navigationGeneration
                    && !Thread.currentThread().isInterrupted() && owner.effectivelyDesired(key)
                    && captureEpoch == owner.captureEpochs.getOrDefault(key, 0L)) {
                owner.failedAt.put(key, System.nanoTime());
            }
        } catch (OutOfMemoryError error) {
            buildOutcome = PredictionMemoryBudget.BuildOutcome.FAILED;
            metrics.failedTiles.incrementAndGet();
            if (owner.memoryBudget.pauseAfterOutOfMemory()) {
                dev.xantha.vss.common.VSSLogger.warn(
                        "VSS prediction builds paused after JVM heap exhaustion; retaining coarse coverage");
            }
        } catch (Throwable throwable) {
            buildOutcome = PredictionMemoryBudget.BuildOutcome.FAILED;
            owner.failedAt.put(key, System.nanoTime());
            if (owner.closed || owner.paused || Thread.currentThread().isInterrupted()) return;
            metrics.failedTiles.incrementAndGet();
            dev.xantha.vss.common.VSSLogger.error(
                    "VSS prediction tile build failed: " + key, throwable);
        } finally {
            if (denseRun != null) owner.denseAdmission.finish(key, denseRun, PredictionTileManager.currentCpuNanos());
            if (buildAdmitted) {
                (visibleBuild ? metrics.visibleCpuNanos : metrics.backgroundCpuNanos)
                        .add(Math.max(0, PredictionTileManager.currentCpuNanos() - buildCpuStart));
                (visibleBuild ? metrics.visibleQueueTimings : metrics.backgroundQueueTimings).record(waitNanos);
            }
            // Normal execution transfers the reservation to its lease;
            // early cancellation releases it here. Both closes are idempotent.
            if (cpuReservation != null) cpuReservation.close();
            if (captureEpoch != owner.captureEpochs.getOrDefault(key, 0L))
                metrics.captureDiscardNanos.add(System.nanoTime() - buildStartedNanos);
            if (diskLease != null) diskLease.close();
            if (decorationRequest != null) decorationRequest.close();
            if (terrainRequest != null) terrainRequest.close();
            owner.activeBuildThreads.remove(Thread.currentThread());
            if (buildSlots != null) buildSlots.close();
            if (reservation != null) { reservation.finishBuild(buildOutcome); reservation.close(); }
            if (cpuLease != null) cpuLease.close();
            owner.builds.finish(key);
            if (!owner.closed && !owner.paused) owner.dispatch.finish(new PredictionDispatch.Done<>(key, navigation, revision,
                    captureEpoch, !surface, continueSurface, cacheOnly, buildAdmitted, System.nanoTime()));
        }
    }

    private void execute() {
        if (!owner.captureCurrent(key, captureEpoch, revision)) {
            metrics.admissionReasons[PredictionBuildMetrics.ADMIT_NOT_DESIRED].increment();
            return;
        }
        if (!cacheOnly && owner.deferBackground(key, surface)) { owner.detailEvent(key,"view-deferred");metrics.viewDeferredAdmissions.increment(); return; }
        if (idle && (!owner.idleAdmissionReady() || !owner.idleTargets.containsKey(key))) return;
        // A queued coverage/scope task may have become ordinary work.
        // Release it for bounded admission instead of filling the CPU.
        if (!cacheOnly && !(surface && owner.visibleSurface(key)) && owner.ordinaryRefinement(key) && !owner.refinementPending.contains(key)) {
            metrics.admissionReasons[PredictionBuildMetrics.ADMIT_RELEASED].increment();
            return;
        }
        if (!cacheOnly && !owner.localWorkAllowed(key, surface)) {
            metrics.admissionReasons[PredictionBuildMetrics.ADMIT_MEDIUM].increment();
            return;
        }
        if (!cacheOnly && !surface && !owner.terrainBuildNeeded(key)) {
            metrics.admissionReasons[PredictionBuildMetrics.ADMIT_TERRAIN_NEEDED].increment();
            return;
        }
        if (surface && !owner.surfaceBuildReady(key)) {
            metrics.admissionReasons[PredictionBuildMetrics.ADMIT_SURFACE_READY].increment();
            return;
        }
        previousTerrain = surface ? owner.ready.get(key) : null;
        if (surface && previousTerrain == null) {
            metrics.admissionReasons[PredictionBuildMetrics.ADMIT_NO_PREVIOUS].increment();
            return;
        }
        boolean workerUrgent = !idle && (owner.urgentDirty(key)
                || surface && owner.visibleSurface(key) || !surface && owner.voxyDetail(key)
                || !surface && (owner.ready.get(key) == null || owner.mediumCoverageWork(key))
                || PredictionWorkOrder.scoped(key, tileLayout, owner.buildFocus));
        // Keep queued capacity until all validity checks pass, then
        // transfer it to execution under the budget's single lock.
        cpuLease = cacheOnly ? null : cpuReservation.acquire(workerUrgent);
        if (!cacheOnly && cpuLease == null) {
            owner.detailEvent(key,"cpu-budget");metrics.admissionReasons[PredictionBuildMetrics.ADMIT_CPU_BUDGET].increment();
            // The task already waited in the executor queue. Let the
            // next planner tick decide when to retry; adding another
            // wall-clock backoff here would restart a detail delay
            // that may have elapsed while this worker was waiting.
            return;
        }
        // Lease acquisition can span a camera update. Check before opening any sampler context.
        if (!cacheOnly && !owner.buildCurrent(key, captureEpoch, revision, 0, surface, false, null)) {
            metrics.admissionReasons[PredictionBuildMetrics.ADMIT_NOT_DESIRED].increment();
            return;
        }
        prepareBuild();
    }

    private void prepareBuild() {
        decorationRequest = owner.decorationRange.enter();
        boolean previewSurface=surface && !cacheOnly && owner.farTemplatePreview(key);
        if (buildSlots != null && buildSlots.farPreview && !previewSurface) {
            continueSurface = true;
            return;
        }
        // Decide at execution time, after queue wait. Keep the existing completion slot
        // and the resident preview until the normal exact publisher accepts the result.
        // With no real-chunk ring, only the outer band can finish with templates.
        // Inner previews remain provisional and still promote to exact placement.
        boolean templateBuild = surface && !cacheOnly && (owner.templatesOnly()
                || (previewSurface || key.dimension().equals(net.minecraft.world.level.Level.NETHER)) && owner.farRegion(key));
        boolean promote = !templateBuild && !previewSurface && !cacheOnly && buildSlots != null && buildSlots.farCompletion
                && owner.farCompletion(key) && owner.flight.approaching(owner.cameraBlockX,owner.cameraBlockZ,
                previousTerrain.baseBlockX(),previousTerrain.baseBlockZ(),previousTerrain.spanBlocks(),
                owner.farDecorationRadius(),System.nanoTime());
        boolean approximateSurface=templateBuild || previewSurface || surface && !cacheOnly && !promote && owner.useFarSurface(key);
        if (surface && !cacheOnly && !approximateSurface) {
            int span = tileLayout.tileBlocks(key.lod());
            owner.vegetationForBuild(buildSurfaceSettings).deferIfRenderingBusy(key.tileX() * span,
                    key.tileZ() * span, span, 1,
                    () -> owner.buildCurrent(key, captureEpoch, revision, previousTerrain.cellAxis(), true, false, null));
        }
        reservation = owner.reserveWorkspace(key, cacheOnly, surface);
        if (reservation == null) return;
        if (!cacheOnly) owner.requireBuildCurrent(key, captureEpoch, revision, 0, surface, false, null);
        terrainRequest = owner.sampler().terrainRequest();
        voxelIdentity = owner.diskCache() == null ? null : owner.voxelContentIdentity();
        PredictionTile voxelResident = owner.ready.get(key);
        boolean lookupUpgrade = owner.diskCache() != null && !surface && voxelResident != null
                && (owner.diskCache().terrainProbePending(owner.diskKey(key)) || owner.cachedUpgrade(key));
        if (restoreVoxels(voxelResident, lookupUpgrade) || finishedCacheOnly) return;
        if (surface) buildSurface(previewSurface, templateBuild, approximateSurface, promote);
        else new TerrainGrid().build(lookupUpgrade);
    }

    private boolean restoreVoxels(PredictionTile voxelResident, boolean lookupUpgrade) {
        if (owner.diskCache() != null && !owner.dirtyTiles.contains(key) && (voxelResident == null || cacheOnly || lookupUpgrade)) {
            long readStarted = System.nanoTime();
            try (var lease = owner.diskCache().lease(PredictionDiskCache.Key.voxels(key.tileX(),key.tileZ(),key.lod()))) {
                var saved = owner.diskCache().readVoxels(lease,key,buildSurfaceSettings,voxelIdentity,owner.restoreTemplates());
                owner.requireCaptureCurrent(key,captureEpoch,revision);
                if (saved != null && (!lease.valid() || saved.voxels().axis() > tileLayout.cellAxis(key.lod()))) saved = null;
                if (saved != null && PredictionVoxelCache.improves(saved, voxelResident)) {
                    // A cached tile can predate the first city response. Restoring it
                    // bypasses TerrainGrid, so register its missing regions here too.
                    var cached = saved.voxels();
                    if (cached.step() <= 16 && owner.decorationAllowed(key))
                        owner.cityHints.observeArea(cached.baseX() - 16, cached.baseZ() - 16, cached.span() + 32);
                    buildAdmitted = true;
                    var completed = saved.restore(owner.meshIds.incrementAndGet(),
                            scopePromoted && (voxelResident == null || voxelResident.scopeOnly()),voxelResident);
                    if (owner.publishTile(completed,reservation,revision,captureEpoch,false,false,true,PredictionRelief.of(completed))) {
                        reservation.completeBuild(completed.retainedHeapBytes(),0,false); reservation = null;
                        if (completed.data().voxyTile != saved.voxels())
                            owner.persistVoxels(completed,revision,captureEpoch,buildSurfaceSettings,voxelIdentity);
                        if (saved.completedTemplates()) metrics.templateRestores.increment();
                        metrics.voxelRestores.increment(); metrics.builtTiles.incrementAndGet();
                        continueSurface = owner.surfaceBuildReady(key);
                    }
                    return true;
                }
            } finally { metrics.diskReadNanos.add(System.nanoTime()-readStarted); }
        }
        return false;
    }

    private void buildSurface(boolean previewSurface, boolean templateBuild, boolean approximateSurface, boolean promote) {
        // Decoration owns world-coordinate voxels, not the terrain sampling grid.
        // Attach it to the current immutable terrain instead of waiting for final
        // terrain resolution and replaying the complete density/colour build.
        buildAdmitted = true;
        if (!cacheOnly && !PredictionWorkOrder.scoped(key, tileLayout, owner.buildFocus)) owner.mediumSinceSurface.set(0);
        long surfaceStarted = System.nanoTime();
        owner.requireBuildCurrent(key, captureEpoch, revision, previousTerrain.cellAxis(), true, cacheOnly, null);
        var base = previousTerrain.data().voxyTile;
        var vegetation=approximateSurface ? null : owner.vegetationForBuild(buildSurfaceSettings);
        java.util.function.BooleanSupplier currentSurface=() ->
                owner.buildCurrent(key,captureEpoch,revision,previousTerrain.cellAxis(),true,cacheOnly,null);
        var cachedPlants=cacheOnly ? vegetation.restoreForRendering(base.baseX(),base.baseZ(),
                base.span(),1,tileLayout.trees(),owner.editedCells::contains,currentSurface) : null;
        var plants=approximateSurface ? PredictionVegetation.Tile.EMPTY : cacheOnly ? cachedPlants.tile()
                : vegetation.tileForRendering(base.baseX(),base.baseZ(),base.span(),1,tileLayout.trees(),owner.editedCells::contains,currentSurface);
        boolean complete=!previewSurface && (!cacheOnly || cachedPlants.complete());
        owner.requireBuildCurrent(key, captureEpoch, revision, previousTerrain.cellAxis(), true, cacheOnly, null);
        if(cacheOnly)owner.surfaceCacheAttempts.put(key,new SurfaceCacheAttempt(captureEpoch,revision,buildSurfaceSettings));
        var cities = owner.cityHints.cacheSnapshot(base.baseX(), base.baseZ(), base.span()).buildings();
        var surfaceVoxels=templateBuild
                ? owner.farDecorations().templatesOnly(base,cities,tileLayout.trees(),owner.editedCells::contains,
                        () -> currentSurface.getAsBoolean() && owner.farRegion(key))
                : approximateSurface
                ? previewSurface
                    ? owner.farDecorations().preview(base,previousTerrain.samples(),cities,tileLayout.trees(),owner.editedCells::contains,()->currentSurface.getAsBoolean() && owner.farTemplatePreview(key))
                    : owner.farDecorations().build(base,cities,tileLayout.trees(),owner.editedCells::contains,()->currentSurface.getAsBoolean() && owner.farRegion(key))
                : base.withVegetation(plants,cities,complete);
        if(approximateSurface)complete=surfaceVoxels.surfaceComplete();
        if(!complete && !approximateSurface && retainSurface)surfaceVoxels=surfaceVoxels.retainFeatures(base);
        var mesh = PredictionVoxelData.forVoxy(surfaceVoxels);
        mesh.completedTemplates = templateBuild && PredictionVoxelCache.validTemplates(surfaceVoxels)
                && !PredictionDecorationRange.partial(surfaceVoxels);
        mesh.terrainRevision = previousTerrain.terrainRevision();
        mesh.parentLod = previousTerrain.data().parentLod;
        mesh.surfaceRefinement = previousTerrain.data().surfaceRefinement;
        mesh.exteriorOnly = previousTerrain.data().exteriorOnly;
        mesh.hintedTerrain = previousTerrain.data().hintedTerrain;
        mesh.sparseTerrain = previousTerrain.data().sparseTerrain;
        if (templateBuild) {
            if (previousTerrain.data().completedTemplates) metrics.templateUpgrades.increment();
            if (!mesh.completedTemplates) metrics.templatePartial.increment();
            if (mesh.hintedTerrain) metrics.templateHinted.increment();
            if (owner.dirtyTiles.contains(key)) metrics.templateDirty.increment();
        }
        mesh.retainedSampleObjects = previousTerrain.data().retainedSampleObjects;
        mesh.retainedVolumeBytes = previousTerrain.data().retainedVolumeBytes;
        var completed = new PredictionTile(key, previousTerrain.heights(), previousTerrain.groundHeights(),
                previousTerrain.samples(), mesh, new PredictionDepthBound(previousTerrain.depthBound().minY(),
                Math.max(previousTerrain.depthBound().maxY(), surfaceVoxels.features().stream().mapToInt(PredictionVoxySource.Box::maxY).max().orElse(plants.maxY()))), System.nanoTime(), owner.meshIds.incrementAndGet(),
                previousTerrain.cellAxis(), previousTerrain.spacingBlocks(), previousTerrain.scopeOnly());
        metrics.decorationNanos.add(System.nanoTime() - surfaceStarted);
        if (owner.publishTile(completed, reservation, revision, captureEpoch, true, complete && !approximateSurface,
                owner.storedTiles.contains(key), PredictionRelief.of(completed))) {
            reservation.completeBuild(completed.retainedHeapBytes(), 0, false);
            reservation = null;
            if(promote)metrics.flightExactPromotions.increment();
            // A preview slot can produce a final template. Persist the validated
            // result, never an incomplete preview or a clipped decoration window.
            if (mesh.completedTemplates || (complete && !approximateSurface))
                owner.persistVoxels(completed,revision,captureEpoch,buildSurfaceSettings,voxelIdentity);
            metrics.builtTiles.incrementAndGet();
        }
        continueSurface=!complete;
    }

    private final class TerrainGrid {
        private PredictionTile resident;
        private ClientColumnSample[] batch, samples, capturedOverrides;
        private PredictionParentLod.Result derivedParent;
        private PredictionWorkView buildView;
        private boolean diskHit, preview, basicSurface, displayGoal, denseUpgrade, hintedTerrain, sparseTerrain, exteriorOnly;
        private dev.xantha.vss.common.worldgen.LostCityPreview.Tile cityBuildings;
        private int cellAxis, gridSize, stepBlocks, baseBlockX, baseBlockZ;
        private int[] heights;
        private PredictionCapturedTerrain.GridReader captureReader;

        private void build(boolean lookupUpgrade) {
            // A voxel probe may have outlived the request. Do not start another read on a miss.
            if (!cacheOnly && owner.diskCache() != null)
                owner.requireBuildCurrent(key, captureEpoch, revision, 0, false, false, null);
            resident = owner.ready.get(key);
            long diskStartedNanos = System.nanoTime();
            diskLease = owner.diskCache() == null ? null : owner.diskCache().lease(PredictionDiskCache.Key.terrain(key.tileX(), key.tileZ(), key.lod()));
            // Expired header probes may still have a better legacy payload.
            // A resident preview is only useful if the saved grid improves it.
            PredictionDiskCache.TerrainData cached = diskLease == null
                    || resident != null && !cacheOnly && !lookupUpgrade ? null
                    : owner.diskCache().readTerrainData(diskLease, 0);
            metrics.diskReadNanos.add(System.nanoTime() - diskStartedNanos);
            owner.requireCaptureCurrent(key, captureEpoch, revision);
            if (cached != null && (cached.cellAxis() < 1 || cached.cellAxis() > tileLayout.cellAxis(key.lod())
                    || (cached.cellAxis() & (cached.cellAxis()-1)) != 0
                    || (cached.cellAxis()+2)*(cached.cellAxis()+2) != cached.samples().length
                    || PredictionSurfaceRefinement.pending(cached.samples())
                    || resident != null && cached.cellAxis() <= resident.cellAxis())) cached=null;
            if (cacheOnly && (cached == null || resident != null && cached.cellAxis() <= resident.cellAxis())) {
                owner.diskCache().forgetTerrain(owner.diskKey(key));
                return;
            }
            batch = cached == null ? null : cached.samples();
            diskHit = batch != null;
            final int buildTargetAxis;
            synchronized (owner) {
                buildTargetAxis = owner.targetCellAxis(key);
                buildView = owner.workView;
            }
            cellAxis = diskHit ? cached.cellAxis()
                    : owner.terrainCellAxis(key, resident, buildTargetAxis);
            if (resident != null) cellAxis = Math.max(cellAxis, resident.cellAxis());
            buildAdmitted = true;
            // Recheck the actual axis before collecting parent inputs, not just before reduction.
            if (!cacheOnly && !diskHit)
                owner.requireBuildCurrent(key, captureEpoch, revision, cellAxis, false, false, buildView);
            PredictionParentLod.Input parentSource = !cacheOnly && !diskHit
                    ? owner.parentInput(key, cellAxis, tileLayout) : null;
            if (parentSource != null) requireCurrent();
            derivedParent = parentSource == null ? null : PredictionParentLod.reduce(parentSource, owner.sampler());
            if (derivedParent != null) batch = derivedParent.samples();
            requireCurrent();
            preview = cellAxis < tileLayout.cellAxis(key.lod());
            displayGoal = resident != null && cellAxis > resident.cellAxis() && !diskHit && !cacheOnly
                    && !PredictionVisualQuality.control(key)
                    && (preview || owner.sampler().stagedSurface())
                    && owner.visualTarget(key,resident,false) > 0;
            basicSurface = !diskHit && derivedParent == null && (displayGoal && owner.sampler().stagedSurface() || PredictionSurfaceRefinement.basicPass(owner.sampler().stagedSurface(),
                    resident == null ? null : resident.samples(), cellAxis, buildTargetAxis));
            gridSize = cellAxis + VssLodLayout.SAMPLE_MARGIN * 2;
            stepBlocks = tileLayout.tileBlocks(key.lod()) / cellAxis;
            denseUpgrade = batch == null && owner.unifiedVoxy && !cacheOnly && !scoped
                    && PredictionDenseAdmission.upgrade(resident, cellAxis, tileLayout.tileBlocks(key.lod()), owner.dirtyTiles.contains(key));
            if (denseUpgrade) {
                // A queued upgrade may have crossed the real window since admission.
                if (owner.nearDenseTakeover(key, tileLayout.tileBlocks(key.lod()))) return;
            }
            baseBlockX = key.tileX() * (key.lod() < tileLayout.levelCount()
                    ? tileLayout.tileBlocks(key.lod()) : PredictionTileManager.TILE_CHUNKS << key.lod());
            baseBlockZ = key.tileZ() * tileLayout.tileBlocks(key.lod());
            if (stepBlocks <= 16 && owner.decorationAllowed(key))
                owner.cityHints.observeArea(baseBlockX - 16, baseBlockZ - 16,
                    tileLayout.tileBlocks(key.lod()) + 32);
            LostCityHints.Snapshot citySnapshot = stepBlocks <= 16 && owner.decorationAllowed(key)
                    ? owner.cityHints.cacheSnapshot(baseBlockX, baseBlockZ, tileLayout.tileBlocks(key.lod()))
                    : new LostCityHints.Snapshot(null, true);
            cityBuildings = citySnapshot.buildings();
            sample();
        }

        private void requireCurrent() {
            owner.requireBuildCurrent(key, captureEpoch, revision, cellAxis, false, cacheOnly, buildView);
        }

        private void sample() {
            heights = new int[gridSize * gridSize];
            captureReader = owner.capturedTerrain.new GridReader();
            // Bounded native batches evaluate the grid; the Java fallback
            // samples the exterior surface without underground spans.
            exitStage = "grid";
            requireCurrent();
            long sampleStartedNanos = System.nanoTime();
            if (batch == null) {
                boolean captureChanged = owner.urgentDirty(key);
                if (owner.unifiedVoxy && !cacheOnly && !owner.dirtyTiles.contains(key)) {
                    resumeIdentity = new PredictionSuspendedSamples.Identity(revision, captureEpoch, cellAxis, basicSurface);
                    resumableGrid = owner.suspendedSamples.take(key, resumeIdentity);
                    resumedGrid = resumableGrid != null;
                }
                samples = resumedGrid ? resumableGrid : new ClientColumnSample[gridSize * gridSize];
                boolean exterior = owner.exteriorView && owner.unifiedVoxy && !scoped && !cacheOnly && !displayGoal
                        && stepBlocks == 1 && gridSize == 66 && cityBuildings == null && !captureChanged
                        && !owner.dirtyTiles.contains(key) && owner.sampler() instanceof PredictionExteriorGrid
                        && owner.sampler().preferChunkSurfaceGrid(stepBlocks);
                if (resumedGrid && !exterior) {
                    for (int i = 0; i < samples.length; i++)
                        if (samples[i] != null && samples[i].exteriorOnly()) samples[i] = null;
                }
                PredictionTile reusable = resident;
                for (int z = 0; z < gridSize; z++) for (int x = 0; x < gridSize; x++) {
                    // Bound capture/retained lookups by points rather than eight potentially wide rows.
                    if (((z * gridSize + x) & 63) == 0)
                        requireCurrent();
                    int blockX = baseBlockX + (x - VssLodLayout.SAMPLE_MARGIN) * stepBlocks;
                    int blockZ = baseBlockZ + (z - VssLodLayout.SAMPLE_MARGIN) * stepBlocks;
                    ClientColumnSample captured = owner.gridSampler.cachedGridSample(blockX, blockZ, stepBlocks, captureReader);
                    if (captured != null && captured.captured()) {
                        if (capturedOverrides == null) capturedOverrides = new ClientColumnSample[samples.length];
                        capturedOverrides[z * gridSize + x] = captured;
                    }
                    boolean staged = owner.sampler().stagedSurface();
                    boolean replaceWithCache = captured != null && (!staged || captured.captured());
                    ClientColumnSample retained = replaceWithCache ? null
                            : PredictionGridSampler.retainedSample(reusable, x, z, stepBlocks, (preview || staged), !preview && !staged);
                    if (captureChanged) retained = owner.sampler().retainAfterCapture(retained);
                    if (retained != null) retained = owner.capturedTerrain.gridSeed(retained);
                    if (captured != null || retained != null) metrics.reusedPointBuilds.increment();
                    int index = z * gridSize + x;
                    if (resumedGrid && samples[index] != null
                            && (samples[index].terrainHint() || samples[index].sparsePreview())) samples[index] = null;
                    boolean seed = resumeIdentity != null && samples[index] == null;
                    // A point cache can contain a preview. Keep completed slices
                    // from this grid, while still giving real captures precedence.
                    if (retained != null && retained.terrainHint()) retained = null;
                    if (replaceWithCache) samples[index] = captured;
                    else if (samples[index] == null) samples[index] = retained != null ? retained : captured;
                    if (seed && samples[index] != null) {
                        seedSamples++;
                        if (samples[index].surfacePending()) pendingSeeds++;
                    }
                }
                // Don't enter a whole-grid backend or retain a seed-only array after withdrawal.
                requireCurrent();
                if (resumeIdentity != null) resumableGrid = samples;
                java.util.function.BooleanSupplier gridCurrent =
                        () -> owner.buildCurrent(key, captureEpoch, revision, cellAxis, false, cacheOnly, buildView);
                if (!displayGoal && owner.sampler().preferChunkSurfaceGrid(stepBlocks)) {
                    if (!resumedGrid) owner.recordDenseStart(key,resident);
                    // Published columns should not consume the slice's chunk generation budget.
                    owner.sampler().reuseSurfaceGrid(baseBlockX, baseBlockZ, stepBlocks, gridSize, samples, gridCurrent);
                    // Keep partial direct grids private. Only a completed grid may reach
                    // columns, mesh, disk or the renderer. First coverage never yields.
                    boolean sliced = denseUpgrade && resumeIdentity != null && owner.denseAdmission.slice(key, resumedGrid);
                    boolean filled = exterior && PredictionExteriorGrid.prepare((PredictionExteriorGrid) owner.sampler(),
                            baseBlockX, baseBlockZ, gridSize, samples, sliced, () -> owner.exteriorView && gridCurrent.getAsBoolean());
                    if (sliced) {
                        boolean complete = filled ? !java.util.Arrays.stream(samples).anyMatch(PredictionSurfaceRefinement::required)
                                : PredictionSurfaceRefinement.completeChunks(owner.sampler(), baseBlockX, baseBlockZ,
                                stepBlocks, gridSize, samples, gridCurrent, System::nanoTime, 32_000_000L, 8);
                        if (!complete) {
                            owner.requireBuildCurrent(key, captureEpoch, revision, cellAxis, false, false, buildView);
                            if (navigation == owner.navigationGeneration && !owner.dirtyTiles.contains(key)) {
                                owner.suspendedSamples.keep(key, resumeIdentity, samples, seedSamples, pendingSeeds, false);
                                if (navigation != owner.navigationGeneration || !owner.captureContentCurrent(key, captureEpoch, revision)
                                        || owner.dirtyTiles.contains(key) || owner.voxyOwnedTiles.contains(key)) owner.suspendedSamples.discard(key);
                            }
                            metrics.gridSampleNanos.add(System.nanoTime() - sampleStartedNanos);
                            owner.detailEvent(key, "dense-slice");
                            return;
                        }
                    } else {
                        PredictionSurfaceRefinement.completeGrid(owner.sampler(), baseBlockX, baseBlockZ, stepBlocks, gridSize, samples, gridCurrent);
                    }
                    batch = samples;
                } else {
                    boolean checkpointable = resumeIdentity != null && owner.sampler().supportsLodGrid();
                    if (checkpointable) PredictionGridWait.enter();
                    try {
                        // Full geometry can still use a staged display grid. Never seed this
                        // upgrade with new server hints or let it mark surface rules complete.
                        if (displayGoal && !resumedGrid) owner.visualQuality.basicUpgrade();
                        batch = owner.gridSampler.sampleGridFast(baseBlockX, baseBlockZ, stepBlocks, gridSize, samples,
                                (preview || displayGoal), !preview || displayGoal && !basicSurface, basicSurface,
                                !cacheOnly && !displayGoal, gridCurrent);
                    } finally {
                        if (checkpointable) PredictionGridWait.leave();
                    }
                }
            } else {
                // Disk and parent inputs remain immutable during capture overlays.
                samples = new ClientColumnSample[gridSize * gridSize];
            }
            requireCurrent();
            // Keep the raw batch across late withdrawals in transit and on retries.
            // Every output slot is written below; never checkpoint overlays or enrichment.
            if (resumableGrid != null && (resumedGrid || owner.nearPreload.transit() != null
                    || basicSurface && preview && cellAxis <= 16)
                    && (seedSamples < samples.length || pendingSeeds != 0)) {
                samples = new ClientColumnSample[samples.length];
            } else {
                resumableGrid = null;
            }
            exitStage = "columns";
            metrics.gridSampleNanos.add(System.nanoTime() - sampleStartedNanos);
            resolveColumns();
        }

        private void resolveColumns() {
            if (diskHit) metrics.diskHitBuilds.increment(); else metrics.diskMissBuilds.increment();
            long colorStartedNanos = System.nanoTime();
            for (int dz = 0; dz < gridSize; dz++) {
                requireCurrent();
                if (captureEpoch != owner.captureEpochs.getOrDefault(key, 0L)) { metrics.captureEarlyExits.increment(); return; }
                if (owner.closed || owner.paused || revision != owner.meshRevision.get()
                        || Thread.currentThread().isInterrupted() || !owner.effectivelyDesired(key)) return;
                for (int dx = 0; dx < gridSize; dx++) {
                    int blockX = baseBlockX
                            + (dx - VssLodLayout.SAMPLE_MARGIN) * stepBlocks;
                    int blockZ = baseBlockZ
                            + (dz - VssLodLayout.SAMPLE_MARGIN) * stepBlocks;
                    int sampleIndex = dz * gridSize + dx;
                    // Captures are protected by captureEpoch; predicted columns can improve concurrently.
                    ClientColumnSample sample = derivedParent != null ? batch[sampleIndex]
                            : owner.sampler().stagedSurface() ? batch[sampleIndex] : owner.sampler().interiorTerrain() ? null
                            : !diskHit && capturedOverrides != null && capturedOverrides[sampleIndex] != null
                                    ? capturedOverrides[sampleIndex] : owner.gridSampler.cachedGridSample(blockX, blockZ, stepBlocks, captureReader);
                    if (sample == null) sample = batch != null ? batch[sampleIndex] : samples[sampleIndex];
                    // The native grid misses are rare; fill individual
                    // holes through the per-column path rather than
                    // dropping the tile.
                    if (sample == null) {
                        // A single cold column can span a view or preload change. Hits stay on the row check.
                        if (!cacheOnly)
                            owner.requireBuildCurrent(key, captureEpoch, revision, cellAxis, false, false, buildView);
                        metrics.colorFallbackPoints.increment();
                        sample = owner.gridSampler.sampleAt(blockX, blockZ, key.lod(), stepBlocks);
                    }
                    // Partial capture mips can blend a fallback and replace its flags.
                    exteriorOnly |= sample.exteriorOnly();
                    hintedTerrain |= sample.terrainHint();
                    sparseTerrain |= sample.sparsePreview();
                    if (!owner.sampler().interiorTerrain())
                        sample = owner.capturedTerrain.sample(blockX, blockZ, stepBlocks, sample, captureReader);
                    samples[sampleIndex] = sample;
                    heights[sampleIndex] = sample.surfaceY();
                }
            }
            requireCurrent();
            metrics.colorNanos.add(System.nanoTime() - colorStartedNanos);
            enrich();
        }

        private void enrich() {
            exitStage = "exterior";
            long exteriorStartedNanos = System.nanoTime();
            int exteriorUpdates = owner.previewOnly(key) || derivedParent != null || basicSurface || PredictionSurfaceRefinement.pending(samples) ? 0 : PredictionExteriorColumns.enrich(samples, gridSize, stepBlocks,
                    baseBlockX, baseBlockZ, owner.sampler(), () -> owner.buildCurrent(key, captureEpoch, revision, cellAxis, false, cacheOnly, buildView));
            // Complete floating columns can correct a preview's top as well as its underside.
            if (exteriorUpdates != 0)
                for (int i = 0; i < samples.length; i++) heights[i] = samples[i].surfaceY();
            requireCurrent();
            owner.sampler().resolveBiomeIndices(samples, gridSize, baseBlockX, baseBlockZ, stepBlocks);
            // Records and the tiles that a parent is reduced from have been through this.
            if (!diskHit && derivedParent == null)
                owner.sampler().finishWater(samples, gridSize, baseBlockX, baseBlockZ, stepBlocks);
            metrics.exteriorNanos.add(System.nanoTime() - exteriorStartedNanos);
            if (captureEpoch != owner.captureEpochs.getOrDefault(key, 0L)) { metrics.captureEarlyExits.increment(); return; }
            requireCurrent();
            long surfaceStarted = System.nanoTime();
            metrics.samplingNanos.add(surfaceStarted - buildStartedNanos);
            requireCurrent();
            var cachedVegetation = owner.vegetation;
            PredictionVegetation.Tile plants = cachedVegetation != null && owner.decorationAllowed(key)
                    ? cachedVegetation.cachedDisplayForRendering(baseBlockX, baseBlockZ,
                        tileLayout.tileBlocks(key.lod()), stepBlocks, owner.editedCells::contains)
                    : PredictionVegetation.Tile.EMPTY;
            if (captureEpoch != owner.captureEpochs.getOrDefault(key, 0L)) { metrics.captureEarlyExits.increment(); return; }
            requireCurrent();
            mesh(plants, surfaceStarted);
        }

        private void mesh(PredictionVegetation.Tile plants, long surfaceStarted) {
            exitStage = "mesh";
            long meshStarted = System.nanoTime();
            metrics.decorationNanos.add(meshStarted - surfaceStarted);
            requireCurrent();
            PredictionVoxySource.Tile voxels = PredictionVoxySource.build(key, samples,
                    gridSize, stepBlocks, owner.sampler(), plants, cityBuildings, false,
                    resident==null?null:resident.data().voxyTile,resident==null?null:resident.samples());
            requireCurrent();
            if (voxels != null && resident != null && retainSurface)
                voxels = voxels.retainFeatures(resident.data().voxyTile);
            else if (voxels != null && resident != null && localEdit)
                voxels = voxels.afterLocalEdit(resident.data().voxyTile, owner.editedCells::contains);
            PredictionVoxelData mesh = PredictionVoxelData.forVoxy(voxels);
            mesh.completedTemplates = resident != null && retainSurface && resident.data().completedTemplates
                    && PredictionVoxelCache.validTemplates(voxels);
            requireCurrent();
            int meshGridSize = cellAxis + 1;
            ClientColumnSample[] meshSamples = PredictionGridSampler.cropMargin(samples, gridSize, meshGridSize);
            int[] meshHeights = PredictionGridSampler.cropMargin(heights, gridSize, meshGridSize);
            if (cityBuildings != null) {
                meshSamples = PredictionCityGeometry.ground(meshSamples, cityBuildings, baseBlockX, baseBlockZ,
                        stepBlocks, meshGridSize, null).samples();
                for (int i = 0; i < meshHeights.length; i++) meshHeights[i] = meshSamples[i].surfaceY();
            }
            int[] meshGroundHeights = meshHeights;
            // Retain sampling provenance and immutable voxel columns for Voxy workers.
            mesh.parentLod = derivedParent == null ? null : derivedParent.proof();
            // Record provenance before cropping the halo or replacing city ground can hide a hint.
            mesh.exteriorOnly = exteriorOnly;
            mesh.hintedTerrain = hintedTerrain;
            mesh.sparseTerrain = sparseTerrain;
            if(owner.sampler().stagedSurface() && PredictionSurfaceRefinement.pending(samples))mesh.surfaceRefinement=samples;
            var retainedSamples=mesh.surfaceRefinement==null?new ClientColumnSample[0]:samples;
            mesh.retainedSampleObjects = PredictionSampleCompaction.compact(meshSamples,retainedSamples);
            mesh.retainedVolumeBytes = PredictionSampleCompaction.volumeBytes(meshSamples,retainedSamples);
            requireCurrent();
            PredictionDepthBound surfaceBounds = PredictionDepthBound.fromSamples(samples);
            if (resident != null && (retainSurface || localEdit)
                    && mesh.voxyTile.hasVegetation())
                surfaceBounds = new PredictionDepthBound(Math.min(surfaceBounds.minY(), resident.depthBound().minY()),
                        Math.max(surfaceBounds.maxY(), resident.depthBound().maxY()));
            PredictionTile completed = new PredictionTile(key, meshHeights, meshGroundHeights,
                    meshSamples, mesh, LostCityHints.includeBuildings(new PredictionDepthBound(surfaceBounds.minY(),
                    Math.max(surfaceBounds.maxY(), plants.maxY())), cityBuildings),
                    System.nanoTime(), owner.meshIds.incrementAndGet(), mesh.cellAxis(), stepBlocks,
                    // Refining an ordinary resident must not revoke its ordinary coverage.
                    scopePromoted && (resident == null || resident.scopeOnly()));
            long packStarted = System.nanoTime();
            metrics.meshingNanos.add(packStarted - meshStarted);
            requireCurrent();
            if (owner.publishTile(completed, reservation, revision, captureEpoch, false, false,
                    diskHit && diskLease.valid(), PredictionRelief.of(completed))) {
                reservation.completeBuild(completed.retainedHeapBytes(), 0, false);
                reservation = null;
                long commitStartedNanos = System.nanoTime();
                owner.persistVoxels(completed,revision,captureEpoch,buildSurfaceSettings,voxelIdentity);
                // An unusually large feature set can exceed the voxel codec's limit.
                // Keep terrain recovery for that case without writing every grid twice.
                if (diskLease != null && !diskHit && derivedParent == null && !mesh.transientTerrain() && !mesh.exteriorOnly
                        && completed.data().voxyTile.features().size() > PredictionVoxelCache.MAX_FEATURES
                        && PredictionVoxelCache.persistable(completed, owner.decorationRange).data().voxyTile.features().size()
                        > PredictionVoxelCache.MAX_FEATURES) {
                    owner.persistTerrain(diskLease, completed, samples, revision, captureEpoch);
                }
                metrics.commitNanos.add(System.nanoTime() - commitStartedNanos);
                if (cellAxis >= PredictionWorkOrder.PREVIEW_CELL_AXIS
                        && (owner.terrainLeaves.contains(key) || owner.mediumCoverage.frontier().contains(key))
                        && (resident == null || resident.cellAxis() < cellAxis)) {
                    owner.mediumSinceSurface.updateAndGet(count -> Math.min(PredictionTileManager.MEDIUM_BUILDS_PER_SURFACE_TURN, count + 1));
                }
                continueSurface = owner.surfaceBuildReady(key);
                long built = metrics.builtTiles.incrementAndGet();
                if (built == 1L && metrics.firstTileLogged.compareAndSet(false, true) && VSSClientConfig.CONFIG.debugLogging) {
                    dev.xantha.vss.common.VSSLogger.info(
                            "VSS prediction first tile ready: key=" + key
                                    + ", samples=" + (gridSize * gridSize)
                                    + ", preview=" + preview
                                    + ", voxelBytes=" + mesh.voxyTile.bytes()
                                    + ", buildMs=" + String.format(java.util.Locale.ROOT,
                                    "%.1f", (System.nanoTime() - buildStartedNanos)
                                            / 1_000_000.0D));
                }
            }
        }
    }
}
