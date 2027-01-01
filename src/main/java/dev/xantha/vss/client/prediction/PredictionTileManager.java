package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionVisualQuality.Reason;
import dev.xantha.vss.client.prediction.PredictionTerrainHints.Gate;
import static dev.xantha.vss.client.prediction.PredictionTileResidencyPolicy.COLD_TILE_NANOS;
import static dev.xantha.vss.client.prediction.PredictionTileResidencyPolicy.RETIREMENT_MARGIN_BLOCKS;
import static dev.xantha.vss.client.prediction.PredictionTileResidencyPolicy.beyondHorizon;
import static dev.xantha.vss.client.prediction.PredictionTileResidencyPolicy.canRetireStored;
import static dev.xantha.vss.client.prediction.PredictionTileResidencyPolicy.coveredByAncestor;
import static dev.xantha.vss.client.prediction.PredictionTileResidencyPolicy.firstMissingAncestor;
import static dev.xantha.vss.client.prediction.PredictionTileResidencyPolicy.outOfRetirementRange;
import static dev.xantha.vss.client.prediction.PredictionTileResidencyPolicy.shouldRetirePinned;

import dev.xantha.vss.client.prediction.PredictionDispatch.Wait;
import dev.xantha.vss.client.prediction.PredictionDispatch.Stage;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import dev.xantha.vss.config.PredictionDetail;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.api.VoxelColumnData;

/**
 * 一个维度的预测 CPU 场景：协调需求、缓存恢复、生成任务和带版本的瓦片发布。
 * <p>客户端线程提交需求并消费渲染快照；工作线程只计算安全采样上下文。
 * 本类拥有生成/缓存执行器与 CPU 结果，不拥有 OpenGL 缓冲，也不向 Voxy 写入预测列。
 * 关闭或版本失效后不能发布旧结果；取消路径仍须归还预算租约与暂存资源。
 */
public final class PredictionTileManager implements AutoCloseable {
    public static final int TILE_CHUNKS = 16;
    public static final int GRID_SIZE = TILE_CHUNKS + 1;
    public static final int MAX_LOD = 8;
    /** the supports up to twenty levels; the legacy constants remain for old tests/API callers. */
    public static final int MAX_LOD_LEVEL = 19;
    /**
     * the allows 512 concurrent build tasks.  A tight pending window
     * throttles the fill rate directly: keys beyond the cap are dropped and
     * re-derived only on the next 5-tick replan.
     */
    private static final int MAX_PENDING = 512;
    final PredictionBuildMetrics metrics = new PredictionBuildMetrics();
    final GpuPreviewQueue gpuPreviews = new GpuPreviewQueue(this);
    final PredictionGridSampler gridSampler = new PredictionGridSampler(this);
    final PredictionDetailSampler detailSampler = new PredictionDetailSampler(this);
    final ResourceKey<Level> dimension;
    private volatile ClientTerrainSampler sampler;
    private volatile boolean generationReady;
    volatile PredictionNearPreload nearPreload = PredictionNearPreload.OFF;

    void setNearPreload(int x, int z, int radius) {
        var next = radius > 0 ? new PredictionNearPreload(x, z, radius) : PredictionNearPreload.OFF;
        var current = nearPreload;
        if (current.x() == next.x() && current.z() == next.z() && current.radius() == next.radius()) return;
        synchronized (this) { updatePreviewWindow(next.withTransit(nearPreload.transit())); }
    }

    private void updatePreviewWindow(PredictionNearPreload next) {
        if (next.equals(nearPreload)) return;
        nearPreload = next;
        invalidateLoadingWork(false);
        voxyDemandRefill = true;
        refillGeneration = true;
    }

    boolean previewOnly(PredictionTileKey key) {
        return nearPreload.covers(key, layout);
    }
    volatile PredictionVegetation vegetation;
    volatile PredictionDecorationRange decorationRange = PredictionDecorationRange.at(0, 0);
    private final PredictionRetirementQueue<PredictionTileKey> decorationUpdates = new PredictionRetirementQueue<>();
    // Only boundary surfaces need a placement window; an absent entry means unrestricted cached coverage.
    private final Map<PredictionTileKey, PredictionDecorationRange> partialSurfaceRanges = new java.util.HashMap<>();
    volatile PredictionFarDecorations farDecorations;
    final LostCityHints cityHints;
    int surfaceSettings;
    private int surfaceContextSettings;
    private final Object surfaceContextLock = new Object();
    private final java.util.concurrent.atomic.AtomicInteger activeSurfaceBuilds = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger activeFarCompletions = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger activeFarPreviews = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger activeDetailBuilds = new java.util.concurrent.atomic.AtomicInteger();
    private volatile boolean previewWorkPending;
    private volatile PredictionLoadingProgress loadingProgress = PredictionLoadingProgress.INITIALIZING;
    private volatile PredictionLoadingProgress loadingDisplayProgress = PredictionLoadingProgress.INITIALIZING;
    private long loadingDisplayAt, loadingDisplayCommits, loadingReadinessCommits, loadingReadinessDiscards;
    private volatile boolean loadingDisplayCurrent;
    private volatile boolean surfacePreviewWorkPending = true;
    volatile PredictionMediumCoverage mediumCoverage = PredictionMediumCoverage.EMPTY;
    private volatile boolean mediumCoveragePending;
    private int mediumCoverageLevelBias;
    static final int MEDIUM_BUILDS_PER_SURFACE_TURN = 16;
    final java.util.concurrent.atomic.AtomicInteger mediumSinceSurface = new java.util.concurrent.atomic.AtomicInteger();
    private final ThreadPoolExecutor executor;
    private final ThreadPoolExecutor cacheExecutor;
    private final PredictionTileStates<PredictionTileKey> tileStates = new PredictionTileStates<>(11,5);
    private final Map<PredictionTileKey, Long> cacheMissUntil = tileStates.values(0);
    record SurfaceCacheAttempt(long epoch,long revision,int settings) { }
    final Map<PredictionTileKey,SurfaceCacheAttempt> surfaceCacheAttempts=new java.util.concurrent.ConcurrentHashMap<>();
    private record VoxelIdentity(long tags, byte[] bytes) { }
    private volatile VoxelIdentity voxelIdentity;

    private final Object voxelIdentityLock = new Object();
    byte[] voxelContentIdentity() {
        var current = voxelIdentity;
        if (current != null && current.tags() == PredictionVegetationTraits.generation()) return current.bytes();
        // The first restore workers race the profile worker. Decompress/hash once, off the manager lock.
        synchronized (voxelIdentityLock) {
            long tags = PredictionVegetationTraits.generation();
            current = voxelIdentity;
            if (current == null || current.tags() != tags) {
                current = new VoxelIdentity(tags, PredictionVoxelCache.identity(sampler));
                voxelIdentity = current;
            }
            return current.bytes();
        }
    }
    final PredictionMemoryBudget memoryBudget;
    private final PredictionCpuBudget cpuBudget;
    private final Map<PredictionTileKey, PredictionMemoryBudget.Reservation> residentMemory =
            new java.util.HashMap<>();
    private final Set<Long> pendingCaptures = ConcurrentHashMap.newKeySet();
    private final Map<Long, VoxelColumnData> latestCaptures = new java.util.LinkedHashMap<>();
    private final Map<Long, Long> captureRetryAfter = new java.util.HashMap<>();
    private final PredictionCaptureHandoff captureHandoff = new PredictionCaptureHandoff();
    private final Map<Long, Long> captureVersions = new java.util.HashMap<>();
    private static final int MAX_PENDING_CAPTURES = 32;
    private static final long MAX_PENDING_CAPTURE_BYTES = 16L * PredictionMemoryBudget.MIB;
    private static final int CAPTURES_PER_COMMIT = 4;
    private volatile long pendingCaptureBytes;
    private volatile boolean captureDrainQueued;
    // Columns of the running drain. It alone removes their queue entries.
    private final it.unimi.dsi.fastutil.longs.LongOpenHashSet activeCaptures = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    private final Set<Long> captureEdits = new HashSet<>();
    // A dirty notice masks predicted plants immediately. Invalidate their placement once
    // when the first authoritative replacement commits, even if its ground is identical.
    private final Set<Long> pendingExclusions = ConcurrentHashMap.newKeySet();
    // Columns with new ground, from before its commit until the tiles hear of it. An entry outlives a failed or
    // superseded capture. The next capture then announces the ground even when it finds it stored, and closing revokes
    // the stored tiles.
    private final Set<Long> supersededCaptures = new HashSet<>();
    final PredictionCapturedTerrain capturedTerrain;
    final Map<PredictionTileKey, PredictionTile> ready = new ConcurrentHashMap<>();
    private final PredictionVoxySource voxySource = new PredictionVoxySource(ready);
    final PredictionVisualQuality visualQuality = new PredictionVisualQuality();
    private final PredictionClientPreparation<PredictionVoxySource.DetailInput,PredictionVoxySource.DemandUpdate>
            voxyDemand=new PredictionClientPreparation<>(voxySource::refreshDemand);
    private volatile Map<PredictionVoxySource.Detail, Long> rendererDemand = Map.of();
    List<PredictionVoxyWorkPreparation.RendererTurn> rendererTurns = List.of();
    private int rendererTurnCursor;
    long agedRendererAdmissions, agedParentAdmissions;
    private final Map<PredictionTileKey, Long> parentSince = PredictionInputSnapshots.concurrentMap();
    private PredictionTileKey reservedRendererTurn;
    private static final long RENDERER_WAIT_NANOS = 2_000_000_000L;
    private ArrayDeque<PredictionTileKey> nearbyRendererWork = new ArrayDeque<>();
    private ArrayDeque<PredictionTileKey> nearbyRendererGridWork = new ArrayDeque<>();
    private ArrayDeque<PredictionTileKey> expansionWork = new ArrayDeque<>(), materialWork = new ArrayDeque<>();
    private final PredictionHeadroom headroom = new PredictionHeadroom();
    private long expansionAdmissions, materialAdmissions, coalescedCaptureChanges;
    private long nearbyRendererAdmissions;
    private boolean voxyDemandRefill;
    private Set<PredictionVoxySource.Detail> lastVoxyDemand = Set.of();
    private boolean voxyDemandNeedsSync = true;
    private double demandCameraX, demandCameraZ;
    private static final int RANGE_WINDOW = 512;
    private double rangeAnchorX, rangeAnchorZ;
    private final Set<PredictionTileKey> rangeBoundary = new HashSet<>();
    private VssLodLayout demandLayout;
    volatile Set<PredictionTileKey> voxyDetailTargets = PredictionInputSnapshots.concurrentSet();
    final Map<PredictionTileKey, PredictionDetailTrace> detailTraces = new ConcurrentHashMap<>();
    void detailEvent(PredictionTileKey key,String event) {
        var trace=detailTraces.get(key);if(trace!=null)trace.event(event,System.nanoTime());
    }
    private final Set<PredictionTileKey> derivedRefresh = PredictionInputSnapshots.concurrentSet();
    boolean urgentDirty(PredictionTileKey key) {
        return dirtyTiles.contains(key) && !derivedRefresh.contains(key);
    }
    // A resident may outlive the child revision from which its terrain was reduced.
    // A surface pass copies that proof unchanged and can never repair it.
    synchronized boolean requireFreshParent(PredictionTileKey key) {
        var resident = ready.get(key);
        var proof = resident == null || resident.data() == null ? null : resident.data().parentLod;
        if (proof == null || proof.current(ready, dirtyTiles, captureEpochs)) return false;
        if (!dirtyTiles.contains(key)) {
            advanceCaptureEpoch(key);
            markDerivedDirty(key);
            markCoverageDirty(key, false);
        }
        return true;
    }

    volatile boolean exteriorView;
    void setExteriorView(boolean open) {
        if (exteriorView != open) changeExteriorView(open);
    }

    private synchronized void changeExteriorView(boolean open) {
        if (exteriorView == open) return;
        exteriorView = open;
        if (open) return;
        for (var tile : ready.values()) {
            if (!tile.data().exteriorOnly) continue;
            var key = tile.key();
            advanceCaptureEpoch(key);
            markDirty(key);
            markCoverageDirty(key, false);
        }
    }

    private void markDerivedDirty(PredictionTileKey key) {
        if (dirtyTiles.contains(key)) return; // Never downgrade a real capture invalidation.
        markDirty(key);
        derivedRefresh.add(key);
    }
    private void markDirty(PredictionTileKey key) {
        derivedRefresh.remove(key);
        dirtyTiles.add(key);
        suspendedSamples.discard(key);
        var trace=detailTraces.get(key);
        if(trace!=null)trace.dirty(System.nanoTime(),captureEpochs.getOrDefault(key,0L));
    }
    java.util.ArrayDeque<PredictionTileKey> voxyDetailWork = new java.util.ArrayDeque<>();

    boolean voxyDetail(PredictionTileKey key) { return unifiedVoxy && voxyDetailTargets.contains(key); }

    /** Source demand crosses the worker boundary as a snapshot; admission stays on the client thread. */
    private synchronized void refreshVoxyDetails(boolean refill) {
        if(closed)return;
        voxyDemandRefill|=refill;
        var update = voxyDemand.poll();
        var demand = update == null ? null : update.details();
        if (update != null && rendererDemand != update.rendererDemand()) {
            rendererDemand = update.rendererDemand();
            voxyDemandRefill = true;
        }
        if(!voxyDemand.pending())voxyDemand.request(new PredictionVoxySource.DetailInput(cameraBlockX,cameraBlockZ,
                layout,workView,dimension,buildFocus,sampler.profile().minY(),sampler.profile().minY()+sampler.profile().height(),
                navigationGeneration));
        boolean changed = demand != null && synchronizeVoxyDemand(demand);
        voxyDemandRefill |= changed;
        publishVoxyWork();
        if ((changed || voxyDemandRefill) && !planning.details.pending()) {
            voxyDemandRefill=false;
            planning.details.request(new PredictionVoxyWorkPreparation.Input(layout,buildFocus,workView,
                    cameraBlockX,cameraBlockY,cameraBlockZ,schedulingPixels,sampler.profile().minY(),
                    sampler.profile().minY()+sampler.profile().height()+64,surfaceRadius,meshRevision.get(),navigationGeneration,
                    inputSnapshots.set(voxyDetailTargets),surfaceDesired,inputSnapshots.set(surfaceReady),inputSnapshots.set(dirtyTiles),
                    renderSnapshot(),viewBands,farDecorationRadius(), coverageEstablished(), rendererDemand, inputSnapshots.map(parentSince),
                    inputSnapshots.set(refinableSurfaces), decorationRange, inputSnapshots.set(pending), nearPreload));
        }
    }

    private boolean synchronizeVoxyDemand(Set<PredictionVoxySource.Detail> demand) {
        boolean reset = voxyDemandNeedsSync || !layout.equals(demandLayout);
        boolean moved = cameraBlockX != demandCameraX || cameraBlockZ != demandCameraZ;
        if (!reset && !moved && demand == lastVoxyDemand) return false;
        int previousSize = voxyDetailTargets.size();
        var added = new ArrayList<PredictionTileKey>();
        if (reset || Math.hypot(cameraBlockX - rangeAnchorX, cameraBlockZ - rangeAnchorZ) > RANGE_WINDOW) {
            rangeAnchorX = cameraBlockX;
            rangeAnchorZ = cameraBlockZ;
            rangeBoundary.clear();
            for (var key : voxyDetailTargets) {
                if (key.lod() >= layout.levelCount() || !demand.contains(
                        new PredictionVoxySource.Detail(key.tileX(), key.tileZ(), key.lod()))) removeVoxyTarget(key);
            }
            for (var detail : demand) indexVoxyTarget(detail, added);
        } else {
            PredictionInputSnapshots.forEachSetChange(lastVoxyDemand, demand, detail -> {
                var key = new PredictionTileKey(dimension, detail.x(), detail.z(), detail.lod());
                rangeBoundary.remove(key);
                removeVoxyTarget(key);
            }, detail -> indexVoxyTarget(detail, added));
            if (moved) for (var key : rangeBoundary) updateVoxyRange(key, added);
        }
        lastVoxyDemand = demand;
        voxyDemandNeedsSync = false;
        demandLayout = layout;
        demandCameraX = cameraBlockX;
        demandCameraZ = cameraBlockZ;
        if (added.isEmpty() && previousSize == voxyDetailTargets.size()) return false;
        if (diskCache != null && !added.isEmpty()) probeNearbyCache(added);
        scheduleAgain = true;
        return true;
    }

    private void indexVoxyTarget(PredictionVoxySource.Detail detail, List<PredictionTileKey> added) {
        if (detail.lod() >= layout.levelCount()) return;
        var key = new PredictionTileKey(dimension, detail.x(), detail.z(), detail.lod());
        // Distance to a tile changes by at most the camera displacement. Index new
        // requests against the same anchor, including those just outside the horizon.
        double distance = Math.sqrt(PredictionWorkOrder.distanceSquared(key, layout, rangeAnchorX, rangeAnchorZ));
        if (Math.abs(distance - layout.maxDistanceBlocks()) <= RANGE_WINDOW) rangeBoundary.add(key);
        updateVoxyRange(key, added);
    }

    private void updateVoxyRange(PredictionTileKey key, List<PredictionTileKey> added) {
        double radius = layout.maxDistanceBlocks();
        if (PredictionWorkOrder.distanceSquared(key, layout, cameraBlockX, cameraBlockZ) <= radius * radius) {
            if (!voxyDetailTargets.contains(key)) addVoxyTarget(key, added);
        } else if (voxyDetailTargets.contains(key)) removeVoxyTarget(key);
    }

    private void removeVoxyTarget(PredictionTileKey key) {
        if (!voxyDetailTargets.remove(key)) return;
        parentSince.remove(key);
        detailTraces.remove(key);
        if (!ordinaryTargets.containsKey(key) && !fallbackKeys.contains(key)) {
            desiredKeys.remove(key);
            recordDemandLoss(key);
        }
    }

    private void recordDemandLoss(PredictionTileKey key) {
        if (!effectivelyDesired(key)) denseAdmission.lostDemand(key, CPU_TIMES::getThreadCpuTime);
    }

    private void addVoxyTarget(PredictionTileKey key, List<PredictionTileKey> added) {
        if (!voxyDetailTargets.add(key)) return;
        added.add(key);
        long now = System.nanoTime();
        // Age visible mid-range work across queue rebuilds, not just coarse ancestors.
        parentSince.put(key, now);
        detailTraces.computeIfAbsent(key, k -> new PredictionDetailTrace(now,
                dirtyTiles.contains(k), captureEpochs.getOrDefault(k, 0L)));
        desiredKeys.add(key);
    }

    /** Both demand refresh and task servicing can receive completed priority hints without waiting. */
    private synchronized void publishVoxyWork() {
        var prepared = planning.details.poll(result -> !closed && !paused
                && result.input().layout().equals(layout) && Objects.equals(result.input().focus(),buildFocus)
                && result.input().revision()==meshRevision.get() && result.input().navigation()==navigationGeneration);
        if (prepared != null) {
            // The mailbox transfers ownership. Only reconcile events newer than the snapshot.
            voxyDetailWork = prepared.terrainQueue();
            gpuPreviews.offer(voxyDetailWork);
            rendererTurns = prepared.rendererTurns();
            if (rendererTurnCursor >= rendererTurns.size()) rendererTurnCursor = 0;
            nearbyRendererWork = prepared.nearbyQueue();
            expansionWork = prepared.expansionQueue();
            materialWork = prepared.materialQueue();
            nearbyRendererGridWork = sampler.stagedSurface() ? prepared.gridQueue() : new ArrayDeque<>();
            visibleSurfaceWork = visibleSurfaceWork.replaceWith(prepared.plants());
            canopyWork = canopyWork.replaceWith(prepared.previews());
            if (!canopyWork.isEmpty()) gpuPreviews.plants.anticipate(canopyWork);
            for (var key : prepared.promotions()) {
                if (ready.get(key)==prepared.input().residents().tiles().get(key) && needsExactSurface(key))
                    surfaceReady.remove(key);
            }
            for (var key : surfaceHandoffs) {
                if (!pending.contains(key) && effectivelyDesired(key) && visibleSurface(key) && surfaceBuildReady(key)) {
                    visibleSurfaceWork.add(key);
                    if (farTemplatePreview(key)) canopyWork.add(key);
                }
            }
            surfaceHandoffs.clear();
        }
    }

    enum Admission { DEFERRED, CPU_BUSY, QUEUED }
    Admission deferAdmission(PredictionTileKey key, Stage stage, Wait reason) {
        waits.defer(key, stage, reason);
        return Admission.DEFERRED;
    }

    private boolean serviceVisibleSurfaces(int cx, int cz, long until) {
        return admitVisibleSurfaces(cx, cz, until) == Admission.QUEUED;
    }
    Admission admitVisibleSurfaces(int cx, int cz, long until) {
        var deferred=new ArrayList<PredictionTileKey>();
        try {
            for (int checked=0; checked<8 && !visibleSurfaceWork.isEmpty() && System.nanoTime()<until; checked++) {
                // Lane fairness guarantees a turn for plants. Spend that turn on
                // the nearest unfinished surface; terrain lanes still serve their far end.
                var key=visibleSurfaceWork.removeFirst();
                if (pending.contains(key) || !visibleSurface(key) || !surfaceBuildReady(key)) continue;
                var admission=enqueue(key,cx,cz,true);
                if (admission == Admission.QUEUED) return admission;
                deferred.add(key);
                if (admission == Admission.CPU_BUSY) return admission;
            }
            return Admission.DEFERRED;
        } finally { visibleSurfaceWork.addAll(deferred); }
    }
    private final Set<PredictionTileKey> surfaceHandoffs = new java.util.HashSet<>();
    private final Set<PredictionTileKey> refinableSurfaces = PredictionInputSnapshots.concurrentSet();
    private void queueSurfaceCompletion(PredictionTileKey key) {
        if (pending.contains(key)) return;
        surfaceHandoffs.add(key);
        visibleSurfaceWork.add(key);
        if (farTemplatePreview(key)) canopyWork.add(key);
    }

    // Real chunk preloading selects the all-template policy, not cache eligibility.
    private boolean templatesEnabled() {
        return layout.trees() && VSSClientConfig.CONFIG.predictionDecorations
                && VSSClientConfig.CONFIG.predictionFarDecorations;
    }

    boolean templatesOnly() {
        // A Nether preview cannot replace full cavern placement in the exact band.
        return !dimension.equals(Level.NETHER) && nearPreload.radius() > 0 && templatesEnabled() && PredictionFarDecorations.supported(sampler);
    }

    boolean restoreTemplates() {
        // The early sampler can display validated records but cannot generate anything.
        // Its missing generator capabilities are not a request to strip cached crowns.
        var current = sampler;
        return templatesEnabled() && (current instanceof PredictionCacheSampler
                || PredictionFarDecorations.supported(current));
    }
    boolean farRegion(PredictionTileKey key) {
        if (templatesOnly()) return true;
        if(!VSSClientConfig.CONFIG.predictionFarDecorations || !PredictionFarDecorations.supported(sampler)
                || layout.maxDistanceBlocks()<=VSSClientConfig.CONFIG.predictionExactDistanceBlocks)return false;
        int span=layout.tileBlocks(key.lod());
        return PredictionFarPolicy.outside(cameraBlockX,cameraBlockZ,key.tileX()*span,key.tileZ()*span,span,
                VSSClientConfig.CONFIG.predictionExactDistanceBlocks);
    }
    int farDecorationRadius() {
        if (templatesOnly()) return PredictionFarPolicy.TEMPLATES_ONLY;
        return VSSClientConfig.CONFIG.predictionFarDecorations && PredictionFarDecorations.supported(sampler)
                && layout.maxDistanceBlocks()>PredictionFarPolicy.DIRECT_BLOCKS
                ? VSSClientConfig.CONFIG.predictionExactDistanceBlocks : 0;
    }
    boolean farTemplatePreview(PredictionTileKey key) {
        var tile=ready.get(key);
        return tile!=null && layout.trees() && PredictionFarPolicy.preview(tile.data().voxyTile,cameraBlockX,cameraBlockZ,
                farDecorationRadius(),PredictionWorkOrder.scoped(key,layout,buildFocus));
    }
    private double surfaceOrderingDistance(PredictionTileKey key,double distance) {
        var tile=ready.get(key);
        if(tile==null || PredictionWorkOrder.scoped(key,layout,buildFocus))return distance;
        return PredictionFarPolicy.surfaceDistance(distance,tile.data().voxyTile,farDecorationRadius());
    }
    private boolean needsExactSurface(PredictionTileKey key) {
        if (!decorationAllowed(key)) return false;
        var tile=ready.get(key);
        return tile!=null && tile.data().voxyTile!=null && tile.data().voxyTile.approximateDecorations() && !farRegion(key);
    }
    private boolean needsFarSurface(PredictionTileKey key) {
        if (!decorationAllowed(key)) return false;
        var tile=ready.get(key);
        return tile!=null && tile.data().voxyTile!=null
                && (!tile.data().voxyTile.surfaceComplete() || tile.data().voxyTile.needsDecorationRefinement())
                && tile.spacingBlocks()<=16 && farRegion(key);
    }
    boolean useFarSurface(PredictionTileKey key) {
        var tile=ready.get(key);
        return farRegion(key) && tile!=null && tile.spacingBlocks()<=16
                && (!tile.data().voxyTile.surfaceComplete() || tile.data().voxyTile.approximateDecorations());
    }
    /** An incomplete approximate tile already has templates; its next job fills the retained fallback. */
    boolean farCompletion(PredictionTileKey key) {
        var tile=ready.get(key);
        return !templatesOnly() && useFarSurface(key) && tile.data().voxyTile.approximateDecorations()
                && !tile.data().voxyTile.surfaceComplete() && !tile.data().voxyTile.needsDecorationRefinement();
    }
    PredictionFarDecorations farDecorations() {
        var current=farDecorations;
        if(current!=null)return current;
        synchronized(surfaceContextLock) {
            if(farDecorations==null)farDecorations=new PredictionFarDecorations(sampler,gpuPreviews.plants);
            return farDecorations;
        }
    }
    Map<String,Object> acceptanceFarDecorationCatalog() {
        var active = farDecorations;
        return active == null ? Map.of() : active.catalog();
    }
    private void refreshFarSurfaces() {
        if(farDecorations==null && !VSSClientConfig.CONFIG.predictionFarDecorations)return;
        for(var entry:ready.entrySet()) {
            var key=entry.getKey();
            if(needsExactSurface(key) || needsFarSurface(key)) {
                surfaceReady.remove(key);
                if(!pending.contains(key) && !visibleSurfaceWork.contains(key) && viewWork(key,true))queueSurfaceCompletion(key);
            }
        }
    }

    boolean visibleSurface(PredictionTileKey key) {
        return decorationAllowed(key) && unifiedVoxy && viewWork(key,true) && (surfaceDesired.contains(key) || voxyDetailSurface(key) || voxyDetail(key) && farTemplatePreview(key) || needsExactSurface(key) || needsFarSurface(key));
    }

    Admission serviceAgedRendererWork(int cx, int cz, long until) {
        int limit = Math.min(8, rendererTurns.size());
        for (int checked = 0; checked < limit && System.nanoTime() < until; checked++) {
            var turn = rendererTurns.get(rendererTurnCursor);
            if (System.nanoTime() - turn.since() < RENDERER_WAIT_NANOS) {
                if (rendererTurnCursor == 0) break;
                rendererTurnCursor = 0;
                continue;
            }
            var key = turn.key();
            Admission result = Admission.DEFERRED;
            Long nativeSince = rendererDemand.get(PredictionVoxyWorkPreparation.detail(key));
            if (voxyDetail(key) && !pending.contains(key)
                    && Objects.equals(nativeSince != null ? nativeSince : parentSince.get(key), turn.since())
                    && (nativeSince != null || key.lod() >= 4 ? viewWork(key, false)
                        : viewBand(key) == PredictionWorkView.VISIBLE && PredictionVoxyWorkPreparation.middleTurn(key,
                                PredictionWorkOrder.distanceSquared(key, layout, cameraBlockX, cameraBlockZ)))
                    && terrainBuildNeeded(key)) {
                reservedRendererTurn = key;
                try { result = enqueue(key, cx, cz, false); }
                finally { reservedRendererTurn = null; }
                if (result == Admission.CPU_BUSY) return result;
            }
            if (++rendererTurnCursor == rendererTurns.size()) rendererTurnCursor = 0;
            if (result == Admission.QUEUED) {
                agedRendererAdmissions++;
                if (nativeSince == null) agedParentAdmissions++;
                return result;
            }
        }
        return Admission.DEFERRED;
    }

    Admission serviceVoxyDetails(int cx, int cz, long until) {
        if (fairGenerationAdmission && !rendererTurns.isEmpty()) {
            var aged = serviceAgedRendererWork(cx, cz, until);
            if (aged != Admission.DEFERRED) return aged;
        }
        var deferred=new ArrayList<PredictionTileKey>();
        try {
            for (int checked=0; checked<8 && !voxyDetailWork.isEmpty() && System.nanoTime()<until; checked++) {
                var key=fairGenerationAdmission ? voxyDetailWork.removeLast() : voxyDetailWork.removeFirst();
                if (!voxyDetail(key)) continue;
                if (pending.contains(key)) { deferred.add(key); continue; }
                boolean terrain = terrainBuildNeeded(key);
                boolean surface = surfaceBuildReady(key) && (!terrain || farTemplatePreview(key));
                if (!surface && !terrain) continue;
                var admission=enqueue(key,cx,cz,surface);
                if (admission == Admission.QUEUED) return admission;
                if (admission == Admission.CPU_BUSY) {
                    if (fairGenerationAdmission) voxyDetailWork.addLast(key);
                    else voxyDetailWork.addFirst(key);
                    return admission;
                }
                deferred.add(key);
            }
            return Admission.DEFERRED;
        } finally {
            // Move locally blocked work past the scan window. Only global CPU refusal keeps its turn.
            for (var key : deferred) {
                if (fairGenerationAdmission) voxyDetailWork.addFirst(key);
                else voxyDetailWork.addLast(key);
            }
        }
    }

    private static <T> void restoreDeferred(ArrayDeque<T> queue,List<T> deferred,boolean fromTail) {
        for (int index=deferred.size()-1; index>=0; index--) {
            if (fromTail) queue.addLast(deferred.get(index)); else queue.addFirst(deferred.get(index));
        }
    }

    /** Prefer nearby work across all three lanes. Every fourth admission preserves a fair lane turn. */
    private void serviceGenerationWork(int cx, int cz, long until) {
        for (int admitted=0; admitted<Math.max(3, Math.min(32,executor.getCorePoolSize()*4))
                && System.nanoTime()<until; admitted++) {
            if (!serviceGenerationTurn(cx,cz,until)) break;
        }
    }

    Admission admitFlight(int cx,int cz,long until) {
        for (var key : flightWork) {
            if (System.nanoTime()>=until) break;
            if (ready.containsKey(key) || pending.contains(key) || !desiredKeys.contains(key)) continue;
            var target=missingParent(key);
            if (!desiredKeys.contains(target) || pending.contains(target) || !retryReady(target)) continue;
            var result=enqueue(target,cx,cz,false);
            if (result==Admission.QUEUED) {
                flightAdmissions++;
                nextFlightTurn=generationEnqueues+2;
            }
            if (result!=Admission.DEFERRED) return result;
        }
        return Admission.DEFERRED;
    }

    private boolean serviceGenerationTurn(int cx, int cz, long until) {
        return previews.serviceGenerationTurn(cx, cz, until);
    }

