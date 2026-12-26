package dev.xantha.vss.client.prediction;

import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;

/** Additional checks for terrestrial decorations whose placement filters were lost during capture. */
final class PredictionPlantSupport {
    private PredictionPlantSupport() { }

    static boolean trunk(BlockState state) {
        var block = state.getBlock();
        return block == Blocks.OAK_LOG || block == Blocks.SPRUCE_LOG || block == Blocks.BIRCH_LOG
                || block == Blocks.JUNGLE_LOG || block == Blocks.ACACIA_LOG
                || block == Blocks.DARK_OAK_LOG || block == Blocks.CHERRY_LOG;
    }

    static boolean unsuitable(BlockState state) {
        if (state.is(BlockTags.DIRT)) return false;
        var block = state.getBlock();
        // A refined shoreline can retain plants from a dry preview. Reject open
        // liquid at the visible surface without treating waterlogged solids as water.
        return block instanceof LiquidBlock || block == Blocks.SAND || block == Blocks.RED_SAND || block == Blocks.SUSPICIOUS_SAND
                || block == Blocks.ICE || block == Blocks.FROSTED_ICE || block == Blocks.PACKED_ICE
                || block == Blocks.BLUE_ICE || state.is(BlockTags.SAND) || state.is(BlockTags.ICE);
    }

    // A snow layer can hide either soil or an ice cap. In overlapping water/ice
    // runs, the last run at the same height is the visible material.
    static boolean blocked(PredictionVoxySource.Column column) {
        PredictionVoxySource.Run top = null;
        for (var run : column.runs()) {
            if (run.state().isAir() || run.state().is(Blocks.SNOW)) continue;
            if (top == null || run.top() >= top.top()) top = run;
        }
        return top != null && unsuitable(top.state());
    }

    static boolean blocked(PredictionVoxySource.Tile tile, int x, int z) {
        if (tile == null) return false;
        int dx = x - tile.baseX(), dz = z - tile.baseZ();
        // An off-tile root may still have a canopy here. Never clamp it to a shoreline.
        if (dx < 0 || dz < 0 || dx >= tile.span() || dz >= tile.span()) return false;
        return blocked(tile.columns()[dz / tile.step() * tile.axis() + dx / tile.step()]);
    }

    static boolean needsCheck(BlockState state, boolean template) {
        return PredictionVegetationTraits.groundCover(state) || template && trunk(state);
    }
}
