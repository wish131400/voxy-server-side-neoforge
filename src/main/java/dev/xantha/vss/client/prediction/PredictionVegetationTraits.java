package dev.xantha.vss.client.prediction;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** Immutable state classification, replaced when registry tags change. */
final class PredictionVegetationTraits {
    // Test before merging feature writes: after the last writer wins, skipping the
    // plant would also lose the supporting block. Y is world-aligned, even on faces.
    static boolean omitGroundCover(BlockState state, int bottom, int step) {
        if (step <= 1) return false;
        bottom = rootY(state, bottom);
        // At step 2 only an odd root shares its voxel with the support immediately below.
        if (step == 2 && (bottom & 1) == 0) return false;
        return groundCover(state);
    }

    static int rootY(BlockState state, int bottom) {
        return tallGroundCover(state) && state.getValue(
                net.minecraft.world.level.block.state.properties.BlockStateProperties.DOUBLE_BLOCK_HALF)
                == net.minecraft.world.level.block.state.properties.DoubleBlockHalf.UPPER ? bottom - 1 : bottom;
    }

    static boolean tallGroundCover(BlockState state) {
        var block = state.getBlock();
        return block == Blocks.TALL_GRASS || block == Blocks.LARGE_FERN
                || block == Blocks.SUNFLOWER || block == Blocks.LILAC
                || block == Blocks.ROSE_BUSH || block == Blocks.PEONY || block == Blocks.PITCHER_PLANT;
    }

    static boolean groundCover(BlockState state) {
        var block = state.getBlock();
        // Explicit vanilla ground cover only. Do not infer support from biome, water,
        // flower tags or plant base classes: aquatic and modded plants can use all of them.
        return tallGroundCover(state) || block == Blocks.SHORT_GRASS || block == Blocks.FERN
                || block == Blocks.DANDELION || block == Blocks.POPPY || block == Blocks.BLUE_ORCHID
                || block == Blocks.ALLIUM || block == Blocks.AZURE_BLUET || block == Blocks.OXEYE_DAISY
                || block == Blocks.CORNFLOWER || block == Blocks.LILY_OF_THE_VALLEY
                || block == Blocks.RED_TULIP || block == Blocks.ORANGE_TULIP
                || block == Blocks.WHITE_TULIP || block == Blocks.PINK_TULIP
                || block == Blocks.PINK_PETALS || block == Blocks.TORCHFLOWER;
    }

    record Traits(boolean woody, boolean vegetation, boolean solid, boolean renderable) { }
    private static volatile Map<BlockState, Traits> cache = new ConcurrentHashMap<>();
    private static volatile long generation;

    static Traits of(BlockState state) {
        var states = cache;
        var traits = states.get(state);
        return traits != null ? traits : states.computeIfAbsent(state, PredictionVegetationTraits::classify);
    }
    static long generation() { return generation; }
    static synchronized void invalidate() { cache = new ConcurrentHashMap<>(); generation++; }

    private static Traits classify(BlockState state) {
        boolean woody = state.getBlock() instanceof net.minecraft.world.level.block.LeavesBlock
                || state.is(BlockTags.LOGS) || state.is(BlockTags.LEAVES)
                || state.is(Blocks.MUSHROOM_STEM) || state.is(Blocks.RED_MUSHROOM_BLOCK)
                || state.is(Blocks.BROWN_MUSHROOM_BLOCK) || state.is(Blocks.CRIMSON_STEM) || state.is(Blocks.WARPED_STEM)
                || state.is(Blocks.NETHER_WART_BLOCK) || state.is(Blocks.WARPED_WART_BLOCK);
        boolean chorus = state.is(Blocks.CHORUS_PLANT) || state.is(Blocks.CHORUS_FLOWER);
        boolean vegetation = woody || chorus || state.getBlock() instanceof net.minecraft.world.level.block.GrowingPlantBlock
                || state.getBlock() instanceof net.minecraft.world.level.block.BushBlock
                && !state.is(Blocks.LILY_PAD) || state.is(BlockTags.FLOWERS) || state.is(BlockTags.SAPLINGS)
                || state.is(Blocks.SHORT_GRASS) || state.is(Blocks.TALL_GRASS)
                || state.is(Blocks.FERN) || state.is(Blocks.LARGE_FERN)
                || state.is(Blocks.DEAD_BUSH) || state.is(Blocks.BROWN_MUSHROOM) || state.is(Blocks.RED_MUSHROOM)
                || state.is(Blocks.CACTUS) || state.is(Blocks.SUGAR_CANE) || state.is(Blocks.BAMBOO)
                || state.is(Blocks.KELP) || state.is(Blocks.KELP_PLANT)
                || state.is(Blocks.WEEPING_VINES) || state.is(Blocks.WEEPING_VINES_PLANT)
                || state.is(Blocks.TWISTING_VINES) || state.is(Blocks.TWISTING_VINES_PLANT)
                || state.is(Blocks.SEAGRASS) || state.is(Blocks.TALL_SEAGRASS);
        boolean solid = !PredictionVegetation.fire(state) && (woody || chorus || !vegetation || state.is(Blocks.CACTUS));
        boolean renderable = !state.isAir() && !state.is(Blocks.BARRIER) && !state.is(Blocks.STRUCTURE_BLOCK)
                && !state.is(Blocks.STRUCTURE_VOID) && !state.is(Blocks.JIGSAW)
                && !(state.getBlock() instanceof net.minecraft.world.level.block.LiquidBlock);
        return new Traits(woody, vegetation, solid, renderable);
    }

    private PredictionVegetationTraits() { }
}