    boolean selectGenerationWork(int cx, int cz, long until) {
        if (!flightWork.isEmpty() && generationEnqueues>=nextFlightTurn) {
            var ahead=admitFlight(cx,cz,until);
            if (ahead!=Admission.DEFERRED) return ahead==Admission.QUEUED;
        }
        if (!canopyWork.isEmpty() && activeFarPreviews.get()==0 && generationEnqueues>=nextCanopyTurn) {
            var preview = admitCanopy(cx,cz,until);
            if (preview != Admission.DEFERRED) return preview == Admission.QUEUED;
        }
        boolean fair = nearGenerationAdmissions >= NEAR_WORK_BURST;
        // Reserve a close visible turn during initial coverage. Afterward, give
        // ordinary turns to visible terrain and keep the existing fair turn.
        boolean coverage = coverageEstablished();
        boolean stagedSurface = sampler.stagedSurface();
        if (!fair && (stagedSurface ? coverage || nearGenerationAdmissions == 0
                : coverage && (nearGenerationAdmissions == 0 || nearGenerationAdmissions == 1 && !expansionWork.isEmpty()))) {
            long generationBefore = generationEnqueues;
            // First fix actual near gaps; give the second geometry turn to the horizon and
            // the third to unfinished materials. Empty/blocked lanes always lend their turn.
            Admission near = Admission.DEFERRED;
            // Lend reserved turns only after initial coverage. The fair turn and in-flight work stay intact.
            boolean refine = coverage && nearGenerationAdmissions > 0 && preferNearGrid(System.nanoTime());
            if (coverage && (nearGenerationAdmissions == 0 || refine))
                near = serviceNearTerrainGoals(cx, cz, until);
            if (refine && near == Admission.DEFERRED)
                near = serviceNearbyRendererWork(nearbyRendererGridWork, true, cx, cz, until, false);
            if (!refine && coverage && nearGenerationAdmissions == 1) {
                near = serviceNearbyRendererWork(expansionWork, true, cx, cz, until, true);
                if (generationEnqueues != generationBefore) expansionAdmissions++;
            }
            if (!refine && coverage && stagedSurface && nearGenerationAdmissions == 2) {
                near = serviceNearbyRendererWork(materialWork, false, cx, cz, until, true);
                if (generationEnqueues != generationBefore) materialAdmissions++;
            }
            if (!refine && near == Admission.DEFERRED && stagedSurface && nearGenerationAdmissions < 2)
                near = serviceNearbyRendererWork(nearbyRendererGridWork, true, cx, cz, until, coverage);
            if (near == Admission.DEFERRED)
                near = serviceNearbyRendererWork(nearbyRendererWork, false, cx, cz, until, coverage && !refine);
            if (near == Admission.CPU_BUSY) return false;
            if (near == Admission.QUEUED) {
                if (generationEnqueues != generationBefore) nearGenerationAdmissions++;
                return true;
            }
        }
        int first = fair ? fairGenerationLane : generationAdmissionLane;
        if (!fair) {
            BuildRequest best = null;
            for (int offset=0; offset<3; offset++) {
                int lane=(generationAdmissionLane+offset)%3;
                BuildRequest candidate = generationHead(lane);
                if (candidate != null && (best == null || compareWork(candidate.priority(),candidate.distance(),candidate.key(),
                        best.priority(),best.distance(),best.key()) < 0)) { best=candidate; first=lane; }
            }
        }
        long before=generationEnqueues;
        fairGenerationAdmission=fair;
        try {
        for (int offset=0; offset<3 && System.nanoTime()<until; offset++) {
            int lane=(first+offset)%3;
            Admission admitted = switch(lane) {
                case 0 -> admitVisibleSurfaces(cx,cz,until);
                case 1 -> serviceVoxyDetails(cx,cz,until);
                default -> servicePreparedCandidates(cx,cz,until);
            };
            // A released worker may free capacity midway through a scan. Preserve
            // the selected head after a global CPU refusal; retry it next turn.
            if (admitted == Admission.CPU_BUSY) return false;
            if (admitted == Admission.QUEUED) {
                generationAdmissionLane=(lane+1)%3;
                // A surface request can progress through the independent cache lane.
                // Rotate its fair lane too, without spending a generation burst turn.
                if (fair) fairGenerationLane=(lane+1)%3;
                if (generationEnqueues != before)
                    nearGenerationAdmissions = fair ? 0 : nearGenerationAdmissions+1;
                return true;
            }
        }
        } finally { fairGenerationAdmission=false; }
        return false;
    }

    Admission serviceNearbyRendererWork(ArrayDeque<PredictionTileKey> work, boolean gridsOnly,
                                                 int cx, int cz, long until, boolean coverage) {
        int count = Math.min(64, work.size());
        for (int checked = 0; checked < count && System.nanoTime() < until; checked++) {
            var key = work.removeFirst();
            if (!voxyDetail(key) || !terrainBuildNeeded(key)
                    || !PredictionVoxyWorkPreparation.visibleDetailTurn(key, viewBand(key))) continue;
            var resident = ready.get(key);
            if (gridsOnly && resident != null && resident.cellAxis() >= targetCellAxis(key)) continue;
            if (!coverage && !nearbyDetail(key)) {
                work.addLast(key);
                continue;
            }
            if (work == materialWork && (resident == null || resident.cellAxis() < targetCellAxis(key)
                    || dirtyTiles.contains(key) || !PredictionSurfaceRefinement.pending(resident))) continue;
            // A real expansion turn must not lose the last slot to the same nearby queue again.
            if (work == expansionWork) reservedRendererTurn = key;
            Admission admission;
            try { admission = pending.contains(key) ? Admission.DEFERRED : enqueue(key, cx, cz, false); }
            finally { if (work == expansionWork) reservedRendererTurn = null; }
            if (admission == Admission.CPU_BUSY) {
                work.addFirst(key);
                return admission;
            }
            work.addLast(key);
            if (admission == Admission.QUEUED) {
                nearbyRendererAdmissions++;
                return admission;
            }
        }
        return Admission.DEFERRED;
    }

    private static final long NEAR_GRID_TIMEOUT = 15_000_000_000L;
    private long nearGridProgress;

    boolean preferNearGrid(long now) {
        if (!dimension.equals(net.minecraft.world.level.Level.OVERWORLD)
                || now - nearGridProgress >= NEAR_GRID_TIMEOUT) return false;
        for (var key : nearTerrainGoals) {
            var tile = ready.get(key);
            if (tile != null && tile.cellAxis() < ordinaryTargets.getOrDefault(key, 0)
                    && !PredictionWorkOrder.scoped(key, layout, buildFocus)
                    && viewWork(key, false) && tile.cellAxis() < targetCellAxis(key)) return true;
        }
        return false;
    }

    Admission serviceNearTerrainGoals(int cx, int cz, long until) {
        for (var key : nearTerrainGoals) {
            if (System.nanoTime() >= until) break;
            if (pending.contains(key) || !viewWork(key, false) || !retryReady(key)) continue;
            int goal = ordinaryTargets.getOrDefault(key, 0);
            var tile = ready.get(key);
            int axis = tile == null ? 0 : tile.cellAxis();
            if (goal == 0 || axis >= goal || targetCellAxis(key) <= axis) continue;
            Admission admitted = enqueue(key, cx, cz, false);
            if (admitted != Admission.DEFERRED) return admitted;
        }
        return Admission.DEFERRED;
    }

    private BuildRequest generationHead(int lane) {
        if (lane == 2) {
            int count = Math.min(64, preparedWork.size());
            for (int checked=0; checked<count && !preparedWork.isEmpty(); checked++) {
                var request=preparedWork.peekFirst(); var key=request.key();
                boolean needed = desiredKeys.contains(key)
                        && (request.surface() ? surfaceBuildReady(key) : terrainBuildNeeded(key));
                if (needed && !pending.contains(key))
                    return new BuildRequest(key,request.surface(),workPriority(key,request.surface()),
                            PredictionWorkOrder.orderingDistance(key,layout,cameraBlockX,cameraBlockZ,buildFocus));
                preparedWork.removeFirst();
                if (needed) preparedWork.addLast(request);
            }
        } else {
            int count = Math.min(64, lane == 0 ? visibleSurfaceWork.size() : voxyDetailWork.size());
            for (int checked=0; checked<count; checked++) {
                var key=lane == 0 ? visibleSurfaceWork.peekFirst() : voxyDetailWork.peekFirst();
                if (key == null) break;
                if (!pending.contains(key) && (lane == 0 ? visibleSurface(key) : voxyDetail(key))) {
                    // A terrain check also evaluates the resident's visual evidence.
                    // Reuse it within this selection only. Enqueue still revalidates.
                    boolean surface = lane == 0 || !terrainBuildNeeded(key);
                    if (!surface || surfaceBuildReady(key))
                        return new BuildRequest(key,surface,workPriority(key,surface),
                                PredictionWorkOrder.orderingDistance(key,layout,cameraBlockX,cameraBlockZ,buildFocus));
                }
                if (lane == 0) visibleSurfaceWork.removeFirst();
                else {
                    voxyDetailWork.removeFirst();
                    // A cache/surface job may temporarily own this key. Its
                    // completion must not erase unfinished native terrain demand.
                    if (voxyDetail(key) && pending.contains(key)) voxyDetailWork.addLast(key);
                }
            }
        }
        return null;
    }

    Admission servicePreparedCandidates(int cx,int cz,long until) {
        int count=Math.min(64,preparedWork.size());
        var deferred=new ArrayList<PredictionSchedulePreparation.Request>();
        try {
            for(int checked=0;checked<count && System.nanoTime()<until;checked++) {
                var request=fairGenerationAdmission ? preparedWork.removeLast() : preparedWork.removeFirst(); admissionChecks++;
                var key=request.key();
                if(!desiredKeys.contains(key)
                        || !(request.surface()?surfaceBuildReady(key):terrainBuildNeeded(key)))continue;
                if (pending.contains(key)) { deferred.add(request); continue; }
                var target=request.surface() || cachedUpgrade(key) ? key : missingParent(key);
                if (pending.contains(target)) { deferred.add(request); continue; }
                var admission=enqueue(target,cx,cz,request.surface());
                // Admission is not publication: a worker may still yield its
                // memory/CPU lease. Keep demand until the requested result exists.
                deferred.add(request);
                if(admission == Admission.CPU_BUSY || admission == Admission.QUEUED)return admission;
            }
            return Admission.DEFERRED;
        } finally { restoreDeferred(preparedWork,deferred,fairGenerationAdmission); }
    }

    /** Resolve only the selected region's missing ancestor chain, never a horizon-wide quality pass. */
    private PredictionTileKey missingParent(PredictionTileKey key) {
        var target=key;
        while (!terrainParentReady(target)) {
            var parent=new PredictionTileKey(key.dimension(),target.tileX()>>1,target.tileZ()>>1,target.lod()+1);
            if (!effectivelyDesired(parent)) break;
            target=parent;
        }
        return target;
    }
    volatile boolean unifiedVoxy;

    void connectVoxy() {
        if (!dev.xantha.vss.compat.VoxyPredictionBridge.attachmentCurrent(dimension, unifiedVoxy ? voxySource : null))
            refreshVoxyConnection();
    }

    private synchronized void refreshVoxyConnection() {
        // Prediction-to-Xaero projection is temporarily suspended; retain the Voxy source.
        boolean connected = dev.xantha.vss.compat.VoxyPredictionBridge.attach(dimension, voxySource);
        if (connected != unifiedVoxy) {
            unifiedVoxy = connected;
            if (!connected) dev.xantha.vss.compat.VoxyPredictionBridge.detach(voxySource);
            // Renderer availability does not change the sampled voxels. Keep resident
            // tiles and valid builds so a replacement renderer can read them directly.
        }
    }
    boolean usesVoxyRendering() { return unifiedVoxy; }
    private volatile Set<PredictionTileKey> surfaceDesired = ConcurrentHashMap.newKeySet();
    private final Set<PredictionTileKey> surfaceReady = tileStates.flag(0);
    private PredictionSurfaceQueue<PredictionTileKey> canopyWork = new PredictionSurfaceQueue<>(key ->
            new PredictionSurfaceQueue.Priority(viewBand(key),
                    PredictionWorkOrder.distanceSquared(key,this.layout,this.cameraBlockX,this.cameraBlockZ)));
    private long nextCanopyTurn, canopyAdmissions;
    private boolean canopyTurn;

    Admission admitCanopy(int cx,int cz,long until) {
        canopyTurn=true;
        var deferred = new ArrayList<PredictionTileKey>(16);
        try {
            for (int i=0; i<16 && !canopyWork.isEmpty() && System.nanoTime()<until; i++) {
                var key=canopyWork.removeFirst();
                if (pending.contains(key) || !voxyDetail(key) || !viewWork(key,true)
                        || !farTemplatePreview(key) || !surfaceBuildReady(key)) continue;
                var admission=enqueue(key,cx,cz,true);
                if (admission==Admission.QUEUED) {
                    visibleSurfaceWork.remove(key);
                    return admission;
                }
                deferred.add(key);
                if (admission==Admission.CPU_BUSY) return admission;
            }
            return Admission.DEFERRED;
        } finally { canopyTurn=false; canopyWork.addAll(deferred); }
    }

    private PredictionSurfaceQueue<PredictionTileKey> visibleSurfaceWork = new PredictionSurfaceQueue<>(key ->
            new PredictionSurfaceQueue.Priority(viewBand(key)*2+(farCompletion(key)?1:0),
                    surfaceOrderingDistance(key,PredictionWorkOrder.distanceSquared(key,this.layout,this.cameraBlockX,this.cameraBlockZ))));
    private int generationAdmissionLane;
    private int nearGenerationAdmissions;
    private int fairGenerationLane;
    private boolean fairGenerationAdmission;
    private long generationEnqueues;
    private static final int FAIR_WORK_PRIORITY = Integer.MIN_VALUE;
    private static final int NEAR_WORK_BURST = 3;
    volatile double cameraBlockX, cameraBlockY, cameraBlockZ;
    private boolean cameraInitialized;
    volatile PredictionGridRequest.Origin gridOrigin;
    final PredictionFlightCoverage flight = new PredictionFlightCoverage();
    List<PredictionTileKey> flightWork = List.of();
    private long nextFlightTurn, flightAdmissions;
    volatile long navigationGeneration;
    volatile Set<PredictionTileKey> voxyOwnedTiles = Set.of();
    private PredictionPreviewHandoff.Uploads voxyUploads = PredictionPreviewHandoff.VOXY;
    private long voxyUploadRevision = -1;
    volatile VssLodFocus buildFocus;
    volatile PredictionWorkView workView;
    final PredictionZoomFocus zoomFocus = new PredictionZoomFocus();
    private volatile double schedulingPixels = 1;
    private volatile PredictionWorkView lastScheduledView;
    private volatile PredictionVisibilityFeedback.Snapshot visibilityFeedback = PredictionVisibilityFeedback.Snapshot.EMPTY;
    private PredictionVisibilityFeedback.Snapshot lastScheduledVisibility = visibilityFeedback;
    private volatile Map<PredictionTileKey, Integer> viewBands = Map.of();
    private volatile Set<PredictionTileKey> viewDependencies = Set.of();
    private Set<PredictionTileKey> scheduledOccluded = Set.of();
    private final Map<PredictionTileKey, Long> recentlyVisible = tileStates.values(4);
    private final PredictionSpatialIndex<PredictionTileKey> coverageSpatial = new PredictionSpatialIndex<>();
    private int coverageSpatialSize;
    private final PredictionPlanningPipeline planning =
            new PredictionPlanningPipeline(ClientPredictionState::planningCoverage);
    private final PredictionInputSnapshots inputSnapshots = new PredictionInputSnapshots();
    private final PredictionInputSnapshots.Union<PredictionTileKey> planningCandidates = new PredictionInputSnapshots.Union<>();
    private long loadingStateVersion;
    final java.util.ArrayDeque<PredictionSchedulePreparation.Request> preparedWork = new java.util.ArrayDeque<>();
    private final java.util.ArrayDeque<PredictionTileKey> preparedReclaim = new java.util.ArrayDeque<>();
    private record ReclaimCandidate(PredictionTileKey key, long revision, long bytes) { }
    private final java.util.ArrayDeque<ReclaimCandidate> validatedReclaim = new java.util.ArrayDeque<>();
    private final Map<PredictionTileKey, ReclaimCandidate> validatedReclaimEntries = new java.util.HashMap<>();
    private long validatedReclaimBytes;
    private PredictionTileKey reclaimTarget;
    // An asynchronous eviction pays for this replacement, not another queued key.
    private PredictionTileKey reclaimAdmissionTarget;
    private Map<PredictionTileKey, PredictionSchedulePreparation.Hint> scheduledHints = Map.of();
    private Runnable[] queuedRefresh = new Runnable[0];
    private int queuedRefreshIndex;
    private long queuedRefreshChecks;
    private boolean admissionBatch;
    final PredictionDispatch.Waits<PredictionTileKey> waits = new PredictionDispatch.Waits<>(MAX_PENDING * 4);
    final PredictionDispatch<PredictionTileKey> dispatch = new PredictionDispatch<>(MAX_PENDING * 2,
            PredictionTileManager::postCompletion, this::serviceCompletions);
    private long budgetFrame = -1, frameBudget;
    private volatile long exhaustedFrame = -1;
    private boolean refillGeneration, refillCache;
    private static void postCompletion(Runnable task) {
        var client = net.minecraft.client.Minecraft.getInstance();
        if (client != null) client.execute(task);
        else PredictionClientPreparation.WORKER.execute(task);
    }
    private volatile boolean scheduleAgain;
    private long quietSince;
    private long scheduledProbeRevision;
    private long admissionChecks;
    private volatile boolean foregroundWorkPending;
    private Map<PredictionTileKey, PredictionLoadingPreparation.DisplayGoal> displayGoals = Map.of();
    List<PredictionTileKey> scheduledPlan = List.of(), scheduledLeaves = List.of();
    private List<PredictionTileKey> nearTerrainGoals = List.of();
    private Set<PredictionTileKey> desiredSnapshot() {
        return inputSnapshots.set(desiredKeys);
    }

    static final java.lang.management.ThreadMXBean CPU_TIMES = java.lang.management.ManagementFactory.getThreadMXBean();
    final PredictionGridWait.Queue<PredictionTileKey> gridWaits = new PredictionGridWait.Queue<>();
    final PredictionDenseAdmission denseAdmission = new PredictionDenseAdmission();
    final PredictionSuspendedSamples suspendedSamples = new PredictionSuspendedSamples();
    private volatile Map<String, Object> lastTerrainGoalWithdrawal = Map.of();
    private volatile long viewStartedNanos, lastViewReadyNanos;
    private volatile boolean viewCompletionRecorded;
    private final Set<PredictionTileKey> backgroundPending = tileStates.flag(1);
    private final Set<PredictionTileKey> surfacePending = tileStates.flag(2);
    final Set<PredictionTileKey> refinementPending = tileStates.flag(3);
    private volatile RenderSnapshot renderSnapshot;
    private PredictionTileTable<PredictionTile> publishedTiles;
    private PredictionTileTable<Long> publishedEpochs;
    private final Set<PredictionTileKey> snapshotChanges = new HashSet<>();
    private final PredictionScopeFamilies.Index scopeFamilies = new PredictionScopeFamilies.Index();
    private volatile int surfaceRadius = 768;
    final Set<PredictionTileKey> pending = tileStates.flag(4);
    final Set<PredictionTileKey> cachePending = tileStates.flag(5);
    private final java.util.ArrayDeque<PredictionTileKey> cacheCandidates = new java.util.ArrayDeque<>();
    private int nearCacheAdmissions;
    private static final long STARTUP_CACHE_NANOS = 5_000_000_000L;
    private PredictionTileKey startupGenerationPending;
    private volatile long startupCacheStarted, startupCacheElapsed;
    private volatile String startupCacheState = "waiting";
    /** Keep several independent disk decodes in flight without opening an unbounded IO lane. */
    private static final int CACHE_RESTORE_IN_FLIGHT = 8;
    private final Set<PredictionTileKey> scopePending = tileStates.flag(6);
    private final java.util.ArrayDeque<BuildRequest> scopeCandidates = new java.util.ArrayDeque<>();
    /**
     * Tiles whose build exhausted the memory budget, with the failure time.
     * A permanent blacklist leaves a permanent hole: an OOM during a
     * teleport burst (hundreds of tiles allocated at once) retired tiles
     * that were never retried for the whole session.  A backoff window
     * still prevents the OOM/logging spiral while letting a later, calmer
     * plan rebuild the region.
     */
    final Map<PredictionTileKey, Long> failedAt = tileStates.values(1);
    final Map<PredictionTileKey, Long> deferredUntil = tileStates.values(2);
    static final long CONTENTION_RETRY_NANOS = 100_000_000L;
    /** Avoid repeatedly starting workers that cannot acquire the shared CPU budget. */
    // The bounded admission queue already limits repeated worker starts. Keep
    // the retry delay to one planner tick so initial coverage does not lose
    // throughput at the end of a single-worker load window.
    private static final long FAILED_RETRY_NANOS = 30_000_000_000L;
    /** Latest planner output; drives enqueue and the OOM-guard eviction order. */
    final Set<PredictionTileKey> desiredKeys = PredictionInputSnapshots.concurrentSet();
    /**
     * Ancestors that are being prepared as a safe hand-off for detail tiles
     * which have just left the moving camera horizon.  Keeping this separate
     * from the planner output lets the normal plan move on while a single
     * coarse parent is built for several retiring children.
     */
    final Set<PredictionTileKey> fallbackKeys = PredictionInputSnapshots.concurrentSet();
    private final AtomicLong retiredOutOfRange = new AtomicLong();
    private final AtomicLong retainedForFallback = new AtomicLong();
    private final AtomicLong fallbackParentsQueued = new AtomicLong();
    /** Final leaves upgrade temporary coverage; ancestors can hand off to children. */
    final Set<PredictionTileKey> terrainLeaves = ConcurrentHashMap.newKeySet();
    private final Map<PredictionTileKey, PredictionRelief> relief = PredictionInputSnapshots.concurrentMap();
    private volatile Map<PredictionTileKey, Integer> terrainTargets = Map.of();
    private PredictionIdleRefinement idleRefinement = new PredictionIdleRefinement();
    private volatile Map<PredictionTileKey, Integer> ordinaryTargets = Map.of();
    volatile Map<PredictionTileKey, Integer> idleTargets = Map.of();
    private final Set<PredictionTileKey> idlePending = tileStates.flag(7);
    final PredictionBuildLifecycle<PredictionTileKey> builds = new PredictionBuildLifecycle<>(tileStates,
            activeDetailBuilds, activeSurfaceBuilds, activeFarCompletions, activeFarPreviews);
    private final Map<PredictionTileKey, Long> idleResidents = new ConcurrentHashMap<>();
    private volatile boolean idleAllowed;
    private volatile String idleState = "ordinary-work";
    private volatile long idleRejectedBytes = Long.MAX_VALUE;
    volatile Map<PredictionTileKey, Integer> transitionTargets = Map.of();
    /**
     * Last plan cycle each tile was desired.  Within the grace window a tile
     * is still treated as desired by the OOM-guard eviction, so plan-budget
     * and focus flips while moving cannot drop a tile that is about to be
     * re-planned.
     */
    private final Map<PredictionTileKey, Long> desiredGrace = PredictionInputSnapshots.concurrentMap();
    private static final long DESIRED_GRACE_NANOS = 5_000_000_000L;

    /** True when the tile is desired now or was desired within the grace window. */
    boolean effectivelyDesired(PredictionTileKey key) {
        if (key.lod() < 0 || key.lod() >= layout.levelCount()) return false;
        if (voxyOwnedTiles.contains(key)) return false;
        if (voxyDetail(key)) return true;
        return effectivelyDesired(desiredKeys, desiredGrace, key,
                System.nanoTime(), DESIRED_GRACE_NANOS);
    }

    static boolean effectivelyDesired(Set<PredictionTileKey> desired,
                                      Map<PredictionTileKey, Long> grace,
                                      PredictionTileKey key, long now, long graceNanos) {
        if (desired.contains(key)) {
            return true;
        }
        Long last = grace.get(key);
        return last != null && now - last <= graceNanos;
    }
    private final Set<Long> authoritativeCells = PredictionColumnSet.concurrent();
    final Set<Long> editedCells = PredictionColumnSet.tracked();
    final VssLodSampleCache sampleCache = new VssLodSampleCache();
    final PredictionSampleStore sampleStore;
    private final PredictionDiskCache diskCache;
    final Set<PredictionTileKey> storedTiles = tileStates.flag(8);
    final AtomicLong meshRevision = new AtomicLong();
    final AtomicLong meshIds = new AtomicLong();
    final Map<PredictionTileKey, Long> captureEpochs = tileStates.values(3);
    final Set<PredictionTileKey> dirtyTiles = tileStates.flag(9);
    // Ground refreshes (captures/child mips) do not invalidate placement inputs.
    final Set<PredictionTileKey> invalidatedSurfaces = tileStates.flag(10);
    // Only local edits permit a partial handoff. Settings and city changes revoke the entire layer.
    final Set<PredictionTileKey> localSurfaceEdits = new java.util.HashSet<>();
    /**
     * Per-tile coverage epoch.  A tile's cell masks depend only on the
     * residency of tiles in its own quadtree column (a new child takes
     * cells from whichever ancestor covered them; a retired tile hands
     * them back).  Bumping just the affected column replaces the old
     * global revision, where every ready/retire invalidated all ~900
     * cached masks and the 32-per-frame re-resolve budget replayed the
     * handovers staggered across thirty frames — visible as crawling
     * "reloading" flicker whenever tiles filled while moving.
     */
    private final java.util.concurrent.ConcurrentHashMap<PredictionTileKey, Long> coverageEpochs =
            new java.util.concurrent.ConcurrentHashMap<>();
    /** Tiles whose masks changed this frame; resolved with priority. */
    private final Set<PredictionTileKey> coverageHot =
            ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.atomic.LongAdder publishedTileCount = new java.util.concurrent.atomic.LongAdder();
    private final AtomicLong captureCancelledBuilds = new AtomicLong();
    private final AtomicLong ignoredCaptureInvalidations = new AtomicLong();
    final PredictionCaptureRefresh captureRefresh = new PredictionCaptureRefresh();
    private volatile VssLodLayout layout;
    volatile boolean closed;
    volatile boolean paused;
    final Set<Thread> activeBuildThreads = ConcurrentHashMap.newKeySet();
    private int selectionTicks;
    private final PredictionCpuCachePolicy cpuCachePolicy = new PredictionCpuCachePolicy(Runtime.getRuntime().maxMemory());
    private long nextCacheMaintenance, coldCacheBytes, coldCacheEvictions, coldCacheReleasedBytes;
    private java.util.Iterator<PredictionTile> cacheScan, retirementScan;
    private long retirementChecks;
    private java.util.Iterator<Map.Entry<PredictionTileKey, Long>> deferredCleanup, cacheMissCleanup;
    private long cacheScanBytes, cacheScanSlices;
    private final java.util.PriorityQueue<PredictionTile> cacheScanCandidates = new java.util.PriorityQueue<>(
            Comparator.comparingLong((PredictionTile t) -> t.generatedAtNanos()).reversed());

    public PredictionTileManager(ResourceKey<Level> dimension, ClientTerrainSampler sampler) {
        this(dimension, sampler, PredictionMemoryBudget.SHARED);
    }

    PredictionTileManager(ResourceKey<Level> dimension, ClientTerrainSampler sampler,
                          PredictionMemoryBudget memoryBudget) {
        this(dimension, sampler, memoryBudget, VSSClientConfig.CONFIG.rememberTerrain ? openDiskCache(sampler) : null);
    }

    PredictionTileManager(ResourceKey<Level> dimension, ClientTerrainSampler sampler,
                          PredictionMemoryBudget memoryBudget, PredictionDiskCache diskCache) {
        this(dimension, sampler, memoryBudget, diskCache, memoryBudget.hasFixedAllowance()
                ? PredictionCpuBudget.fixed(memoryBudget.buildLimit()) : PredictionCpuBudget.SHARED);
    }

    PredictionTileManager(ResourceKey<Level> dimension, ClientTerrainSampler sampler,
                          PredictionMemoryBudget memoryBudget, PredictionDiskCache diskCache,
                          PredictionCpuBudget cpuBudget) {
        this.dimension = dimension;
        this.sampler = sampler;
        this.generationReady = !(sampler instanceof PredictionCacheSampler);
        this.diskCache = diskCache;
        this.cityHints = new LostCityHints(dimension, sampler.profile().fingerprint());
        this.surfaceSettings = surfaceSettings();
        this.surfaceContextSettings = surfaceSettings;
        this.memoryBudget = memoryBudget;
        voxySource.budget(memoryBudget);
        this.cpuBudget = cpuBudget;
        this.layout = createLayout();
        this.sampleStore = diskCache == null ? null
                : new PredictionSampleStore(diskCache.root().resolve("captures.smp"), sampler.cacheFingerprint(), diskCache.mappings());
        this.capturedTerrain = new PredictionCapturedTerrain(diskCache, PredictionCapturedTerrain.MAX_BYTES, sampler);
        // The shared budget also limits simultaneous builders across dimensions.
        int workers = Math.min(memoryBudget.buildLimit(),
                PredictionMemoryBudget.workerCount(Runtime.getRuntime().availableProcessors()));
        this.executor = new PredictionWorkerPool(workers, workers, 0L, TimeUnit.MILLISECONDS,
                new PriorityBlockingQueue<>(), runnable -> {
            Thread thread = PredictionCoreAffinity.newWorker(runnable, "vss-prediction-" + dimension.location().getPath());
            thread.setDaemon(true);
            thread.setPriority(Thread.NORM_PRIORITY - 1);
            return thread;
        });
        // Cache recovery has its own bounded lane. Small CPUs retain two workers;
        // machines with at least eight logical processors can decode four tiles.
        int cacheWorkers = PredictionCoreAffinity.capWorkers(Runtime.getRuntime().availableProcessors() >= 8 ? 4 : 2);
        this.cacheExecutor = new PredictionWorkerPool(cacheWorkers, cacheWorkers, 15L, TimeUnit.SECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(CACHE_RESTORE_IN_FLIGHT), runnable -> {
            Thread thread = PredictionCoreAffinity.newWorker(runnable, "vss-cache-restore-" + dimension.location().getPath());
            thread.setDaemon(true);
            thread.setPriority(Thread.NORM_PRIORITY - 1);
            return thread;
        });
        this.cacheExecutor.allowCoreThreadTimeOut(true);
    }

    void serviceCaptures() {
        if (!captureDrainQueued && !pendingCaptures.isEmpty()) queueCaptureDrain();
    }

    void setWorkView(PredictionWorkView view) {
        // Render projection includes zoom/bob/tilt; the tick camera is a startup fallback.
        if (workView == null || !workView.freshRender(System.nanoTime())) workView = view;
    }

    void setRenderWorkView(PredictionWorkView view) {
        if (!closed) {
            if (view != null && view.changedFrom(workView)) loadingDisplayCurrent = false;
            workView = view;
            if (dispatch.pending() || refillGeneration || refillCache) serviceCompletions();
        }
    }

    void setNativeDetailLoading(boolean allowed) { voxySource.detailLoading(allowed); }

    void setVisibilityFeedback(PredictionVisibilityFeedback.Snapshot feedback) {
        if (!closed) visibilityFeedback = feedback;
    }

    private boolean occludedWork(PredictionTileKey key) {
        return occludedWork(key, System.nanoTime());
    }

    private boolean occludedWork(PredictionTileKey key, long now) {
        return !visibilityFeedback.proofs().isEmpty() && !PredictionWorkOrder.scoped(key, layout, buildFocus)
                && visibilityFeedback.hidden(key, layout, workView, now, ready, coverageEpochs, dirtyTiles);
    }

    private int classifyView(PredictionTileKey key) {
        PredictionWorkView view = workView;
        if (view == null || key.lod() < 0 || key.lod() >= layout.levelCount()) return PredictionWorkView.VISIBLE;
        double minY = sampler.profile().minY(), maxY = minY + sampler.profile().height() + 64;
        PredictionTile tile = ready.get(key);
        // Unknown vegetation/buildings and coarse samples retain full-height bounds.
        if (tile != null && tile.data() != null && tile.cellAxis() > 8
                && tile.cellAxis() >= (voxyDetail(key) ? layout.cellAxis(key.lod())
                        : Math.max(ordinaryTargets.getOrDefault(key, tile.cellAxis()),
                            terrainTargets.getOrDefault(key, tile.cellAxis())))
                && (!surfaceDesired.contains(key) || surfaceReady.contains(key))) {
            double margin = Math.max(32, tile.spacingBlocks() * 2D);
            minY = Math.min(tile.depthBound().minY(), Math.max(minY, tile.depthBound().minY() - margin));
            maxY = tile.depthBound().maxY() + margin + 64;
        }
        return view.band(key, layout, buildFocus, minY, maxY);
    }

    int viewBand(PredictionTileKey key) {
        if (key.lod() < 0 || key.lod() >= layout.levelCount()) return PredictionWorkView.VISIBLE;
        if (PredictionWorkOrder.scoped(key, layout, buildFocus)) return PredictionWorkView.VISIBLE;
        if (voxyDetail(key)) return classifyView(key);
        Integer band = viewBands.get(key);
        return band == null ? classifyView(key) : band;
    }

    private boolean backgroundWork(PredictionTileKey key) {
        return viewBand(key) >= PredictionWorkView.RECENT;
    }

    private boolean viewRelevant(PredictionTileKey key) { return viewWork(key, false); }

    boolean viewWork(PredictionTileKey key, boolean surface) {
        return viewBand(key) <= PredictionWorkView.BUFFER || !surface && viewDependencies.contains(key);
    }

