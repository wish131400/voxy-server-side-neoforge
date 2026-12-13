package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionVoxySource.Column;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Run;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Tile;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;

/** Surface rules precede FREEZE_TOP_LAYER. Preview snow only in the display projection. */
final class PredictionSnowCover {
    static Tile preview(Tile raw, ClientColumnSample[] samples, ClientTerrainSampler sampler) {
        if (raw.surfaceComplete() && !raw.approximateDecorations()) return raw;
        int axis = raw.axis(), stride = axis + 1;
        if (samples == null || samples.length != stride * stride) return raw;
        var pos = new BlockPos.MutableBlockPos();
        var indices = sampler.cacheBiomeIndices();
        if (indices.isEmpty()) return raw;
        Column[] columns = null;
        IdentityHashMap<Column, Column> covered = null;
        long extra = 0;
        String lastBiome = null;
        int index = -1;
        for (int z = 0; z < axis; z++) for (int x = 0; x < axis; x++) {
            var sample = samples[z * stride + x];
            if (sample == null || sample.captured() || sample.cityGround() || sample.hasFluid()
                    || !sample.hasSurface() || sample.snow() || (sample.flags() & ClientColumnSample.FLAG_CAPTURE_MIP) != 0) continue;
            int cell = z * axis + x;
            var column = raw.columns()[cell];
            if (lastBiome != column.biome()) {
                lastBiome = column.biome();
                index = indices.getOrDefault(lastBiome, -1);
            }
            int y = sample.surfaceY();
            if (index < 0 || !sampler.snowAt(index, pos.set(raw.baseX() + x * raw.step(), y, raw.baseZ() + z * raw.step()))) continue;
            var replacement = covered == null ? null : covered.get(column);
            if (replacement == null) {
                replacement = cover(column, y);
                if (replacement == column) continue;
                if (columns == null) {
                    columns = raw.columns().clone();
                    covered = new IdentityHashMap<>();
                    extra = 128L + 8L * columns.length;
                }
                covered.put(column, replacement);
                extra += 184L + 8L * replacement.runs().size();
            }
            if (replacement.runs().get(replacement.runs().size() - 1).bottom() == y) columns[cell] = replacement;
        }
        return columns == null ? raw : new Tile(raw.key(), raw.baseX(), raw.baseZ(), raw.span(), axis, raw.step(),
                columns, raw.features(), raw.terrainBytes() + extra, raw.surfaceComplete(), raw.cityFeatures(),
                raw.featureIndex(), raw.approximateDecorations(), raw.decorationStep(), raw.templateFeatures());
    }

    private static Column cover(Column column, int y) {
        var runs = column.runs();
        int cap = -1;
        for (int i = 0; i < runs.size(); i++) {
            var run = runs.get(i);
            if (run.top() > y) return column;
            if (run.top() == y) cap = i;
        }
        if (cap < 0) return column;
        var top = runs.get(cap);
        var state = top.state();
        if (state.isAir() || !state.getFluidState().isEmpty() || state.is(Blocks.SNOW) || state.is(Blocks.SNOW_BLOCK)
                || state.is(Blocks.POWDER_SNOW) || !PredictionMaterialPalette.supportsSnow(BuiltInRegistries.BLOCK.getId(state.getBlock()))) return column;
        var result = new ArrayList<>(runs);
        if (state.hasProperty(BlockStateProperties.SNOWY)) {
            if (top.bottom() < y - 1) result.set(cap, new Run(top.bottom(), y - 1, state));
            else result.remove(cap);
            result.add(new Run(y - 1, y, state.setValue(BlockStateProperties.SNOWY, true)));
        }
        result.add(new Run(y, y + 1, Blocks.SNOW.defaultBlockState()));
        return new Column(List.copyOf(result), column.biome());
    }
}
