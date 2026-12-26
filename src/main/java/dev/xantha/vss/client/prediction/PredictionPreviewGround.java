package dev.xantha.vss.client.prediction;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Blocks;

/** Temporary support for template scattering. Never shared with exact placement or other terrain revisions. */
final class PredictionPreviewGround {
    private final PredictionVoxySource.Tile tile;
    private final Map<String,Integer> biomes = new HashMap<>();
    private final ClientColumnSample[] samples;

    PredictionPreviewGround(PredictionVoxySource.Tile tile, List<String> names) {
        this.tile = tile;
        for (int i=0; i<names.size(); i++) biomes.putIfAbsent(names.get(i), i);
        samples = new ClientColumnSample[tile.columns().length];
    }

    ClientColumnSample sample(int x, int z) {
        // Only the canopy halo extends outside this tile. Its boxes are clipped at the tile edge.
        int cx = Math.max(0,Math.min(tile.axis()-1,(x-tile.baseX())/tile.step()));
        int cz = Math.max(0,Math.min(tile.axis()-1,(z-tile.baseZ())/tile.step()));
        int index = cz*tile.axis()+cx;
        if (samples[index]!=null) return samples[index];
        var column = tile.columns()[index];
        int biome = biomes.getOrDefault(column.biome(),-1);
        int top = Integer.MIN_VALUE, water = Integer.MIN_VALUE, block = ClientColumnSample.NO_BLOCK;
        for (var run : column.runs()) {
            if (run.state().isAir()) continue;
            // The ice of a frozen sea is no ground to plant on: the column stays water down to its bed.
            if (!run.state().getFluidState().isEmpty() || run.state().is(Blocks.ICE) && water >= run.bottom())
                water = Math.max(water,run.top());
            else if (run.top()>=top) {
                top=run.top();
                block=BuiltInRegistries.BLOCK.getId(run.state().getBlock());
            }
        }
        int flags = top==Integer.MIN_VALUE ? ClientColumnSample.FLAG_NO_SURFACE : 0;
        return samples[index] = new ClientColumnSample(top,water,biome,block,0,0,0,0,water>top?1:0,flags,0,0,0,0,0,0,0);
    }
}