    private boolean requiredCoverage(PredictionTileKey key, boolean surface) {
        if (dirtyTiles.contains(key) || fallbackKeys.contains(key)
                || PredictionWorkOrder.scoped(key, layout, buildFocus)) return true;
        if (surface) return false;
        // Native requests outlive the view that created them. Only current view
        // dependencies need foreground quality; missing rear tiles still get coverage.
        if (voxyDetail(key)) return !outsideCurrentView(key) || liveViewDependency(key);
        PredictionTile tile = ready.get(key);
        if (tile == null) return true; // Every missing region needs its first usable terrain.
        if ((mediumCoverage.paths().contains(key) || viewDependencies.contains(key)) && tile.scopeOnly()) return true;
        return viewDependencies.contains(key) && transitionTargets.containsKey(key)
                && (tile == null || tile.cellAxis() < transitionTargets.get(key));
    }

    boolean nearDenseTakeover(PredictionTileKey key, int span) {
        // Ingest is only a reason to yield briefly, not evidence for retiring a drawable tile.
        return nearPreload.takingOver(key, span >> 4,
                (x, z) -> isAuthoritative(x, z) || isRenderAuthoritative(x, z))
                && denseAdmission.defer(key, System.nanoTime());
    }

    private String previewWithdrawal(PredictionTileKey key) {
        var window = nearPreload;
        if (window.radius() == 0 && window.transit() == null) return null;
        var currentLayout = layout;
        if (!window.covers(key, currentLayout) || dirtyTiles.contains(key)) return null;
        var resident = ready.get(key);
        if (resident == null || resident.scopeOnly() || resident.cellAxis() < PredictionNearPreload.AXIS) return null;
        int span = currentLayout.tileBlocks(key.lod()) >> 4;
        return window.playerCovers(key.tileX() * span, key.tileZ() * span, span) ? "near-preload" : "transit";
    }

    boolean deferBackground(PredictionTileKey key, boolean surface) {
        // Apply the same gate to queued and newly started upgrades as to running builders.
        if (previewWithdrawal(key) != null) return true;
        return offscreenUpgrade(key, surface);
    }

    // Each visible key is also its own dependency. On a camera cut that self-edge
    // describes the *old* view until the next plan arrives. Keep real transition
    // and first-coverage obligations even during that handoff.
    boolean liveViewDependency(PredictionTileKey key) {
        if (!viewDependencies.contains(key)) return false;
        var current = workView;
        var scheduled = lastScheduledView;
        return current == null || current == scheduled || !current.cutFrom(scheduled)
                || transitionTargets.containsKey(key);
    }

    private boolean offscreenUpgrade(PredictionTileKey key, boolean surface) {
        // Coarse first coverage remains omnidirectional. Completed invisible detail does not keep upgrading.
        if (workView == null || !surface && (!ready.containsKey(key) || liveViewDependency(key))) return false;
        return outsideCurrentView(key) && !requiredCoverage(key, surface);
    }

    /** Prepared bands rank work, but must not authorize an upgrade after the camera has moved on. */
    boolean outsideCurrentView(PredictionTileKey key) {
        var scheduled = lastScheduledView;
        var current = workView;
        int band = scheduled != null && current != scheduled ? classifyView(key) : viewBand(key);
        return band >= PredictionWorkView.RECENT;
    }

    /** Scalar validity is captured only when a completed result is polled; no extra world snapshot is copied. */
    private PredictionPlanningValidity.Current planningState() {
        return new PredictionPlanningValidity.Current(layout, workView, buildFocus,
                cameraBlockX, cameraBlockY, cameraBlockZ, surfaceSettings, meshRevision.get(),
                ClientPredictionState.exactCoverageRemovalRevision(), loadingStateVersion, closed, paused);
    }

    private boolean publishViewWork() {
        var result = planning.view.poll(candidate ->
                PredictionPlanningValidity.view(candidate.input(), planningState(), desiredSnapshot()));
        if (result == null) return false;
        var input = result.input();
        if (input.view() != null && input.view().changedFrom(lastScheduledView)) {
            viewStartedNanos = input.now(); viewCompletionRecorded = false;
        }
        viewBands = result.bands(); viewDependencies = result.dependencies(); lastScheduledView = input.view();
        recentlyVisible.clear(); recentlyVisible.putAll(result.recent());
        foregroundWorkPending = true; loadingProgress = PredictionLoadingProgress.INITIALIZING;
        metrics.viewRefreshes.increment(); return true;
    }

    private void requestViewWork(long now) {
        if (workView != null && workView.cutFrom(lastScheduledView)) {
            viewBands = Map.of(); viewDependencies = Set.of();
        }
        if (planning.view.pending()) return;
        var recent = workView != null && workView.cutFrom(lastScheduledView) ? Map.<PredictionTileKey, Long>of()
                : inputSnapshots.map(recentlyVisible);
        planning.view.request(new PredictionDemandPreparation.Input(layout, workView, buildFocus,
                desiredSnapshot(), renderSnapshot().tiles(), ordinaryTargets, terrainTargets,
                surfaceDesired, inputSnapshots.set(surfaceReady), recent, sampler.profile().minY(),
                sampler.profile().minY() + sampler.profile().height() + 64, now));
    }

    static long currentCpuNanos() {
        return CPU_TIMES.isCurrentThreadCpuTimeSupported() && CPU_TIMES.isThreadCpuTimeEnabled()
                ? Math.max(0, CPU_TIMES.getCurrentThreadCpuTime()) : 0;
    }

    private int backgroundLimit() {
        return Math.min(executor.getCorePoolSize(), Math.max(1, Math.min(4,
                VSSClientConfig.CONFIG.predictionBackgroundWorkers)));
    }

    private int refinementLimit() {
        return Math.min(executor.getCorePoolSize(), PredictionWorkOrder.refinementWorkers(
                Runtime.getRuntime().availableProcessors(), VSSClientConfig.CONFIG.predictionRefinementWorkers));
    }

    boolean nearbyDetail(PredictionTileKey key) {
        return PredictionWorkOrder.distanceSquared(key,layout,cameraBlockX,cameraBlockZ)
                <= (double)PredictionWorkOrder.SCOPED_RADIUS_BLOCKS*PredictionWorkOrder.SCOPED_RADIUS_BLOCKS;
    }

    /** Reserve the next ordinary turn for useful nearby work, without cancelling running jobs. */
    private boolean canReserveNearby(PredictionTileKey key, boolean surface) {
        if (!nearbyDetail(key) || pending.contains(key) || voxyOwnedTiles.contains(key)
                || captureHandoff.blocked(key) || !retryReady(key)
                || admissionBatch && waits.blocked(key, surface ? Stage.SURFACE : Stage.TERRAIN)
                || deferBackground(key, surface) || previewOnly(key) && surface
                || dirtyTiles.contains(key) && captureRefresh.defer(key, System.nanoTime())) return false;
        if (surface) return activeSurfaceBuilds.get() < PredictionWorkOrder.surfaceBuildLimit(
                executor.getCorePoolSize(), refinementLimit()) && surfaceBuildReady(key);
        return localWorkAllowed(key, false) && !idleWork(key) && terrainBuildNeeded(key);
    }

    private boolean nearbyDetailWaiting() {
        return nearbyDetailWaiting(Integer.MAX_VALUE);
    }

    private boolean nearbyDetailWaiting(int belowLod) {
        int checked=0;
        for(var key:voxyDetailWork) {
            if(checked++==64)break;
            if (key.lod() < belowLod && voxyDetail(key) && canReserveNearby(key, false)) return true;
        }
        checked=0;
        for(var request:preparedWork) {
            if(checked++==64)break;
            var key=request.key();
            if (key.lod() < belowLod && desiredKeys.contains(key) && canReserveNearby(key, request.surface())) return true;
        }
        return false;
    }

    boolean ordinaryRefinement(PredictionTileKey key) {
        return !requiredCoverage(key, false) && (!mediumCoverageWork(key) || backgroundWork(key))
                && !PredictionWorkOrder.scoped(key, layout, buildFocus) && !dirtyTiles.contains(key);
    }

    boolean mediumCoverageWork(PredictionTileKey key) {
        if (!mediumCoveragePending || !mediumCoverage.paths().contains(key)) return false;
        PredictionTile tile = ready.get(key);
        return tile == null || tile.cellAxis() < mediumAxis(key);
    }

    private int mediumAxis(PredictionTileKey key) {
        if (previewOnly(key)) return PredictionNearPreload.AXIS;
        int axis = mediumCoverage.frontier().contains(key) ? PredictionWorkOrder.PREVIEW_CELL_AXIS
                : sampler.initialTerrainCellAxis(key.lod());
        // A leaf already meeting the screen error does not owe a redundant 32-cell bootstrap upgrade.
        return workView != null && terrainTargets.containsKey(key)
                ? Math.min(axis, ordinaryTargets.getOrDefault(key, axis)) : axis;
    }

    public void tick(int centerChunkX, int centerChunkZ) {
        tick(centerChunkX * 16.0D + 8.0D, 64.0D, centerChunkZ * 16.0D + 8.0D,
                1.0D, null);
    }

    /** Updates desired tiles from the real camera projection and the layout. */
    public void tick(double cameraX, double cameraY, double cameraZ,
                     double pixelsPerBlock, VssLodFocus focus) {
        tick(cameraX, cameraY, cameraZ, pixelsPerBlock, focus, 0);
    }

    public void tick(double cameraX, double cameraY, double cameraZ,
                     double pixelsPerBlock, VssLodFocus focus, int vanillaRadius) {
        long timingStart = PredictionRenderTimings.start();
        try { tickWork(cameraX, cameraY, cameraZ, pixelsPerBlock, focus, vanillaRadius); }
        finally { PredictionRenderTimings.end(PredictionRenderTimings.Stage.CLIENT_SCHEDULE, timingStart); }
    }

    private synchronized void tickWork(double cameraX, double cameraY, double cameraZ,
                          double pixelsPerBlock, VssLodFocus focus, int vanillaRadius) {
        if (!VSSClientConfig.CONFIG.predictionSpyglassLoading && focus != null) {
            tick(cameraX, cameraY, cameraZ, pixelsPerBlock, null, vanillaRadius);
            return;
        }
        if (closed) return;
        refreshDecorations(cameraX, cameraZ);
        if (paused) {
            return;
        }
        refreshWorkerAllocation();
        if (unifiedVoxy && cpuBudget == PredictionCpuBudget.SHARED)
            headroom.update(executor.getCorePoolSize(), PredictionPerformanceProfile.current());
        schedulingPixels = pixelsPerBlock;
        VssLodLayout nextLayout = createLayout();
        boolean changed = !nextLayout.equals(layout) || surfaceSettings() != surfaceSettings
                || !java.util.Objects.equals(buildFocus, focus);
        boolean distanceReduced = nextLayout.maxDistanceBlocks() < layout.maxDistanceBlocks();
        int settings = surfaceSettings();
        if (settings != surfaceSettings) {
            surfaceSettings = settings; meshRevision.incrementAndGet();
            synchronized (surfaceContextLock) {
                farDecorations = null;
            }
            localSurfaceEdits.clear();
            invalidatedSurfaces.addAll(ready.keySet());
            invalidatedSurfaces.addAll(pending);
            invalidatedSurfaces.forEach(this::markDirty); surfaceReady.clear();
        }
        boolean radiusChanged = layout.maxDistanceBlocks() != nextLayout.maxDistanceBlocks();
        boolean captureLayoutChanged = layout.levelCount() != nextLayout.levelCount();
        layout = nextLayout;
        boolean wasFlying = flight.flying();
        boolean jumped = flight.move(cameraInitialized ? cameraX-cameraBlockX : 0,
                cameraInitialized ? cameraZ-cameraBlockZ : 0,System.nanoTime());
        boolean relocated = cameraInitialized && (jumped || Math.abs(cameraY-cameraBlockY)>128);
        cameraInitialized = true;
        gridOrigin = new PredictionGridRequest.Origin(cameraX, cameraZ);
        cameraBlockX = cameraX; cameraBlockY = cameraY; cameraBlockZ = cameraZ; buildFocus = focus;
        // Filter once against the new camera AND layout, before polling any old results.
        if (relocated || radiusChanged || captureLayoutChanged) abandonOldViewWork();
        if (captureLayoutChanged) captureHandoff.reindex(column -> captureDependencies(
                it.unimi.dsi.fastutil.longs.LongSets.singleton(column)));
        if (distanceReduced) {
            fallbackKeys.clear();
            retireAfterDistanceReduction(cameraX, cameraZ);
        }
        long now = System.nanoTime();
        var transit = unifiedVoxy && focus == null ? flight.transit(cameraX, cameraZ, now) : null;
        boolean transitChanged = (nearPreload.transit() == null) != (transit == null);
        updatePreviewWindow(nearPreload.withTransit(transit));
        // Reuse the tick's existing monitor ownership. Frame callbacks only read published results.
        if (PredictionPerformanceMonitor.active()) sampleDetails(PredictionPerformanceMonitor.detailInterval());
        boolean ownershipChanged = refreshUploadedOwnership();
        boolean planChanged = publishPlan(now);
        boolean demandChanged = publishViewWork();
        boolean priorityChanged = visibilityFeedback != lastScheduledVisibility;
        publishLoadingWork();
        int tick=selectionTicks++;
        boolean flying=unifiedVoxy && flight.flying();
        boolean sweep=tick % (PredictionMotionPace.fastMoving() ? 10 : 5)==0;
        // Observe native demand every tick. Slow only the periodic full-plan sweep when
        // stationary and drained. A changed view, edit or completion wakes the normal path.
        if (!unifiedVoxy || changed || relocated || flying || ownershipChanged || planChanged || demandChanged
                || scheduleAgain || !pending.isEmpty() || !dirtyTiles.isEmpty() || !generationReady
                || workView == null || workView.changedFrom(lastScheduledView)) quietSince = now;
        else if (now - quietSince >= PredictionIdleRefinement.SETTLE_NANOS) sweep = tick % 20 == 0;
        boolean periodic=transitChanged || (flying ? (tick&1)==0 || !wasFlying : sweep || wasFlying && unifiedVoxy);
        flightWork=flying ? flight.corridor(dimension,layout,cameraX,cameraZ,mediumCoverageLevelBias) : List.of();
        voxySource.flightLead(flying ? flight.publicationLead(layout) : dev.xantha.vss.compat.VoxyPredictionBridge.FlightLead.NONE);
        if (changed && !unifiedVoxy) refreshFarSurfaces();
        refreshVoxyDetails(periodic || planChanged || relocated);
        if (periodic || changed || relocated || ownershipChanged || scheduledPlan.isEmpty()) requestPlan(vanillaRadius, now);
        if (scheduledPlan.isEmpty()) {
            pruneReady(Math.floorDiv((int)Math.floor(cameraX),16),Math.floorDiv((int)Math.floor(cameraZ),16));
            servicePreparedWork(now); return;
        }
        if (workView != null && workView.changedFrom(lastScheduledView)) requestViewWork(now);
        if (planChanged || demandChanged || priorityChanged || periodic) {
            scheduleWork(scheduledPlan, cameraX, cameraZ, now, planChanged);
        }
        pruneReady(Math.floorDiv((int) Math.floor(cameraX), 16), Math.floorDiv((int) Math.floor(cameraZ), 16));
        servicePreparedWork(now);
    }

    /** Navigation invalidates demand, never resident geometry or its content revision. */
    private synchronized void abandonOldViewWork() {
        flight.reset(); flightWork=List.of(); nextFlightTurn=generationEnqueues;
        // Revalidate active regions against the next plan, not the camera generation.
        previews.abandonView();
        voxyDemandNeedsSync = true;
        voxySource.navigate(++navigationGeneration);
        waits.clear();
        refillGeneration = refillCache = false;
        voxyDemand.clear();
        voxyDemandRefill = true;
        rendererDemand = Map.of();
        rendererTurns = List.of(); rendererTurnCursor = 0;
        lastVoxyDemand = Set.of();
        if (diskCache != null) diskCache.resetTerrainProbes();
        voxyOwnedTiles = Set.of(); renderSnapshot = null;
        planning.invalidate();
        scheduledPlan = List.of(); scheduledLeaves = List.of(); nearTerrainGoals = List.of();
        // Keep overlapping demand/residents, but old native requests must not pin
        // invisible terrain or occupy admission while the asynchronous window catches up.
        voxyDetailTargets.removeIf(key -> key.lod()>=layout.levelCount()
                || PredictionWorkOrder.distanceSquared(key,layout,cameraBlockX,cameraBlockZ)
                    > (double)layout.maxDistanceBlocks()*layout.maxDistanceBlocks());
        voxyDetailWork.removeIf(key -> !voxyDetailTargets.contains(key));
        nearbyRendererWork.clear();
        nearbyRendererGridWork.clear(); expansionWork.clear(); materialWork.clear();
        visibleSurfaceWork.clear(); canopyWork.clear(); nextCanopyTurn=generationEnqueues; surfaceHandoffs.clear();
        detailTraces.keySet().retainAll(voxyDetailTargets);
        parentSince.keySet().retainAll(voxyDetailTargets);
        desiredKeys.clear(); desiredKeys.addAll(voxyDetailTargets); desiredGrace.clear(); fallbackKeys.clear();
        terrainLeaves.clear(); ordinaryTargets = terrainTargets = transitionTargets = idleTargets = Map.of();
        surfaceDesired = Set.of(); mediumCoverage = PredictionMediumCoverage.EMPTY; mediumCoveragePending = false;
        idleAllowed = false; idleState = "ordinary-work";
        viewBands = Map.of(); viewDependencies = Set.of(); recentlyVisible.clear(); lastScheduledView = null;
        scheduledOccluded = Set.of(); visibilityFeedback = lastScheduledVisibility = PredictionVisibilityFeedback.Snapshot.EMPTY;
        displayGoals = Map.of();
        loadingDisplayProgress = PredictionLoadingProgress.INITIALIZING; loadingDisplayAt = 0; loadingDisplayCurrent = false;
        preparedWork.clear(); scopeCandidates.clear(); cacheCandidates.clear(); preparedReclaim.clear();
        nearGenerationAdmissions=nearCacheAdmissions=fairGenerationLane=0;
        clearValidatedReclaim(); reclaimTarget = reclaimAdmissionTarget = null; scheduledHints = Map.of();
        queuedRefresh = new Runnable[0]; queuedRefreshIndex = 0;
        cancelQueuedBuilds();
        foregroundWorkPending = previewWorkPending = surfacePreviewWorkPending = true;
        loadingProgress = PredictionLoadingProgress.INITIALIZING;
        viewStartedNanos = System.nanoTime(); viewCompletionRecorded = false;
        scheduleAgain = true;
    }

    private void requestPlan(int vanillaRadius, long now) {
        if (planning.plan.pending()) return;
        var residents = renderSnapshot();
        var candidates = planningCandidates.snapshot(inputSnapshots.set(pending),
                inputSnapshots.set(fallbackKeys), inputSnapshots.keys(desiredGrace));
        int voxyRadius = dev.xantha.vss.compat.ModCompat.getVoxyViewDistanceChunks().orElse(0);
        Set<PredictionTileKey> uploaded = Set.of(); // Prediction uploads cannot retire their own voxel source.
        var axes = new ArrayList<Integer>();
        for (int lod = 0; lod < layout.levelCount(); lod++) axes.add(sampler.initialTerrainCellAxis(lod));
        boolean busy = foregroundWorkPending || !pendingCaptures.isEmpty()
                || pending.stream().anyMatch(key -> !idlePending.contains(key) && viewWork(key, surfacePending.contains(key)));
        planning.plan.request(new PredictionPlanPreparation.Input(dimension, layout, workView, buildFocus,
                cameraBlockX, cameraBlockY, cameraBlockZ, schedulingPixels, vanillaRadius,
                768, sampler.profile().minY(),
                sampler.profile().minY() + sampler.profile().height(), decorationsAvailable(), List.copyOf(axes),
                surfaceSettings, meshRevision.get(), ClientPredictionState.exactCoverageRemovalRevision(), residents,
                inputSnapshots.map(relief), inputSnapshots.set(editedCells), candidates, voxyOwnedTiles, uploaded,
                voxyRadius, mediumCoverageLevelBias,
                visibilityFeedback, inputSnapshots.set(dirtyTiles), viewBands, viewDependencies, inputSnapshots.map(failedAt),
                inputSnapshots.map(deferredUntil), idleRefinement.copy(), busy,
                memoryBudget.allowsIdleRefinement() && idleResidentBytes() < Math.min(
                        PredictionIdleRefinement.MAX_RESIDENT_BYTES, idleRejectedBytes), !idlePending.isEmpty(), now, unifiedVoxy));
    }

    private boolean uploadedOwnership(PredictionTileKey key) {
        // Prediction uploads cannot retire the source that feeds the same Voxy nodes.
        return false;
    }

    private boolean refreshUploadedOwnership() {
        long revision = voxyUploads.revision();
        if (voxyUploadRevision == revision) return false;
        voxyUploadRevision = revision;
        if (voxyOwnedTiles.isEmpty()) return false;
        var retained = new HashSet<>(voxyOwnedTiles);
        retained.removeIf(key -> key.lod() >= layout.levelCount() || !uploadedOwnership(key));
        if (retained.size() == voxyOwnedTiles.size()) return false;
        voxyOwnedTiles = Set.copyOf(retained); renderSnapshot = null;
        return true;
    }

    private boolean publishPlan(long now) {
        var result = planning.plan.poll(candidate -> PredictionPlanningValidity.plan(
                candidate, planningState(), this::uploadedOwnership, unifiedVoxy ? flight.planTolerance(layout) : 128));
        if (result == null) return false;
        boolean goalsChanged = !sameMembers(scheduledPlan, result.plan()) || !sameMembers(scheduledLeaves, result.leaves())
                || !voxyOwnedTiles.equals(result.owned()) || !surfaceDesired.equals(result.surfaces())
                || surfaceRadius != result.surfaceRadius() || !ordinaryTargets.equals(result.ordinary())
                || !terrainTargets.equals(result.terrain()) || !transitionTargets.equals(result.transitions())
                || !mediumCoverage.equals(result.medium()) || !idleTargets.equals(result.idleTargets());
        idleRefinement = result.idle(); idleState = result.idleState();
        idleAllowed = result.idleAllowed() && memoryBudget.allowsIdleRefinement();
        for (var key : result.plan()) desiredGrace.put(key, now);
        desiredGrace.values().removeIf(deadline -> now - deadline > (diskCache == null ? DESIRED_GRACE_NANOS : COLD_TILE_NANOS));
        // A polling result with the same goals is not a new demand generation.
        // Keep publication identities and completed readiness for in-flight work.
        if (!goalsChanged) { refreshMediumCoveragePending(); return false; }
        // The index snapshot may safely omit new positives, but never an already
        // revoked column. All published goal collections are immutable together.
        if (!voxyOwnedTiles.equals(result.owned())) renderSnapshot = null;
        voxyOwnedTiles = result.owned();
        desiredGrace.keySet().removeAll(voxyOwnedTiles); fallbackKeys.removeAll(voxyOwnedTiles);
        // Stop redundant generation, retaining completed fallback content under
        // the existing CPU/GPU cache budgets. Frame coverage owns visibility;
        // a renderer reset must not force regeneration of a just-retired tile.
        surfaceRadius = result.surfaceRadius(); surfaceDesired = result.surfaces();
        var nextDesired = new HashSet<>(result.plan());
        nextDesired.addAll(fallbackKeys); nextDesired.addAll(voxyDetailTargets);
        desiredKeys.removeIf(key -> !nextDesired.contains(key)); desiredKeys.addAll(nextDesired);
        for (var key : pending) if (!nextDesired.contains(key)) recordDemandLoss(key);
        var nextLeaves = new HashSet<>(result.leaves()); nextLeaves.addAll(result.idleTargets().keySet());
        terrainLeaves.removeIf(key -> !nextLeaves.contains(key)); terrainLeaves.addAll(nextLeaves);
        ordinaryTargets = result.ordinary(); terrainTargets = result.terrain(); transitionTargets = result.transitions();
        mediumCoverage = result.medium(); refreshMediumCoveragePending();
        idleTargets = result.idleTargets();
        scheduledPlan = result.plan(); scheduledLeaves = result.leaves();
        // A plan is visible before the async scheduler publishes its admission queue.
        // Only legacy peers speculate here; region peers wait for actual admission.
        if (!scheduledPlan.isEmpty()) previews.anticipatePreviews(now);
        double nearRadius = PredictionDetailBands.fineRadius(layout.maxDistanceBlocks(), dimension);
        var previousNear = new HashSet<>(nearTerrainGoals);
        nearTerrainGoals = scheduledLeaves.stream()
                .filter(key -> PredictionWorkOrder.distanceSquared(key, layout, cameraBlockX, cameraBlockZ)
                        <= nearRadius * nearRadius)
                .sorted(Comparator.comparingDouble(key ->
                        PredictionWorkOrder.distanceSquared(key, layout, cameraBlockX, cameraBlockZ)))
                .toList();
        if (!previousNear.containsAll(nearTerrainGoals)) nearGridProgress = System.nanoTime();
        foregroundWorkPending = true; previewWorkPending = surfacePreviewWorkPending = true;
        loadingProgress = PredictionLoadingProgress.INITIALIZING;
        requestViewWork(now); return true;
    }

    private static boolean sameMembers(List<PredictionTileKey> a, List<PredictionTileKey> b) {
        return a.equals(b) || a.size() == b.size() && new HashSet<>(a).equals(new HashSet<>(b));
    }

    final PredictionPreviewPlanner previews = new PredictionPreviewPlanner(this);

    private void scheduleWork(List<PredictionTileKey> plan, double cameraX, double cameraZ, long now, boolean planChanged) {
        int cx = Math.floorDiv((int) Math.floor(cameraX), 16), cz = Math.floorDiv((int) Math.floor(cameraZ), 16);
        if (diskCache != null && startupCacheState.equals("waiting")) {
            startupCacheStarted = now;
            startupCacheState = "restoring";
        }
        maintainCpuCache(cx, cz, now); maintainRetryMetadata(now);
        if (planChanged) { serviceFallbacks(cx, cz, now); pruneCaptureEpochs(); }
        if (diskCache != null && planChanged) probeNearbyCache(plan);
        if (planning.schedule.pending()) { scheduleAgain = true; return; }
        requestScheduledWork(now);
    }

    private void maintainRetryMetadata(long now) {
        if (deferredCleanup == null) deferredCleanup = deferredUntil.entrySet().iterator();
        if (cacheMissCleanup == null) cacheMissCleanup = cacheMissUntil.entrySet().iterator();
        for (int j = 0; j < 64 && deferredCleanup.hasNext(); j++) {
            var entry = deferredCleanup.next();
            if (now - entry.getValue() >= 0 || !effectivelyDesired(entry.getKey()))
                deferredUntil.remove(entry.getKey(), entry.getValue());
        }
        for (int j = 0; j < 64 && cacheMissCleanup.hasNext(); j++) {
            var entry = cacheMissCleanup.next();
            if (now - entry.getValue() >= 0 || !effectivelyDesired(entry.getKey()))
                cacheMissUntil.remove(entry.getKey(), entry.getValue());
        }
        if (!deferredCleanup.hasNext()) deferredCleanup = null;
        if (!cacheMissCleanup.hasNext()) cacheMissCleanup = null;
    }

    private synchronized void requestScheduledWork(long now) {
        if (planning.schedule.pending() || scheduledPlan.isEmpty()) return;
        var scheduling = schedulingInput(now);
        planning.schedule.request(scheduling);
        if (!planning.loading.pending()) {
            planning.loading.request(loadingInput(scheduling));
        }
        scheduleAgain = false;
    }

    private PredictionSchedulePreparation.Input schedulingInput(long now) {
        var axes = new ArrayList<Integer>();
        for (int lod = 0; lod < layout.levelCount(); lod++) axes.add(sampler.initialTerrainCellAxis(lod));
        return new PredictionSchedulePreparation.Input(nearPreload, layout, buildFocus, workView,
                cameraBlockX, cameraBlockY, cameraBlockZ, schedulingPixels, sampler.profile().minY(),
                sampler.profile().minY() + sampler.profile().height() + 64, meshRevision.get(), scheduledPlan,
                renderSnapshot(), desiredSnapshot(), surfaceDesired, inputSnapshots.set(surfaceReady),
                inputSnapshots.set(dirtyTiles), inputSnapshots.set(derivedRefresh), inputSnapshots.set(fallbackKeys), inputSnapshots.set(pending), ordinaryTargets, terrainTargets,
                transitionTargets, idleTargets, mediumCoverage, mediumCoveragePending, previewWorkPending,
                mediumSinceSurface.get() >= MEDIUM_BUILDS_PER_SURFACE_TURN, PredictionMotionPace.fastMoving(),
                viewBands, viewDependencies, scheduledOccluded, List.copyOf(axes), diskCache, inputSnapshots.map(cacheMissUntil),
                inputSnapshots.map(failedAt), inputSnapshots.map(deferredUntil), now, memoryBudget.reclaimTargetBytes() > 0);
    }

    private synchronized PredictionLoadingPreparation.Input loadingInput(PredictionSchedulePreparation.Input scheduling) {
        return new PredictionLoadingPreparation.Input(scheduling, scheduledLeaves, terrainTargets.keySet(),
                voxyOwnedTiles, inputSnapshots.map(captureEpochs), displayGoals,
                surfaceRadius, visibilityFeedback, surfaceSettings, loadingStateVersion);
    }

    private synchronized void publishLoadingWork() {
        if (!planning.loading.pending()) return;
        long now = System.nanoTime();
        var current = planningState();
        var result = planning.loading.poll(candidate -> PredictionPlanningValidity.loading(candidate.input(), current,
                scheduledPlan, renderSnapshot(), viewBands) || PredictionPlanningValidity.loadingDisplay(
                candidate.input(), current, scheduledPlan, now));
        if (result == null) return;
        var request = result.input();
        // Refresh the native ranking on the coverage transition, even if demand is unchanged.
        if (unifiedVoxy && coverageEstablished() != coverageEstablished(result.progress())) voxyDemandRefill = true;
        loadingDisplayProgress = result.progress(); loadingDisplayAt = request.scheduling().now(); loadingDisplayCommits++;
        loadingDisplayCurrent = false;
        // Display is a dated observation. Only exact evidence may release the
        // foreground turn, replace display goals or change hidden scheduling.
        if (!PredictionPlanningValidity.loading(request, current, scheduledPlan,
                renderSnapshot(), viewBands)
                && !PredictionPlanningValidity.loading(result,current,loadingInput(schedulingInput(now)))) {
            loadingReadinessDiscards++;
            return;
        }
        loadingReadinessCommits++;
        loadingDisplayCurrent = true;
        loadingProgress = result.progress(); displayGoals = result.goals();
        foregroundWorkPending = result.foreground(); previewWorkPending = result.preview();
        surfacePreviewWorkPending = result.surfacePreview();
        if (!scheduledOccluded.equals(result.hidden())) { scheduledOccluded = result.hidden(); scheduleAgain = true; }
        lastScheduledVisibility = request.visibility();
        if (loadingProgress.view() != null && !viewCompletionRecorded && loadingProgress.view().ready(100)) {
            lastViewReadyNanos = Math.max(0, System.nanoTime() - viewStartedNanos); viewCompletionRecorded = true;
        }
    }

    private void acceptCompletion(PredictionDispatch.Done<PredictionTileKey> done) {
        refillCache |= done.cache();
        refillGeneration |= done.generated() || done.cache() && generationReady;
        var key = done.key();
        if (pending.contains(key) || !effectivelyDesired(key)
                || done.capture() != captureEpochs.getOrDefault(key, 0L)) return;
        if (done.terrain() && voxyDetail(key) && terrainBuildNeeded(key) && !voxyDetailWork.contains(key))
            voxyDetailWork.addLast(key);
        if ((done.surfaceNext() || unifiedVoxy && farTemplatePreview(key)) && surfaceBuildReady(key)) {
            if (unifiedVoxy) queueSurfaceCompletion(key);
            else enqueue(key, Math.floorDiv((int)Math.floor(cameraBlockX), 16),
                    Math.floorDiv((int)Math.floor(cameraBlockZ), 16), true);
        }
    }

    private void serviceCompletions() {
        if (closed || paused || (exhaustedFrame == PredictionFramePace.frameId()
                && net.minecraft.client.Minecraft.getInstance() != null)) return;
        drainCompletions();
    }

