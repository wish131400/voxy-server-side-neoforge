package dev.xantha.vss.client.prediction;

import java.util.function.BooleanSupplier;
import java.util.function.LongPredicate;

/** World-owned distant decoration context. Approximate placements never enter exact surface/disk caches. */
final class PredictionFarDecorations {
    static boolean supported(ClientTerrainSampler terrain) {
        return terrain.supportsFarDecorations();
    }
    private final ClientTerrainSampler terrain;
    private volatile PredictionVegetation vegetation;
    private volatile PredictionTemplateStructures structures;

    private PredictionTemplateStructures structures() {
        var value = structures;
        if (value != null) return value;
        synchronized (this) {
            if (structures == null) structures = new PredictionTemplateStructures(terrain);
            return structures;
        }
    }
    private volatile PredictionFarDecoration models;
    private PredictionFarDecoration initializingModels;
    private final java.util.concurrent.atomic.LongAdder woodyAnchors=new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder scatteredBoxes=new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder builds=new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder nanos=new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder previews=new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder previewNanos=new java.util.concurrent.atomic.LongAdder();
    private final GpuPlantQueue gpuPlants;
    PredictionFarDecorations(ClientTerrainSampler terrain) { this(terrain,null); }
    PredictionFarDecorations(ClientTerrainSampler terrain,GpuPlantQueue gpuPlants) {
        this.gpuPlants=gpuPlants;
        this.terrain=terrain;
    }
    private PredictionVegetation vegetation() {
        var value=vegetation;
        if(value!=null)return value;
        synchronized(this) {
            if(vegetation==null)vegetation=new PredictionVegetation(terrain,null,true);
            return vegetation;
        }
    }
    private PredictionFarDecoration models(BooleanSupplier current) {
        var value=models;
        if(value!=null)return value;
        synchronized(this) {
            if (models == null) {
                if (initializingModels == null) initializingModels = new PredictionFarDecoration(terrain, true, 8);
                initializingModels.initialize(current);
                models = initializingModels;
                initializingModels = null;
            }
            return models;
        }
    }
    PredictionVoxySource.Tile build(PredictionVoxySource.Tile base,
            dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities,boolean trees,
            LongPredicate captured,BooleanSupplier current) {
        // Interior templates already cover every sampled floor. Full placement uses
        // its own volume outside this approximation scope when the tile moves closer.
        return build(base,cities,trees,captured,current,true,null,
                base.key().dimension().equals(net.minecraft.world.level.Level.NETHER));
    }
    /** Publish template coverage without executing the remaining exact placement graph. */
    PredictionVoxySource.Tile preview(PredictionVoxySource.Tile base,
            dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities,boolean trees,
            LongPredicate captured,BooleanSupplier current) {
        return preview(base,null,cities,trees,captured,current);
    }
    PredictionVoxySource.Tile preview(PredictionVoxySource.Tile base, ClientColumnSample[] ground,
            dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities,boolean trees,
            LongPredicate captured,BooleanSupplier current) {
        return build(base,cities,trees,captured,current,false,ground,false);
    }
    PredictionVoxySource.Tile templatesOnly(PredictionVoxySource.Tile base,
            dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities, boolean trees,
            LongPredicate captured, BooleanSupplier current) {
        return build(base,cities,trees,captured,current,true,null,true);
    }
    private PredictionVoxySource.Tile build(PredictionVoxySource.Tile base,
            dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities,boolean trees,
            LongPredicate captured,BooleanSupplier current,boolean complete,ClientColumnSample[] ground,boolean templatesOnly) {
        long start=System.nanoTime();
        var session=models(current).session();
        try(var scope=session.enter(current,PredictionCityGeometry.templateExclusions(cities,base,captured),base)) {
            boolean regenerate=templatesOnly || !base.approximateDecorations() || base.needsDecorationRefinement()
                    // A coarse preview used resident columns, not the final anchor sampler.
                    || complete && !base.surfaceComplete() && base.decorationStep() >= 4
                    || PredictionDecorationRange.partial(base);
            // A busy neighbouring chunk can defer the entire build. Resolve it before projecting crowns.
            var fallback = templatesOnly && PredictionTemplateStructures.eligible(base.span(), base.step())
                    ? structures().tile(base, captured, current)
                    : complete && !templatesOnly && !base.surfaceComplete() ? vegetation().tileForRendering(base.baseX(),base.baseZ(),base.span(),1,trees,captured,current)
                    : PredictionVegetation.Tile.EMPTY;
            if (trees && regenerate) {
                // Java has no batched anchor sampler. Reuse this tile's materials and biomes
                // at every spacing instead of running the density graph for each candidate.
                if (templatesOnly || terrain.floatingTerrain() || !(terrain instanceof RustTerrainSampler rust) || !complete && base.step() >= 4)
                    session.usePreviewGround();
                else if (!complete && ground != null)
                    session.useAnchorGrid(rust, ground);
            }
            if (gpuPlants!=null && trees && regenerate && base.span()==GpuPlantQueue.SPAN)
                session.gpuCandidates=gpuPlants.consume(base,session.anchorGround);
            var scattered=trees && regenerate ? session.generateForDisplay(base.baseX(),base.baseZ(),base.span(),Math.min(16,base.step())) : null;
            var retained=base.withVegetation(fallback,cities,complete);
            if(scattered!=null) {
                woodyAnchors.add(session.woodyCount);
                scatteredBoxes.add(scattered.boxes().size());
            }
            var boxes=new PredictionVoxyBoxes.Builder();
            // City box offsets retain their documented prefix; actual fallback edits win over scattered templates.
            boxes.addRange(retained.features(),0,retained.cityFeatures());
            if(scattered!=null) {
                boxes.addAll(scattered.boxes());
            } else if(!regenerate) base.copyTemplates(boxes,base);
            int templateFeatures=boxes.size()-retained.cityFeatures();
            // Structure boxes have block precision even on a coarse tile. Keep them
            // outside the canopy LOD gate and replace rather than append on upgrade.
            if (templatesOnly) boxes.addRange(retained.features(), retained.cityFeatures(), retained.features().size());
            // A geometric upgrade replaces templates; completed fallback placement stays immutable.
            if(!templatesOnly && base.approximateDecorations() && (base.surfaceComplete() || !complete))
                boxes.addRange(base.features(),base.cityFeatures()+base.templateFeatures(),base.features().size());
            else if(!complete)boxes.addRange(base.features(),base.cityFeatures(),base.features().size());
            else if (!templatesOnly) boxes.addRange(retained.features(),retained.cityFeatures(),retained.features().size());
            if(!current.getAsBoolean())throw new java.util.concurrent.CancellationException("far decoration changed");
            if(complete)builds.increment();else previews.increment();
            return new PredictionVoxySource.Tile(base.key(),base.baseX(),base.baseZ(),base.span(),base.axis(),base.step(),
                    base.columns(),boxes.build(),base.terrainBytes(),complete || base.surfaceComplete(),retained.cityFeatures(),null,true,
                    regenerate?base.step():base.decorationStep(),templateFeatures);
        } finally {
            long elapsed=System.nanoTime()-start;
            if(complete)nanos.add(elapsed);else previewNanos.add(elapsed);
        }
    }
    void invalidate(int x,int z) {
        var value=vegetation;
        if(value!=null)value.invalidate(x,z);
        var placed = structures;
        if (placed != null) placed.invalidate(x, z);
    }
    java.util.Map<String,Object> catalog() {
        var active = models;
        return active == null ? java.util.Map.of() : active.initialization();
    }
    java.util.Map<String,Object> performanceSnapshot() {
        var active=models;
        var placed = structures;
        return java.util.Map.ofEntries(
                java.util.Map.entry("structureBlocks", placed == null ? 0L : placed.structureBlocks.sum()),
                java.util.Map.entry("initialized", models != null),
                java.util.Map.entry("previewBuilds", previews.sum()),
                java.util.Map.entry("previewNanos", previewNanos.sum()),
                java.util.Map.entry("completionBuilds", builds.sum()),
                java.util.Map.entry("completionNanos", nanos.sum()),
                java.util.Map.entry("woodyAnchors", woodyAnchors.sum()),
                java.util.Map.entry("boxes", scatteredBoxes.sum()),
                java.util.Map.entry("selectionCache", active == null ? java.util.Map.of() : active.selections.statistics()),
                java.util.Map.entry("rotationCache", active == null ? java.util.Map.of() : active.rotations.statistics()),
                java.util.Map.entry("projectionCache", active == null ? java.util.Map.of() : active.projections.statistics()));
    }
    String diagnostics() { return "farDecoration="+performanceSnapshot(); }
}
