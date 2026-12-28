package dev.xantha.vss.client.prediction;

import static dev.xantha.vss.client.prediction.PredictionFarDecoration.mix;
import static dev.xantha.vss.client.prediction.PredictionFarDecoration.unit;
import java.util.HashMap;
import java.util.Map;
import java.util.function.LongPredicate;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.HugeFungusConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.NetherForestVegetationConfig;
import net.minecraft.world.level.levelgen.placement.*;

/** Distant forest silhouettes. Only gaps between resident runs are planting space. */
final class PredictionNetherCanopy {
    private static final class Forest {
        HugeFungusConfiguration fungus;
        int attempts;
        NetherForestVegetationConfig cover, sprouts;
        boolean weeping, twisting;
    }

    private final Map<String,Forest> forests = new HashMap<>();
    private final long seed;

    PredictionNetherCanopy(ClientTerrainSampler context, Runnable check) {
        seed = context.profile().seed();
        var names = context.cacheBiomes();
        for (int i=0; i<names.size(); i++) {
            check.run();
            var biome = context.cacheBiomeHolder(i);
            if (biome == null) continue;
            var steps = context.generatorContext().getBiomeGenerationSettings(biome).features();
            var forest = new Forest();
            for (var stage : new GenerationStep.Decoration[]{GenerationStep.Decoration.UNDERGROUND_DECORATION,
                    GenerationStep.Decoration.VEGETAL_DECORATION}) {
                if (stage.ordinal() >= steps.size()) continue;
                for (var entry : steps.get(stage.ordinal())) {
                    var placed = entry.value();
                    var feature = placed.feature().value();
                    if (feature.feature() == Feature.HUGE_FUNGUS && feature.config() instanceof HugeFungusConfiguration f
                            && !f.planted && (f.validBaseState.is(Blocks.CRIMSON_NYLIUM) || f.validBaseState.is(Blocks.WARPED_NYLIUM))) {
                        int count = layerCount(placed);
                        if (count > 0) {
                            forest.fungus = f;
                            forest.attempts = count;
                        }
                    } else if (feature.feature() == Feature.NETHER_FOREST_VEGETATION
                            && feature.config() instanceof NetherForestVegetationConfig c && layerCount(placed)>0) {
                        if (forest.cover == null) forest.cover = c;
                        else forest.sprouts = c;
                    } else if (feature.feature() == Feature.WEEPING_VINES) forest.weeping = true;
                    else if (feature.feature() == Feature.TWISTING_VINES) forest.twisting = true;
                }
            }
            if (forest.fungus != null) forests.put(names.get(i), forest);
        }
    }

    int biomeCount() { return forests.size(); }