    private synchronized void drainCompletions() {
        if (closed || paused || admissionBatch) return;
        boolean standalone = net.minecraft.client.Minecraft.getInstance() == null;
        long frame = PredictionFramePace.frameId();
        if (standalone || frame != budgetFrame) {
            budgetFrame = frame;
            frameBudget = 1_000_000L;
        }
        if (frameBudget <= 0) return;
        long start = System.nanoTime(), until = start + frameBudget;
        admissionBatch = true;
        waits.nextTurn();
        try {
            dispatch.drain(navigationGeneration, meshRevision.get(), until, this::acceptCompletion);
            int cx = Math.floorDiv((int)Math.floor(cameraBlockX),16);
            int cz = Math.floorDiv((int)Math.floor(cameraBlockZ),16);
            if (refillCache && System.nanoTime() < until) {
                refillCache = false;
                restoreCached(cx, cz);
            }
            if (refillGeneration && System.nanoTime() < until) {
                refillGeneration = false;
                refillScope(cx, cz);
                if (unifiedVoxy) serviceGenerationWork(cx, cz, until);
            }
        } finally {
            admissionBatch = false;
            long elapsed = System.nanoTime() - start;
            frameBudget -= elapsed;
            if (!standalone && frameBudget <= 0) exhaustedFrame = frame;
            dispatch.record(elapsed);
            if (standalone && (dispatch.pending() || refillCache || refillGeneration)) dispatch.signal();
        }
    }

    private void servicePreparedWork(long now) {
        refreshVoxyDetails(false);
        publishVoxyWork();
        long discarded = planning.schedule.discards();
        var result = planning.schedule.poll(candidate ->
                PredictionPlanningValidity.schedule(candidate.input(), planningState(), scheduledPlan));
        if (result != null) {
            synchronized (this) {
                preparedWork.clear(); scopeCandidates.clear(); cacheCandidates.clear();
                preparedReclaim.clear(); preparedReclaim.addAll(result.reclaim());
                clearValidatedReclaim(); reclaimTarget = null;
                scheduledHints = result.hints(); queuedRefresh = executor.getQueue().toArray(Runnable[]::new); queuedRefreshIndex = 0;
                cacheCandidates.addAll(result.cached());
                int gpuCandidates = gpuPreviews.accepting() ? 256 : 0;
                for (var request : result.work()) {
                    if (PredictionWorkOrder.scoped(request.key(), layout, buildFocus))
                        scopeCandidates.add(new BuildRequest(request.key(), request.surface(), request.priority(), request.distance()));
                    else {
                        preparedWork.add(request);
                        if (gpuCandidates > 0 && !request.surface()) {
                            gpuPreviews.offerShared(request.key());
                            gpuCandidates--;
                        }
                    }
                }
            }
        }
        previews.anticipatePreviews(now);
        if (planning.schedule.discards() != discarded) scheduleAgain = true;
        if ((!generationReady || startupCacheActive()) && diskCache != null && cacheCandidates.isEmpty()) {
            long revision = diskCache.readyProbeRevision();
            if (scheduledProbeRevision != revision) {
                scheduledProbeRevision = revision;
                scheduleAgain = true;
            }
        }
        if (scheduleAgain && !planning.schedule.pending()) requestScheduledWork(now);
        int cx = Math.floorDiv((int) Math.floor(cameraBlockX), 16), cz = Math.floorDiv((int) Math.floor(cameraBlockZ), 16);
        long until = System.nanoTime() + 1_000_000L;
        synchronized (this) {
            refreshQueuedWork();
            waits.nextTurn();
            admissionBatch = true;
            try {
            dispatch.drain(navigationGeneration, meshRevision.get(), until, this::acceptCompletion);
            if (reclaimAdmissionTarget != null) {
                var target = reclaimAdmissionTarget;
                boolean surface = surfaceBuildReady(target);
                if (!effectivelyDesired(target) || !retryReady(target) || deferBackground(target, surface)
                        || !localWorkAllowed(target, surface) || voxyOwnedTiles.contains(target)
                        || captureHandoff.blocked(target)
                        || !generationReady && !cachedUpgrade(target)
                        || generationReady && !cachedUpgrade(target) && !surface && idleWork(target)
                                && !idleAdmissionReady()
                        || !terrainBuildNeeded(target) && !surface) {
                    reclaimAdmissionTarget = null;
                } else if (pending.contains(target)) {
                    return;
                } else {
                    if (voxySource.retiring()) return;
                    enqueue(target, cx, cz, surfaceBuildReady(target));
                    if (!pending.contains(target)) reclaimPreparedWork(cx, cz, until);
                    return;
                }
            }
            refillCache = refillGeneration = false;
            restoreCached(cx, cz);
            updateStartupCache(now);
            refillScope(cx, cz);
            previews.resumeRegions(cx, cz, until);
            if(unifiedVoxy) serviceGenerationWork(cx, cz, until);
            else servicePreparedCandidates(cx,cz,until);
            if (reclaimPreparedWork(cx, cz, until)) return;
            } finally { admissionBatch = false; }
        }
    }

    private boolean reclaimPreparedWork(int cx, int cz, long until) {
        if (memoryBudget.reclaimTargetBytes() == 0 || memoryBudget.activeBuildCount() != 0) return false;
        // Retired source data remains charged until disposal finishes. Do not
        // evict another working set to pay a shortage already being released.
        if (voxySource.retiring()) return true;
        PredictionTileKey target = reclaimAdmissionTarget;
        // A memory handoff bypasses normal lane selection. Preserve the first-display turn here too.
        if (target==null && generationEnqueues>=nextCanopyTurn && activeFarPreviews.get()==0) {
            var first=canopyWork.peekFirst();
            if (first!=null && !pending.contains(first) && voxyDetail(first) && viewWork(first,true)
                    && retryReady(first) && farTemplatePreview(first) && surfaceBuildReady(first)
                    && !captureHandoff.blocked(first)) target=first;
        }
        int inspected = 0;
        for (var key : voxyDetailWork) {
            if (target != null) break;
            if (inspected++ >= 64 || System.nanoTime() >= until) break;
            if (!pending.contains(key) && retryReady(key) && terrainBuildNeeded(key)) { target = key; break; }
        }
        for (var request : preparedWork) {
            if (target != null) break;
            if (inspected++ >= 64 || System.nanoTime() >= until) break;
            var key = request.key();
            if (desiredKeys.contains(key) && !pending.contains(key) && !idleWork(key) && retryReady(key)
                    && !deferBackground(key, request.surface())
                    && localWorkAllowed(key, request.surface()) && (terrainBuildNeeded(key) || surfaceBuildReady(key))) {
                target = key; break;
            }
        }
        if (target == null) return true;
        // Reclaim must preserve the evidence that selected this replacement.
        // Dropping one of its four children would make the parent fall back to
        // independent sampling, then become dirty again when that child returns.
        var parentSource = surfaceBuildReady(target) ? null
                : parentInput(target, terrainCellAxis(target, ready.get(target), targetCellAxis(target)), layout);
        if (!target.equals(reclaimTarget)) { reclaimTarget = target; clearValidatedReclaim(); }
        for (int checked = 0; checked < 64 && !preparedReclaim.isEmpty() && validatedReclaim.size() < 1024
                && System.nanoTime() < until; checked++) {
            var key = preparedReclaim.removeFirst();
            if (!reclaimEligible(key, target, parentSource)) continue;
            var tile = ready.get(key);
            var candidate = new ReclaimCandidate(key, tile.revision(), tile.retainedHeapBytes());
            if (validatedReclaimEntries.putIfAbsent(key, candidate) == null) {
                validatedReclaim.add(candidate); validatedReclaimBytes += candidate.bytes();
            }
        }
        // A visible downgrade must be capable of paying for its replacement.
        // Accumulate bounded slices instead of repeatedly scanning all meshes.
        if (memoryBudget.canReclaimDetail(validatedReclaimBytes)) {
            // Reservations remain charged until disposal completes; account the bytes
            // already assigned to this slice rather than evicting the entire batch.
            long reclaimRemaining = memoryBudget.reclaimTargetBytes();
            for (int removed = 0; removed < 8 && reclaimRemaining > 0 && !validatedReclaim.isEmpty()
                    && memoryBudget.reclaimTargetBytes() > 0 && System.nanoTime() < until; removed++) {
                var candidate = validatedReclaim.removeFirst();
                if (validatedReclaimEntries.get(candidate.key()) != candidate) continue;
                discardReclaim(candidate.key());
                var tile = ready.get(candidate.key());
                if (tile != null && tile.revision() == candidate.revision() && reclaimEligible(candidate.key(), target, parentSource)) {
                    removeTile(candidate.key());
                    reclaimAdmissionTarget = target;
                    reclaimRemaining -= candidate.bytes();
                }
            }
        }
        if (memoryBudget.hasFixedAllowance() && mediumCoveragePending && memoryBudget.reclaimTargetBytes() > 0
                && preparedReclaim.isEmpty() && mediumCoverageLevelBias < layout.levelCount() - 1) {
            mediumCoverageLevelBias++; refreshMediumCoverage(scheduledLeaves); scheduleAgain = true;
        }
        enqueue(target, cx, cz, surfaceBuildReady(target));
        return true;
    }

    private boolean reclaimEligible(PredictionTileKey key, PredictionTileKey target,
                                    PredictionParentLod.Input parentSource) {
        return !key.equals(target) && (parentSource == null || !parentSource.uses(key)) && !pending.contains(key) && !PredictionWorkOrder.scoped(key, layout, buildFocus)
                && !mediumCoverage.paths().contains(key) && ready.containsKey(key)
                && coveredByAncestor(ready.keySet(), layout, key)
                && surfaceFallbackReady(key)
                && compareBuildKeys(key, target) > 0;
    }

    private void clearValidatedReclaim() {
        validatedReclaim.clear(); validatedReclaimEntries.clear(); validatedReclaimBytes = 0;
    }
    private void discardReclaim(PredictionTileKey key) {
        var candidate = validatedReclaimEntries.remove(key);
        if (candidate != null) validatedReclaimBytes -= candidate.bytes();
    }

    private record BuildRequest(PredictionTileKey key, boolean surface, int priority, double distance) { }

    private long idleResidentBytes() {
        return idleResidents.values().stream().mapToLong(Long::longValue).sum();
    }

    private boolean idleWork(PredictionTileKey key) {
        if (voxyDetail(key)) return false;
        if (!idleTargets.containsKey(key) || dirtyTiles.contains(key)
                || PredictionWorkOrder.scoped(key, layout, buildFocus)) return false;
        PredictionTile tile = ready.get(key);
        return !ordinaryTargets.containsKey(key) || tile != null && tile.cellAxis() >= ordinaryTargets.get(key);
    }

    boolean idleAdmissionReady() {
        return idleAllowed
                && memoryBudget.allowsIdleRefinement() && pendingCaptures.isEmpty()
                && !foregroundWorkPending
                && pending.stream().noneMatch(key -> !idlePending.contains(key) && viewWork(key, surfacePending.contains(key)));
    }

    private int workPriority(PredictionTileKey key, boolean surface) {
        if (urgentDirty(key)) return Integer.MIN_VALUE + 1 + key.lod();
        if (!surface && idleWork(key)) return workView == null ? 2_000_000 : 400_000 + viewPriorityOffset(key, surface);
        var tile = ready.get(key);
        int axis = tile == null ? 0 : tile.cellAxis();
        double distance = PredictionWorkOrder.orderingDistance(key, layout, cameraBlockX, cameraBlockZ, buildFocus);
        if (PredictionWorkOrder.scoped(key, layout, buildFocus))
            return PredictionWorkOrder.priority(key, layout, distance, axis, surface, buildFocus);
        int screen = workView != null && viewBand(key) <= PredictionWorkView.BUFFER && !mediumCoverageWork(key)
                ? screenWorkPriority(key, surface) : 0;
        if(surface)distance=surfaceOrderingDistance(key,distance);
        return viewPriorityOffset(key, surface) + (surface && farCompletion(key) ? 50_000 : 0)
                + PredictionWorkOrder.coveragePriority(distance, axis, surface, screen, voxyDetail(key)
                    && PredictionWorkOrder.nearbyVisibleDetail(key,layout,distance,viewBand(key)),
                    coverageAllowsFinePriority(key));
    }

    private boolean coverageAllowsFinePriority(PredictionTileKey key) {
        // Sparse End islands can refine while the horizon still includes unproven void.
        return key.dimension().equals(net.minecraft.world.level.Level.END) || coverageEstablished();
    }

    private boolean coverageEstablished() {
        return coverageEstablished(loadingDisplayProgress);
    }

    private static boolean coverageEstablished(PredictionLoadingProgress progress) {
        return progress.coverageTotal() > 0 && progress.coverageReady() * 10L >= progress.coverageTotal() * 9L;
    }

    private int viewPriorityOffset(PredictionTileKey key, boolean surface) {
        if (occludedWork(key) && !requiredCoverage(key, surface))
            return viewBand(key) == PredictionWorkView.VISIBLE ? 350_000 : 650_000;
        if (viewBand(key) == PredictionWorkView.VISIBLE || !surface && viewDependencies.contains(key)) return 0;
        return switch (viewBand(key)) {
            case PredictionWorkView.BUFFER -> 300_000;
            case PredictionWorkView.RECENT -> 600_000;
            default -> PredictionWorkOrder.BACKGROUND_PRIORITY;
        };
    }

    private int screenWorkPriority(PredictionTileKey key, boolean surface) {
        var tile = ready.get(key);
        double projected = PredictionScreenDetail.projected(workView, key, layout,
                cameraBlockX, cameraBlockY, cameraBlockZ, schedulingPixels,
                sampler.profile().minY(), sampler.profile().minY() + sampler.profile().height() + 64);
        double pixelsPerCell = layout.pixelThreshold() / VssLodLayout.TILE_QUADS;
        double error = surface ? projected * 8 / layout.tileBlocks(key.lod()) / Math.max(1.5, Math.min(3, pixelsPerCell))
                : projected / Math.max(1, tile == null ? 8 : tile.cellAxis()) / pixelsPerCell;
        return (int) (6000 / (1 + Math.max(0, error)));
    }

    private synchronized void refreshQueuedWork() {
        if (closed || paused) return;
        if (queuedRefresh.length == 0 && !executor.getQueue().isEmpty()) {
            queuedRefresh = executor.getQueue().toArray(Runnable[]::new); queuedRefreshIndex = 0;
        }
        long until = System.nanoTime() + 250_000L;
        for (int checked = 0; queuedRefreshIndex < queuedRefresh.length && checked < 32
                && System.nanoTime() < until; checked++) {
            var runnable = queuedRefresh[queuedRefreshIndex]; queuedRefresh[queuedRefreshIndex++] = null;
            queuedRefreshChecks++;
            if (!(runnable instanceof PredictionTask task) || task.key == null) continue;
            var key = task.key;
            boolean retain = key.lod() >= 0 && key.lod() < layout.levelCount() && effectivelyDesired(key)
                    && (cachePending.contains(key) || !deferBackground(key, task.surface))
                    && (cachePending.contains(key) || !idleWork(key) || idleAdmissionReady())
                    && (cachePending.contains(key) || fallbackKeys.contains(key) || localWorkAllowed(key, task.surface)
                        && (task.surface && visibleSurface(key) || !ordinaryRefinement(key) || refinementPending.contains(key))
                        && (!backgroundWork(key) || requiredCoverage(key, false) || backgroundPending.contains(key)));
            if (!retain) {
                if (executor.getQueue().remove(task)) { cancelQueued(task); }
                continue;
            }
            var hint = (voxyDetail(key) && !task.surface || task.surface && visibleSurface(key))
                    ? new PredictionSchedulePreparation.Hint(workPriority(key, false), workPriority(key, true),
                        PredictionWorkOrder.distanceSquared(key, layout, cameraBlockX, cameraBlockZ)) : scheduledHints.get(key);
            if (hint == null) continue;
            int priority = task.priority == FAIR_WORK_PRIORITY ? FAIR_WORK_PRIORITY
                    : urgentDirty(key) ? Integer.MIN_VALUE + 1 + key.lod() : cachePending.contains(key) ? -100
                : task.surface ? hint.surface() : hint.terrain();
            if ((priority != task.priority || hint.distance() != task.distanceSquared) && executor.getQueue().remove(task))
                executor.getQueue().offer(new PredictionTask(key, priority, hint.distance(), task.surface, task.delegate, task.cpuReservation, task.buildSlots));
        }
        if (queuedRefreshIndex == queuedRefresh.length) { queuedRefresh = new Runnable[0]; queuedRefreshIndex = 0; }
    }

    /** Only after successful queue removal. A running worker owns its own release. */
    private void cancelQueued(PredictionTask task) {
        task.releaseAdmission();
        builds.finish(task.key);
    }

    private void cancelQueuedBuilds() {
        for (var pool : List.of(executor, cacheExecutor)) {
            var queue = pool.getQueue();
            for (var runnable : queue.toArray(Runnable[]::new)) {
                if (runnable instanceof PredictionTask task && task.key != null && queue.remove(task))
                    cancelQueued(task);
            }
        }
    }

    /** Reinsert only unstarted work: changing a priority in place breaks the heap. */
    static void refreshQueuedWork(java.util.concurrent.BlockingQueue<Runnable> queue,
                                  Set<PredictionTileKey> pending,
                                  java.util.function.Predicate<PredictionTileKey> retain,
                                  java.util.function.ToIntBiFunction<PredictionTileKey, Boolean> priorityOf,
                                  java.util.function.ToDoubleFunction<PredictionTileKey> distanceOf) {
        for (Runnable runnable : queue.toArray(Runnable[]::new)) {
            if (!(runnable instanceof PredictionTask task) || task.key == null) continue;
            // Release only tasks we actually removed: a worker may have
            // taken ownership since the queue snapshot was made.
            if (!retain.test(task.key)) {
                if (queue.remove(task)) {
                    task.releaseAdmission();
                    pending.remove(task.key);
                }
                continue;
            }
            double distance = distanceOf.applyAsDouble(task.key);
            int priority = priorityOf.applyAsInt(task.key, task.surface);
            if ((priority != task.priority || distance != task.distanceSquared) && queue.remove(task)) {
                // The pending reservation and delegate stay unchanged. If a
                // worker already took the task, leave that running task alone.
                queue.offer(new PredictionTask(task.key, priority, distance, task.surface,
                        task.delegate, task.cpuReservation, task.buildSlots));
            }
        }
    }

    private boolean voxyDetailSurface(PredictionTileKey key) {
        return decorationAllowed(key) && voxyDetail(key) && PredictionWorkOrder.surfaceEligible(key, layout, workView, buildFocus,
                cameraBlockX, cameraBlockY, cameraBlockZ, surfaceRadius, schedulingPixels,
                sampler.profile().minY(), sampler.profile().minY() + sampler.profile().height() + 64);
    }

    boolean surfaceBuildReady(PredictionTileKey key) {
        if (!decorationAllowed(key)) return false;
        PredictionTile tile = ready.get(key);
        if (tile!=null && tile.spacingBlocks()>16 && farRegion(key) && !farTemplatePreview(key)) return false;
        boolean terrainReady = tile != null && tile.data().voxyTile != null
                && (!PredictionSurfaceRefinement.pending(tile) || farTemplatePreview(key));
        return (surfaceDesired.contains(key) || voxyDetailSurface(key) || voxyDetail(key) && farTemplatePreview(key) || needsExactSurface(key) || needsFarSurface(key)) && terrainReady
                && !dirtyTiles.contains(key) && !surfaceReady.contains(key);
    }

    private int compareBuildKeys(PredictionTileKey a, PredictionTileKey b) {
        // Residency order must stay stable when a tile becomes more detailed;
        // otherwise publishing it makes it the next eviction candidate.
        return compareWork(PredictionWorkOrder.priority(a, layout,
                        PredictionWorkOrder.distanceSquared(a, layout, cameraBlockX, cameraBlockZ), 0, false, buildFocus),
                PredictionWorkOrder.orderingDistance(a, layout,
                        cameraBlockX, cameraBlockZ, buildFocus), a,
                PredictionWorkOrder.priority(b, layout,
                        PredictionWorkOrder.distanceSquared(b, layout, cameraBlockX, cameraBlockZ), 0, false, buildFocus),
                PredictionWorkOrder.orderingDistance(b, layout,
                        cameraBlockX, cameraBlockZ, buildFocus), b);
    }

    boolean publishTile(PredictionTile tile,
                                PredictionMemoryBudget.Reservation reservation,
                                long revision, long captureEpoch, boolean surface, boolean refreshAncestors,
                                boolean stored, PredictionRelief error) {
        // Don't start snow projection with revoked inputs. Recheck under lock at commit.
        if (captureHandoff.blocked(tile.key())) return false;
        tile.data().surfacePending = PredictionSurfaceRefinement.pending(tile);
        if (error != null && dimension.equals(net.minecraft.world.level.Level.OVERWORLD)
                && PredictionVisualQuality.supported(sampler))
            tile.data().visualEvidence = error;
        PredictionTile prior;
        var original = tile.data().voxyTile;
        for (;;) {
            PredictionTile observed;
            synchronized (this) { observed = ready.get(tile.key()); }
            // Immutable comparisons must not occupy the planner/publication monitor.
            var canonical = original.reuseContent(observed == null ? null : observed.data().voxyTile);
            boolean sameTerrain = observed != null && tile.cellAxis() == observed.cellAxis()
                    && tile.spacingBlocks() == observed.spacingBlocks()
                    && canonical.columns() == observed.data().voxyTile.columns()
                    && java.util.Arrays.equals(tile.samples(), observed.samples())
                    && java.util.Arrays.equals(tile.heights(), observed.heights())
                    && java.util.Arrays.equals(tile.groundHeights(), observed.groundHeights());
            var display = sameTerrain && canonical == observed.data().voxyTile
                    ? observed.data().displayTerrain() : PredictionSnowCover.preview(canonical, tile.samples(), sampler,
                            () -> captureCurrent(tile.key(), captureEpoch, revision));
            synchronized (this) {
                if (tile.data().exteriorOnly && !exteriorView) return false;
                if (ready.get(tile.key()) != observed) continue;
                tile.data().snowPreview = display == canonical ? null : display;
                tile.data().voxyTile = canonical;
                if (sameTerrain) tile.data().terrainRevision = observed.terrainRevision();
                if (sameTerrain && canonical == observed.data().voxyTile
                        && java.util.Arrays.equals(tile.data().surfaceRefinement,observed.data().surfaceRefinement)
                        && tile.depthBound().equals(observed.depthBound()))
                    tile.data().cacheContentIdentity = observed.data().cacheContentIdentity;
                if (!publishTileLocked(tile,reservation,revision,captureEpoch,surface,refreshAncestors,stored,error)) return false;
                prior = observed;
                break;
            }
        }
        if (!surface && prior != null && prior.data().visualControl)
            visualQuality.compare(prior,tile,visualScale(tile.key()));
        var raw = tile.data().voxyTile;
        var window = decorationRange;
        var projected = window.display(tile.data().displayTerrain());
        var canonical=voxySource.put(projected, () -> !closed && ready.get(tile.key()) == tile && decorationRange == window);
        if (canonical == null && !closed && ready.get(tile.key()) == tile) queueDecorationUpdate(tile);
        if(canonical!=null && projected == raw) synchronized(this) {
            if(!closed && ready.get(tile.key())==tile) {
                tile.data().voxyTile=canonical;
                reservation.accountResident(tile.retainedHeapBytes());
            }
        }
        return true;
    }

    /** Caller owns the manager monitor; expensive immutable-content walks and notifications run after commit. */
    private boolean publishTileLocked(PredictionTile tile,
                                     PredictionMemoryBudget.Reservation reservation,
                                     long revision, long captureEpoch, boolean surface, boolean refreshAncestors,
                                     boolean stored, PredictionRelief error) {
        if (tile.data().parentLod != null
                && !tile.data().parentLod.current(ready, dirtyTiles, captureEpochs)) {
            if (surface && !closed) requireFreshParent(tile.key());
            return false;
        }
        boolean optional = idlePending.contains(tile.key());
        if (optional && idleResidentBytes() - idleResidents.getOrDefault(tile.key(), 0L)
                + tile.retainedHeapBytes() > PredictionIdleRefinement.MAX_RESIDENT_BYTES) {
            idleRejectedBytes = idleResidentBytes();
            failedAt.put(tile.key(), System.nanoTime());
            return false;
        }
        if (captureEpoch != captureEpochs.getOrDefault(tile.key(), 0L)) captureCancelledBuilds.incrementAndGet();
        if (closed || captureHandoff.blocked(tile.key()) || revision != meshRevision.get()
                || surface && !decorationAllowed(tile.key())
                || captureEpoch != captureEpochs.getOrDefault(tile.key(), 0L)
                || !effectivelyDesired(tile.key())
                || !reservation.retain(tile.retainedHeapBytes())) {
            return false;
        }
        // A terrain refresh may retain old templates while exact placement is pending.
        var placementRange = PredictionDecorationRange.current();
        if (surface && placementRange != null && !placementRange.covers(decorationRange)
                && !placementRange.contains(tile.baseBlockX(), tile.baseBlockZ(), tile.spanBlocks())) return false;
        // Allow only a first, incomplete preview in the exact band. Recheck against live camera and resident.
        if(surface && tile.data().voxyTile.approximateDecorations() && !farRegion(tile.key())
                && (tile.data().voxyTile.surfaceComplete() || !farTemplatePreview(tile.key())))return false;
        PredictionTile current = ready.get(tile.key());
        if(tile.data().voxyTile.approximateDecorations() && current!=null
                && current.data().voxyTile.surfaceComplete() && !current.data().voxyTile.approximateDecorations())return false;
        boolean terrainChanged = current == null || current.terrainRevision() != tile.terrainRevision();
        boolean contentChanged = current == null || current.data().voxyTile != tile.data().voxyTile;
        // A material slice does not revoke an already drawable ordinary grid. Keep testing
        // the new snapshot asynchronously, including surface loss, edits and upload proofs.
        boolean preservesOrdinaryReadiness = (optional || unifiedVoxy) && current != null
                && !current.scopeOnly() && !tile.scopeOnly() && !dirtyTiles.contains(tile.key())
                && current.cellAxis() >= ordinaryTargets.getOrDefault(tile.key(), layout.cellAxis(tile.key().lod()))
                && (!surfaceDesired.contains(tile.key()) || !surfaceReady.contains(tile.key())
                    || tile.data().voxyTile.surfaceComplete() && !tile.data().voxyTile.needsDecorationRefinement());
        // A late disk/build completion cannot undo already published detail.
        if (current != null && current.spacingBlocks() < tile.spacingBlocks()) return false;
        if (current != null && current.cellAxis() >= tile.cellAxis() && !dirtyTiles.contains(tile.key())
                && !PredictionSurfaceRefinement.pending(current) && PredictionSurfaceRefinement.pending(tile)) return false;
        // Completed decoration does not complete the staged terrain grid.
        // Its boxes are carried by the terrain build while pending columns improve.
        if (current != null && !surface && surfaceReady.contains(tile.key()) && !dirtyTiles.contains(tile.key())
                && current.spacingBlocks() == tile.spacingBlocks()
                && (!tile.data().voxyTile.surfaceComplete() || !PredictionSurfaceRefinement.advances(current, tile))) return false;
        PredictionMemoryBudget.Reservation previous = residentMemory.put(tile.key(), reservation);
        if (previous != null) previous.close();
        ready.put(tile.key(), tile);
        int nearGoal = ordinaryTargets.getOrDefault(tile.key(), 0);
        if (nearGoal > 0 && tile.cellAxis() >= nearGoal && (current == null || current.cellAxis() < nearGoal)
                && nearTerrainGoals.contains(tile.key())) nearGridProgress = System.nanoTime();
        if (tile.cellAxis() == layout.cellAxis(tile.key().lod())) denseAdmission.release(tile.key());
        var residentSurface = tile.data().voxyTile;
        if (residentSurface != null && (residentSurface.approximateDecorations() || tile.spacingBlocks() <= 16
                && (!residentSurface.surfaceComplete() || residentSurface.needsDecorationRefinement())))
            refinableSurfaces.add(tile.key());
        else refinableSurfaces.remove(tile.key());
        if (surface && tile.data().voxyTile.surfaceComplete()) {
            var range = placementRange == null ? decorationRange : placementRange;
            if (range.contains(tile.baseBlockX(), tile.baseBlockZ(), tile.spanBlocks())) partialSurfaceRanges.remove(tile.key());
            else partialSurfaceRanges.put(tile.key(), range);
        } else if (!tile.data().voxyTile.surfaceComplete()) partialSurfaceRanges.remove(tile.key());
        discardReclaim(tile.key());
        coverageSpatial.put(tile.key(), tile.key());
        if (current == null) coverageSpatialSize++;
        if (optional || idleResidents.containsKey(tile.key())) idleResidents.put(tile.key(), tile.retainedHeapBytes());
        relief.put(tile.key(), error);
        if (stored) storedTiles.add(tile.key()); else storedTiles.remove(tile.key());
        if (surface) {
            if(tile.data().voxyTile.surfaceComplete() && !tile.data().voxyTile.needsDecorationRefinement()) surfaceReady.add(tile.key());
            else surfaceReady.remove(tile.key());
            // Refresh only the closest cached tree representation, not every
            // horizon ancestor on every completed vegetation chunk.
            for (int lod=tile.key().lod()+1;refreshAncestors && contentChanged && lod<layout.levelCount();lod++) {
                int shift=lod-tile.key().lod();
                var ancestor=new PredictionTileKey(dimension,tile.key().tileX()>>shift,tile.key().tileZ()>>shift,lod);
                var cached=ready.get(ancestor);
                if (cached != null && cached.spacingBlocks()>2 && cached.spacingBlocks()<=8
                        && desiredKeys.contains(ancestor)) { markDerivedDirty(ancestor); break; }
            }
        } else if (tile.data().voxyTile != null && tile.data().voxyTile.surfaceComplete()
                && !tile.data().voxyTile.needsDecorationRefinement()) surfaceReady.add(tile.key());
        else surfaceReady.remove(tile.key());
        dirtyTiles.remove(tile.key());
        derivedRefresh.remove(tile.key());
        localSurfaceEdits.remove(tile.key());
        invalidatedSurfaces.remove(tile.key());
        var trace=detailTraces.get(tile.key());
        if (trace != null) {
            long now = System.nanoTime();
            trace.published(now,captureEpoch);
            if (!surface && (terrainChanged || tile.cellAxis() > current.cellAxis())) parentSince.replace(tile.key(), now);
        }
        if (current != null && !contentChanged && current.scopeOnly() == tile.scopeOnly()
                && current.data().displayTerrain() == tile.data().displayTerrain()) {
            // Publish freshness and readiness, without invalidating unchanged ancestor/child meshes.
            renderSnapshot = null;
            snapshotChanges.add(tile.key());
            invalidateLoadingWork(!preservesOrdinaryReadiness);
        } else markCoverageDirty(tile.key(), !preservesOrdinaryReadiness);
        if (terrainChanged) refreshDerivedParent(tile.key());
        publishedTileCount.increment();
        return true;
    }

    /** Child publication invalidates only its direct source-derived parent. Old geometry stays drawable. */
    private void refreshDerivedParent(PredictionTileKey child) {
        if (child.lod() + 1 >= layout.levelCount()) return;
        var key = new PredictionTileKey(dimension, child.tileX() >> 1, child.tileZ() >> 1, child.lod() + 1);
        var parent = ready.get(key);
        if (parent == null || !desiredKeys.contains(key) || surfaceDesired.contains(key) || dirtyTiles.contains(key)) return;
        var proof = parent.data().parentLod;
        if (proof != null && proof.current(ready, dirtyTiles, captureEpochs)) return;
        if (proof == null && voxyDetail(key) && coveredByChildren(key)) return;
        if (PredictionParentLod.capture(key, parent.cellAxis(), layout, ready, dirtyTiles, captureEpochs) == null) return;
        advanceCaptureEpoch(key);
        markDerivedDirty(key);
        failedAt.remove(key);
        markCoverageDirty(key, false);
    }

    synchronized PredictionParentLod.Input parentInput(PredictionTileKey key, int axis, VssLodLayout buildLayout) {
        return PredictionParentLod.capture(key, axis, buildLayout, ready, dirtyTiles, captureEpochs);
    }

    private synchronized void removeTile(PredictionTileKey key) {
        discardReclaim(key);
        if (ready.remove(key) != null) {
            coverageSpatial.remove(key); coverageSpatialSize--;
            markCoverageDirty(key);
        }
        releaseTileResources(key);
    }

    // Only capture scalar identities for asynchronous completion, never the worker's grid.
    void persistTerrain(PredictionDiskCache.Lease lease, PredictionTile completed,
                        ClientColumnSample[] samples, long revision, long captureEpoch) {
        var key = completed.key();
        long tileRevision = completed.revision();
        diskCache.writeTerrainLater(lease, new PredictionDiskCache.TerrainData(
                samples, Long.MIN_VALUE, null, null, null)).thenAccept(written -> {
            if (written) terrainStored(key, tileRevision, revision, captureEpoch);
        });
    }

