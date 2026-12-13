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
                 Set<PredictionTileKey> refinable, PredictionDecorationRange range, Set<PredictionTileKey> pending) {
        Input(VssLodLayout layout, VssLodFocus focus, PredictionWorkView view,
                 double x, double y, double z, double pixels, double minY, double maxY,
                 int surfaceRadius, long revision, long navigation,
                 Set<PredictionTileKey> targets, Set<PredictionTileKey> surfaces,
                 Set<PredictionTileKey> surfaceReady, Set<PredictionTileKey> dirty,
                 RenderSnapshot residents, Map<PredictionTileKey,Integer> bands, int farRadius, boolean coverageEstablished,
                 Map<PredictionVoxySource.Detail, Long> rendererDemand, Map<PredictionTileKey, Long> parentSince) {
            this(layout,focus,view,x,y,z,pixels,minY,maxY,surfaceRadius,revision,navigation,targets,surfaces,
                    surfaceReady,dirty,residents,bands,farRadius,coverageEstablished,rendererDemand,parentSince,Set.of(),null,Set.of());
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
            if (PredictionWorkOrder.scoped(key,layout,focus)) return PredictionWorkView.VISIBLE;
            // Native requests outlive a planning snapshot. Rank against the current projection.
            return view == null ? PredictionWorkView.VISIBLE
                    : view.band(key,layout,focus,minY,maxY);
        }
    }
    private record Ranked(PredictionTileKey key, int band, int priority, double distance) { }
    record RendererTurn(PredictionTileKey key, long since) { }
    record Result(Input input, ArrayDeque<PredictionTileKey> terrainQueue, PredictionSurfaceQueue<PredictionTileKey> plants,
                  PredictionSurfaceQueue<PredictionTileKey> previews, List<PredictionTileKey> promotions,
                  ArrayDeque<PredictionTileKey> nearbyQueue, ArrayDeque<PredictionTileKey> gridQueue,
                  List<RendererTurn> rendererTurns) {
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
            boolean allowed=raw!=null && (input.range()==null || input.range().allows(raw.baseX(),raw.baseZ(),raw.span()));
            boolean outside=allowed && input.farRadius()>0 && input.layout().maxDistanceBlocks()>input.farRadius()
                    && PredictionFarPolicy.outside(input.x(),input.z(),raw.baseX(),raw.baseZ(),raw.span(),input.farRadius());
            boolean promote=allowed && !outside && raw.approximateDecorations();
            boolean farDemand=outside && tile.spacingBlocks()<=16 && (!raw.surfaceComplete() || raw.needsDecorationRefinement());
            if (promote && input.surfaceReady().contains(key)) promotions.add(key);
            if (input.pending().contains(key)) continue;
            boolean needsFinerGrid = tile == null || tile.cellAxis() < input.layout().cellAxis(key.lod());
            boolean needsTerrain = detail && (needsFinerGrid || dirty || PredictionSurfaceRefinement.pending(tile));
            boolean scoped=allowed && PredictionWorkOrder.scoped(key,input.layout(),input.focus());
            boolean farPreview=allowed && input.layout().trees() && PredictionFarPolicy.preview(raw,
                    input.x(),input.z(),input.farRadius(),scoped);
            boolean needsSurface=allowed && (!PredictionSurfaceRefinement.pending(tile) || farPreview) && !dirty
                    && (promote || !input.surfaceReady().contains(key))
                    // The exact-placement footprint limit does not apply to coarse templates.
                    && (promote || farDemand || farPreview || input.surfaces().contains(key) || detail && PredictionWorkOrder.surfaceEligible(key,
                        input.layout(),input.view(),input.focus(),input.x(),input.y(),input.z(),
                        input.surfaceRadius(),input.pixels(),input.minY(),input.maxY()));
            if (!needsTerrain && !needsSurface) continue;
            int band=input.band(key);
            double distance=PredictionWorkOrder.distanceSquared(key,input.layout(),input.x(),input.z());
            if(needsTerrain) terrain.add(new Ranked(key,band,PredictionWorkOrder.coveragePriority(distance,
                    tile==null ? 0 : tile.cellAxis(),false,0,
                    PredictionWorkOrder.nearbyVisibleDetail(key,input.layout(),distance,band),
                    input.coverageEstablished() || key.dimension().equals(net.minecraft.world.level.Level.END)),distance));
            if(needsSurface && band<=PredictionWorkView.BUFFER) {
                boolean completion=farDemand && raw.approximateDecorations() && !raw.surfaceComplete() && !raw.needsDecorationRefinement();
                plants.insert(key,new PredictionSurfaceQueue.Priority(band*2+(completion?1:0),scoped ? distance
                        : PredictionFarPolicy.surfaceDistance(distance,raw,input.farRadius())));
                if(farPreview && detail) previews.insert(key,new PredictionSurfaceQueue.Priority(band,distance));
            }
        }
        var comparator=Comparator.comparingInt(Ranked::band).thenComparingInt(Ranked::priority).thenComparingDouble(Ranked::distance)
                .thenComparingInt(r->r.key().lod()).thenComparingInt(r->r.key().tileX()).thenComparingInt(r->r.key().tileZ());
        terrain.sort(comparator);
        // Keep original native request times across replans. Check the age at admission
        // so a stationary view needs no timer or fresh sort to become eligible.
        var turns = new ArrayList<RendererTurn>();
        for (var candidate : terrain) {
            var key = candidate.key();
            if (candidate.band() > PredictionWorkView.BUFFER || PredictionWorkOrder.nearbyVisibleDetail(
                    key, input.layout(), candidate.distance(), candidate.band())) continue;
            Long since = input.rendererDemand().get(detail(key));
            if (since == null && candidate.band() == PredictionWorkView.VISIBLE) since = input.parentSince().get(key);
            if (since != null) turns.add(new RendererTurn(key, since));
        }
        turns.sort(Comparator.comparingLong(RendererTurn::since));
        // Reserve a turn for visible fine terrain even if the renderer is
        // still drawing an ancestor and has not requested this exact tile.
        var nearbyRenderer = terrain.stream()
                .filter(r -> visibleDetailTurn(r.key(), r.band()))
                .sorted(Comparator.comparingInt((Ranked r) -> (int) (Math.sqrt(r.distance()) / 128))
                        .thenComparingInt(r -> r.key().lod())
                        .thenComparing(r -> !input.rendererDemand().containsKey(detail(r.key())))
                        .thenComparingDouble(Ranked::distance)
                        .thenComparingLong(r -> input.rendererDemand().getOrDefault(detail(r.key()), Long.MAX_VALUE)))
                .map(Ranked::key).toList();
        var nearbyRendererGrids = nearbyRenderer.stream()
                .filter(key -> {
                    var tile = input.residents().tiles().get(key);
                    return tile == null || tile.cellAxis() < input.layout().cellAxis(key.lod());
                })
                .sorted(Comparator.comparingInt(PredictionTileKey::lod))
                .toList();
        var ordered=new ArrayDeque<PredictionTileKey>(terrain.size());
        for(var candidate:terrain) ordered.addLast(candidate.key());
        return new Result(input, ordered, plants, previews, promotions, new ArrayDeque<>(nearbyRenderer),
                new ArrayDeque<>(nearbyRendererGrids), List.copyOf(turns));
    }

    static boolean visibleDetailTurn(PredictionTileKey key, int band) {
        return key.lod() <= 3 && band == PredictionWorkView.VISIBLE;
    }

    static PredictionVoxySource.Detail detail(PredictionTileKey key) {
        return new PredictionVoxySource.Detail(key.tileX(), key.tileZ(), key.lod());
    }
}
