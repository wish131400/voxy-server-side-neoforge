package dev.xantha.vss.client.prediction;

import java.util.*;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;

/** Sampling look-ahead only. Native Voxy still owns mesh subdivision and drawing. */
final class PredictionVoxyViewDemand {
    private record Leaf(PredictionTileKey key, double distance) {}

    static List<PredictionTileKey> build(PredictionVoxySource.DetailInput input) {
        return build(input, false);
    }

    static List<PredictionTileKey> build(PredictionVoxySource.DetailInput input, boolean settled) {
        if (input.view()==null || !input.view().hasProjection()) return List.of();
        var result=new ArrayList<Leaf>();
        int top=input.layout().levelCount()-1, span=input.layout().tileBlocks(top);
        int radius=input.layout().maxDistanceBlocks();
        for(int z=(int)Math.floor((input.z()-radius)/span);z<=(int)Math.floor((input.z()+radius)/span);z++)
            for(int x=(int)Math.floor((input.x()-radius)/span);x<=(int)Math.floor((input.x()+radius)/span);x++)
                collect(input,new PredictionTileKey(input.dimension(),x,z,top),result,settled);
        result.sort(Comparator.comparingDouble(Leaf::distance).thenComparingInt(leaf -> leaf.key().lod()));
        return result.stream().map(Leaf::key).toList();
    }
    static List<PredictionTileKey> appendExtra(List<PredictionTileKey> ordinary, List<PredictionTileKey> finer) {
        var merged = new LinkedHashSet<>(ordinary);
        merged.addAll(finer);
        return List.copyOf(merged);
    }

    private static void collect(PredictionVoxySource.DetailInput input,PredictionTileKey key,List<Leaf> result,boolean settled) {
        var layout=input.layout();var view=input.view();
        double distance = PredictionWorkOrder.distanceSquared(key,layout,input.x(),input.z());
        if(distance > (double)layout.maxDistanceBlocks()*layout.maxDistanceBlocks()
                || !view.visible(key,layout,input.minY(),input.maxY())) return;
        // LOD zero cannot split; above four the Voxy limit always forces a split.
        if (key.lod() <= 4 && (key.lod() == 0 || !split(input, key, settled))) {
            int rank = zoomRank(key, layout, input.focus());
            result.add(new Leaf(key, rank < 0 ? rank : distance));
            return;
        }
        for(int z=0;z<2;z++)for(int x=0;x<2;x++)
            collect(input,new PredictionTileKey(key.dimension(),key.tileX()*2+x,key.tileZ()*2+z,key.lod()-1),result,settled);
    }

    // Separate zoom turns from the ordinary visible band. Camera distance would
    // otherwise demote the crosshair behind every nearer visible source tile.
    static int zoomRank(PredictionTileKey key, VssLodLayout layout, VssLodFocus focus) {
        if (focus == null || key.lod() != 0 || !PredictionWorkOrder.scoped(key, layout, focus)) return 0;
        int span = layout.tileBlocks(0);
        return key.tileX() == (int)Math.floor(focus.x()/span)
                && key.tileZ() == (int)Math.floor(focus.z()/span) ? -2 : -1;
    }

    private static boolean split(PredictionVoxySource.DetailInput input, PredictionTileKey key, boolean settled) {
        var layout=input.layout();var view=input.view();
        // Native Voxy bypasses the ordinary LOD planner. Split only the visible
        // centre patch all the way to the existing one-block source level.
        if (PredictionWorkOrder.scoped(key, layout, input.focus())) return true;
        double projected=view.projectedSize(key,layout,input.minY(),input.maxY(),0);
        boolean plants=layout.trees() && projected*8/layout.tileBlocks(key.lod())>3;
        // Full 64-cell tiles are the shared source unit. Do not generate a second
        // mesh hierarchy: submit the required horizontal sample identities to
        // the same bounded queue as GPU requests, including unseeded regions.
        double threshold = layout.pixelThreshold();
        if (projected > threshold || plants && !PredictionWorkOrder.surfaceTile(key,layout)) return true;
        return settled && layout.refineWhenIdle() && projected > threshold * .5 && projected <= threshold
                && (PredictionWorkOrder.scoped(key,layout,input.focus())
                    || view.refinementFocus(key,layout,input.minY(),input.maxY()));
    }
}
