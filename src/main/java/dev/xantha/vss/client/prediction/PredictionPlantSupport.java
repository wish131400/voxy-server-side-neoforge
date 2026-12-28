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

    static boolean treeSoil(BlockState state) {
        // The preview sampler reports snow instead of its substrate. The display
        // check below sees through snow and still excludes frozen water.
        return state.is(Blocks.SNOW) || soil(state);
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
        return top == null || unsuitable(top.state());
    }

    static boolean blocked(PredictionVoxySource.Tile tile, int x, int z) {
        if (tile == null) return false;
        int dx = x - tile.baseX(), dz = z - tile.baseZ();
        // An off-tile root may still have a canopy here. Never clamp it to a shoreline.
        if (dx < 0 || dz < 0 || dx >= tile.span() || dz >= tile.span()) return false;
        return blocked(tile.columns()[dz / tile.step() * tile.axis() + dx / tile.step()]);
    }

    static boolean soil(BlockState state) {
        return (state.is(Blocks.GRASS_BLOCK) || state.is(Blocks.DIRT) || state.is(Blocks.FARMLAND)
                || state.is(BlockTags.DIRT)) && state.getFluidState().isEmpty();
    }

    // Runs have exclusive tops. The last material at a tied height owns the cap.
    static int plantY(PredictionVoxySource.Column column) {
        if (column.cityGround()) return Integer.MIN_VALUE;
        PredictionVoxySource.Run cap = null;
        var runs = column.runs();
        for (int i = runs.size() - 1; i >= 0; i--) {
            var run = runs.get(i);
            if ((cap == null || run.top() > cap.top()) && !run.state().isAir()) cap = run;
        }
        return cap != null && soil(cap.state()) ? cap.top() : Integer.MIN_VALUE;
    }

    // The terrain owner may change while an older patch or exact decoration survives.
    // Use the original root even when the upper half is drawn in a different section.
    static boolean rejects(PredictionVoxySource.Tile owner, PredictionVoxySource.Tile features,
                           int x, int z, BlockState state, int bottom, boolean template, int step) {
        if (owner == null) return true;
        if (trunk(state)) return blocked(owner,x,z);
        int dx = x - owner.baseX(), dz = z - owner.baseZ();
        if (dx < 0 || dz < 0 || dx >= owner.span() || dz >= owner.span()) return true;
        var column = owner.columns()[dz / owner.step() * owner.axis() + dx / owner.step()];
        int root = PredictionVegetationTraits.rootY(state,bottom);
        // Even an aligned exact plant must not expand from the dry corner of
        // a mixed 2x2 shoreline cell. Coarser cells already omit ground cover.
        if (step == 2 && owner.step() == 1) {
            if (dx == 0 || dz == 0) return true;
            int i = dz * owner.axis() + dx;
            return plantY(column) != root || plantY(owner.columns()[i-1]) != root
                    || plantY(owner.columns()[i-owner.axis()]) != root
                    || plantY(owner.columns()[i-owner.axis()-1]) != root;
        }
        if (plantY(column) == root) return false;
        // An exact feature may itself have replaced a shoreline block with dirt.
        // Only that same terrain revision can supply this extra support.
        if (template || owner != features || column.cityGround()) return true;
        boolean replaced = false;
        for (var run : column.runs()) {
            if (run.state().isAir()) continue;
            if (run.top() > root) return true;
            if (run.top() == root) replaced = true;
        }
        if (!replaced) return true;
        var hits = owner.featureIndex().intersect(dx,root-1,dz,dx+1,root,dz+1);
        for (int i = hits.length - 1; i >= 0; i--) {
            int f = hits[i];
            if (f >= owner.cityFeatures() + owner.templateFeatures())
                return owner.boxes().coordinate(f,4) != root || !soil(owner.boxes().state(f));
        }
        return true;
    }

    static boolean needsCheck(BlockState state, boolean template) {
        return PredictionVegetationTraits.groundCover(state) || template && trunk(state);
    }
}
