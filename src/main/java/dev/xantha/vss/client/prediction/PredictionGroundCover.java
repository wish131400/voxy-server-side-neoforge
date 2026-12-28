package dev.xantha.vss.client.prediction;

import java.util.function.LongPredicate;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;

/** One claim per destination column, local to this tile and terrain revision. */
final class PredictionGroundCover {
    private static final Rotation[] ROTATIONS = Rotation.values();
    private final PredictionVoxySource.Tile tile;
    private final LongPredicate captured;
    private long lastChunk;
    private boolean excluded, checked;
    private BlockState[] plants;
    private int[] heights;

    PredictionGroundCover(PredictionVoxySource.Tile tile, LongPredicate captured) {
        this.tile = tile;
        this.captured = captured;
    }

    void scatter(PredictionFarDecoration.Anchor site, int rotation, String biome) {
        int axis = tile.axis();
        if (plants == null) {
            plants = new BlockState[tile.columns().length];
            heights = new int[plants.length];
        }
        var roots = site.model().roots();
        for (int i = 0; i < roots.size(); i++) {
            var root = roots.get(i);
            int dx = (rotation & 1) == 0 ? root.x() : -root.z();
            int dz = (rotation & 1) == 0 ? root.z() : root.x();
            int wx = site.x() + (rotation < 2 ? dx : -dx);
            int wz = site.z() + (rotation < 2 ? dz : -dz);
            int x = wx - tile.baseX(), z = wz - tile.baseZ();
            if (x < 0 || z < 0 || x >= axis || z >= axis) continue;
            int index = z * axis + x;
            var column = tile.columns()[index];
            if (plants[index] != null || !biome.equals(column.biome())) continue;
            int y = PredictionPlantSupport.plantY(column);
            // A patch follows a single step but cannot jump to another ledge.
            if (y < site.y() - 1 || y > site.y() + 1) continue;
            long chunk = ((long)(wx >> 4) << 32) | ((wz >> 4) & 0xffffffffL);
            if (!checked || lastChunk != chunk) {
                lastChunk = chunk;
                excluded = captured.test(chunk);
                checked = true;
            }
            if (excluded) continue;
            plants[index] = root.state().rotate(ROTATIONS[rotation]);
            heights[index] = y;
        }
    }

    PredictionVoxyBoxes finish(PredictionVoxyBoxes rigid) {
        if (plants == null) return rigid;
        int axis = tile.axis();
        // At step one every projected span is one column wide. Reserve both halves
        // together so a trunk or low canopy cannot cut a tall plant in half.
        for (int i = 0; i < rigid.size(); i++) {
            int index = rigid.coordinate(i, 2) * axis + rigid.coordinate(i, 0);
            var state = plants[index];
            if (state == null) continue;
            int y = heights[index];
            if (rigid.coordinate(i, 4) > y && rigid.coordinate(i, 1) < y +
                    (PredictionVegetationTraits.tallGroundCover(state) ? 2 : 1)) plants[index] = null;
        }
        var boxes = new PredictionVoxyBoxes.Builder();
        boxes.addAll(rigid);
        for (int i = 0; i < plants.length; i++) {
            var state = plants[i];
            if (state == null) continue;
            int x = i % axis, z = i / axis, y = heights[i];
            boxes.add(x,y,z,x+1,y+1,z+1,state);
            if (PredictionVegetationTraits.tallGroundCover(state))
                boxes.add(x,y+1,z,x+1,y+2,z+1,state.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF,DoubleBlockHalf.UPPER));
        }
        return boxes.build();
    }
}