    private synchronized void terrainStored(PredictionTileKey key, long tileRevision, long revision, long captureEpoch) {
        PredictionTile tile = ready.get(key);
        if (!closed && revision == meshRevision.get() && captureEpoch == captureEpochs.getOrDefault(key, 0L)
                && tile != null && tile.revision() == tileRevision && !dirtyTiles.contains(key)) storedTiles.add(key);
    }

    void persistVoxels(PredictionTile tile, long revision, long captureEpoch,
                                            int settings, byte[] identity) {
        if (diskCache == null || tile.data().transientTerrain() || tile.data().exteriorOnly) return;
        var window = decorationRange;
        PredictionDiskCache.Lease lease;
        synchronized(this) {
            if (diskCache == null || closed || revision != meshRevision.get()
                    || captureEpoch != captureEpochs.getOrDefault(tile.key(),0L)
                    || ready.get(tile.key()) != tile || dirtyTiles.contains(tile.key())) return;
            lease=diskCache.lease(PredictionDiskCache.Key.voxels(tile.key().tileX(),tile.key().tileZ(),tile.key().lod()));
        }
        try (lease) {
            var saved = PredictionVoxelCache.persistable(tile, window);
            diskCache.writeVoxelsLater(lease,saved,settings,identity,()->!closed && revision==meshRevision.get()
                    && captureEpoch==captureEpochs.getOrDefault(tile.key(),0L)
                    && ready.get(tile.key())==tile && !dirtyTiles.contains(tile.key())).thenAccept(written -> {
                if (written) terrainStored(tile.key(),tile.revision(),revision,captureEpoch);
            });
        }
    }

    private void releaseTileResources(PredictionTileKey key) {
        denseAdmission.release(key);
        refinableSurfaces.remove(key);
        surfaceHandoffs.remove(key);
        partialSurfaceRanges.remove(key);
        surfaceCacheAttempts.remove(key);
        localSurfaceEdits.remove(key);
        invalidatedSurfaces.remove(key);
        idleResidents.remove(key);
        relief.remove(key);
        storedTiles.remove(key);
        surfaceReady.remove(key);
        PredictionMemoryBudget.Reservation reservation = residentMemory.remove(key);
        voxySource.removeLater(key, () -> !closed && !ready.containsKey(key),
                () -> { if (reservation != null) reservation.close(); });
    }

    /** Explicit radius reductions must not wait for movement grace or a disk copy. */
    private synchronized void retireAfterDistanceReduction(double cameraX, double cameraZ) {
        java.util.function.Predicate<PredictionTileKey> retire = key -> PredictionTileResidencyPolicy.retireAfterDistanceReduction(
                key, desiredKeys, layout, cameraX, cameraZ);
        // Also cancels running builders at their next desired/publication check.
        // Keep disk entries: increasing the radius can restore them later.
        desiredGrace.keySet().removeIf(retire);
        fallbackKeys.removeIf(retire);
        boolean changed = false;
        for (var key : List.copyOf(ready.keySet())) if (retire.test(key)) {
            ready.remove(key);
            snapshotChanges.add(key);
            releaseTileResources(key);
            changed = true;
        }
        if (changed) {
            // One ownership invalidation for the batch, avoiding a descendant
            // scan per removed tile when a very large horizon is reduced.
            renderSnapshot = null;
            coverageEpochs.replaceAll((key, epoch) -> epoch + 1);
            for (var key : ready.keySet()) coverageEpochs.putIfAbsent(key, 1L);
            snapshotChanges.addAll(coverageEpochs.keySet());
            coverageHot.addAll(ready.keySet());
        }
        dirtyTiles.removeIf(retire);
        derivedRefresh.retainAll(dirtyTiles);
        deferredUntil.keySet().removeIf(retire);
        failedAt.keySet().removeIf(retire);
    }

    public VssLodLayout layout() {
        return layout;
    }

    /** Cache context is replaced once, in place, when generation is ready. */
    public ClientTerrainSampler sampler() {
        return sampler;
    }

    boolean generationReady() { return generationReady; }
    PredictionDiskCache diskCache() { return diskCache; }

    /** Profile worker: validate identity before preparing the full decoration context. */
    boolean acceptsGeneration(ClientTerrainSampler replacement) {
        var current = sampler;
        return !closed && !generationReady && current.profile().equals(replacement.profile())
                && java.util.Objects.equals(current.predictionCacheNamespace(), replacement.predictionCacheNamespace())
                && current.cacheBiomes().equals(replacement.cacheBiomes())
                && java.util.Arrays.equals(voxelContentIdentity(), PredictionVoxelCache.identity(replacement));
    }

    /** Client thread: resident voxels, source, cache leases and coverage stay owned by this manager. */
    synchronized boolean enableGeneration(ClientTerrainSampler replacement, PredictionVegetation preparedVegetation) {
        if (closed || generationReady) return false;
        var previous = sampler;
        synchronized (surfaceContextLock) {
            gpuPreviews.clear();
            sampler = replacement;
            farDecorations = null;
            vegetation = preparedVegetation;
            surfaceContextSettings = surfaceSettings;
            generationReady = true;
        }
        previous.close();
        planning.invalidate();
        cacheMissUntil.clear();
        surfaceCacheAttempts.clear();
        selectionTicks = 0;
        scheduleAgain = true;
        queueCaptureDrain();
        return true;
    }

    PredictionVegetation vegetationForBuild(int settings) {
        synchronized (surfaceContextLock) {
        if (!VSSClientConfig.CONFIG.predictionDecorations) throw new PredictionDemandChanged("decoration-disabled");
        if (vegetation == null || surfaceContextSettings != settings) {
            vegetation = new PredictionVegetation(sampler, diskCache, true);
            if (surfaceContextSettings != settings) farDecorations = null;
            surfaceContextSettings = settings;
        }
        return vegetation;
        }
    }

    private boolean decorationsAvailable() {
        var current = vegetation;
        return VSSClientConfig.CONFIG.predictionDecorations && (current == null || current.available());
    }

    boolean decorationAllowed(PredictionTileKey key) {
        if (previewOnly(key)) return false;
        if (!VSSClientConfig.CONFIG.predictionDecorations || key.lod() < 0 || key.lod() >= layout.levelCount()) return false;
        int span = layout.tileBlocks(key.lod());
        return decorationRange.allows(key.tileX() * span, key.tileZ() * span, span);
    }

    private void ensureCoverageIndex() {
        if (coverageSpatialSize != ready.size()) {
            coverageSpatial.clear(); ready.keySet().forEach(k -> coverageSpatial.put(k, k));
            coverageSpatialSize = ready.size();
        }
    }

    /** Visibility changes reuse resident terrain and cached placement; no terrain invalidation is needed. */
    private void refreshDecorations(double x, double z) {
        var next = PredictionDecorationRange.at(x, z);
        var previous = decorationRange;
        if (next.equals(previous)) return;
        decorationRange = next;
        boolean settingsChanged = next.enabled() != previous.enabled() || next.radius() != previous.radius();
        if (settingsChanged) { planning.invalidate(); selectionTicks = 0; scheduleAgain = true; }
        ensureCoverageIndex();
        coverageSpatial.changedRange(previous,next,key -> {
            var tile=ready.get(key);
            if (tile==null) return;
            var raw = tile.data().voxyTile;
            if (raw == null) return;
            var coverage = partialSurfaceRanges.get(tile.key());
            if (coverage != null && next.allows(raw.baseX(), raw.baseZ(), raw.span()) && !coverage.covers(next)
                    && !coverage.contains(raw.baseX(), raw.baseZ(), raw.span()))
                surfaceReady.remove(tile.key());
            queueDecorationUpdate(tile);
        });
        for (var pool : List.of(executor, cacheExecutor))
            for (var runnable : pool.getQueue().toArray(Runnable[]::new))
                if (runnable instanceof PredictionTask task && task.surface && task.key != null
                        && !decorationAllowed(task.key) && pool.getQueue().remove(task)) {
                    cancelQueued(task);
                }
        if (settingsChanged) {
            visibleSurfaceWork.removeIf(key -> !decorationAllowed(key));
            canopyWork.removeIf(key -> !decorationAllowed(key));
        }
    }

    private void queueDecorationUpdate(PredictionTile tile) {
        decorationUpdates.submit(tile.key(), () -> {
            if (closed || ready.get(tile.key()) != tile) return;
            var window = decorationRange;
            var projected = window.display(tile.data().displayTerrain());
            if (voxySource.put(projected, () -> !closed && ready.get(tile.key()) == tile && decorationRange == window) == null
                    && !closed && ready.get(tile.key()) == tile) queueDecorationUpdate(tile);
        });
    }

    void refreshWorkerAllocation() {
        int workers = Math.min(memoryBudget.buildLimit(),
                PredictionMemoryBudget.workerCount(Runtime.getRuntime().availableProcessors()));
        resizeWorkerPool(executor, workers);
        resizeWorkerPool(cacheExecutor, PredictionCoreAffinity.capWorkers(
                Runtime.getRuntime().availableProcessors() >= 8 ? 4 : 2));
    }

    private static void resizeWorkerPool(ThreadPoolExecutor pool, int workers) {
        if (pool.getCorePoolSize() == workers) return;
        // Raising maximum first and lowering core first keeps both transitions valid.
        if (workers > pool.getMaximumPoolSize()) pool.setMaximumPoolSize(workers);
        pool.setCorePoolSize(workers);
        if (workers < pool.getMaximumPoolSize()) pool.setMaximumPoolSize(workers);
    }

    void tickCityHints(int chunkX, int chunkZ) {
        if (VSSClientConfig.CONFIG.predictionDecorations) cityHints.tick(chunkX, chunkZ);
    }

    synchronized void acceptCityHints(dev.xantha.vss.networking.payloads.LostCityHintsS2CPayload response) {
        boolean known = cityHints.regionKnown(response.regionX(), response.regionZ());
        boolean changed = cityHints.accept(response);
        // The first confirmed empty region can remove buildings restored from disk.
        if (!changed && (known || !response.active()
                || !cityHints.regionKnown(response.regionX(), response.regionZ()))) return;
        int minX = response.regionX() * 128 - 16, minZ = response.regionZ() * 128 - 16;
        int maxX = minX + 159, maxZ = minZ + 159;
        Set<PredictionTileKey> affected = new java.util.HashSet<>(ready.keySet());
        affected.addAll(pending);
        for (PredictionTileKey key : affected) {
            int span = layout.tileBlocks(key.lod());
            PredictionTile tile = ready.get(key);
            if (span / Math.max(1, tile == null ? layout.cellAxis(key.lod()) : tile.cellAxis()) > 16) continue;
            long x = (long) key.tileX() * span, z = (long) key.tileZ() * span;
            if (x > maxX || z > maxZ || x + span - 1 < minX || z + span - 1 < minZ) continue;
            cacheMissUntil.remove(key);
            advanceCaptureEpoch(key);
            markDirty(key);
            localSurfaceEdits.remove(key);
            invalidatedSurfaces.add(key);
            surfaceReady.remove(key);
            failedAt.remove(key);
        }
        if (!affected.isEmpty()) invalidateLoadingWork();
    }

    int surfaceSettings() {
        return 3 | PredictionVoxelCache.SURFACE_PREVIEW_VERSION
                | PredictionVegetation.runtimeSettings(dimension.location());
    }

    private VssLodLayout createLayout() {
        int distance = Math.max(VSSClientConfig.MIN_PREDICTION_DISTANCE_BLOCKS,
                Math.min(VSSClientConfig.MAX_PREDICTION_DISTANCE_BLOCKS,
                        VSSClientConfig.CONFIG.predictionDistanceBlocks));
        var detail = PredictionDetail.fromName(VSSClientConfig.CONFIG.predictionDetail);
        return VssLodLayout.of(distance, detail, true, VSSClientConfig.CONFIG.rememberTerrain);
    }

    private static PredictionDiskCache openDiskCache(ClientTerrainSampler sampler) {
        var storage = PredictionCacheStorage.current();
        return storage == null ? null : storage.open(sampler);
    }

    /**
     * Returns the ready tile that should own this chunk for the requested LOD.
     *
     * <p>The planner and the worker queue are asynchronous, so a finer child
     * can become ready before the requested LOD, and a coarser parent can be
     * the only available fallback.  Resolving the complete LOD chain keeps
     * those transient states drawable instead of leaving a hole between two
     * ready tiles.</p>
     */
    public PredictionTile coveringTile(int chunkX, int chunkZ, int desiredLod) {
        if (desiredLod < 0) {
            return null;
        }
        return renderSnapshot().coveringTile(chunkX, chunkZ, desiredLod);
    }

    /**
     * Selects the finest nominal tile key for a chunk. The set-based form keeps
     * the selection contract independent of worker-thread tile contents and
     * makes it possible to test without constructing GPU mesh data.
     */
    static PredictionTileKey findCoveringKey(Set<PredictionTileKey> readyKeys,
                                              ResourceKey<Level> dimension,
                                              VssLodLayout layout,
                                              int chunkX, int chunkZ,
                                              int desiredLod) {
        if (readyKeys == null || dimension == null || layout == null || desiredLod < 0) {
            return null;
        }
        // Finest-data lookup for CPU consumers; rendering uses coveringTileAtDetail.
        for (int lod = 0; lod < layout.levelCount(); lod++) {
            PredictionTileKey key = keyFor(dimension, layout, chunkX, chunkZ, lod);
            if (readyKeys.contains(key)) {
                return key;
            }
        }
        return null;
    }

    private static PredictionTileKey keyFor(ResourceKey<Level> dimension,
                                             VssLodLayout layout,
                                             int chunkX, int chunkZ, int lod) {
        int span = layout.tileBlocks(lod) / 16;
        return new PredictionTileKey(dimension, Math.floorDiv(chunkX, span),
                Math.floorDiv(chunkZ, span), lod);
    }

    public PredictionTile parentTile(PredictionTile tile) {
        if (tile == null || tile.key().lod() >= layout.levelCount() - 1) {
            return null;
        }
        int parentLod = tile.key().lod() + 1;
        int span = layout.tileBlocks(parentLod) / 16;
        PredictionTileKey parentKey = new PredictionTileKey(dimension,
                Math.floorDiv(tile.baseBlockX() >> 4, span),
                Math.floorDiv(tile.baseBlockZ() >> 4, span), parentLod);
        return ready.get(parentKey);
    }

    public boolean isAuthoritative(int chunkX, int chunkZ) {
        return authoritativeCells.contains(pack(chunkX, chunkZ));
    }

    /**
     * Planning ownership is stricter than network ownership. Keep a
     * prediction tile until the exact column has settled. Local storage
     * discoveries count even without a network delivery in this session.
     */
    boolean isRenderAuthoritative(int chunkX, int chunkZ) {
        long key = pack(chunkX, chunkZ);
        return editedCells.contains(key)
                || ClientPredictionState.hasSettledExactCoverage(dimension, chunkX, chunkZ);
    }

    void acceptExactColumn(int chunkX, int chunkZ) {
        authoritativeCells.add(pack(chunkX, chunkZ));
    }

    /**
     * Withdraws the ingest claim for a chunk when Voxy reports the data is
     * genuinely gone.  Returns true when the claim actually flipped, so the
     * caller bumps the exact-coverage revision exactly once.
     */
    public boolean revokeAuthoritative(int chunkX, int chunkZ) {
        long packed = pack(chunkX, chunkZ);
        Long key = null;
        // A coverage sweep mostly sees missing columns. Each empty-set read
        // can linearize its no-op removal without allocating a boxed key.
        if (!editedCells.isEmpty()) {
            key = packed;
            editedCells.remove(key);
            pendingExclusions.remove(key);
        }
        if (authoritativeCells.isEmpty()) return false;
        return authoritativeCells.remove(key == null ? Long.valueOf(packed) : key);
    }

    public synchronized void invalidate(int chunkX, int chunkZ) {
        invalidateColumns(it.unimi.dsi.fastutil.longs.LongSets.singleton(pack(chunkX, chunkZ)));
    }

    /** A network dirty packet is one snapshot; overlapping tiles advance once. */
    public synchronized void invalidate(long[] packedPositions) {
        if (packedPositions == null || packedPositions.length == 0) return;
        invalidateColumns(new it.unimi.dsi.fastutil.longs.LongOpenHashSet(packedPositions));
    }

    /** A dirty notice withdraws obsolete inputs; rebuilding waits for their replacement. */
    public synchronized void awaitExactColumns(long[] positions, long[] timestamps) {
        if (closed || positions == null) return;
        var changed = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        for (int i = 0; i < positions.length; i++) {
            long column = positions[i];
            long timestamp = timestamps != null && i < timestamps.length ? timestamps[i] : 0L;
            if (captureHandoff.await(column, timestamp, captureDependencies(
                    it.unimi.dsi.fastutil.longs.LongSets.singleton(column)))) changed.add(column);
        }
        withdrawCaptures(changed);
        // Revoke disk leases and in-flight builders, while keeping resident terrain and plants drawable.
        if (diskCache != null && !changed.isEmpty()) diskCache.invalidateChunks(changed);
        for (PredictionTileKey key : captureDependencies(changed)) {
            suspendedSamples.discard(key);
            if (!ready.containsKey(key) && !pending.contains(key)) continue;
            advanceCaptureEpoch(key);
            storedTiles.remove(key);
            detailEvent(key, "capture-wait");
        }
    }

    /** The request owner retires out-of-range refreshes; do not leave orphan build barriers. */
    public synchronized void retireExactColumns(long[] columns) {
        if (closed) return;
        boolean changed = false;
        var abandoned = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        for (long column : columns) {
            if (!captureHandoff.retired(column)) continue;
            changed = true;
            // A queued replacement still owns its commit. Otherwise apply the edit
            // mask once and release the bookkeeping even if we never return here.
            if (latestCaptures.containsKey(column)) continue;
            boolean placement = pendingExclusions.remove(column);
            if (supersededCaptures.remove(column) || placement) abandoned.add(column);
        }
        if (!abandoned.isEmpty()) capturedTerrainChanged(abandoned, true);
        if (changed) { invalidateLoadingWork(false); refillGeneration = true; }
    }

    private void invalidateColumns(it.unimi.dsi.fastutil.longs.LongSet columns) {
        if (closed) return;
        withdrawCaptures(columns);
        capturedTerrainChanged(columns, true);
        pendingExclusions.removeAll(columns);
        supersededCaptures.removeAll(columns);
    }

    private void withdrawCaptures(it.unimi.dsi.fastutil.longs.LongSet columns) {
        for (long columnKey : columns) {
            captureVersions.computeIfPresent(columnKey, (key, version) -> version + 1);
            VoxelColumnData withdrawn = latestCaptures.remove(columnKey);
            if (withdrawn != null) pendingCaptureBytes -= captureBytes(withdrawn);
            captureRetryAfter.remove(columnKey);
            if (!activeCaptures.contains(columnKey)) {
                pendingCaptures.remove(columnKey); captureVersions.remove(columnKey); captureEdits.remove(columnKey);
            }
            authoritativeCells.add(columnKey);
            if (editedCells.add(columnKey)) pendingExclusions.add(columnKey);
            // Keep the last real snapshot while the next version is in transit.
            sampleCache.removePredictedChunk((int) (columnKey >> 32), (int) columnKey);
        }
    }

    public int readyCount() {
        return ready.size();
    }

    /** Reject voxel content built with outdated generation inputs, such as block tags. */
    synchronized void invalidateContent() {
        meshRevision.incrementAndGet();
        suspendedSamples.clear();
        denseAdmission.clear();
        gridWaits.clear();
        synchronized (surfaceContextLock) {
            vegetation = null;
            farDecorations = null;
        }
        for (PredictionTileKey key : List.copyOf(ready.keySet())) removeTile(key);
        failedAt.clear();
        deferredUntil.clear();
        selectionTicks = 0;
        // Existing tasks retain their pending claims until finally runs, and
        // their old revision prevents publishing voxels from outdated inputs.
    }

    public int pendingCount() {
        return pending.size();
    }
    boolean completionPending() { return dispatch.busy(); }

    public long readyVoxelBytes() {
        long bytes = 0;
        for (PredictionTile tile : ready.values()) bytes += tile.data().voxyTile.bytes();
        return bytes;
    }

    public long builtTileCount() {
        return metrics.builtTiles.get();
    }

    public String surfaceDiagnostics() {
        long ordinaryRemaining = ordinaryTargets.entrySet().stream().filter(entry -> {
            PredictionTile tile = ready.get(entry.getKey());
            return tile == null || tile.cellAxis() < entry.getValue();
        }).count();
        return "detailDriver=" + (unifiedVoxy ? "voxy" : "vss") + ",radius=" + surfaceRadius + ",eligible=" + surfaceDesired.size() + ",ready=" + surfaceReady.size()
                + ",voxyOwnedTiles=" + voxyOwnedTiles.size()
                + ",groundReady=" + surfaceDesired.stream().filter(this::surfaceBuildReady).count()
                + ",terrainFull=" + ready.values().stream().filter(tile -> tile.cellAxis() == VssLodLayout.TILE_QUADS).count()
                + ",terrainPreview=" + ready.values().stream().filter(tile -> tile.cellAxis() < VssLodLayout.TILE_QUADS).count()
                + ",transitionPending=" + transitionTargets.size()
                + ",terrainRemaining=" + desiredKeys.stream().filter(this::terrainBuildNeeded).count()
                + ",ordinaryTargets=" + ordinaryTargets.size() + ",ordinaryRemaining=" + ordinaryRemaining
                + ",sampleStorage={references=" + ready.values().stream().mapToLong(t -> t.samples().length).sum()
                + ",objects=" + ready.values().stream().mapToLong(t -> t.data().retainedSampleObjects < 0
                        ? t.samples().length : t.data().retainedSampleObjects).sum() + "}"
                + ",viewScheduling={refreshes=" + metrics.viewRefreshes.sum()
                + ",planJobs=" + planning.plan.jobs() + ",planCommits=" + planning.plan.commits() + ",planDiscards=" + planning.plan.discards()
                + ",scheduleJobs=" + planning.schedule.jobs() + ",scheduleCommits=" + planning.schedule.commits() + ",admissionChecks=" + admissionChecks
                + ",planPrepareMs=" + planning.plan.preparationNanos() / 1_000_000
                + ",schedulePrepareMs=" + planning.schedule.preparationNanos() / 1_000_000
                + ",queuedRefreshChecks=" + queuedRefreshChecks + ",retirementChecks=" + retirementChecks
                + ",demandJobs=" + planning.view.jobs() + ",demandCommits=" + planning.view.commits() + ",demandDiscards=" + planning.view.discards()
                + ",cacheScanSlices=" + cacheScanSlices
                + ",foregroundDebt=" + foregroundWorkPending + ",deferredAdmissions=" + metrics.viewDeferredAdmissions.sum()
                + ",supersededBuilds=" + metrics.supersededBuilds.sum()
                + ",visibilityRecords=" + visibilityFeedback.proofs().size()
                + ",visibleCpuMs=" + metrics.visibleCpuNanos.sum() / 1_000_000
                + ",backgroundCpuMs=" + metrics.backgroundCpuNanos.sum() / 1_000_000
                + ",visibleQueue={" + metrics.visibleQueueTimings.diagnostics() + "}"
                + ",backgroundQueue={" + metrics.backgroundQueueTimings.diagnostics() + "}"
                + ",viewReadyMs=" + (viewCompletionRecorded ? lastViewReadyNanos / 1_000_000 : -1)
                + ",viewWaitingMs=" + (!viewCompletionRecorded && viewStartedNanos != 0
                        ? Math.max(0, System.nanoTime() - viewStartedNanos) / 1_000_000 : 0)
                + ",loading=" + loadingProgress.view() + "}"
                + ",foregroundPending=" + pending.stream().filter(key -> !backgroundWork(key)).count()
                + ",cacheRestorePending=" + cachePending.stream().filter(pending::contains).count()
                + ",backgroundSlots=" + backgroundPending.stream().filter(pending::contains).count()
                + ",refinementSlots=" + refinementPending.stream().filter(pending::contains).count()
                + ",refinementLimit=" + refinementLimit()
                + ",backgroundLimit=" + backgroundLimit()
                + ",idle={state=" + idleState + ",targets=" + idleTargets.size()
                + ",remaining=" + idleTargets.entrySet().stream().filter(e -> {
                    var tile = ready.get(e.getKey()); return tile == null || tile.cellAxis() < e.getValue();
                }).count()
                + ",pending=" + idlePending.stream().filter(pending::contains).count()
                + ",residentMiB=" + idleResidentBytes() / PredictionMemoryBudget.MIB + ",limitMiB=64}"
                + ",mediumSinceSurface=" + mediumSinceSurface.get()
                + ",nearPreloadChunks=" + nearPreload.radius()
                + ",mediumCoveragePending=" + mediumCoveragePending
                + ",mediumCoverageLevelBias=" + mediumCoverageLevelBias
                + ",mediumCoverageRemaining=" + mediumCoverage.frontier().stream().filter(key -> {
                    PredictionTile tile = ready.get(key);
                    return tile == null || tile.cellAxis() < mediumAxis(key);
                }).count()
                + "," + memoryBudget.diagnostics()
                + "," + memoryBudget.costDiagnostics()
                + ",cpuCache={coldBytes=" + coldCacheBytes + ",highBytes=" + cpuCachePolicy.highBytes
                + ",lowBytes=" + cpuCachePolicy.lowBytes + ",evictions=" + coldCacheEvictions
                + ",releasedBytes=" + coldCacheReleasedBytes + "}"
                + ",residency={ready=" + ready.size()
                + ",desired=" + desiredKeys.size()
                + ",fine=" + ready.values().stream().filter(tile -> tile.key().lod() <= 1).count()
                + ",coarse=" + ready.values().stream().filter(tile -> tile.key().lod() >= Math.max(0, layout.levelCount() - 2)).count()
                + ",fallbackPending=" + fallbackKeys.size()
                + ",retiredOutOfRange=" + retiredOutOfRange.get()
                + ",retainedForFallback=" + retainedForFallback.get()
                + ",fallbackParentsQueued=" + fallbackParentsQueued.get() + "}"
                + "," + capturedTerrain.diagnostics()
                + "," + captureHandoff.diagnostics()
                + ",captureQueue=" + pendingCaptures.size() + ",captureQueueBytes=" + pendingCaptureBytes
                + ",captureCancelledBuilds=" + captureCancelledBuilds.get()
                + ",captureRefreshDeferrals=" + metrics.captureRefreshDeferrals.sum()
                + ",ignoredCaptureInvalidations=" + ignoredCaptureInvalidations.get()
                + ",contentionDeferrals=" + metrics.contentionDeferrals.get()
                + ",deferred=" + deferredUntil.size()
                + ",active=" + activeSurfaceBuilds.get() + "," + (vegetation == null ? "vegetation=uninitialized" : vegetation.diagnostics())
                + "," + (farDecorations==null ? "farDecoration=uninitialized" : farDecorations.diagnostics())
                + ",detailActive=" + activeDetailBuilds.get() + ",previewWorkPending=" + previewWorkPending
                + ",surfacePreviewWorkPending=" + surfacePreviewWorkPending
                + ",framePace={" + PredictionFramePace.diagnostics() + "}"
                + ",cpuBudget={" + cpuBudget.diagnostics() + "}"
                + ",biomeCache={" + sampler.decorationContext().biomeCacheDiagnostics() + "}"
                + ",densityCompiler={" + sampler.decorationContext().densityCompilerDiagnostics() + "}"
                + ",terrainPlan={" + sampler.predictionBackendDiagnostics() + "}"
                + ",climateCompiler={" + sampler.decorationContext().climateCompilerDiagnostics() + "}"
                + ",wallEvidence={mode=capturedOnly}"
                + metrics.diagnostics(cacheExecutor)
                + "," + (diskCache == null ? "disk=disabled" : diskCache.diagnostics())
                + (sampler instanceof RustTerrainSampler rust ? ","+rust.diagnostics() : "");
    }

    public long failedTileCount() {
        return metrics.failedTiles.get();
    }

    /** Current coverage epoch of a tile key (0 = never invalidated). */
    public long coverageFamilyEpoch(PredictionTileKey key) {
        Long epoch = coverageEpochs.get(key);
        return epoch == null ? 0L : epoch;
    }

    /**
     * Marks a residency change: bumps the epochs of every quadtree
     * ancestor (their masks lose or regain the tile's cells) and queues
     * the tile itself for same-frame priority resolution so the handover
     * swaps atomically instead of leaving holes or overlap for several
     * frames.
     */
    public synchronized void markCoverageDirty(PredictionTileKey key) {
        markCoverageDirty(key, true);
    }

    private synchronized void markCoverageDirty(PredictionTileKey key, boolean resetReadiness) {
        renderSnapshot = null;
        snapshotChanges.add(key);
        invalidateLoadingWork(resetReadiness);
        VssLodLayout tileLayout = layout;
        if (tileLayout != null && key.lod() + 1 < tileLayout.levelCount()) {
            int span = tileLayout.tileBlocks(key.lod()) / 16;
            for (int lod = key.lod() + 1; lod < tileLayout.levelCount(); lod++) {
                int ancestorSpan = tileLayout.tileBlocks(lod) / 16;
                PredictionTileKey ancestor = new PredictionTileKey(key.dimension(),
                        Math.floorDiv(key.tileX() * span, ancestorSpan),
                        Math.floorDiv(key.tileZ() * span, ancestorSpan), lod);
                coverageEpochs.merge(ancestor, 1L, Long::sum);
                snapshotChanges.add(ancestor);
                coverageHot.add(ancestor);
            }
        }
        coverageEpochs.merge(key, 1L, Long::sum);
        coverageHot.add(key);
        // A late parent can replace a finer fallback too, so its resident
        // descendants must release the same region on the next resolve.
        // Restore the index if a headless fixture/legacy caller populated ready
        // directly. Normal publication/removal maintains it incrementally.
        ensureCoverageIndex();
        long span = 64L << key.lod(), x = key.tileX() * span, z = key.tileZ() * span;
        coverageSpatial.intersect(x, z, x + span, z + span, descendant -> {
            if (descendant.lod() >= key.lod()) return;
            int levels = key.lod() - descendant.lod();
            if ((descendant.tileX() >> levels) == key.tileX()
                    && (descendant.tileZ() >> levels) == key.tileZ()) {
                coverageEpochs.merge(descendant, 1L, Long::sum);
                snapshotChanges.add(descendant);
                coverageHot.add(descendant);
            }
        });
    }

    /** Drains the hot set for priority resolution; renderer thread only. */
    public Set<PredictionTileKey> drainCoverageHot() {
        if (coverageHot.isEmpty()) {
            return Set.of();
        }
        Set<PredictionTileKey> drained = new HashSet<>(coverageHot);
        coverageHot.clear();
        return drained;
    }

    public int sampleCacheSize() {
        // Disk entries are mirrored into the bounded memory cache on first
        // use; counting both would report every sample twice.
        return sampleCache.size();
    }

    public int persistentSampleCount() {
        return sampleStore == null ? 0 : sampleStore.size();
    }

    /** Complete server/local snapshots share one bounded, serialized lane on the existing workers. */
    public synchronized boolean captureExactColumn(int chunkX, int chunkZ, VoxelColumnData data) {
        if (closed || data == null || !data.completesRequest() || !data.authoritative()) return false;
        long captureKey = pack(chunkX, chunkZ);
        if (!captureHandoff.accepts(captureKey, data.columnTimestamp())) return false;
        if (!pendingCaptures.contains(captureKey) && pendingCaptures.size() >= MAX_PENDING_CAPTURES) return false;
        long size = captureBytes(data);
        VoxelColumnData old = latestCaptures.get(captureKey);
        long replacementBytes = pendingCaptureBytes + size - (old == null ? 0 : captureBytes(old));
        if (replacementBytes > MAX_PENDING_CAPTURE_BYTES) return false;
        pendingCaptureBytes = replacementBytes;
        pendingCaptures.add(captureKey);
        latestCaptures.put(captureKey, data);
        if (captureHandoff.awaiting(captureKey)) captureEdits.add(captureKey);
        captureRetryAfter.remove(captureKey);
        captureVersions.merge(captureKey, 1L, Long::sum);
        queueCaptureDrain();
        return true;
    }

    synchronized boolean captureLocalColumn(int chunkX, int chunkZ, VoxelColumnData data, boolean edited) {
        // Local snapshots have a different clock and cannot settle a server version watermark.
        if (captureHandoff.awaiting(pack(chunkX, chunkZ))) return false;
        if (!captureExactColumn(chunkX, chunkZ, data)) return false;
        if (edited) captureEdits.add(pack(chunkX, chunkZ));
        return true;
    }

    public synchronized boolean requiresExactCapture(int chunkX, int chunkZ) {
        return captureHandoff.awaiting(pack(chunkX, chunkZ));
    }

