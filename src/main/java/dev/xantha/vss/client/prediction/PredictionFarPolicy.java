package dev.xantha.vss.client.prediction;

/** Whole-footprint distance test. The promotion band starts exact work before the inner boundary. */
final class PredictionFarPolicy {
    // Distinct from zero (templates disabled). Shared with asynchronous work snapshots.
    static final int TEMPLATES_ONLY = -1;
    static final int PROMOTION_BLOCKS=256;
    static final int DIRECT_BLOCKS=24*16;
    private static final int COVERAGE_LEAD=12*16;

    static boolean preview(PredictionVoxySource.Tile tile,double cameraX,double cameraZ,int exactRadius,boolean scoped) {
        // Terrain may still be on its first 8x8 grid. Only LODs with a final step <=16 get templates.
        if(exactRadius==0 || tile==null || tile.span()>1024 || tile.step()>128) return false;
        double distance=distanceSquared(cameraX,cameraZ,tile.baseX(),tile.baseZ(),tile.span());
        if(exactRadius==TEMPLATES_ONLY || outside(distance,exactRadius)) return !tile.approximateDecorations()
                ? !tile.surfaceComplete() : tile.needsDecorationRefinement();
        // In the exact band only fill bare, bounded tiles once. Never scatter over partial real plants.
        return !scoped && distance>DIRECT_BLOCKS*DIRECT_BLOCKS && tile.span()<=PredictionWorkOrder.MAX_SURFACE_TILE_BLOCKS
                && !tile.surfaceComplete() && !tile.approximateDecorations() && !tile.hasVegetation();
    }

    static double surfaceDistance(double distanceSquared,PredictionVoxySource.Tile tile,int exactRadius) {
        if(tile==null || !tile.approximateDecorations() || !tile.hasVegetation() || exactRadius<=0
                || distanceSquared<=DIRECT_BLOCKS*DIRECT_BLOCKS || outside(distanceSquared,exactRadius)) return distanceSquared;
        double delayed=Math.sqrt(distanceSquared)+COVERAGE_LEAD;
        return delayed*delayed;
    }

    static boolean outside(double cameraX,double cameraZ,int x,int z,int span,int exactRadius) {
        return outside(distanceSquared(cameraX,cameraZ,x,z,span),exactRadius);
    }
    private static boolean outside(double distanceSquared,int exactRadius) {
        double radius=(double)exactRadius+PROMOTION_BLOCKS;
        return distanceSquared>radius*radius;
    }
    private static double distanceSquared(double cameraX,double cameraZ,int x,int z,int span) {
        double dx=Math.max(Math.max(x-cameraX,cameraX-((double)x+span)),0);
        double dz=Math.max(Math.max(z-cameraZ,cameraZ-((double)z+span)),0);
        return dx*dx+dz*dz;
    }
    private PredictionFarPolicy() { }
}