    // Decode only once per biome. Unknown filters stay with exact placement.
    private static int layerCount(PlacedFeature feature) {
        int count = 0;
        for (var modifier : feature.placement()) {
            if (modifier instanceof BiomeFilter) continue;
            if (!(modifier instanceof CountOnEveryLayerPlacement)) return 0;
            var json = PlacementModifier.CODEC.encodeStart(com.mojang.serialization.JsonOps.INSTANCE, modifier).result().orElse(null);
            if (json == null || !json.isJsonObject()) return 0;
            var value = json.getAsJsonObject().get("count");
            if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) return 0;
            count = value.getAsInt();
        }
        return count;
    }

    PredictionVoxyBoxes generate(PredictionVoxySource.Tile tile, LongPredicate excluded, Runnable check) {
        var boxes = new PredictionVoxyBoxes.Builder();
        int step = tile.step(), stride = Math.min(16,step), cell = Math.max(4, stride);
        for (int z=0; z<tile.span(); z+=stride) {
            check.run();
            for (int x=0; x<tile.span(); x+=stride) {
                var column = tile.columns()[z/step*tile.axis()+x/step];
                var forest = forests.get(column.biome());
                if (forest == null || column.cityGround()) continue;
                int wx=tile.baseX()+x, wz=tile.baseZ()+z;
                if (excluded.test(PredictionVegetationDisplayCache.chunkKey(wx>>4,wz>>4))
                        || !PredictionDecorationRange.placementPoint(wx,wz)) continue;
                var runs = column.runs();
                for (int i=0; i+1<runs.size(); i++) {
                    var floor = runs.get(i);
                    if (!floor.state().is(forest.fungus.validBaseState.getBlock())) continue;
                    var roof = runs.get(i+1);
                    int y=floor.top(), space=roof.bottom()-y;
                    if (space<=0 || roof.state().isAir() || !roof.state().getFluidState().isEmpty()) continue;

                    // Use the same world-aligned 4x4 candidate through steps 1, 2 and 4.
                    // At greater distances one visible fungus represents a populated cell.
                    int left=x & -cell, front=z & -cell;
                    long hash=mix(seed ^ BlockPos.asLong(tile.baseX()+left,y,tile.baseZ()+front));
                    int ax=left+1+(int)Long.remainderUnsigned(hash,cell-2);
                    int az=front+1+(int)Long.remainderUnsigned(mix(hash+1),cell-2);
                    if (space>=5 && ax/step==x/step && az/step==z/step
                            && unit(mix(hash+2)) < forest.attempts * (cell*cell/256.0)) {
                        int height=Math.min(space,5+(int)Long.remainderUnsigned(mix(hash+3),10));
                        int top=y+height, cap=top-Math.min(5,(height+1)/2);
                        int radius=1+(int)(mix(hash+4)&1);
                        int x0=Math.max(left,ax-radius), x1=Math.min(left+cell,ax+radius+1);
                        int z0=Math.max(front,az-radius), z1=Math.min(front+cell,az+radius+1);
                        if (!clear(tile,x0,z0,x1,z1,cap,top)) {
                            if (radius==1 || !clear(tile,ax-1,az-1,ax+2,az+2,cap,top)) continue;
                            x0=ax-1; x1=ax+2; z0=az-1; z1=az+2;
                        }
                        boxes.add(ax,y,az,ax+1,cap,az+1,forest.fungus.stemState);
                        boxes.add(x0,cap,z0,x1,top,z1,forest.fungus.hatState);
                        if ((mix(hash+5)&1)==0) boxes.add(x0,cap,z0,x0+1,cap+1,z0+1,forest.fungus.decorState);
                    } else if (step==1) {
                        long point=mix(seed ^ BlockPos.asLong(wx,y,wz) ^ 0x4e59534c49414dL);
                        if (forest.weeping && roof.state().is(Blocks.NETHERRACK) && space>=3 && unit(point)<0.035) {
                            int bottom=roof.bottom()-Math.min(space-1,2+(int)(point&7));
                            boxes.add(x,bottom+1,z,x+1,roof.bottom(),z+1,Blocks.WEEPING_VINES_PLANT.defaultBlockState());
                            boxes.add(x,bottom,z,x+1,bottom+1,z+1,Blocks.WEEPING_VINES.defaultBlockState());
                        } else if (forest.twisting && space>=3 && unit(point)<0.012) {
                            int top=y+Math.min(space-1,2+(int)(point&7));
                            boxes.add(x,y,z,x+1,top-1,z+1,Blocks.TWISTING_VINES_PLANT.defaultBlockState());
                            boxes.add(x,top-1,z,x+1,top,z+1,Blocks.TWISTING_VINES.defaultBlockState());
                        } else if (forest.cover!=null && unit(point)<(forest.sprouts==null ? 0.23 : 0.31)) {
                            var cover=forest.sprouts!=null && (point&1)==0 ? forest.sprouts : forest.cover;
                            var state=cover.stateProvider.getState(RandomSource.create(point),new BlockPos(wx,y,wz));
                            if (state.is(Blocks.CRIMSON_ROOTS) || state.is(Blocks.WARPED_ROOTS)
                                    || state.is(Blocks.CRIMSON_FUNGUS) || state.is(Blocks.WARPED_FUNGUS)
                                    || state.is(Blocks.NETHER_SPROUTS)) boxes.add(x,y,z,x+1,y+1,z+1,state);
                        }
                    }
                }
            }
        }
        return boxes.build();
    }

    // A cell never straddles a chunk. Only the cap reaches neighbouring terrain samples.
    private static boolean clear(PredictionVoxySource.Tile tile,int x0,int z0,int x1,int z1,int bottom,int top) {
        int step=tile.step();
        for (int z=z0/step;z<=(z1-1)/step;z++) for (int x=x0/step;x<=(x1-1)/step;x++) {
            var column=tile.columns()[z*tile.axis()+x];
            if (column.cityGround()) return false;
            for (var run:column.runs())
                if (run.bottom()<top && run.top()>bottom && !run.state().isAir()) return false;
        }
        return true;
    }
}

