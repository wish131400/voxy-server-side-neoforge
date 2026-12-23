package dev.xantha.vss.client.prediction;

import java.util.*;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionTileManager.RenderSnapshot;

/** Pure candidate ranking. Completed resident demand stays pinned, but never enters the sort. */
final class PredictionVoxyWorkPreparation {
    record Input(VssLodLayout layout, VssLodFocus focus, PredictionWorkView view,
                 double x, double y, double z, double pixels, double minY, double maxY,
                 int surfaceRadius, long revision, long navigation,
                 Set<PredictionTileKey> targets, Set<PredictionTileKey> surfaces,
                 Set<PredictionTileKey> surfaceReady, Set<PredictionTileKey> dirty,
                 RenderSnapshot residents, Map<PredictionTileKey,Integer> bands, int farRadius, boolean coverageEstablished,
                 Map<PredictionVoxySource.Detail, Long> rendererDemand, Map<PredictionTileKey, Long> parentSince,
                 Set<PredictionTileKey> refinable, PredictionDecorationRange range, Set<PredictionTileKey> pending, PredictionNearPreload preload) {
        Input(VssLodLayout layout, VssLodFocus focus, PredictionWorkView view,
                 double x, double y, double z, double pixels, double minY, double maxY,
                 int surfaceRadius, long revision, long navigation,
                 Set<PredictionTileKey> targets, Set<PredictionTileKey> surfaces,
                 Set<PredictionTileKey> surfaceReady, Set<PredictionTileKey> dirty,
                 RenderSnapshot residents, Map<PredictionTileKey,Integer> bands, int farRadius, boolean coverageEstablished,
                 Map<PredictionVoxySource.Detail, Long> rendererDemand, Map<PredictionTileKey, Long> parentSince) {
            this(layout,focus,view,x,y,z,pixels,minY,maxY,surfaceRadius,revision,navigation,targets,surfaces,
                    surfaceReady,dirty,residents,bands,farRadius,coverageEstablished,rendererDemand,parentSince,Set.of(),null,Set.of(),PredictionNearPreload.OFF);
        }
        Input(VssLodLayout layout, VssLodFocus focus, PredictionWorkView view,
              double x, double y, double z, double pixels, double minY, double maxY,
              int surfaceRadius, long revision, long navigation, Set<PredictionTileKey> targets,
              Set<PredictionTileKey> surfaces, Set<PredictionTileKey> surfaceReady, Set<PredictionTileKey> dirty,
              RenderSnapshot residents, Map<PredictionTileKey, Integer> bands, int farRadius, boolean coverageEstablished,
              Map<PredictionVoxySource.Detail, Long> rendererDemand) {
            this(layout, focus, view, x, y, z, pixels, minY, maxY, surfaceRadius, revision, navigation,
                    targets, surfaces, surfaceReady, dirty, residents, bands, farRadius, coverageEstablished, rendererDemand, Map.of());
        }
        Input(VssLodLayout layout, VssLodFocus focus, PredictionWorkView view,
              double x, double y, double z, double pixels, double minY, double maxY,
              int surfaceRadius, long revision, long navigation, Set<PredictionTileKey> targets,
              Set<PredictionTileKey> surfaces, Set<PredictionTileKey> surfaceReady, Set<PredictionTileKey> dirty,
              RenderSnapshot residents, Map<PredictionTileKey, Integer> bands, int farRadius, boolean coverageEstablished) {
            this(layout, focus, view, x, y, z, pixels, minY, maxY, surfaceRadius, revision, navigation,
                    targets, surfaces, surfaceReady, dirty, residents, bands, farRadius, coverageEstablished, Map.of());
        }
        Input(VssLodLayout layout, VssLodFocus focus, PredictionWorkView view,
              double x, double y, double z, double pixels, double minY, double maxY,
              int surfaceRadius, long revision, long navigation, Set<PredictionTileKey> targets,
              Set<PredictionTileKey> surfaces, Set<PredictionTileKey> surfaceReady, Set<PredictionTileKey> dirty,
              RenderSnapshot residents, Map<PredictionTileKey, Integer> bands, int farRadius) {
            this(layout, focus, view, x, y, z, pixels, minY, maxY, surfaceRadius, revision,
                    navigation, targets, surfaces, surfaceReady, dirty, residents, bands, farRadius, false);
        }
        int band(PredictionTileKey key) {
            // Native requests outlive a planning snapshot. Rank against the current projection.
            return view == null ? PredictionWorkView.VISIBLE
                    : view.band(key,layout,focus,minY,maxY);
        }
    }
    private record Ranked(PredictionTileKey key, int band, int priority, double distance,
                          boolean nearby, boolean reserved, boolean grid, int ring, Long requested) { }
    private static final int MAX_DETAIL_LOD = 3;
    private static final Comparator<Ranked> TERRAIN_ORDER = Comparator.comparingInt(Ranked::band)
            .thenComparingInt(Ranked::priority).thenComparingDouble(Ranked::distance)
            .thenComparingInt(r -> r.key().lod()).thenComparingInt(r -> r.key().tileX())
            .thenComparingInt(r -> r.key().tileZ());
    private static final Comparator<Ranked> DETAIL_ORDER = Comparator.comparingInt(Ranked::ring)
            .thenComparingInt(r -> r.key().lod()).thenComparingInt(r -> r.requested() == null ? 1 : 0)
            .thenComparingDouble(Ranked::distance)
            .thenComparingLong(r -> r.requested() == null ? Long.MAX_VALUE : r.requested());
    record RendererTurn(PredictionTileKey key, long since) { }
    record Result(Input input, ArrayDeque<PredictionTileKey> terrainQueue, PredictionSurfaceQueue<PredictionTileKey> plants,
                  PredictionSurfaceQueue<PredictionTileKey> previews, List<PredictionTileKey> promotions,
                  ArrayDeque<PredictionTileKey> nearbyQueue, ArrayDeque<PredictionTileKey> gridQueue,
                  List<RendererTurn> rendererTurns, ArrayDeque<PredictionTileKey> expansionQueue,
                  ArrayDeque<PredictionTileKey> materialQueue) {
        List<PredictionTileKey> terrain() { return List.copyOf(terrainQueue); }
        List<PredictionTileKey> nearbyRendererTerrain() { return List.copyOf(nearbyQueue); }
        List<PredictionTileKey> nearbyRendererGrids() { return List.copyOf(gridQueue); }
        List<PredictionTileKey> surfaces() { return List.copyOf(plants); }
    }
    static Result build(Input input) {
        var terrain = new ArrayList<Ranked>();
        var plants = PredictionSurfaceQueue.<PredictionTileKey>preparing();
        var previews = PredictionSurfaceQueue.<PredictionTileKey>preparing();
        var promotions = new ArrayList<PredictionTileKey>();
        // Walk the shared snapshots directly. Older resident previews can enter the exact band
        // even after the native renderer stopped requesting their LOD.
        var groups = List.of(input.targets(), input.surfaces(), input.refinable());
        for (int group=0; group<groups.size(); group++) for (var key : groups.get(group)) {
            if (group>0 && input.targets().contains(key) || group>1 && input.surfaces().contains(key)) continue;
            if (key.lod()<0 || key.lod()>=input.layout().levelCount()) continue;
            var tile=input.residents().tiles().get(key);
            boolean dirty=input.dirty().contains(key), detail=group==0;
            var raw=tile==null ? null : tile.data().voxyTile;
            boolean previewOnly = input.preload().covers(key, input.layout());
            // A queued tile can only affect promotions. Dirty tiles cannot start decoration.
            boolean pending = input.pending().contains(key);
            if ((pending || dirty && !detail) && (raw == null || !raw.approximateDecorations())) continue;
            boolean allowed=!previewOnly && raw!=null && (input.range()==null || input.range().allows(raw.baseX(),raw.baseZ(),raw.span()));
            boolean outside=allowed && (input.farRadius()==PredictionFarPolicy.TEMPLATES_ONLY || input.farRadius()>0 && input.layout().maxDistanceBlocks()>input.farRadius()
                    && PredictionFarPolicy.outside(input.x(),input.z(),raw.baseX(),raw.baseZ(),raw.span(),input.farRadius()));
            boolean promote=allowed && !outside && raw.approximateDecorations();
            boolean farDemand=outside && tile.spacingBlocks()<=16 && (!raw.surfaceComplete() || raw.needsDecorationRefinement());
            boolean ready = allowed && input.surfaceReady().contains(key);
            if (promote && ready) promotions.add(key);
            if (pending) continue;
            boolean checkSurface = allowed && !dirty && (promote || !ready);
            if (!detail && !checkSurface) continue;
            boolean needsFinerGrid = tile == null || tile.cellAxis() < (previewOnly
                    ? PredictionNearPreload.AXIS : input.layout().cellAxis(key.lod()));
            boolean checkTerrain = detail && !needsFinerGrid && !dirty && !previewOnly;
            boolean refining = (checkTerrain || checkSurface) && PredictionSurfaceRefinement.pending(tile);
            boolean needsTerrain = detail && (needsFinerGrid || dirty || !previewOnly && refining);
            if (!needsTerrain && !checkSurface) continue;
            boolean scoped=input.focus()!=null && PredictionWorkOrder.scoped(key,input.layout(),input.focus());
            boolean farPreview=checkSurface && input.layout().trees() && PredictionFarPolicy.preview(raw,
                    input.x(),input.z(),input.farRadius(),scoped);
            boolean needsSurface=checkSurface && (!refining || farPreview)
                    // The exact-placement footprint limit does not apply to coarse templates.
                    && (promote || farDemand || farPreview || input.surfaces().contains(key) || detail && PredictionWorkOrder.surfaceEligible(key,
                        input.layout(),input.view(),input.focus(),input.x(),input.y(),input.z(),
                        input.surfaceRadius(),input.pixels(),input.minY(),input.maxY()));
            Long nativeRequest = needsTerrain && !input.rendererDemand().isEmpty() ? input.rendererDemand().get(detail(key)) : null;
            if (needsTerrain && nativeRequest == null && !dirty && !scoped && !previewOnly && !promote
                    && !input.surfaces().contains(key) && (!allowed || ready || farPreview)
                    && PredictionVisualQuality.stillSatisfied(tile,input.view(),input.layout(),input.minY(),input.maxY(),
                            input.pixels(),input.x(),input.z(),input.preload())) needsTerrain = false;
            if (!needsTerrain && !needsSurface) continue;
            int band=input.band(key);
            double distance=PredictionWorkOrder.distanceSquared(key,input.layout(),input.x(),input.z());
            if (needsTerrain) {
                boolean nearby = PredictionWorkOrder.nearbyVisibleDetail(key, input.layout(), distance, band);
                int priority = PredictionWorkOrder.coveragePriority(distance, tile == null ? 0 : tile.cellAxis(),
                        false, 0, nearby, input.coverageEstablished() || key.dimension().equals(net.minecraft.world.level.Level.END));
                boolean visibleDetail = visibleDetailTurn(key, band);
                // Preload admission uses a smaller grid; the renderer still needs the full layout grid.
                boolean grid = visibleDetail && (previewOnly
                        ? tile == null || tile.cellAxis() < input.layout().cellAxis(key.lod()) : needsFinerGrid);
                Long requested = band <= PredictionWorkView.BUFFER ? nativeRequest : null;
                // Keep covered peripheral guesses in the ordinary queue for eventual completion.
                // Never displace first coverage, repairs, or renderer/ancestor demand from reserved turns.
                boolean reserved = visibleDetail && (tile == null || dirty || nearby || scoped || previewOnly
                        || requested != null
                        || !input.coverageEstablished() || input.view() == null || !input.view().hasProjection()
                        || input.view().refinementFocus(key, input.layout(), input.minY(), input.maxY())
                        || tile.cellAxis() < PredictionScreenDetail.targetAxis(input.view().projectedSize(key,
                                input.layout(), input.minY(), input.maxY(), input.pixels()), input.layout()));
                terrain.add(new Ranked(key, band, priority, distance, nearby, reserved, grid,
                        reserved ? (int) (Math.sqrt(distance) / 128) : 0, requested));
            }
            if(needsSurface && band<=PredictionWorkView.BUFFER) {
                boolean completion=farDemand && raw.approximateDecorations() && !raw.surfaceComplete() && !raw.needsDecorationRefinement();
                plants.insert(key,new PredictionSurfaceQueue.Priority(band*2+(completion?1:0),scoped ? distance
                        : PredictionFarPolicy.surfaceDistance(distance,raw,input.farRadius())));
                if(farPreview && detail) previews.insert(key,new PredictionSurfaceQueue.Priority(band,distance));
            }
        }
        terrain.sort(TERRAIN_ORDER);
        var ordered = new ArrayDeque<PredictionTileKey>(terrain.size());
        var details = new ArrayList<Ranked>();
        // Keep original native request times across replans. Check the age at admission
        // so a stationary view needs no timer or fresh sort to become eligible.
        var turns = new ArrayList<RendererTurn>();
        for (var candidate : terrain) {
            var key = candidate.key();
            ordered.addLast(key);
            if (candidate.reserved()) details.add(candidate);
            if (candidate.band() > PredictionWorkView.BUFFER || candidate.nearby()) continue;
            Long since = candidate.requested();
            // Age is a tie breaker for useful work, not evidence of visual demand.
            // A covered peripheral guess must not take a reserved turn just by waiting.
            if (since == null && candidate.band() == PredictionWorkView.VISIBLE
                    && (key.lod() > MAX_DETAIL_LOD || candidate.reserved() && middleTurn(key, candidate.distance())))
                since = input.parentSince().get(key);
            if (since != null) turns.add(new RendererTurn(key, since));
        }
        turns.sort(Comparator.comparingLong(RendererTurn::since));
        // Reserve a turn for visible fine terrain even if the renderer is
        // still drawing an ancestor and has not requested this exact tile.
        details.sort(DETAIL_ORDER);
        var nearbyRenderer = new ArrayDeque<PredictionTileKey>(details.size());
        // Stable LOD buckets retain detail order within each level without another sort.
        var grids = new ArrayList<List<PredictionTileKey>>(MAX_DETAIL_LOD + 1);
        for (int lod = 0; lod <= MAX_DETAIL_LOD; lod++) grids.add(new ArrayList<>());
        for (var candidate : details) {
            nearbyRenderer.addLast(candidate.key());
            if (candidate.grid()) grids.get(candidate.key().lod()).add(candidate.key());
        }
        var gridQueue = new ArrayDeque<PredictionTileKey>(details.size());
        for (var level : grids) gridQueue.addAll(level);
        // Bounded turns consume these queues, not an extra pool. Rebuild order from the
        // last terrain publication so frequent replans cannot keep returning the same head.
        var expansion = new ArrayList<PredictionTileKey>();
        var material = new ArrayList<PredictionTileKey>();
        for (var candidate : details) {
            var key = candidate.key();
            if (candidate.grid()) {
                if (candidate.distance() > (double) PredictionWorkOrder.SCOPED_RADIUS_BLOCKS
                        * PredictionWorkOrder.SCOPED_RADIUS_BLOCKS) expansion.add(key);
            } else if (!input.dirty().contains(key) && !input.preload().covers(key,input.layout())
                    && (candidate.nearby() || candidate.requested() != null)) material.add(key);
        }
        Comparator<PredictionTileKey> oldest = Comparator.comparingLong(k -> input.parentSince().getOrDefault(k, Long.MAX_VALUE));
        expansion.sort(oldest);
        material.sort(oldest);
        return new Result(input, ordered, plants, previews, promotions, nearbyRenderer, gridQueue,
                List.copyOf(turns), new ArrayDeque<>(expansion), new ArrayDeque<>(material));
    }

    static boolean middleTurn(PredictionTileKey key, double distanceSquared) {
        return key.lod() <= MAX_DETAIL_LOD && distanceSquared <= PredictionWorkOrder.LOCAL_COVERAGE_SQUARED;
    }

    static boolean visibleDetailTurn(PredictionTileKey key, int band) {
        return key.lod() <= MAX_DETAIL_LOD && band == PredictionWorkView.VISIBLE;
    }

    static PredictionVoxySource.Detail detail(PredictionTileKey key) {
        return new PredictionVoxySource.Detail(key.tileX(), key.tileZ(), key.lod());
    }
}
