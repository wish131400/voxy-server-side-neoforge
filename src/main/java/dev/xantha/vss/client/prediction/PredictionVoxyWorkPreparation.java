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
                 Map<PredictionVoxySource.Detail, Long> rendererDemand) {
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
    record Result(Input input, List<PredictionTileKey> terrain, List<PredictionTileKey> surfaces,
                  List<PredictionTileKey> nearbyRendererTerrain, List<PredictionTileKey> nearbyRendererGrids) { }
    static Result build(Input input) {
        var terrain = new ArrayList<Ranked>(); var surfaces = new ArrayList<Ranked>();
        var candidates = new HashSet<>(input.targets()); candidates.addAll(input.surfaces());
        for (var key : candidates) {
            if (key.lod()<0 || key.lod()>=input.layout().levelCount()) continue;
            var tile=input.residents().tiles().get(key);
            boolean dirty=input.dirty().contains(key), detail=input.targets().contains(key);
            boolean needsFinerGrid = tile == null || tile.cellAxis() < input.layout().cellAxis(key.lod());
            boolean needsTerrain = detail && (needsFinerGrid || dirty || PredictionSurfaceRefinement.pending(tile));
            boolean farPreview=tile!=null && PredictionFarPolicy.preview(tile.data().voxyTile,input.x(),input.z(),input.farRadius());
            boolean needsSurface=tile!=null && (!PredictionSurfaceRefinement.pending(tile) || farPreview) && !dirty && !input.surfaceReady().contains(key)
                    && (input.surfaces().contains(key) || detail && PredictionWorkOrder.surfaceEligible(key,
                        input.layout(),input.view(),input.focus(),input.x(),input.y(),input.z(),
                        input.surfaceRadius(),input.pixels(),input.minY(),input.maxY()));
            if (!needsTerrain && !needsSurface) continue;
            int band=input.band(key);
            double distance=PredictionWorkOrder.distanceSquared(key,input.layout(),input.x(),input.z());
            var ranked=new Ranked(key,band,PredictionWorkOrder.coveragePriority(distance,
                    tile==null ? 0 : tile.cellAxis(),false,0,
                    needsTerrain && PredictionWorkOrder.nearbyVisibleDetail(key,input.layout(),distance,band),
                    input.coverageEstablished() || key.dimension().equals(net.minecraft.world.level.Level.END)),distance);
            if(needsTerrain)terrain.add(ranked);
            if(needsSurface && band<=PredictionWorkView.BUFFER)surfaces.add(ranked);
        }
        var comparator=Comparator.comparingInt(Ranked::band).thenComparingInt(Ranked::priority).thenComparingDouble(Ranked::distance)
                .thenComparingInt(r->r.key().lod()).thenComparingInt(r->r.key().tileX()).thenComparingInt(r->r.key().tileZ());
        terrain.sort(comparator);surfaces.sort(comparator);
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
        return new Result(input, terrain.stream().map(Ranked::key).toList(),
                surfaces.stream().map(Ranked::key).toList(), nearbyRenderer, nearbyRendererGrids);
    }

    static boolean visibleDetailTurn(PredictionTileKey key, int band) {
        return key.lod() <= 3 && band == PredictionWorkView.VISIBLE;
    }

    static PredictionVoxySource.Detail detail(PredictionTileKey key) {
        return new PredictionVoxySource.Detail(key.tileX(), key.tileZ(), key.lod());
    }
}