    private static long captureBytes(VoxelColumnData data) {
        long size = 256;
        for (var section : data.sections()) if (section != null && section.section() != null)
            size += 8192L + section.section().getStates().getSerializedSize() + section.section().getBiomes().getSerializedSize();
        return size;
    }

    private synchronized void queueCaptureDrain() {
        if (closed || !generationReady || captureDrainQueued || latestCaptures.isEmpty()) return;
        long now = System.nanoTime();
        if (latestCaptures.keySet().stream().noneMatch(key -> now >= captureRetryAfter.getOrDefault(key, 0L))) return;
        captureDrainQueued = true;
        try { executor.execute(new PredictionTask(Integer.MIN_VALUE, Long.MAX_VALUE, this::drainCaptures)); }
        catch (RejectedExecutionException ignored) { captureDrainQueued = false; }
    }

    /** A column between its extraction and its publication. */
    private record ExtractedCapture(long key, long version, VoxelColumnData data, ClientColumnSample[] samples) { }

    private void drainCaptures() {
        var cpu = cpuBudget.tryAcquire(true);
        var reservation = memoryBudget.tryReserve(2L * PredictionMemoryBudget.MIB);
        try {
            if (cpu == null || reservation == null) return;
            // The first steps extract one column each, one commit then stores them all, and the remaining steps publish
            // them. After the extraction the worker mostly waits for the disk, so it gives its CPU seat back.
            var extracted = new ArrayList<ExtractedCapture>(CAPTURES_PER_COMMIT);
            var batch = new ArrayList<PredictionCapturedTerrain.Column>(CAPTURES_PER_COMMIT);
            for (int step = 0; step < CAPTURES_PER_COMMIT + extracted.size() && !closed; step++) {
                if (step == CAPTURES_PER_COMMIT) {
                    cpu.close();
                    capturedTerrain.putAhead(batch);
                }
                ExtractedCapture stored = null;
                long captureKey, version;
                VoxelColumnData current;
                if (step < CAPTURES_PER_COMMIT) synchronized (this) {
                    long now = System.nanoTime();
                    Long next = latestCaptures.keySet().stream().filter(key -> !activeCaptures.contains(key.longValue())
                            && now >= captureRetryAfter.getOrDefault(key, 0L)).findFirst().orElse(null);
                    if (next == null) continue;
                    captureKey = next;
                    activeCaptures.add(captureKey);
                    // Retain the accepted snapshot and account for its bytes until it commits.
                    current = latestCaptures.get(captureKey);
                    version = captureVersions.getOrDefault(captureKey, 0L);
                } else {
                    stored = extracted.get(step - CAPTURES_PER_COMMIT);
                    captureKey = stored.key; version = stored.version; current = stored.data;
                }
                int chunkX = (int) (captureKey >> 32), chunkZ = (int) captureKey;
                try {
                    if (stored == null) {
                        var samples = ClientCaptureExtractor.extractAll(chunkX, chunkZ, current, sampler);
                        var column = new PredictionCapturedTerrain.Column(chunkX, chunkZ, samples);
                        var before = capturedTerrain.column(chunkX, chunkZ);
                        synchronized (this) {
                            if (closed || version != captureVersions.getOrDefault(captureKey, -1L)) continue;
                            if (!java.util.Arrays.equals(before, samples)) supersededCaptures.add(captureKey);
                        }
                        batch.add(column);
                        extracted.add(new ExtractedCapture(captureKey, version, current, samples));
                        continue;
                    }
                    var samples = stored.samples;
                    // Disk IO and mip generation never hold the monitor used by rendering/ticks.
                    boolean changed = capturedTerrain.put(chunkX, chunkZ, samples);
                    synchronized (this) {
                        // The newer replacement can match the write we just made. Carry its
                        // unpublished change forward until a current snapshot commits.
                        if (closed) return;
                        if (version != captureVersions.getOrDefault(captureKey, -1L)) {
                            if (changed) {
                                if (latestCaptures.containsKey(captureKey) || captureHandoff.awaiting(captureKey))
                                    supersededCaptures.add(captureKey);
                                else {
                                    supersededCaptures.remove(captureKey);
                                    capturedTerrainChanged(it.unimi.dsi.fastutil.longs.LongSets.singleton(captureKey), false);
                                }
                            }
                            continue;
                        }
                        changed |= supersededCaptures.remove(captureKey);
                        for (int index = 0; index < samples.length; index++) {
                            long sampleKey = pack(chunkX * 16 + (index & 15), chunkZ * 16 + (index >>> 4));
                            sampleCache.putCaptured(sampleKey, samples[index]);
                            if (sampleStore != null) sampleStore.remove(sampleKey);
                        }
                        boolean edited = captureEdits.contains(captureKey);
                        boolean refreshed = captureHandoff.committed(captureKey, current.columnTimestamp());
                        if (refreshed) { refillGeneration = true; dispatch.signal(); }
                        boolean placementChanged = pendingExclusions.remove(captureKey);
                        if (edited || refreshed) placementChanged |= editedCells.add(captureKey);
                        // The exact renderer owns subsequent edits inside a masked column.
                        // Only changed input samples can then affect prediction outside it.
                        if (changed || placementChanged)
                            capturedTerrainChanged(it.unimi.dsi.fastutil.longs.LongSets.singleton(captureKey), placementChanged);
                        latestCaptures.remove(captureKey);
                        pendingCaptureBytes -= captureBytes(current);
                        captureRetryAfter.remove(captureKey);
                    }
                    // The handoff commits under the manager lock. The eviction scan only needs the cache.
                    sampleCache.trimOverflow();
                } catch (java.util.concurrent.CancellationException failure) {
                    retryCapture(captureKey, version);
                    if (Thread.currentThread().isInterrupted()) return;
                } catch (RuntimeException failure) {
                    retryCapture(captureKey, version);
                    dev.xantha.vss.common.VSSLogger.warn("VSS real-terrain capture failed; retrying retained snapshot", failure);
                }
            }
        } finally {
            if (reservation != null) reservation.close();
            if (cpu != null) cpu.close();
            synchronized (this) {
                boolean replaced = false;
                for (long key : activeCaptures) {
                    if (latestCaptures.containsKey(key)) replaced = true;
                    else { pendingCaptures.remove(key); captureVersions.remove(key); captureEdits.remove(key); }
                }
                activeCaptures.clear();
                captureDrainQueued = false;
                // A newer capture of a column could not start while this drain held it.
                if (replaced) queueCaptureDrain();
            }
        }
    }

    private synchronized void retryCapture(long key, long version) {
        if (closed || version != captureVersions.getOrDefault(key, -1L)) return;
        captureRetryAfter.put(key, System.nanoTime() + 1_000_000_000L);
    }

    boolean acceptsLocalCapture() {
        // Advisory only. captureExactColumn rechecks both limits under the manager lock.
        return !closed && pendingCaptures.size() < MAX_PENDING_CAPTURES
                && pendingCaptureBytes < MAX_PENDING_CAPTURE_BYTES - 2L * PredictionMemoryBudget.MIB;
    }

    final PredictionLocalCaptures localCaptures = new PredictionLocalCaptures();

    synchronized void capturedTerrainChanged(int chunkX, int chunkZ) {
        capturedTerrainChanged(it.unimi.dsi.fastutil.longs.LongSets.singleton(pack(chunkX, chunkZ)), false);
    }

    private void capturedTerrainChanged(it.unimi.dsi.fastutil.longs.LongSet columns, boolean worldEdit) {
        if (diskCache != null) {
            if (worldEdit) diskCache.invalidateChunks(columns);
            else diskCache.invalidateCaptures(columns);
        }
        if (worldEdit) for (long column : columns) {
            var currentVegetation = vegetation;
            if (currentVegetation != null) currentVegetation.invalidate((int) (column >> 32), (int) column);
            if(farDecorations!=null)farDecorations.invalidate((int)(column>>32),(int)column);
        }
        // Include neighboring columns used by seam walls. Retain old meshes
        // until their replacements are ready, and reject in-flight stale data.
        Set<PredictionTileKey> affected = captureDependencies(columns, worldEdit);
        suspendedSamples.discardAll(affected);
        affected.removeIf(key -> !ready.containsKey(key) && !pending.contains(key));
        if (!worldEdit && columns.size() == 1) {
            long column = columns.iterator().nextLong();
            affected.removeIf(key -> {
                var tile = ready.get(key);
                return tile != null && !pending.contains(key)
                        && !captureTouchesResident(key, tile.spacingBlocks(), (int) (column >> 32), (int) column);
            });
        }
        long now = System.nanoTime();
        boolean invalidate = false;
        for (PredictionTileKey key : affected) {
            // A blocked, already-dirty resident cannot have started a new build. Keep
            // invalidating disk leases and edit flags; the last barrier release gets a fresh epoch.
            boolean merge = captureHandoff.blocked(key) && urgentDirty(key) && !pending.contains(key)
                    && !storedTiles.contains(key) && (!worldEdit || invalidatedSurfaces.contains(key));
            // A capture invalidating a resident wide grid has already cost one build.
            // Coalesce its retry with incoming neighbours, without delaying the epoch change.
            boolean interruptedGrid = unifiedVoxy && !worldEdit && key.lod() >= 3
                    && pending.contains(key) && ready.containsKey(key)
                    && !surfacePending.contains(key) && !cachePending.contains(key)
                    && !PredictionWorkOrder.scoped(key, layout, buildFocus);
            // A steady stream of nearby real chunks can touch the same coarse footprint.
            // Keep its drawable mesh and merge only background repairs, with a bounded delay.
            boolean batch = unifiedVoxy && !worldEdit && ready.containsKey(key)
                    && !PredictionWorkOrder.scoped(key, layout, buildFocus);
            captureRefresh.changed(key, now, interruptedGrid, batch);
            if (merge) { coalescedCaptureChanges++; continue; }
            invalidate = true;
            advanceCaptureEpoch(key);
            storedTiles.remove(key);
            markDirty(key);
            if (worldEdit) {
                if (invalidatedSurfaces.add(key)) localSurfaceEdits.add(key);
                surfaceReady.remove(key);
            }
            failedAt.remove(key);
            deferredUntil.remove(key);
        }
        if (invalidate) invalidateLoadingWork();
    }

    private Set<PredictionTileKey> captureDependencies(it.unimi.dsi.fastutil.longs.LongSet columns) {
        return captureDependencies(columns, true);
    }

    private Set<PredictionTileKey> captureDependencies(it.unimi.dsi.fastutil.longs.LongSet columns, boolean worldEdit) {
        // Nether prediction uses generated volumes. Surface-only captures cannot change its input;
        // precise Voxy columns still replace the prediction through the normal ownership handoff.
        if (sampler.basicInteriorTerrain()) return new HashSet<>();
        Set<PredictionTileKey> affected = new HashSet<>();
        for (int lod = 0; lod < layout.levelCount(); lod++) {
            int margin = Math.max(worldEdit ? 64 : 0, layout.tileBlocks(lod) / sampler.initialTerrainCellAxis(lod) * VssLodLayout.SAMPLE_MARGIN);
            int span = layout.tileBlocks(lod);
            for (long column : columns) {
                int chunkX = (int) (column >> 32), chunkZ = (int) column;
                for (int tz = Math.floorDiv(chunkZ * 16 - margin, span);
                     tz <= Math.floorDiv(chunkZ * 16 + 15 + margin, span); tz++) {
                    for (int tx = Math.floorDiv(chunkX * 16 - margin, span);
                         tx <= Math.floorDiv(chunkX * 16 + 15 + margin, span); tx++) {
                        PredictionTileKey key = new PredictionTileKey(dimension, tx, tz, lod);
                        // An area mip depends on every intersecting capture, not just grid nodes.
                        affected.add(key);
                    }
                }
            }
        }
        return affected;
    }

    /** Capture/structure dirtiness can change without publishing a new mesh snapshot. */
    private void invalidateLoadingWork() {
        invalidateLoadingWork(true);
    }

    private void invalidateLoadingWork(boolean resetReadiness) {
        loadingStateVersion++;
        loadingDisplayCurrent = false;
        // An optional upgrade keeps the completed ordinary mesh drawable.
        // Reject stale worker results without reacquiring the loading turn.
        if (resetReadiness) {
            foregroundWorkPending = true;
            loadingProgress = PredictionLoadingProgress.INITIALIZING;
        }
        scheduleAgain = true;
    }

    // Include the grid margin and the full area mip rooted at the positive edge.
    // Preview margins remain conservative while a replacement grid is in flight.
    static boolean captureTouchesResident(PredictionTileKey key, int step, int chunkX, int chunkZ) {
        long span = 64L << key.lod(), margin = (long) step * VssLodLayout.SAMPLE_MARGIN;
        long x = (long) chunkX * 16 - key.tileX() * span;
        long z = (long) chunkZ * 16 - key.tileZ() * span;
        return x + 16 > -margin && z + 16 > -margin && x < span + margin && z < span + margin;
    }

    static boolean captureIntersectsGrid(PredictionTileKey key, VssLodLayout layout, int chunkX, int chunkZ) {
        int spacing = layout.sampleSpacing(key.lod());
        int span = layout.tileBlocks(key.lod());
        return captureIntersectsAxis((long) chunkX * 16, (long) key.tileX() * span, span, spacing)
                && captureIntersectsAxis((long) chunkZ * 16, (long) key.tileZ() * span, span, spacing);
    }

    static boolean captureIntersectsAxis(long chunkMin, long base, int span, int spacing) {
        // Final-grid points include every preview/refinement grid. Include the
        // largest preview margin too, which can extend before the final border.
        long minimum = Math.max(chunkMin, base - span / 8);
        long first = -Math.floorDiv(-(minimum - base), spacing) * spacing + base;
        return first <= chunkMin + 15 && first >= base - span / 8 && first <= base + span;
    }

    /** Cheap stage boundary used by every expensive build phase. */
    boolean captureCurrent(PredictionTileKey key, long epoch, long revision) {
        return captureContentCurrent(key, epoch, revision) && effectivelyDesired(key);
    }

    private void advanceCaptureEpoch(PredictionTileKey key) {
        denseAdmission.invalidate(key, CPU_TIMES::getThreadCpuTime);
        captureEpochs.merge(key, 1L, Long::sum);
    }

    boolean captureContentCurrent(PredictionTileKey key, long epoch, long revision) {
        return !closed && !paused && !Thread.currentThread().isInterrupted()
                && (VSSClientConfig.CONFIG.predictionSpyglassLoading || !scopePending.contains(key))
                && revision == meshRevision.get()
                && !captureHandoff.blocked(key)
                && epoch == captureEpochs.getOrDefault(key, 0L);
    }

    void requireCaptureCurrent(PredictionTileKey key, long epoch, long revision) {
        if (!captureCurrent(key, epoch, revision)) {
            metrics.captureEarlyExits.increment();
            throw new java.util.concurrent.CancellationException("prediction capture changed");
        }
    }

    private boolean buildDemandCurrent(PredictionTileKey key, int axis, boolean surface, boolean cacheOnly) {
        return demandWithdrawal(key, axis, surface, cacheOnly, null) == null;
    }

    /** View scheduling controls whether to continue a valid result. */
    private String demandWithdrawal(PredictionTileKey key, int axis, boolean surface, boolean cacheOnly,
                                    PredictionWorkView buildView) {
        if (surface && !decorationAllowed(key)) return "decoration-range";
        if (cacheOnly) return null;
        if (voxyOwnedTiles.contains(key)) return "real-coverage";
        String preview = previewWithdrawal(key);
        if (preview != null) return preview;
        var currentView = workView;
        if (currentView == null) return null;
        PredictionTile resident = ready.get(key);
        if (resident == null || requiredCoverage(key, surface)) return null;
        if ((surface || !liveViewDependency(key)) && outsideCurrentView(key)) return "offscreen";
        if (surface) return surfaceBuildReady(key) ? null : "surface-no-longer-needed";
        if (axis <= resident.cellAxis()) return null;
        // A staged surface pass can improve the resident grid even after the
        // planner lowers its target. Never treat that pass as a finer grid.
        int target = targetCellAxis(key);
        if (target >= axis) return null;
        if (unifiedVoxy && buildView != null && !currentView.changedFrom(buildView)
                && viewBand(key) == PredictionWorkView.VISIBLE) return null;
        lastTerrainGoalWithdrawal = Map.of("x", key.tileX(), "z", key.tileZ(), "lod", key.lod(),
                "buildAxis", axis, "residentAxis", resident.cellAxis(), "targetAxis", target,
                "terrainAxis", terrainTargets.getOrDefault(key, 0), "transitionAxis", transitionTargets.getOrDefault(key, 0),
                "mediumCoveragePending", mediumCoveragePending, "voxyDemand", voxyDetail(key));
        return "terrain-goal-changed";
    }

    static final class PredictionDemandChanged extends java.util.concurrent.CancellationException {
        final String reason;

        PredictionDemandChanged(String reason) {
            super(reason);
            this.reason = reason;
        }

        // Expected scheduling control flow; avoid walking the sampler stack on every withdrawal.
        @Override public Throwable fillInStackTrace() { return this; }
    }

    boolean buildCurrent(PredictionTileKey key, long epoch, long revision,
                                 int axis, boolean surface, boolean cacheOnly, PredictionWorkView buildView) {
        if (!captureContentCurrent(key, epoch, revision)) return false;
        if (!effectivelyDesired(key)) throw new PredictionDemandChanged("no-demand");
        String reason = demandWithdrawal(key, axis, surface, cacheOnly, buildView);
        if (reason != null) throw new PredictionDemandChanged(reason);
        return true;
    }

    void requireBuildCurrent(PredictionTileKey key, long epoch, long revision,
                                     int axis, boolean surface, boolean cacheOnly, PredictionWorkView buildView) {
        if (!buildCurrent(key, epoch, revision, axis, surface, cacheOnly, buildView)) {
            metrics.captureEarlyExits.increment();
            throw new java.util.concurrent.CancellationException("prediction capture changed");
        }
    }

    private synchronized void pruneCaptureEpochs() {
        captureRefresh.retain(dirtyTiles);
        captureEpochs.keySet().removeIf(key -> !ready.containsKey(key) && !pending.contains(key));
        dirtyTiles.removeIf(key -> !ready.containsKey(key) && !pending.contains(key));
        derivedRefresh.retainAll(dirtyTiles);
        localSurfaceEdits.removeIf(key -> !ready.containsKey(key) && !pending.contains(key));
        invalidatedSurfaces.removeIf(key -> !ready.containsKey(key) && !pending.contains(key));
        surfaceCacheAttempts.keySet().removeIf(key -> !ready.containsKey(key) && !pending.contains(key));
    }

    public boolean exactWorldgen() {
        return sampler.exactWorldgen();
    }

    /** A render-hook presence check must not copy/sort the full ready collection. */
    public boolean hasReadyTiles() { return !ready.isEmpty(); }

    public synchronized Collection<PredictionTile> readyTiles() {
        List<PredictionTile> snapshot = new ArrayList<>(ready.values());
        snapshot.sort(Comparator.comparingInt(tile -> tile.key().lod()));
        return List.copyOf(snapshot);
    }

    /** Mesh contents and ownership epochs must describe the same rendered frame. */
    RenderSnapshot renderSnapshot() {
        var current = renderSnapshot;
        return current != null && current.layout().equals(layout) ? current : refreshRenderSnapshot();
    }

    private synchronized RenderSnapshot refreshRenderSnapshot() {
        if (renderSnapshot == null || !renderSnapshot.layout().equals(layout)) {
            // Meshes and epochs are published under the same lock. Unchanged hash
            // pages remain shared with older, immutable frame snapshots.
            if (publishedTiles == null) {
                publishedTiles = new PredictionTileTable<PredictionTile>(dimension).changed(ready, List.of());
                publishedEpochs = new PredictionTileTable<Long>(dimension).changed(coverageEpochs, List.of());
                for (var tile : ready.values()) scopeFamilies.put(tile.key(),tile.scopeOnly());
            } else if (!snapshotChanges.isEmpty()) {
                Map<PredictionTileKey, PredictionTile> tiles = new java.util.HashMap<>();
                Map<PredictionTileKey, Long> epochs = new java.util.HashMap<>();
                List<PredictionTileKey> removedTiles = new ArrayList<>(), removedEpochs = new ArrayList<>();
                for (var key : snapshotChanges) {
                    var tile = ready.get(key);
                    if (tile == null) removedTiles.add(key); else tiles.put(key, tile);
                    if (tile == null) scopeFamilies.remove(key); else scopeFamilies.put(key,tile.scopeOnly());
                    var epoch = coverageEpochs.get(key);
                    if (epoch == null) removedEpochs.add(key); else epochs.put(key, epoch);
                }
                publishedTiles = publishedTiles.changed(tiles, removedTiles);
                publishedEpochs = publishedEpochs.changed(epochs, removedEpochs);
            }
            snapshotChanges.clear();
            renderSnapshot = new RenderSnapshot(dimension, layout, publishedTiles, publishedEpochs,
                    scopeFamilies.snapshot(), voxyOwnedTiles);
        }
        return renderSnapshot;
    }

    static final class RenderSnapshot {
        private final ResourceKey<Level> dimension;
        private final VssLodLayout layout;
        private final Map<PredictionTileKey, PredictionTile> tiles;
        private final Map<PredictionTileKey, Long> epochs;
        private final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<PredictionTile>[] levels;
        private final PredictionTileTable<PredictionTile> paged;
        private final boolean scopedTiles;
        private final Set<PredictionTileKey> scopedFamilies;
        private final Set<PredictionTileKey> voxyOwned;

        @SuppressWarnings("unchecked")
        RenderSnapshot(ResourceKey<Level> dimension, VssLodLayout layout,
                       Map<PredictionTileKey, PredictionTile> tiles, Map<PredictionTileKey, Long> epochs) {
            this(dimension,layout,tiles,epochs,null);
        }
        @SuppressWarnings("unchecked")
        RenderSnapshot(ResourceKey<Level> dimension,VssLodLayout layout,Map<PredictionTileKey,PredictionTile> tiles,
                       Map<PredictionTileKey,Long> epochs,Set<PredictionTileKey> families) {
            this(dimension, layout, tiles, epochs, families, Set.of());
        }
        @SuppressWarnings("unchecked")
        RenderSnapshot(ResourceKey<Level> dimension,VssLodLayout layout,Map<PredictionTileKey,PredictionTile> tiles,
                       Map<PredictionTileKey,Long> epochs,Set<PredictionTileKey> families,Set<PredictionTileKey> voxyOwned) {
            this.voxyOwned = Set.copyOf(voxyOwned);
            if (!(tiles instanceof PredictionTileTable<?>))
                tiles = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(tiles));
            if (!(epochs instanceof PredictionTileTable<?>))
                epochs = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(epochs));
            this.dimension = dimension; this.layout = layout; this.tiles = tiles; this.epochs = epochs;
            paged=tiles instanceof PredictionTileTable<?> table?(PredictionTileTable<PredictionTile>)table:null;
            scopedFamilies = families==null?PredictionScopeFamilies.find(tiles):families;
            this.scopedTiles = !scopedFamilies.isEmpty();
            if(paged!=null) { levels=null;return; }
            levels = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap[layout.levelCount()];
            int[] counts = new int[levels.length];
            for (var tile : tiles.values()) {
                int lod = tile.key().lod();
                if (lod >= 0 && lod < counts.length && dimension.equals(tile.key().dimension())) counts[lod]++;
            }
            for (int lod = 0; lod < counts.length; lod++) if (counts[lod] != 0)
                levels[lod] = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>(counts[lod]);
            for (var tile : tiles.values()) {
                int lod = tile.key().lod();
                if (lod < 0 || lod >= levels.length || !dimension.equals(tile.key().dimension())) continue;
                levels[lod].put(pack(tile.key().tileX(), tile.key().tileZ()), tile);
            }
        }
        ResourceKey<Level> dimension() { return dimension; }
        VssLodLayout layout() { return layout; }
        Map<PredictionTileKey, PredictionTile> tiles() { return tiles; }
        Map<PredictionTileKey, Long> epochs() { return epochs; }
        boolean hasScopedTiles() { return scopedTiles; }
        Set<PredictionTileKey> scopedFamilies() { return scopedFamilies; }
        Set<PredictionTileKey> voxyOwned() { return voxyOwned; }
        boolean scopeAffects(PredictionTileKey key) { return scopedFamilies.contains(key); }
        void forEachChangedTile(RenderSnapshot previous, java.util.function.Consumer<PredictionTileKey> changed) {
            if (tiles == previous.tiles) return;
            if (paged != null && previous.paged != null) { paged.forEachDifference(previous.paged, changed); return; }
            for (var entry : previous.tiles.entrySet())
                if (tiles.get(entry.getKey()) != entry.getValue()) changed.accept(entry.getKey());
            for (var key : tiles.keySet()) if (!previous.tiles.containsKey(key)) changed.accept(key);
        }
        PredictionTile coveringTile(int x, int z, int desiredLod) {
            if (desiredLod < 0) return null;
            PredictionTile finest = null;
            for (int lod = 0; lod < layout.levelCount(); lod++) {
                if (finest != null && layout.sampleSpacing(lod) >= finest.spacingBlocks()) break;
                PredictionTile tile = at(x, z, lod);
                // A small-footprint preview can still be coarser than an
                // already refined ancestor. Compare actual block spacing.
                if (tile != null && (finest == null || tile.spacingBlocks() < finest.spacingBlocks())) finest = tile;
            }
            return finest;
        }
        /** Select cached geometry for today's view without discarding finer cached work. */
        PredictionTile coveringTileAtDetail(int x, int z, int desiredLod) {
            if (desiredLod <= 0 || !scopedTiles) return coveringTile(x, z, desiredLod);
            int target = 1 << Math.min(20, desiredLod);
            PredictionTile ordinary = null, finest = null;
            for (int lod = 0; lod < layout.levelCount(); lod++) {
                PredictionTile tile = at(x, z, lod);
                if (tile == null) continue;
                if (finest == null || tile.spacingBlocks() < finest.spacingBlocks()) finest = tile;
                if (!tile.scopeOnly() && (ordinary == null || tile.spacingBlocks() < ordinary.spacingBlocks())) ordinary = tile;
            }
            // Ordinary loading is monotonic. Only work explicitly promoted for
            // the telescope may return to its resident ordinary representation.
            // Newly arriving coarse ancestors must never steal ordinary detail.
            return ordinary != null && (finest == ordinary || ordinary.spacingBlocks() <= target * 2)
                    ? ordinary : finest;
        }

        /** Decoration can retain an uploaded parent while a finer ground-only child loads. */
        PredictionTile coveringFeatureTileAtDetail(int x, int z, int desiredLod) {
            if (desiredLod < 0) return null;
            PredictionTile ordinary = null, finest = null;
            for (int lod = 0; lod < layout.levelCount(); lod++) {
                PredictionTile tile = at(x, z, lod);
                if (tile == null || !(tile.data().voxyTile.surfaceComplete() || tile.data().voxyTile.hasVegetation())) continue;
                if (betterFeatures(tile, finest)) finest = tile;
                if (!tile.scopeOnly() && betterFeatures(tile, ordinary)) ordinary = tile;
            }
            if (desiredLod <= 0 || !scopedTiles) return finest;
            int target = 1 << Math.min(20, desiredLod);
            return ordinary != null && (finest == ordinary || ordinary.spacingBlocks() <= target * 2)
                    ? ordinary : finest;
        }

        private static boolean betterFeatures(PredictionTile tile, PredictionTile previous) {
            if (previous == null) return true;
            boolean ready = tile.data().voxyTile.surfaceComplete(), oldReady = previous.data().voxyTile.surfaceComplete();
            return ready != oldReady ? ready : tile.spacingBlocks() < previous.spacingBlocks();
        }
        private PredictionTile at(int chunkX, int chunkZ, int lod) {
            int span = layout.tileBlocks(lod) / 16;
            if(paged!=null) return paged.at(Math.floorDiv(chunkX,span),Math.floorDiv(chunkZ,span),lod);
            if (levels[lod] == null) return null;
            return levels[lod].get(pack(Math.floorDiv(chunkX, span), Math.floorDiv(chunkZ, span)));
        }
        long epoch(PredictionTileKey key) { return epochs.getOrDefault(key, 0L); }

        /** Only sub-cell resident footprints can split this tile's ownership cells. */
        List<PredictionTile> subCellTiles(PredictionTile tile) {
            var result = new ArrayList<PredictionTile>();
            for (int lod = 0; lod < layout.levelCount() && layout.tileBlocks(lod) < tile.spacingBlocks(); lod++) {
                int span = layout.tileBlocks(lod), minX = Math.floorDiv(tile.baseBlockX()-1, span), minZ = Math.floorDiv(tile.baseBlockZ()-1, span);
                int maxX = Math.floorDiv(tile.baseBlockX() + tile.spanBlocks(), span);
                int maxZ = Math.floorDiv(tile.baseBlockZ() + tile.spanBlocks(), span);
                if (paged != null) paged.forEachInBounds(lod, minX, minZ, maxX, maxZ, result::add);
                else if (levels[lod] != null) for (var candidate : levels[lod].values())
                    if (candidate.key().tileX() >= minX && candidate.key().tileX() <= maxX
                            && candidate.key().tileZ() >= minZ && candidate.key().tileZ() <= maxZ) result.add(candidate);
            }
            result.sort(java.util.Comparator.comparingInt((PredictionTile t)->t.key().lod())
                    .thenComparingInt(t->t.key().tileX()).thenComparingInt(t->t.key().tileZ()));
            return result;
        }
    }

    /** Returns a stable snapshot of ready tile counts for all active LOD levels. */
    public int[] readyLodCounts() {
        int[] counts = new int[Math.max(MAX_LOD + 1, layout.levelCount())];
        for (PredictionTile tile : ready.values()) {
            int lod = tile.key().lod();
            if (lod >= 0 && lod < counts.length) {
                counts[lod]++;
            }
        }
        return counts;
    }

    private synchronized Admission enqueue(PredictionTileKey key, int centerChunkX, int centerChunkZ) {
        return enqueue(key, centerChunkX, centerChunkZ, false);
    }

    private boolean terrainComplete(PredictionTileKey key) {
        PredictionTile tile = ready.get(key);
        return tile != null && tile.cellAxis() == layout.cellAxis(key.lod());
    }

    private double visualScale(PredictionTileKey key) {
        int min = sampler.profile().minY();
        return PredictionVisualQuality.scale(workView,key,layout,min,min + sampler.profile().height() + 64,schedulingPixels);
    }

    // Shared by admission, worker sizing and withdrawal. Ordinary coverage is a floor;
    // speculative Voxy membership alone is not a request for native spacing.
    private Reason visualProtection(PredictionTileKey key, PredictionTile tile) {
        if (tile == null || tile.data() == null) return Reason.FIRST;
        if (dirtyTiles.contains(key)) return derivedRefresh.contains(key) ? Reason.DERIVED : Reason.EDIT;
        if (!rendererDemand.isEmpty() && rendererDemand.containsKey(PredictionVoxyWorkPreparation.detail(key)))
            return Reason.NATIVE;
        if (tile.scopeOnly() || fallbackKeys.contains(key) || previewOnly(key) || transitionTargets.containsKey(key)
                || mediumCoverageWork(key) || PredictionWorkOrder.scoped(key,layout,buildFocus))
            return Reason.COVERAGE;
        if (PredictionVisualQuality.near(key,layout,cameraBlockX,cameraBlockZ,nearPreload))
            return Reason.NEAR;
        var data = tile.data();
        if (data.visualEvidence == null) return Reason.BACKEND;
        if (data.hintedTerrain) return Reason.HINT;
        if (data.visualEvidence.structure() || data.voxyTile.cityFeatures() != 0)
            return Reason.STRUCTURE;
        if (needsExactSurface(key) || !surfaceReady.contains(key) && !farTemplatePreview(key)
                && (surfaceDesired.contains(key) || needsFarSurface(key) || voxyDetailSurface(key)))
            return Reason.SURFACE;
        if (!data.visualEvidence.materialSafe()) return Reason.GEOMETRY;
        return null;
    }

    private boolean stableVisualParent(PredictionTileKey key) {
        if (key.lod() + 1 >= layout.levelCount()) return false;
        var parent = new PredictionTileKey(key.dimension(), key.tileX() >> 1, key.tileZ() >> 1, key.lod() + 1);
        var tile = ready.get(parent);
        return tile != null && !tile.scopeOnly() && !dirtyTiles.contains(parent) && tile.data() != null
                && !tile.data().transientTerrain() && tile.data().voxyTile.cityFeatures() == 0;
    }

    int visualTarget(PredictionTileKey key, PredictionTile tile, boolean record) {
        Reason protection = visualProtection(key,tile);
        if (protection != null && protection != Reason.GEOMETRY)
            return visualQuality.bypass(protection,record);
        if (!sampler.stagedSurface()) {
            var relief = tile.data().visualEvidence;
            if (relief.coast() || relief.needsRefinement() || tile.data().parentLod != null
                    || !stableVisualParent(key))
                return visualQuality.bypass(Reason.GEOMETRY,record);
            if (protection == Reason.GEOMETRY && voxyDetail(key)) {
                int trial = PredictionVisualQuality.trialAxis(tile.cellAxis(), layout.cellAxis(key.lod()),
                        ordinaryTargets.getOrDefault(key,0), visualScale(key) * layout.tileBlocks(key.lod()), layout);
                // This goal always exceeds the current grid, so a raw preview
                // never pauses refinement. Re-evaluate the published display grid.
                if (trial > 0) return trial;
            }
        }
        if (protection != null) return visualQuality.bypass(protection,record);
        double scale = visualScale(key);
        if (!(scale > 0) || !Double.isFinite(scale)) return visualQuality.bypass(Reason.PROJECTION,record);
        int min = sampler.profile().minY();
        double material = PredictionVisualQuality.materialScale(workView,tile,layout,min,
                min + sampler.profile().height() + 64,schedulingPixels);
        int goal = PredictionVisualQuality.displayAxis(tile.data().visualEvidence,scale,material,layout,key.lod(),
                tile.data().visualHeld,ordinaryTargets.getOrDefault(key,0));
        return goal == 0 ? visualQuality.bypass(Reason.FULL,record) : goal;
    }

    void recordDenseStart(PredictionTileKey key, PredictionTile resident) {
        Reason reason = visualProtection(key,resident);
        if (reason == null) reason = PredictionVisualQuality.control(key) && visualTarget(key,resident,false) > 0
                ? Reason.CONTROL : Reason.FULL;
        visualQuality.denseStart(rendererDemand.containsKey(PredictionVoxyWorkPreparation.detail(key)),reason,key.lod(),
                Math.sqrt(PredictionWorkOrder.distanceSquared(key,layout,cameraBlockX,cameraBlockZ)),visualScale(key));
    }

    boolean terrainBuildNeeded(PredictionTileKey key) {
        var tile = ready.get(key);
        if (tile == null) visualQuality.bypass(Reason.FIRST,true);
        else {
            boolean dirty = dirtyTiles.contains(key);
            int target = baseTargetAxis(key);
            if (!dirty && tile.cellAxis() >= target && (previewOnly(key) || !PredictionSurfaceRefinement.pending(tile))) {
                if (tile.data() != null && (tile.data().visualHeld || tile.data().visualControl))
                    visualQuality.evaluate(tile,0,layout,target);
                return false;
            }
            if (tile.data() != null) {
                int goal = visualTarget(key,tile,true);
                if (visualQuality.evaluate(tile,goal,layout,target)) return false;
                // Server hints are session-only. Never lower their grid target or count as exact.
                if (tile.data().hintedTerrain && !dirty && !tile.scopeOnly() && key.lod() >= 2 && !voxyDetail(key)
                        && !nearbyDetail(key) && !fallbackKeys.contains(key) && !transitionTargets.containsKey(key)
                        && !mediumCoverageWork(key) && !surfaceDesired.contains(key) && !PredictionWorkOrder.scoped(key,layout,buildFocus)
                        && !rendererDemand.containsKey(PredictionVoxyWorkPreparation.detail(key))
                        && tile.cellAxis() >= Math.max(target,ordinaryTargets.getOrDefault(key,0))) {
                    double scale = visualScale(key);
                    if (scale > 0 && PredictionScreenDetail.targetAxis(scale * layout.tileBlocks(key.lod()),layout) <= tile.cellAxis()) return false;
                }
            }
        }
        return !(key.lod() > 0 && voxyDetail(key) && coveredByChildren(key));
    }

    boolean retryReady(PredictionTileKey key) {
        Long deadline = deferredUntil.get(key);
        if (deadline != null && System.nanoTime() - deadline < 0) return false;
        Long failed = failedAt.get(key);
        return failed == null || System.nanoTime() - failed > FAILED_RETRY_NANOS;
    }

    private boolean reserveForNearby(PredictionTileKey key, boolean surface) {
        if (surface && activeFarPreviews.get()==0 && (canopyTurn || key.equals(reclaimAdmissionTarget) && farTemplatePreview(key))) return false;
        if (nearbyDetail(key) || !surface && key.equals(reservedRendererTurn)) return false;
        if (fairGenerationAdmission && !surface && voxyDetail(key)) {
            var since = rendererDemand.get(PredictionVoxyWorkPreparation.detail(key));
            if (since != null && System.nanoTime() - since >= RENDERER_WAIT_NANOS && viewWork(key, false)) return false;
        }
        return nearbyDetailWaiting();
    }

    // A wide grid can keep a worker in native display sampling for several seconds.
    // Leave capacity for missing terrain and finer grids while they are making progress.
    // LOD2 also runs the full native display pass without staged surface rules.
    static int wideGridLevel(boolean stagedSurface) { return stagedSurface ? 3 : 2; }

    private long lastLocalAdmission;
    static int wideGridLimit(int workers, int headroom, boolean covered, long sinceLocal) {
        int available = Math.max(1, Math.min(workers, headroom));
        if (sinceLocal < 0 || sinceLocal >= 500_000_000L) return available;
        return Math.max(1, available / (covered ? 2 : 3));
    }

    private PredictionBuildLifecycle.Slots tryReserveBuildSlots(PredictionTileKey key,boolean surface,boolean farCompletion) {
        boolean nearWaiting = reserveForNearby(key, surface);
        if (!unifiedVoxy || nearWaiting) {
            int detailLimit = PredictionWorkOrder.detailBuildLimit(executor.getCorePoolSize(), previewWorkPending, buildFocus != null);
            if (nearWaiting) detailLimit = Math.max(1, detailLimit - 1);
            if (activeDetailBuilds.get() >= detailLimit) { metrics.admissionReasons[PredictionBuildMetrics.ADMIT_NO_DETAIL_SLOT].increment(); return null; }
        }
        int surfaceLimit = PredictionWorkOrder.surfaceBuildLimit(executor.getCorePoolSize(), refinementLimit());
        if (surface && activeSurfaceBuilds.get() >= surfaceLimit) { metrics.admissionReasons[PredictionBuildMetrics.ADMIT_NO_SURFACE_SLOT].increment(); return null; }
        boolean farPreview = surface && !farCompletion && farTemplatePreview(key);
        // A coarse preview may scan thousands of anchor cells. Keep one moving
        // while nearby terrain waits, then allow the normal surface concurrency.
        if (farPreview && nearWaiting && activeFarPreviews.get() != 0) {
            metrics.admissionReasons[PredictionBuildMetrics.ADMIT_NO_SURFACE_SLOT].increment();
            return null;
        }
        // Slow retained fallback must leave a slot for the next visible template/near surface.
        var nextSurface = visibleSurfaceWork.peekFirst();
        boolean previewWaiting = nextSurface != null && !farCompletion(nextSurface);
        if (farCompletion && (!unifiedVoxy || nearWaiting || previewWaiting)
                && activeFarCompletions.get() >= Math.max(1,surfaceLimit-1)) {
            metrics.admissionReasons[PredictionBuildMetrics.ADMIT_NO_SURFACE_SLOT].increment();return null;
        }
        int wideLevel = wideGridLevel(sampler != null && sampler.stagedSurface());
        boolean wideGrid = unifiedVoxy && !surface && key.lod() >= wideLevel && ready.containsKey(key)
                && !dirtyTiles.contains(key) && !PredictionWorkOrder.scoped(key, layout, buildFocus);
        if (wideGrid) {
            int active = builds.wideGrids();
            int limit = wideGridLimit(executor.getCorePoolSize(), headroom.limit(), coverageEstablished(), 0);
            // A long-running fine grid can outlive the recent-admission window.
            // Lend slots back only when the bounded queue scan finds no ready local work.
            if (active >= limit && (active >= wideGridLimit(executor.getCorePoolSize(), headroom.limit(),
                    coverageEstablished(), System.nanoTime() - lastLocalAdmission) || nearbyDetailWaiting(wideLevel))) {
                metrics.admissionReasons[PredictionBuildMetrics.ADMIT_NO_DETAIL_SLOT].increment();
                return null;
            }
        }
        return builds.reserve(surface, farCompletion, farPreview, wideGrid);
    }

    private void refreshMediumCoverage(List<PredictionTileKey> leaves) {
        mediumCoverage = PredictionMediumCoverage.plan(leaves, layout, mediumCoverageLevelBias);
        refreshMediumCoveragePending();
    }

    private void refreshMediumCoveragePending() {
        mediumCoveragePending = mediumCoverage.frontier().stream().anyMatch(key -> {
            PredictionTile tile = ready.get(key);
            if (tile != null && tile.cellAxis() >= mediumAxis(key)) return false;
            // A failed parent must not freeze all detail during its backoff.
            for (var ancestor = key; ancestor.lod() < layout.levelCount(); ancestor =
                    new PredictionTileKey(key.dimension(), ancestor.tileX() >> 1,
                            ancestor.tileZ() >> 1, ancestor.lod() + 1)) {
                if (!retryReady(ancestor)) return false;
            }
            return true;
        });
    }

    public PredictionLoadingProgress loadingProgress() { return loadingProgress; }

    java.util.Map<String,Object> demandSnapshot() {
        return demandSnapshot(false);
    }

    Map<String,Object> demandSnapshot(boolean sampled) {
        var result = new java.util.LinkedHashMap<String,Object>();
        result.put("publishedTiles",publishedTileCount.sum());
        result.put("voxyRendering", unifiedVoxy);
        var decorationWindow = decorationRange;
        result.put("decorations", java.util.Map.of("enabled", VSSClientConfig.CONFIG.predictionDecorations,
                "radiusChunks", decorationWindow.radius() / 16, "pendingDisplayUpdates", decorationUpdates.size()));
        result.put("detailDriver", unifiedVoxy ? "voxy" : "vss");
        result.put("voxyOverlayBytes", voxySource.bytes());
        result.put("voxyDetailTargets", voxyDetailTargets.size());
        result.put("nearbyRendererAdmissions", nearbyRendererAdmissions);
        var details = sampled ? detailSampler.latest() : detailPipelineSnapshot();
        if (details != null) {
            result.put("voxyDetailRemaining", details.get("remaining"));
            result.put("detailPipeline", details);
        }
        if (sampled) result.put("detailAgeMs", details == null ? -1 : detailSampler.ageMillis());
        var admission=new java.util.LinkedHashMap<String,Long>();
        String[] reasons={"notDesired","released","medium","terrainNeeded","surfaceReady","noPrevious",
                "noReservation","noDetailSlot","noSurfaceSlot","cpuBudget"};
        for(int i=0;i<reasons.length;i++)admission.put(reasons[i],metrics.admissionReasons[i].sum());
        result.put("admission",admission);
        result.put("dispatch", dispatch.snapshot());
        synchronized (this) {
            result.put("predictionAdmissionLimit", Math.min(executor.getCorePoolSize(),headroom.limit()));
            result.put("expansionAdmissions", expansionAdmissions);
            result.put("materialAdmissions", materialAdmissions);
            result.put("coalescedCaptureChanges", coalescedCaptureChanges);
        }
        synchronized (this) { result.put("admissionWaits", waits.counts()); }
        result.put("voxyOverlay", dev.xantha.vss.compat.VoxyPredictionBridge.diagnostics());
        result.put("voxySource", voxySource.diagnostics());
        result.put("coreAffinity", PredictionCoreAffinity.diagnostics());
        result.put("generationActive",executor.getActiveCount()); result.put("cacheActive",cacheExecutor.getActiveCount());
        result.put("generationQueued",executor.getQueue().size()); result.put("cachePending",cachePending.size());
        result.put("cacheWorkerLimit",cacheExecutor.getCorePoolSize());
        result.put("cacheQueued",cacheExecutor.getQueue().size()); result.put("cacheInFlightLimit",CACHE_RESTORE_IN_FLIGHT);
        var currentSampler = sampler;
        java.util.Map<String, ?> terrainStats = currentSampler == null ? java.util.Map.of() : currentSampler.samplingPerformance();
        if (currentSampler != null) result.put("terrainSampling", terrainStats);
        result.put("gpuPreview", gpuPreviews.snapshot());
        result.put("nativeNanos", terrainStats.get("nativeNanos") instanceof Number n ? n.longValue() : 0L);
        result.put("sampleNanos",metrics.samplingNanos.sum()); result.put("surfaceNanos",metrics.decorationNanos.sum());
        result.put("meshNanos",metrics.meshingNanos.sum());
        result.put("diskNanos",metrics.diskReadNanos.sum()); result.put("gridNanos",metrics.gridSampleNanos.sum());
        result.put("colorNanos",metrics.colorNanos.sum()); result.put("exteriorNanos",metrics.exteriorNanos.sum());
        result.put("queueWaitNanos",metrics.queueWaitNanos.sum()); result.put("diskHits",metrics.diskHitBuilds.sum());
        result.put("diskMisses",metrics.diskMissBuilds.sum());
        result.put("contentVersion",meshRevision.get()); result.put("readyTiles",ready.size());
        result.put("pending",pending.size()); result.put("built",metrics.builtTiles.get()); result.put("failed",metrics.failedTiles.get());
        result.put("supersededBuilds",metrics.supersededBuilds.sum()); result.put("viewRefreshes",metrics.viewRefreshes.sum());
        var withdrawals = new java.util.TreeMap<String, Long>();
        metrics.withdrawnBuilds.forEach((reason, count) -> withdrawals.put(reason, count.sum()));
        result.put("transitPreview", nearPreload.transit() != null);
        result.put("withdrawnBuilds", withdrawals);
        result.put("lastTerrainGoalWithdrawal", lastTerrainGoalWithdrawal);
        var costs = new java.util.TreeMap<String, Long>();
        metrics.withdrawalCosts.forEach((cause, cost) -> costs.put(cause, cost.sum()));
        result.put("withdrawnCpuNanosByExit", costs);
        result.put("withdrawnCpuNanos", metrics.withdrawnCpuNanos.sum());
        result.put("backendWaits", gridWaits.snapshot());
        result.put("suspendedSamples", suspendedSamples.statistics());
        result.put("s23DenseAdmission", denseAdmission.snapshot());
        result.put("s23NoDemandCpu", denseAdmission.demandSnapshot());
        result.put("voxelRestores", metrics.voxelRestores.sum());
        result.put("visualQuality", visualQuality.snapshot());
        result.put("templateUpgrades", metrics.templateUpgrades.sum());
        result.put("templatePartial", metrics.templatePartial.sum());
        result.put("templateHinted", metrics.templateHinted.sum());
        result.put("templateDirty", metrics.templateDirty.sum());
        result.put("templateRestores", metrics.templateRestores.sum());
        result.put("voxelStorage", diskCache == null ? Map.of() : diskCache.voxelStorageStats());
        result.put("diskMissReasons", diskCache == null ? Map.of() : diskCache.missReasons());
        result.put("visibleCpuNanos",metrics.visibleCpuNanos.sum()); result.put("backgroundCpuNanos",metrics.backgroundCpuNanos.sum());
        result.put("ordinaryTargets",ordinaryTargets.size()); result.put("idleTargets",idleTargets.size());
        result.put("surfaceDesired",surfaceDesired.size()); result.put("surfaceReady",surfaceReady.size());
        result.put("surfacePipeline",surfacePipelineSnapshot());
        var far=farDecorations;
        result.put("farDecorations",far==null ? Map.of("initialized",false) : far.performanceSnapshot());
        result.put("flightExactPromotions",metrics.flightExactPromotions.sum());
        result.put("farCompletionActive",activeFarCompletions.get());
        result.put("farPreviewActive",activeFarPreviews.get());
        result.put("flightCandidates",flightWork.size());
        result.put("flightAdmissions",flightAdmissions);
        var currentVegetation = vegetation;
        result.put("vegetation",currentVegetation == null ? Map.of("initialized",false) : currentVegetation.performanceSnapshot());
        result.put("generationReady", generationReady);
        result.put("startupCache", startupCacheState);
        result.put("startupCacheMs", startupCacheStarted == 0 ? 0
                : (startupCacheState.equals("restoring") ? System.nanoTime() - startupCacheStarted : startupCacheElapsed) / 1_000_000L);
        result.put("foregroundDebt",foregroundWorkPending); result.put("voxyOwnedTiles",voxyOwnedTiles.size());
        result.put("planJobs",planning.plan.jobs()); result.put("planCommits",planning.plan.commits()); result.put("planDiscards",planning.plan.discards());
        result.put("planTopologyBuilds",planning.planCalculation.topologyBuilds());
        result.put("planTopologyHits",planning.planCalculation.topologyHits());
        result.put("planCoverageBuilds",planning.planCalculation.coverageBuilds());
        result.put("planCoverageHits",planning.planCalculation.coverageHits());
        result.put("scheduleJobs",planning.schedule.jobs()); result.put("scheduleCommits",planning.schedule.commits());
        result.put("admissionChecks",admissionChecks); result.put("queuedRefreshChecks",queuedRefreshChecks);
        result.put("retirementChecks",retirementChecks); result.put("planPrepareNanos",planning.plan.preparationNanos());
        result.put("schedulePrepareNanos",planning.schedule.preparationNanos());
        result.put("loadingJobs",planning.loading.jobs()); result.put("loadingCommits",planning.loading.commits()); result.put("loadingDiscards",planning.loading.discards());
        result.put("loadingPrepareNanos",planning.loading.preparationNanos());
        result.put("loadingDisplayCommits",loadingDisplayCommits); result.put("loadingReadinessCommits",loadingReadinessCommits);
        result.put("loadingReadinessDiscards",loadingReadinessDiscards);
        result.put("progressObservation", loadingObservation());
        return result;
    }

    // Only infer coverage for speculative parents. Native, fallback and planned
    // parents can be required as independent render nodes during transitions.
    boolean coveredByChildren(PredictionTileKey parent) {
        if (parent.lod() <= 0 || parent.lod() >= layout.levelCount() || dirtyTiles.contains(parent)
                || ordinaryTargets.containsKey(parent) || fallbackKeys.contains(parent)
                || viewDependencies.contains(parent) || surfaceDesired.contains(parent)
                || rendererDemand.containsKey(PredictionVoxyWorkPreparation.detail(parent))) return false;
        int step = layout.sampleSpacing(parent.lod()), span = layout.tileBlocks(parent.lod() - 1);
        for (int i = 0; i < 4; i++) {
            var key = new PredictionTileKey(parent.dimension(), parent.tileX() * 2 + (i & 1),
                    parent.tileZ() * 2 + (i >> 1), parent.lod() - 1);
            var child = ready.get(key);
            if (!PredictionParentLod.usableChild(child, key, span, step) || dirtyTiles.contains(key)) return false;
            var grid = child.data().voxyTile;
            if (grid == null || !key.equals(grid.key()) || grid.span() != span || grid.step() != child.spacingBlocks()
                    || PredictionSurfaceRefinement.pending(child)) return false;
        }
        return true;
    }

    private synchronized Map<String,Object> detailPipelineSnapshot() {
        return detailSampler.snapshot();
    }

    synchronized void sampleDetails(long interval) {
        detailSampler.sample(interval);
    }

    /** Separate current plant demand from the global resident completion count. */
    private synchronized Map<String,Object> surfacePipelineSnapshot() {
        int terrain = 0, completed = 0;
        for (var key : surfaceDesired) {
            var tile = ready.get(key);
            if (tile != null && tile.data().voxyTile != null && !dirtyTiles.contains(key)) terrain++;
            if (surfaceReady.contains(key) && !dirtyTiles.contains(key)) completed++;
        }
        return Map.of("desired",surfaceDesired.size(),"terrainReady",terrain,"completed",completed,
                "pending",surfacePending.size(),"active",activeSurfaceBuilds.get(),
                "queuedHints",visibleSurfaceWork.size(),"previewHints",canopyWork.size(),"previewAdmissions",canopyAdmissions);
    }

    /** Diagnostics only. Retained counts carry age and cannot release loading admission. */
    Map<String, Object> loadingObservation() {
        var progress = loadingDisplayProgress;
        double age = loadingDisplayAt == 0 ? -1 : Math.max(0, System.nanoTime() - loadingDisplayAt) / 1e9;
        boolean fresh = loadingDisplayCurrent && progress == loadingProgress && age >= 0 && age <= 1 && !closed && !paused;
        return Map.ofEntries(Map.entry("coverageReady", progress.coverageReady()), Map.entry("coverageTotal", progress.coverageTotal()),
                Map.entry("targetReady", progress.targetReady()), Map.entry("targetTotal", progress.targetTotal()),
                Map.entry("surfaceReady", progress.surfaceReady()), Map.entry("surfaceTotal", progress.surfaceTotal()),
                Map.entry("waitingFor", fresh ? progress.waitingFor(95) : loadingDisplayAt == 0 ? "initializing" : "refreshing"),
                Map.entry("observedWaitingFor", progress.waitingFor(95)), Map.entry("readinessWaitingFor", loadingProgress.waitingFor(95)),
                Map.entry("fresh", fresh), Map.entry("ageSeconds", age));
    }

    private boolean terrainParentReady(PredictionTileKey key) {
        return voxyDetail(key) || ready.containsKey(key) || key.lod() == layout.levelCount()-1
                || ready.containsKey(new PredictionTileKey(key.dimension(), key.tileX() >> 1,
                        key.tileZ() >> 1, key.lod() + 1));
    }

    boolean localWorkAllowed(PredictionTileKey key, boolean surface) {
        return surface || terrainParentReady(key);
    }

    int targetCellAxis(PredictionTileKey key) {
        int base = baseTargetAxis(key);
        if (PredictionVisualQuality.control(key)) return base;
        int goal = visualTarget(key,ready.get(key),false);
        return goal == 0 ? base : Math.min(base,goal);
    }

    private int baseTargetAxis(PredictionTileKey key) {
        if (previewOnly(key)) return PredictionNearPreload.AXIS;
        if (voxyDetail(key)) return layout.cellAxis(key.lod());
        // The immutable map remains valid while replanning rebuilds terrainLeaves.
        int target = terrainTargets.getOrDefault(key, sampler.initialTerrainCellAxis(key.lod()));
        if (mediumCoverage.frontier().contains(key)) target = Math.max(mediumAxis(key), target);
        if (mediumCoveragePending && !PredictionWorkOrder.scoped(key, layout, buildFocus)
                && !(coverageEstablished() && ordinaryTargets.containsKey(key)
                    && nearbyDetail(key) && viewWork(key, false))
                && mediumCoverage.paths().contains(key) && (!mediumCoverage.frontier().contains(key)
                || mediumCoverageWork(key))) {
            return mediumAxis(key);
        }
        return Math.max(target, transitionTargets.getOrDefault(key, target));
    }

    /** One generation target shared by admission/reclaim and the worker. */
    int terrainCellAxis(PredictionTileKey key, PredictionTile resident, int target) {
        if (resident == null) return Math.min(sampler.initialTerrainCellAxis(key.lod()), target);
        int axis = Math.max(target, resident.cellAxis());
        // Repeated captures must still let current native demand refine. Bound
        // each dirty upgrade to one step; historical offscreen requests only
        // repair their existing grid until the view needs them again.
        boolean dirty = dirtyTiles.contains(key);
        if (resident.cellAxis() < axis && (dirty || !voxyDetail(key))) {
            boolean refine = !dirty || voxyDetail(key) && viewWork(key, false);
            axis = Math.min(axis, resident.cellAxis() * (refine ? 2 : 1));
        }
        return axis;
    }

    // Selected grids progress independently of adjacent in-flight previews.
    // The renderer retains parent coverage and stitches the resident surfaces;
    // waiting for neighbours here lets distant sampling block useful detail.
    synchronized Admission enqueue(PredictionTileKey key, int centerChunkX, int centerChunkZ, boolean surface) {
        return enqueue(key, centerChunkX, centerChunkZ, surface, false);
    }

    static PredictionDiskCache.Key diskKey(PredictionTileKey key) {
        return PredictionDiskCache.Key.terrain(key.tileX(), key.tileZ(), key.lod());
    }

    boolean startupCacheActive() {
        return startupCacheState.equals("restoring") && System.nanoTime() - startupCacheStarted < STARTUP_CACHE_NANOS;
    }

    private void updateStartupCache(long now) {
        if (!startupCacheState.equals("restoring")) return;
        boolean expired = now - startupCacheStarted >= STARTUP_CACHE_NANOS;
        if (!expired && (!cachePending.isEmpty() || !cacheCandidates.isEmpty() || diskCache.terrainProbesPending()
                || diskCache.readyProbeRevision() != scheduledProbeRevision || planning.schedule.pending())) return;
        startupCacheElapsed = now - startupCacheStarted;
        startupCacheState = expired ? "timeout" : "ready";
        startupGenerationPending = null;
    }

    private boolean canGenerateDuringStartup(PredictionTileKey key, boolean surface) {
        // A confirmed hole can make progress while metadata is being checked.
        // Once a restore can run, its read and Voxy handoff get the workers first.
        return !surface && cachePending.isEmpty() && cacheCandidates.isEmpty()
                && (startupGenerationPending == null || !pending.contains(startupGenerationPending))
                && mediumCoverage.paths().contains(key) && !ready.containsKey(key)
                && diskCache.terrainKnownMissing(diskKey(key));
    }

    private synchronized void restoreCached(int centerChunkX, int centerChunkZ) {
        int inspected = 0;
        int maxInspected = 32;
        long until = System.nanoTime() + 250_000L;
        while (!closed && !paused && cachePending.size() < CACHE_RESTORE_IN_FLIGHT && !cacheCandidates.isEmpty()
                && inspected++ < maxInspected && System.nanoTime() < until) {
            boolean fair = nearCacheAdmissions >= NEAR_WORK_BURST;
            PredictionTileKey key = fair ? cacheCandidates.removeLast() : cacheCandidates.removeFirst();
            if (effectivelyDesired(key) && !pending.contains(key)) {
                enqueue(key, centerChunkX, centerChunkZ, false, true);
                if (cachePending.contains(key)) nearCacheAdmissions = fair ? 0 : nearCacheAdmissions+1;
            }
        }
    }

    private record CacheProbe(PredictionTileKey key, int band, double distance) { }
    private void probeNearbyCache(Collection<PredictionTileKey> keys) {
        var ordered = new ArrayList<CacheProbe>(keys.size());
        for (var key : keys) ordered.add(new CacheProbe(key,viewBand(key),
                PredictionWorkOrder.orderingDistance(key,layout,cameraBlockX,cameraBlockZ,buildFocus)));
        ordered.sort(Comparator.comparingInt(CacheProbe::band).thenComparingDouble(CacheProbe::distance)
                .thenComparingInt(probe -> -probe.key().lod()));
        diskCache.probeTerrain(ordered.stream().map(probe -> diskKey(probe.key())).toList());
    }

    boolean cachedUpgrade(PredictionTileKey key) {
        PredictionTile tile = ready.get(key);
        Long retryAt = cacheMissUntil.get(key);
        return diskCache != null && (retryAt == null || System.nanoTime() - retryAt >= 0)
                && diskCache.cachedTerrainAxis(diskKey(key)) > (tile == null ? 0 : tile.cellAxis());
    }

    private boolean movementUpgrade(PredictionTileKey key, boolean surface) {
        return PredictionMotionPace.fastMoving() && !dirtyTiles.contains(key)
                && !PredictionWorkOrder.scoped(key, layout, buildFocus)
                && (surface || ready.containsKey(key));
    }

    private VssLodFocus reservedAim;
    private List<PredictionTileKey> zoomTurns = List.of();

    // Unified rendering has no ordinary scoped leaves. Use only visible L0 identities
    // already admitted by Voxy, never invent demand or bypass the shared build limits.
    private void refillNativeFocus(int cx, int cz, int limit) {
        if (!Objects.equals(reservedAim, buildFocus)) {
            reservedAim = buildFocus;
            int span = layout.tileBlocks(0);
            int x = (int)Math.floor(buildFocus.x()/span), z = (int)Math.floor(buildFocus.z()/span);
            var turns = new ArrayList<PredictionTileKey>(9);
            turns.add(new PredictionTileKey(dimension, x, z, 0));
            for (int dz=-1; dz<=1; dz++) for (int dx=-1; dx<=1; dx++) {
                if (dx==0 && dz==0) continue;
                var key = new PredictionTileKey(dimension, x+dx, z+dz, 0);
                if (PredictionWorkOrder.scoped(key,layout,buildFocus)) turns.add(key);
            }
            zoomTurns = turns;
        }
        for (var key : zoomTurns) {
            if (scopePending.size() >= limit) break;
            if (!voxyDetail(key) || pending.contains(key) || !desiredKeys.contains(key)
                    || !terrainBuildNeeded(key)) continue;
            var result = enqueue(key,cx,cz,false);
            if (result == Admission.QUEUED || result == Admission.CPU_BUSY) break;
        }
    }

    private synchronized void refillScope(int centerChunkX, int centerChunkZ) {
        int limit = PredictionWorkOrder.detailBuildLimit(executor.getCorePoolSize(), false, true);
        int inspected = 0; long until = System.nanoTime() + 250_000L;
        if (unifiedVoxy && !closed && !paused && buildFocus != null && scopePending.size() < limit)
            refillNativeFocus(centerChunkX, centerChunkZ, limit);
        while (!closed && !paused && buildFocus != null && scopePending.size() < limit && !scopeCandidates.isEmpty()
                && inspected++ < 32 && System.nanoTime() < until) {
            BuildRequest request = scopeCandidates.removeFirst();
            if (desiredKeys.contains(request.key()) && PredictionWorkOrder.scoped(request.key(), layout, buildFocus))
                enqueue(request.key(), centerChunkX, centerChunkZ, request.surface());
        }
    }

    private synchronized Admission enqueue(PredictionTileKey key, int centerChunkX, int centerChunkZ,
                                      boolean surface, boolean cacheOnly) {
        if (closed || paused) return Admission.DEFERRED;
        if (surface && !decorationAllowed(key)) return Admission.DEFERRED;
        Stage stage = cacheOnly ? (surface ? Stage.SURFACE_CACHE : Stage.CACHE)
                : (surface ? Stage.SURFACE : Stage.TERRAIN);
        if (reclaimAdmissionTarget != null && !key.equals(reclaimAdmissionTarget)) return deferAdmission(key, stage, Wait.RECLAIM);
        if (pending.contains(key)) return deferAdmission(key, stage, Wait.IN_FLIGHT);
        if (!generationReady) {
            if (surface) return Admission.DEFERRED;
            if (!cacheOnly) { return enqueue(key, centerChunkX, centerChunkZ, false, true); }
        }
        if (admissionBatch && waits.blocked(key, stage, stage == Stage.TERRAIN && key.equals(reservedRendererTurn))) return Admission.DEFERRED;
        if (!dimension.equals(key.dimension()) || key.lod() < 0 || key.lod() >= layout.levelCount()) return Admission.DEFERRED;
        if (voxyOwnedTiles.contains(key)) return Admission.DEFERRED;
        if (captureHandoff.blocked(key)) { detailEvent(key, "capture-wait"); return deferAdmission(key, stage, Wait.CAPTURE); }
        // Queued refinements can enter the preview window before admission. Do not
        // start disk probes or install backoffs for them. Keep holes and dirty repairs.
        if (!cacheOnly && previewOnly(key) && (surface || !terrainBuildNeeded(key))) return Admission.DEFERRED;
        // Surface recovery shares the existing bounded cache lane. Only cache
        // misses proceed to CPU/generation admission, once per content epoch.
        // Only the outer band skips recovery before preview. In the exact band a warm hit avoids scattering.
        if(surface && !cacheOnly && diskCache != null && unifiedVoxy && surfaceBuildReady(key)
                && !templatesOnly() && !(farRegion(key) && farTemplatePreview(key))
                && !new SurfaceCacheAttempt(captureEpochs.getOrDefault(key,0L),meshRevision.get(),surfaceSettings).equals(surfaceCacheAttempts.get(key))) {
            return enqueue(key,centerChunkX,centerChunkZ,true,true);
        }
        if (!cacheOnly && deferBackground(key, surface)) { detailEvent(key,"view-deferred");metrics.viewDeferredAdmissions.increment(); return deferAdmission(key, stage, Wait.VIEW); }
        if (cacheOnly && (cachePending.size() >= CACHE_RESTORE_IN_FLIGHT || (surface ? !surfaceBuildReady(key) : !cachedUpgrade(key)))) return deferAdmission(key, stage, Wait.CACHE);
        boolean idle = !cacheOnly && !surface && idleWork(key);
        if (idle && (!idleAdmissionReady() || !idlePending.isEmpty())) return deferAdmission(key, stage, Wait.IDLE);
        if (dirtyTiles.contains(key) && ready.containsKey(key) && captureRefresh.defer(key, System.nanoTime())) {
            detailEvent(key,"capture-debounce");metrics.captureRefreshDeferrals.increment();
            return deferAdmission(key, stage, Wait.CAPTURE);
        }
        if (!cacheOnly && !surface && diskCache != null) {
            if (cachedUpgrade(key)) { return enqueue(key,centerChunkX,centerChunkZ,false,true); }
            // Give warm-cache metadata a short head start. A busy write/probe queue
            // must not hold missing coverage indefinitely; the worker still validates
            // and restores any actual cached payload before sampling new terrain.
            if (diskCache.terrainProbePending(diskKey(key), 250_000_000L)) {detailEvent(key,"cache-probe");return deferAdmission(key, stage, Wait.PROBE);}
        }
        boolean openingGeneration = !cacheOnly && startupCacheActive();
        if (openingGeneration && !canGenerateDuringStartup(key, surface)) return deferAdmission(key, stage, Wait.STARTUP);
        if (!cacheOnly && !localWorkAllowed(key, surface)) return deferAdmission(key, stage, Wait.TERRAIN);
        if (surface && requireFreshParent(key)) return deferAdmission(key, stage, Wait.TERRAIN);
        if (surface && !surfaceBuildReady(key)) return deferAdmission(key, stage, Wait.SURFACE);
        if (!cacheOnly && !surface && !terrainBuildNeeded(key)) return Admission.DEFERRED;
        if (memoryBudget.exhausted(cacheOnly ? PredictionMemoryBudget.BuildKind.RESTORE
                : surface ? PredictionMemoryBudget.BuildKind.SURFACE : PredictionMemoryBudget.BuildKind.TERRAIN)) {
            return deferAdmission(key, stage, Wait.MEMORY);
        }
        // Ingest is not render residency. Keep the selected detail instead
        // of replacing captured surfaces with enormous coarse fallback slabs.
        if (!retryReady(key)) return deferAdmission(key, stage, Wait.RETRY);
        if (!surface && !cacheOnly && sampler.supportsLodGrid() && gridWaits.blocked(key, System.nanoTime(),
                captureEpochs.getOrDefault(key, 0L), meshRevision.get(), navigationGeneration))
            return deferAdmission(key, stage, Wait.RETRY);

        boolean scoped = !cacheOnly && PredictionWorkOrder.scoped(key, layout, buildFocus);
        if (scoped && scopePending.size() >= PredictionWorkOrder.detailBuildLimit(executor.getCorePoolSize(), false, true)) return deferAdmission(key, stage, Wait.SCOPE);
        if (!cacheOnly && !surface && previews.deferToPreview(key, scoped)) return Admission.DEFERRED;
        boolean visibleCompletion = !cacheOnly && surface && visibleSurface(key);
        boolean ordinary = !cacheOnly && !visibleCompletion && ordinaryRefinement(key);
        PredictionTile current = ready.get(key);
        if (!surface && !cacheOnly && unifiedVoxy && !scoped && nearPreload.radius() > 0
                && current != null && !cachedUpgrade(key)) {
            int span = layout.tileBlocks(key.lod());
            int axis = terrainCellAxis(key, current, targetCellAxis(key));
            if (PredictionDenseAdmission.upgrade(current, axis, span, dirtyTiles.contains(key))
                    && nearDenseTakeover(key, span)) {
                detailEvent(key, "dense-takeover");
                return deferAdmission(key, stage, Wait.RETRY);
            }
        }
        long ordinaryPending = ordinary ? refinementPending.stream().filter(k -> !idlePending.contains(k)).count() : 0;
        int ordinaryLimit = refinementLimit();
        if(ordinary && reserveForNearby(key, surface))ordinaryLimit=Math.max(1,ordinaryLimit-1);
        if (ordinary && ordinaryPending >= ordinaryLimit) return deferAdmission(key, stage, Wait.REFINEMENT);
        if (ordinary && movementUpgrade(key, surface)
                && refinementPending.stream().filter(k -> !idlePending.contains(k) && movementUpgrade(k, false)).count()
                    >= PredictionMotionPace.upgradeBuildLimit(executor.getCorePoolSize())) return deferAdmission(key, stage, Wait.MOTION);
        boolean background = !cacheOnly && !visibleCompletion && backgroundWork(key) && !requiredCoverage(key, surface);
        if (background && backgroundPending.size() >= backgroundLimit()) return deferAdmission(key, stage, Wait.BACKGROUND);
        if (!cacheOnly && !surface && previews.remoteTerrain(key, scoped, current, System.nanoTime())) {
            Gate.LEASE_YIELD.hit();
            return Admission.DEFERRED;
        }
        if (!cacheOnly && !surface && !scoped && current == null && !fairGenerationAdmission
                && !key.equals(reservedRendererTurn) && gpuPreviews.yieldToGpu(key)) return Admission.DEFERRED;
        failedAt.remove(key);
        deferredUntil.remove(key);
        // A reserved fair turn must survive both the executor heap and later
        // reprioritization. Repeated dirty parents retain the other three turns.
        int priority = cacheOnly ? -100 : fairGenerationAdmission ? FAIR_WORK_PRIORITY : workPriority(key, surface);
        double distance = PredictionWorkOrder.orderingDistance(key, layout, cameraBlockX, cameraBlockZ, buildFocus);
        VssLodLayout tileLayout = layout;
        // Queue capacity and executing capacity are separate. The worker acquires
        // its shared lease only when it starts; local generation may have changed.
        // Native-demand managers reserve current capacity so rejected queue tails
        // cannot consume the fair turn that the next completion should choose.
        boolean urgent = !idle && (urgentDirty(key)
                || visibleCompletion || !surface && voxyDetail(key)
                || !surface && (ready.get(key) == null || mediumCoverageWork(key))
                || PredictionWorkOrder.scoped(key, tileLayout, buildFocus));
        int queueLimit = Math.max(8, Math.min(32, executor.getCorePoolSize() * 4));
        ThreadPoolExecutor selectedExecutor = cacheOnly ? cacheExecutor : executor;
        PredictionCpuBudget.Reservation cpuReservation = cacheOnly ? null
                : unifiedVoxy ? cpuBudget.tryReserve(urgent, headroom.limit()) : cpuBudget.tryReserveQueued(urgent, queueLimit);
        if (!cacheOnly && cpuReservation == null) {
            detailEvent(key,"cpu-budget");metrics.admissionReasons[PredictionBuildMetrics.ADMIT_CPU_BUDGET].increment();
            // Preserve an urgent head across a shared capacity refusal. A refused
            // detail-only lane may still leave a slot for missing coverage.
            waits.defer(key, stage, Wait.CPU);
            return urgent ? Admission.CPU_BUSY : Admission.DEFERRED;
        }
        // Terrain upgrades of resident grids and decoration use the expensive
        // lane. Fresh coverage and finished-cache restores retain their own lane.
        boolean endInteriorDetail = key.dimension().equals(net.minecraft.world.level.Level.END) && voxyDetail(key);
        boolean needsDetail = !cacheOnly && (surface || endInteriorDetail || current != null && (voxyDetail(key)
                || Math.max(current.cellAxis(), Math.min(targetCellAxis(key), current.cellAxis() * 2))
                    > PredictionWorkOrder.PREVIEW_CELL_AXIS));
        PredictionBuildLifecycle.Slots buildSlots = needsDetail ? tryReserveBuildSlots(key,surface,surface && farCompletion(key)) : null;
        if (needsDetail && buildSlots == null) {
            detailEvent(key,"detail-slot");
            if (cpuReservation != null) cpuReservation.close();
            return deferAdmission(key, stage, Wait.DETAIL);
        }
        if (!reserveQueuedBuild(pending, selectedExecutor.getQueue(), key, priority, distance, MAX_PENDING, builds)) {
            if (cpuReservation != null) cpuReservation.close();
            if (buildSlots != null) buildSlots.close();
            return deferAdmission(key, stage, Wait.QUEUE);
        }
        if (!cacheOnly && !surface) previews.admitted(key);
        waits.admitted(key);
        detailEvent(key,cacheOnly?"cache-queued":"generation-queued");
        captureRefresh.started(key);
        if (background) backgroundPending.add(key);
        if (surface) surfacePending.add(key);
        if (ordinary) refinementPending.add(key);
        if (idle) idlePending.add(key);
        if (cacheOnly) cachePending.add(key);
        if (scoped) scopePending.add(key);
        try {
            var build = new PredictionTileBuild(this, key, stage, idle, scoped, cpuReservation, buildSlots);
            selectedExecutor.execute(new PredictionTask(key, priority, distance, surface, build, cpuReservation, buildSlots));
            if (!cacheOnly) {
                generationEnqueues++;
                if (unifiedVoxy && !surface && (current == null || key.lod() < wideGridLevel(sampler != null && sampler.stagedSurface()))) lastLocalAdmission = System.nanoTime();
            }
            if (surface) {
                surfaceHandoffs.remove(key);
                visibleSurfaceWork.remove(key);
                canopyWork.remove(key);
            }
            if (buildSlots!=null && buildSlots.farPreview) {
                canopyAdmissions++;
                nextCanopyTurn=generationEnqueues+3;
            }
            if (openingGeneration) startupGenerationPending = key;
            return Admission.QUEUED;
        } catch (RejectedExecutionException rejected) {
            if (cpuReservation != null) cpuReservation.close();
            if (buildSlots != null) buildSlots.close();
            builds.finish(key);
            dev.xantha.vss.common.VSSLogger.debug("VSS prediction executor rejected tile " + key);
            return Admission.DEFERRED;
        }
    }

    PredictionTileKey reclaimTargetForAdmission() {
        return reclaimAdmissionTarget;
    }

    // The reclaim target and its reservation must change in the same critical section.
    synchronized PredictionMemoryBudget.Reservation reserveWorkspace(PredictionTileKey key, boolean cacheOnly, boolean surface) {
        if (reclaimAdmissionTarget != null && !key.equals(reclaimAdmissionTarget)) return null;
        var reservation = cacheOnly ? memoryBudget.tryReserveRestore()
                : memoryBudget.tryReserveBuild(surface ? PredictionMemoryBudget.BuildKind.SURFACE
                : PredictionMemoryBudget.BuildKind.TERRAIN);
        if (reservation == null) {
            detailEvent(key, "memory-budget");
            metrics.admissionReasons[PredictionBuildMetrics.ADMIT_NO_RESERVATION].increment();
        } else if (key.equals(reclaimAdmissionTarget)) {
            reclaimAdmissionTarget = null;
        }
        return reservation;
    }

    /** Replace only unstarted lower-priority work; captures and active builds retain ownership. */
    static boolean reserveQueuedBuild(Set<PredictionTileKey> pending,
                                      java.util.concurrent.BlockingQueue<Runnable> queue,
                                      PredictionTileKey key, int priority, double distance, int maxPending) {
        return reserveQueuedBuild(pending, queue, key, priority, distance, maxPending, null);
    }

    private static boolean reserveQueuedBuild(Set<PredictionTileKey> pending,
                                      java.util.concurrent.BlockingQueue<Runnable> queue,
                                      PredictionTileKey key, int priority, double distance, int maxPending,
                                      PredictionBuildLifecycle<PredictionTileKey> lifecycle) {
        if (pending.contains(key)) return false;
        if (pending.size() >= maxPending) {
            PredictionTask worst = null;
            for (Runnable runnable : queue) {
                if (runnable instanceof PredictionTask task && task.key != null
                        && (worst == null || task.compareTo(worst) > 0)) worst = task;
            }
            if (worst == null || compareWork(priority, distance, key, worst.priority,
                    worst.distanceSquared, worst.key) >= 0 || !queue.remove(worst)) return false;
            worst.releaseAdmission();
            if (lifecycle == null) pending.remove(worst.key);
            else lifecycle.finish(worst.key);
        }
        return tryReservePending(pending, key, maxPending);
    }

    private static int compareWork(int priority, double distance, PredictionTileKey key,
                                   int otherPriority, double otherDistance, PredictionTileKey otherKey) {
        int order = Integer.compare(priority, otherPriority);
        if (order == 0) order = Double.compare(distance, otherDistance);
        if (order == 0 && key != null && otherKey != null) order = Integer.compare(otherKey.lod(), key.lod());
        return order;
    }

    static <T> boolean tryReservePending(Set<T> pending, T key, int maxPending) {
        if (pending == null || key == null || maxPending <= 0 || !pending.add(key)) {
            return false;
        }
        if (pending.size() <= maxPending) {
            return true;
        }
        pending.remove(key);
        return false;
    }

    private synchronized void pruneReady(int centerChunkX, int centerChunkZ) {
        if (retirementScan == null) retirementScan = ready.values().iterator();
        long now = System.nanoTime(), until = now + 1_000_000L;
        int checked = 0, retired = 0;
        while (retirementScan.hasNext() && checked++ < 64 && retired < 64 && System.nanoTime() < until) {
            var tile = retirementScan.next(); var key = tile.key();
            if (ready.get(key) != tile) continue;
            // Native rendering no longer needs a hand-off for a region entirely
            // outside the current horizon. Do not generate old-route ancestors
            // just to make that invisible region eligible for retirement.
            boolean pinned = unifiedVoxy && !desiredKeys.contains(key)
                    && outOfRetirementRange(key, layout, centerChunkX * 16, centerChunkZ * 16)
                    || shouldRetirePinned(key, ready.keySet(), desiredKeys, layout, centerChunkX * 16, centerChunkZ * 16);
            if (!pinned && !desiredKeys.contains(key) && outOfRetirementRange(key, layout, centerChunkX * 16, centerChunkZ * 16)
                    && key.lod() < layout.levelCount() - 1) {
                var fallback = firstMissingAncestor(key, ready.keySet(), layout);
                if (fallback != null) { queueFallbackAncestors(fallback, centerChunkX, centerChunkZ); retainedForFallback.incrementAndGet(); }
            }
            long lastUse = Math.max(tile.generatedAtNanos(), desiredGrace.getOrDefault(key, 0L));
            boolean outside = beyondHorizon(tile.baseBlockX(), tile.baseBlockZ(), tile.spanBlocks(),
                    centerChunkX * 16, centerChunkZ * 16, layout.maxDistanceBlocks() + RETIREMENT_MARGIN_BLOCKS);
            boolean stored = diskCache != null && canRetireStored(key, now - lastUse, effectivelyDesired(key),
                    storedTiles.contains(key), layout, outside);
            // Inactive pressure retirement needs a currently resident fallback;
            // optional displayed downgrades use reclaimPreparedWork instead.
            boolean pressure = !voxySource.retiring() && memoryBudget.reclaimTargetBytes() > 0 && !effectivelyDesired(key)
                    && !PredictionWorkOrder.scoped(key, layout, buildFocus) && coveredByAncestor(ready.keySet(), layout, key)
                    && surfaceFallbackReady(key);
            if (pinned || stored || pressure) {
                removeTile(key); fallbackKeys.remove(key); retired++; if (pinned) retiredOutOfRange.incrementAndGet();
            }
        }
        retirementChecks += checked;
        if (!retirementScan.hasNext()) retirementScan = null;
    }

    /** Scan and retirement both share a bounded client-tick time slice. */
    private synchronized void maintainCpuCache(int centerChunkX, int centerChunkZ, long now) {
        long timingStart = PredictionRenderTimings.start();
        try { maintainCpuCacheStep(centerChunkX, centerChunkZ, now); }
        finally { PredictionRenderTimings.end(PredictionRenderTimings.Stage.CPU_CACHE, timingStart); }
    }

    private void maintainCpuCacheStep(int centerChunkX, int centerChunkZ, long now) {
        if (memoryBudget.hasFixedAllowance()) return;
        if (cacheScan == null) {
            if (now < nextCacheMaintenance) return;
            cacheScan = ready.values().iterator(); cacheScanBytes = 0; cacheScanCandidates.clear();
        }
        long until = System.nanoTime() + 1_000_000L;
        int inspected = 0;
        while (cacheScan.hasNext() && inspected++ < 64 && System.nanoTime() < until) {
            PredictionTile tile = cacheScan.next();
            if (ready.get(tile.key()) != tile) continue;
            long retained = tile.retainedHeapBytes();
            var reservation = residentMemory.get(tile.key());
            if (reservation != null) reservation.accountResident(retained);
            if (!cacheEligible(tile, now)) continue;
            cacheScanBytes += retained;
            cacheScanCandidates.add(tile);
            if (cacheScanCandidates.size() > 64) cacheScanCandidates.poll();
        }
        cacheScanSlices++;
        if (cacheScan.hasNext()) return;
        cacheScan = null; nextCacheMaintenance = now + 2_000_000_000L;
        coldCacheBytes = cacheScanBytes;
        long reclaim = cpuCachePolicy.reclaim(coldCacheBytes);
        var cold = new ArrayList<>(cacheScanCandidates); cacheScanCandidates.clear();
        cold.sort(Comparator.comparingLong((PredictionTile tile) -> desiredGrace.getOrDefault(tile.key(), tile.generatedAtNanos()))
                .thenComparing(Comparator.comparingDouble((PredictionTile tile) -> distanceSquared(tile, centerChunkX, centerChunkZ)).reversed()));
        int removed = 0;
        for (PredictionTile tile : cold) {
            if (reclaim <= 0 || removed >= 8 || System.nanoTime() >= until) break;
            if (ready.get(tile.key()) != tile || !cacheEligible(tile, now)) continue;
            long retained = tile.retainedHeapBytes(); removeTile(tile.key()); removed++;
            reclaim -= retained; coldCacheBytes -= retained; coldCacheEvictions++; coldCacheReleasedBytes += retained;
        }
        if (reclaim > 0) nextCacheMaintenance = now;
    }

    private boolean cacheEligible(PredictionTile tile, long now) {
        var key = tile.key();
        long lastUse = Math.max(tile.generatedAtNanos(), desiredGrace.getOrDefault(key, 0L));
        boolean near = PredictionWorkOrder.distanceSquared(key, layout, cameraBlockX, cameraBlockZ) <= 256.0 * 256;
        return PredictionCpuCachePolicy.safe(effectivelyDesired(key), near,
                PredictionWorkOrder.scoped(key, layout, buildFocus), pending.contains(key), storedTiles.contains(key),
                coveredByAncestor(ready.keySet(), layout, key),
                tile.data().voxyTile.surfaceComplete() || tile.data().voxyTile.hasVegetation(), surfaceFallbackReady(key), now - lastUse);
    }

    /** Some cached plants do not prove that an ancestor can replace all of a
     * child's plants (or its completed empty placement) during in-range eviction. */
    private boolean surfaceFallbackReady(PredictionTileKey key) {
        var tile=ready.get(key);
        if(tile==null || !tile.data().voxyTile.surfaceComplete() && !tile.data().voxyTile.hasVegetation())return true;
        for (int lod = key.lod() + 1; lod < layout.levelCount(); lod++) {
            int shift = lod - key.lod();
            var parent = ready.get(new PredictionTileKey(dimension, key.tileX() >> shift, key.tileZ() >> shift, lod));
            if (parent != null && !parent.scopeOnly() && !dirtyTiles.contains(parent.key())
                    && parent.data().voxyTile.surfaceComplete()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Retires tiles that left the prediction horizon and whose region stays
     * covered by a resident ancestor.  Tiles inside the horizon are pinned
     * regardless of the desired set; the ancestor test guarantees the far
     * field never exposes a hole when a tile is finally dropped.
     */
    /** Queue a coarse chain from the root down; each child waits for its parent. */
    private synchronized void queueFallbackAncestors(PredictionTileKey nearest,
                                                       int centerChunkX, int centerChunkZ) {
        if (nearest == null || nearest.lod() < 0 || nearest.lod() >= layout.levelCount()) return;
        List<PredictionTileKey> chain = new ArrayList<>();
        for (int lod = nearest.lod(); lod < layout.levelCount(); lod++) {
            int shift = lod - nearest.lod();
            chain.add(new PredictionTileKey(nearest.dimension(), nearest.tileX() >> shift,
                    nearest.tileZ() >> shift, lod));
        }
        for (int i = chain.size() - 1; i >= 0; i--) {
            PredictionTileKey key = chain.get(i);
            if (voxyOwnedTiles.contains(key)) continue;
            if (ready.containsKey(key)) continue;
            if (fallbackKeys.add(key)) fallbackParentsQueued.incrementAndGet();
            desiredKeys.add(key);
            desiredGrace.put(key, System.nanoTime());
            if (!pending.contains(key)) enqueue(key, centerChunkX, centerChunkZ, false);
        }
    }

    /** Re-admits fallback parents on later planner ticks until they upload. */
    private synchronized void serviceFallbacks(int centerChunkX, int centerChunkZ, long now) {
        for (PredictionTileKey key : List.copyOf(fallbackKeys)) {
            if (key.lod() < 0 || key.lod() >= layout.levelCount()
                    || ready.containsKey(key)) {
                fallbackKeys.remove(key);
                continue;
            }
            if (!outOfRetirementRange(key, layout, (int) Math.floor(cameraBlockX), (int) Math.floor(cameraBlockZ))
                    && !pending.contains(key)) {
                // The current view no longer needs this hand-off.  A pending
                // task will self-cancel when its grace expires.
                fallbackKeys.remove(key);
                continue;
            }
            desiredKeys.add(key);
            desiredGrace.put(key, now);
            if (!pending.contains(key)) enqueue(key, centerChunkX, centerChunkZ, false);
        }
    }

    private long distanceSquared(PredictionTile tile, int centerChunkX, int centerChunkZ) {
        return distanceSquared(tile.key(), centerChunkX, centerChunkZ);
    }

    private long distanceSquared(PredictionTileKey key, int centerChunkX, int centerChunkZ) {
        int span = layout.tileBlocks(key.lod()) / 16;
        long dx = (long) key.tileX() * span + span / 2L - centerChunkX;
        long dz = (long) key.tileZ() * span + span / 2L - centerChunkZ;
        return dx * dx + dz * dz;
    }

    private PredictionTileKey keyFor(int chunkX, int chunkZ, int lod) {
        return keyFor(dimension, layout, chunkX, chunkZ, lod);
    }

    @Override
    public synchronized void close() {
        gpuPreviews.clear();
        previews.close();
        dispatch.close();
        canopyWork.clear(); visibleSurfaceWork.clear(); surfaceHandoffs.clear(); refinableSurfaces.clear();
        waits.clear();
        suspendedSamples.clear();
        denseAdmission.clear();
        gridWaits.clear();
        voxyDemand.clear();
        rangeBoundary.clear();
        lastVoxyDemand = Set.of();
        voxyDetailTargets.clear(); voxyDetailWork.clear(); nearbyRendererWork.clear();
        nearbyRendererGridWork.clear(); expansionWork.clear(); materialWork.clear(); rendererDemand = Map.of();
        rendererTurns = List.of(); rendererTurnCursor = 0;
        detailTraces.clear();
        parentSince.clear();
        voxySource.close();
        planning.invalidate();
        inputSnapshots.clear(); planningCandidates.clear();
        deferredCleanup = cacheMissCleanup = null; cacheScan = retirementScan = null; cacheScanCandidates.clear();
        coverageSpatial.clear(); coverageSpatialSize = 0;
        if (closed) return;
        closed = true;
        decorationUpdates.close();
        partialSurfaceRanges.clear();
        visibilityFeedback = lastScheduledVisibility = PredictionVisibilityFeedback.Snapshot.EMPTY;
        displayGoals = Map.of(); recentlyVisible.clear();
        viewBands = Map.of(); viewDependencies = Set.of();
        scheduledOccluded = Set.of();
        scheduledPlan = List.of(); scheduledLeaves = List.of(); nearTerrainGoals = List.of();
        meshRevision.incrementAndGet();
        ready.clear();
        coverageSpatial.clear(); coverageSpatialSize = 0; cacheScan = retirementScan = null; cacheScanCandidates.clear();
        coverageEpochs.clear();
        renderSnapshot = null;
        coverageHot.clear();
        publishedTiles = null; publishedEpochs = null;
        snapshotChanges.clear(); scopeFamilies.clear();
        // Release CPU reservations for tasks that never reached a worker.
        // Only tasks returned by shutdownNow are guaranteed not to have started.
        for (var pool : List.of(executor, cacheExecutor)) {
            for (Runnable task : pool.shutdownNow()) {
                if (task instanceof PredictionTask prediction) prediction.releaseAdmission();
            }
        }
        cacheMissUntil.clear();
        surfaceCacheAttempts.clear();
        ready.clear();
        coverageSpatial.clear(); coverageSpatialSize = 0; cacheScan = retirementScan = null; cacheScanCandidates.clear();
        residentMemory.values().forEach(PredictionMemoryBudget.Reservation::close);
        residentMemory.clear();
        pending.clear();
        cachePending.clear();
        cacheCandidates.clear();
        startupGenerationPending = null;
        scopePending.clear();
        scopeCandidates.clear(); preparedWork.clear(); preparedReclaim.clear(); clearValidatedReclaim(); reclaimTarget = reclaimAdmissionTarget = null; scheduledHints = Map.of();
        queuedRefresh = new Runnable[0]; queuedRefreshIndex = 0; scheduleAgain = false;
        backgroundPending.clear();
        surfacePending.clear();
        refinementPending.clear();
        idlePending.clear();
        idleResidents.clear();
        idleTargets = Map.of();
        ordinaryTargets = Map.of();
        idleAllowed = false;
        pendingCaptures.clear();
        pendingCaptureBytes = 0;
        activeCaptures.clear(); captureEdits.clear();
        if (diskCache != null && !supersededCaptures.isEmpty())
            diskCache.invalidateChunks(new it.unimi.dsi.fastutil.longs.LongOpenHashSet(supersededCaptures));
        localCaptures.clear();
        capturedTerrain.clear();
        latestCaptures.clear();
        captureVersions.clear();
        captureRetryAfter.clear();
        captureHandoff.clear();
        desiredKeys.clear();
        desiredGrace.clear();
        voxyOwnedTiles = Set.of();
        fallbackKeys.clear();
        terrainLeaves.clear();
        failedAt.clear();
        deferredUntil.clear();
        relief.clear();
        terrainTargets = Map.of();
        transitionTargets = Map.of();
        mediumCoverage = PredictionMediumCoverage.EMPTY;
        mediumCoveragePending = false;
        mediumCoverageLevelBias = 0;
        authoritativeCells.clear();
        editedCells.clear();
        pendingExclusions.clear();
        supersededCaptures.clear();
        captureEpochs.clear();
        captureRefresh.clear();
        dirtyTiles.clear();
        derivedRefresh.clear();
        localSurfaceEdits.clear();
        invalidatedSurfaces.clear();
        sampleCache.clear();
        storedTiles.clear();
        if (diskCache != null) diskCache.finishWrites();
        // Never wait for worker termination or disk I/O on the client thread.
        PredictionResources.retire(executor, sampleStore, sampler, cacheExecutor);
    }

    /** Invalidates in-flight publications without destroying reusable meshes. */
    void setPaused(boolean value) {
        if (closed || paused == value) return;
        synchronized (this) {
            if (closed || paused == value) return;
            paused = value;
            if (value) { previews.pause(); }
            waits.clear();
            refillGeneration = refillCache = false;
            meshRevision.incrementAndGet();
            planning.invalidate();
            selectionTicks = 0;
            // Leave running keys reserved until their finally blocks execute.
            // Clearing those keys here lets an obsolete job remove a new job's key.
            if (value) {
                preparedWork.clear(); preparedReclaim.clear(); clearValidatedReclaim(); reclaimAdmissionTarget = null;
                queuedRefresh = new Runnable[0]; queuedRefreshIndex = 0; scheduledHints = Map.of();
                activeBuildThreads.forEach(Thread::interrupt);
                cancelQueuedBuilds();
            }
        }
    }

    public record PredictionTileKey(ResourceKey<Level> dimension, int tileX, int tileZ, int lod) {
        @Override public int hashCode() {
            // Adjacent x/z pairs collide in the record's linear 31*x+z hash.
            // These keys dominate render residency and planning lookups.
            return PredictionKeyHash.hash(tileX,tileZ,lod) ^ dimension.hashCode();
        }
    }

    public record PredictionTile(PredictionTileKey key, int[] heights, int[] groundHeights,
                                 ClientColumnSample[] samples,
                                 PredictionVoxelData data,
                                 PredictionDepthBound depthBound,
                                 long generatedAtNanos, long revision,
                                 int cellAxis, int spacingBlocks, boolean scopeOnly) {
        long terrainRevision() { return data.terrainRevision < 0 ? revision : data.terrainRevision; }
        public PredictionTile(PredictionTileKey key, int[] heights, int[] groundHeights,
                              ClientColumnSample[] samples, PredictionVoxelData data, PredictionDepthBound depthBound,
                              long generatedAtNanos, long revision, int cellAxis, int spacingBlocks) {
            this(key, heights, groundHeights, samples, data, depthBound, generatedAtNanos, revision, cellAxis, spacingBlocks, false);
        }
        long retainedHeapBytes() {
            // Published meshes account for their single visual payload and seam
            // summary. Unprepared legacy fixtures still reserve the future payload.
            int sampleObjects = data.retainedSampleObjects < 0 ? samples.length : data.retainedSampleObjects;
            return 1024L + 4L * (heights.length + (groundHeights == heights ? 0 : groundHeights.length))
                    + 4L * samples.length + 104L * sampleObjects + data.retainedVolumeBytes
                    + data.retainedHeapBytes()
                    + 16L * cellAxis * cellAxis;
        }

        public int heightAt(int localBlockX, int localBlockZ) {
            int sampleX = Math.max(0, Math.min(cellAxis, Math.floorDiv(localBlockX, spacingBlocks)));
            int sampleZ = Math.max(0, Math.min(cellAxis, Math.floorDiv(localBlockZ, spacingBlocks)));
            return heights[sampleZ * (cellAxis + 1) + sampleX];
        }

        public int groundHeightAt(int localBlockX, int localBlockZ) {
            int sampleX = Math.max(0, Math.min(cellAxis, Math.floorDiv(localBlockX, spacingBlocks)));
            int sampleZ = Math.max(0, Math.min(cellAxis, Math.floorDiv(localBlockZ, spacingBlocks)));
            return groundHeights[sampleZ * (cellAxis + 1) + sampleX];
        }

        public int baseBlockX() {
            return key.tileX() * cellAxis * spacingBlocks;
        }

        public int baseBlockZ() {
            return key.tileZ() * cellAxis * spacingBlocks;
        }

        public int spanBlocks() {
            return cellAxis * spacingBlocks;
        }
    }

    static long pack(int chunkX, int chunkZ) {
        return (long) chunkX << 32 | (long) chunkZ & 0xFFFFFFFFL;
    }

    static final class PredictionTask implements Runnable, Comparable<PredictionTask> {
        private final PredictionTileKey key;
        private final int priority;
        private final double distanceSquared;
        private final boolean surface;
        private final Runnable delegate;
        private final PredictionCpuBudget.Reservation cpuReservation;
        private final PredictionBuildLifecycle.Slots buildSlots;

        PredictionTask(PredictionTileKey key, int priority, double distanceSquared, Runnable delegate) {
            this(key, priority, distanceSquared, false, delegate, null);
        }

        PredictionTask(PredictionTileKey key, int priority, double distanceSquared, boolean surface, Runnable delegate) {
            this(key, priority, distanceSquared, surface, delegate, null);
        }

        PredictionTask(PredictionTileKey key, int priority, double distanceSquared, boolean surface,
                       Runnable delegate, PredictionCpuBudget.Reservation cpuReservation) {
            this(key, priority, distanceSquared, surface, delegate, cpuReservation, null);
        }

        PredictionTask(PredictionTileKey key, int priority, double distanceSquared, boolean surface,
                       Runnable delegate, PredictionCpuBudget.Reservation cpuReservation, PredictionBuildLifecycle.Slots buildSlots) {
            this.key = key;
            this.priority = priority;
            this.distanceSquared = distanceSquared;
            this.surface = surface;
            this.delegate = delegate;
            this.cpuReservation = cpuReservation;
            this.buildSlots = buildSlots;
        }

        private PredictionTask(int priority, long distanceSquared, Runnable delegate) {
            this(null, priority, distanceSquared, false, delegate, null);
        }

        void releaseAdmission() {
            if (cpuReservation != null) cpuReservation.close();
            if (buildSlots != null) buildSlots.close();
        }

        @Override
        public void run() {
            delegate.run();
        }

        @Override
        public int compareTo(PredictionTask other) {
            // Use the same distance-to-tile bounds and parent tie break as
            // admission. Large roots have distant centres even beside the player.
            return compareWork(priority, distanceSquared, key,
                    other.priority, other.distanceSquared, other.key);
        }
    }
}
