package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.common.worldgen.WorldgenFeatureSteps;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.feature.DiskFeature;
import net.minecraft.world.level.levelgen.feature.configurations.DiskConfiguration;
import net.minecraft.world.level.levelgen.placement.HeightmapPlacement;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementContext;

/**
 * The patches of sand, clay and gravel that disk features lay into the bed of predicted water. Cells of every size that shows
 * them show the same ones, because each stands where the game's own random numbers put it and is drawn from the samples within
 * it. Where a mod has changed the shape of the disks, a few shapes made with the real feature stand for all, so a patch has its
 * true kind and place but not its true outline. Client only; any prediction worker may call it.
 */
final class PredictionBedPatches {
    private static final int SHAPES = 16;
    private static final int MAX_REACH_BLOCKS = 24;
    /** Only this many blocks below the top of a bed are followed. */
    private static final int DEPTH_BLOCKS = 8;
    /** Larger cells are wider than most patches, which would show as squares of a cell each. */
    static final int COARSEST_STEP_BLOCKS = 8;
    private static final long SHAPE_SALT = 0x4245445041544348L;
    private final ClientTerrainSampler context;
    /** In the order in which the game places them. */
    private final List<Patch> patches = new ArrayList<>();
    private final Map<Biome, Set<Patch>> byBiome = new ConcurrentHashMap<>();
    private final Set<Patch> failed = ConcurrentHashMap.newKeySet();
    /** Per patch, the kinds of block asked about so far and whether it replaces them. */
    private final Map<Patch, Map<Integer, Boolean>> grounds = new ConcurrentHashMap<>();

    /** For each column, which of the blocks below the origin the shape changes: the lowest bit for the first one. Above it is alike. */
    private record Shape(int reach, byte[] masks) {
        int mask(int dx, int dz) {
            return Math.abs(dx) > reach || Math.abs(dz) > reach ? 0 : masks[(dz + reach) * (2 * reach + 1) + dx + reach] & 0xff;
        }
    }

    private record Disc(int radius, int halfHeight) { }

    /** @param shapes one of these for each place, or null where the radius gives the shape as in the unmodified game */
    private record Patch(PlacedFeature feature, DiskConfiguration disk, int step, int number, int block, int reach, Shape[] shapes) {
        @Override public boolean equals(Object other) { return this == other; }
        @Override public int hashCode() { return 31 * step + number; }
    }

    /** @param plain whether disk features have the shape of the unmodified game, so that their radius says it all */
    PredictionBedPatches(ClientTerrainSampler context, boolean plain) {
        this.context = context;
        List<FeatureSorter.StepFeatureData> steps;
        try {
            // The numbers seed every placement, so they are the ones the generator places with.
            steps = WorldgenFeatureSteps.of(context.generatorContext());
        } catch (IllegalStateException cycle) {
            VSSLogger.warn("VSS leaves distant sea beds without patches, because this client cannot order the features: " + cycle);
            return;
        }
        for (int step = 0; step < steps.size(); step++) {
            var features = steps.get(step).features();
            for (int number = 0; number < features.size(); number++) {
                var placed = features.get(number);
                var feature = placed.feature().value();
                // Disks at a random height, such as those of caves, do not lie on the bed.
                if (!(feature.feature() instanceof DiskFeature) || !(feature.config() instanceof DiskConfiguration disk)
                        || placed.placement().stream().noneMatch(HeightmapPlacement.class::isInstance)) continue;
                try {
                    var patch = patch(placed, disk, step, number, plain);
                    if (patch != null) patches.add(patch);
                } catch (CancellationException | PredictionWorkDeferred | PredictionBiomeCache.LookupFailure passed) {
                    throw passed;
                } catch (RuntimeException | LinkageError failure) { warn(placed, failure); }
            }
        }
    }

    private void warn(PlacedFeature feature, Throwable failure) {
        VSSLogger.warn("VSS leaves " + PredictionSeaIce.name(context, feature) + " out of distant sea beds, because its placement fails", failure);
    }

    /** A bed of one kind of block below zero, under water. */
    private static final class Bed extends PredictionTemplateStampLevel {
        private final BlockState ground;

        Bed(ClientTerrainSampler context, BlockState ground, long seed) {
            // The disk marks the blocks above it in their chunk.
            super(seed, context, ground, true);
            this.ground = ground;
        }

        @Override public BlockState getBlockState(BlockPos pos) {
            var changed = placed().get(pos);
            return changed != null ? changed : pos.getY() < 0 ? ground : Blocks.WATER.defaultBlockState();
        }

        @Override public boolean setBlock(BlockPos pos, BlockState state, int flags, int recursion) {
            if (Math.abs(pos.getX()) > MAX_REACH_BLOCKS || Math.abs(pos.getZ()) > MAX_REACH_BLOCKS)
                throw new UnsupportedOperationException("a disk that reaches further than " + MAX_REACH_BLOCKS + " blocks");
            return super.setBlock(pos, state, flags, recursion);
        }

        @Override public Holder<Biome> getBiome(BlockPos pos) { return predictionContext().cacheBiomeHolder(0); }
    }

    /** Null for a disk that leaves no solid block in any bed. */
    private Patch patch(PlacedFeature placed, DiskConfiguration disk, int step, int number, boolean plain) {
        BlockState ground = null;
        var highest = BlockPos.ZERO.below();
        for (Block block : BuiltInRegistries.BLOCK) {
            var state = block.defaultBlockState();
            if (state.isAir() || !state.getFluidState().isEmpty() || !disk.target().test(new Bed(context, state, 0), highest)) continue;
            ground = state;
            break;
        }
        if (ground == null) return null;
        var laid = disk.stateProvider().getState(new Bed(context, ground, 0), new WorldgenRandom(new XoroshiroRandomSource(0)), highest);
        if (laid.isAir() || !laid.getFluidState().isEmpty()) return null;
        int block = BuiltInRegistries.BLOCK.getId(laid.getBlock());
        if (plain) return new Patch(placed, disk, step, number, block, disk.radius().getMaxValue(), null);
        var shapes = new Shape[SHAPES];
        int reach = 0;
        for (int i = 0; i < SHAPES; i++) {
            long seed = PredictionFarDecoration.mix(SHAPE_SALT + i);
            var level = new Bed(context, ground, seed);
            PredictionConfiguredFeaturePlacement.place(placed.feature().value(), level, context.generatorContext(),
                    new WorldgenRandom(new XoroshiroRandomSource(seed)), BlockPos.ZERO);
            shapes[i] = shape(level.placed().keySet());
            reach = Math.max(reach, shapes[i].reach);
        }
        return new Patch(placed, disk, step, number, block, reach, shapes);
    }

    private static Shape shape(Set<BlockPos> changed) {
        int reach = 0;
        for (var pos : changed) reach = Math.max(reach, Math.max(Math.abs(pos.getX()), Math.abs(pos.getZ())));
        int width = 2 * reach + 1;
        var masks = new byte[width * width];
        for (var pos : changed) if (pos.getY() < 0 && pos.getY() >= -DEPTH_BLOCKS)
            masks[(pos.getZ() + reach) * width + pos.getX() + reach] |= (byte) (1 << -1 - pos.getY());
        return new Shape(reach, masks);
    }

    /** The unmodified game's disk. */
    private static Shape disc(Disc disc) {
        int radius = disc.radius, width = 2 * radius + 1;
        var masks = new byte[width * width];
        for (int z = -radius; z <= radius; z++) for (int x = -radius; x <= radius; x++)
            if (x * x + z * z <= radius * radius) masks[(z + radius) * width + x + radius] = (byte) ((1 << disc.halfHeight) - 1);
        return new Shape(radius, masks);
    }

    /**
     * The sample for a cell of this size that is reduced from smaller ones. Where the cell is too large for patches, one in its
     * bed gives way to the ground under it. Without such ground the bed stays: its own surface is of that kind.
     */
    ClientColumnSample reduced(ClientColumnSample s, int step) {
        // Parent LODs no longer carry FLAG_CAPTURED. Only undo a patch we actually painted.
        if (step <= COARSEST_STEP_BLOCKS || (s.flags() & ClientColumnSample.FLAG_BED_PATCH) == 0
                || patches.isEmpty() || !bed(s)) return s;
        var biome = context.cacheBiomeHolder(s.biomeIndex());
        if (biome == null) return s;
        var here = byBiome.computeIfAbsent(biome.value(), ignored -> of(biome));
        Patch top = null;
        for (var patch : here) if (patch.block == s.topBlockIndex()) top = patch;
        if (top == null) return s;
        for (int depth = 1; depth < DEPTH_BLOCKS; depth++) {
            int ground = blockUnder(s, depth);
            if (ground == ClientColumnSample.NO_BLOCK) return s;
            if (here.stream().anyMatch(patch -> patch.block == ground)) continue;
            if (!laidOn(top, ground)) return s;
            var blocks = new int[DEPTH_BLOCKS];
            for (int i = 0; i < DEPTH_BLOCKS; i++) {
                int block = blockUnder(s, i);
                blocks[i] = here.stream().anyMatch(patch -> patch.block == block) ? ground : ClientColumnSample.NO_BLOCK;
            }
            return withBed(s, blocks, false);
        }
        return s;
    }

    /** Whether the disk replaces blocks of this kind. */
    private boolean laidOn(Patch patch, int block) {
        return grounds.computeIfAbsent(patch, ignored -> new ConcurrentHashMap<>()).computeIfAbsent(block, id -> {
            try {
                return patch.disk.target().test(new Bed(context, BuiltInRegistries.BLOCK.byId(id).defaultBlockState(), 0), BlockPos.ZERO.below());
            } catch (RuntimeException | LinkageError failure) {
                if (failed.add(patch)) warn(patch.feature, failure);
                return false;
            }
        });
    }

    /** The blocks from the top of the bed downwards take the place of its own, but for NO_BLOCK. */
    private static ClientColumnSample withBed(ClientColumnSample s, int[] blocks, boolean painting) {
        int top = s.topBlockIndex(), under = s.underBlockIndex(), deep = s.deepBlockIndex();
        var volume = s.volume();
        if (volume != null && !PredictionExteriorColumns.profiled(s)) {
            var upwards = new int[DEPTH_BLOCKS];
            for (int i = 0; i < DEPTH_BLOCKS; i++) upwards[i] = blocks[DEPTH_BLOCKS - 1 - i];
            volume = volume.withBlocks(s.surfaceY() - DEPTH_BLOCKS, upwards);
            top = volume.blockAt(s.surfaceY() - 1);
            under = volume.blockAt(s.surfaceY() - 2);
            deep = volume.blockAt(s.surfaceY() - 7);
        } else if (blocks[0] != ClientColumnSample.NO_BLOCK) {
            // The rest stays, or the ground could not be told again.
            top = blocks[0];
        }
        int flags = s.flags();
        if (!painting) flags &= ~ClientColumnSample.FLAG_BED_PATCH;
        else if (top != s.topBlockIndex()) flags |= ClientColumnSample.FLAG_BED_PATCH;
        return new ClientColumnSample(s.surfaceY(), s.fluidY(), s.biomeIndex(), top, s.structureIndex(), s.treeKind(), s.treeDensity(),
                s.treeHeight(), s.fluid(), flags, s.groundFeatureKind(), under, deep, s.surfaceBottom(), s.lowerTop(), s.lowerBottom(),
                s.spanFloor(), volume);
    }

    /** NO_BLOCK for a hollow. */
    private static int blockUnder(ClientColumnSample s, int depth) {
        if (s.volume() != null && !PredictionExteriorColumns.profiled(s)) return s.volume().blockAt(s.surfaceY() - 1 - depth);
        return depth == 0 ? s.topBlockIndex() : depth < 4 ? s.underBlockIndex() : s.deepBlockIndex();
    }

    /** Lays the patches into a grid whose first sample stands one step before baseX and baseZ. Repeating it changes nothing. */
    void apply(ClientColumnSample[] samples, int grid, int baseX, int baseZ, int step) {
        if (step > COARSEST_STEP_BLOCKS || patches.isEmpty()) return;
        var present = new HashSet<Patch>();
        int lastBiome = Integer.MIN_VALUE;
        for (var sample : samples) {
            if (sample.biomeIndex() == lastBiome || !bed(sample)) continue;
            lastBiome = sample.biomeIndex();
            var biome = context.cacheBiomeHolder(lastBiome);
            if (biome != null) present.addAll(byBiome.computeIfAbsent(biome.value(), ignored -> of(biome)));
        }
        if (!present.isEmpty()) new Painter(samples, grid, baseX, baseZ, step, patches.stream().filter(present::contains).toList()).paint();
    }

    private Set<Patch> of(Holder<Biome> biome) {
        var settings = context.generatorContext().getBiomeGenerationSettings(biome);
        var result = new HashSet<Patch>();
        for (var patch : patches) if (settings.hasFeature(patch.feature)) result.add(patch);
        return result;
    }

    private static boolean bed(ClientColumnSample s) { return PredictionSeaIce.predictedWater(s) && s.hasSurface() && !s.cityGround(); }

    /** The samples as a level. Between them, and beside the grid, the nearest one answers. */
    private final class Painter extends PredictionTemplateStampLevel {
        private final ClientColumnSample[] samples;
        private final int grid, firstX, firstZ, step, reach;
        private final List<Patch> present;
        /** Per sample, the blocks laid from the top of its bed downwards, NO_BLOCK where there are none; null for an untouched one. */
        private final int[][] laid;
        private final WorldgenRandom random = new WorldgenRandom(new XoroshiroRandomSource(0));
        private final Map<Disc, Shape> discs = new HashMap<>();
        private Patch current;
        private final BlockPos.MutableBlockPos cell = new BlockPos.MutableBlockPos();

        Painter(ClientColumnSample[] samples, int grid, int baseX, int baseZ, int step, List<Patch> present) {
            super(PredictionBedPatches.this.context.profile().seed(), PredictionBedPatches.this.context, Blocks.DIRT.defaultBlockState(), false);
            this.samples = samples;
            this.grid = grid;
            this.step = step;
            this.present = present;
            firstX = baseX - VssLodLayout.SAMPLE_MARGIN * step;
            firstZ = baseZ - VssLodLayout.SAMPLE_MARGIN * step;
            laid = new int[samples.length][];
            int widest = 0;
            for (var patch : present) widest = Math.max(widest, patch.reach);
            reach = widest;
        }

        void paint() {
            int last = (grid - 1) * step;
            for (int z = firstZ - reach & ~15; z <= firstZ + last + reach; z += 16) {
                if (Thread.currentThread().isInterrupted()) throw new CancellationException();
                if (!sampled(z - firstZ, 15, reach)) continue;
                for (int x = firstX - reach & ~15; x <= firstX + last + reach; x += 16) if (sampled(x - firstX, 15, reach)) decorate(x, z);
            }
            finish();
        }

        /** Whether a row of samples comes within reach of the blocks from offset to offset + length. */
        private boolean sampled(int offset, int length, int reach) {
            int next = Math.max(0, Math.ceilDiv(offset - reach, step));
            return next < grid && next * step <= offset + length + reach;
        }

        private void decorate(int x, int z) {
            long seed = random.setDecorationSeed(getSeed(), x, z);
            var origin = new BlockPos(x, getMinBuildHeight(), z);
            for (var patch : present) {
                if (failed.contains(patch)) continue;
                current = patch;
                random.setFeatureSeed(seed, patch.number, patch.step);
                try {
                    PredictionPlacementExecutor.visit(patch.feature, new PlacementContext(this, context.generatorContext(),
                            Optional.of(patch.feature)), random, origin, pos -> lay(patch, pos));
                } catch (CancellationException | PredictionWorkDeferred | PredictionBiomeCache.LookupFailure passed) {
                    throw passed;
                } catch (RuntimeException | LinkageError failure) { if (failed.add(patch)) warn(patch.feature, failure); }
            }
        }

        private void lay(Patch patch, BlockPos pos) {
            Shape shape;
            if (patch.shapes == null) shape = discs.computeIfAbsent(new Disc(patch.disk.radius().sample(random), patch.disk.halfHeight()), PredictionBedPatches::disc);
            else shape = patch.shapes[(int) Long.remainderUnsigned(PredictionFarDecoration.mix(
                    BlockPos.asLong(pos.getX(), 0, pos.getZ()) ^ getSeed() ^ patch.number), SHAPES)];
            int x0 = Math.max(0, Math.ceilDiv(pos.getX() - shape.reach - firstX, step)), z0 = Math.max(0, Math.ceilDiv(pos.getZ() - shape.reach - firstZ, step));
            int x1 = Math.min(grid - 1, Math.floorDiv(pos.getX() + shape.reach - firstX, step));
            int z1 = Math.min(grid - 1, Math.floorDiv(pos.getZ() + shape.reach - firstZ, step));
            for (int gz = z0; gz <= z1; gz++) for (int gx = x0; gx <= x1; gx++) {
                int x = firstX + gx * step, z = firstZ + gz * step, at = gz * grid + gx;
                int mask = shape.mask(x - pos.getX(), z - pos.getZ());
                var sample = samples[at];
                if (mask == 0 || !bed(sample)) continue;
                int top = sample.surfaceY() - 1;
                for (int y = Math.min(top, pos.getY() + DEPTH_BLOCKS); y >= pos.getY() - DEPTH_BLOCKS && y > top - DEPTH_BLOCKS; y--) {
                    if ((mask & 1 << Math.max(1, Math.abs(y - pos.getY())) - 1) == 0) continue;
                    var before = getBlockState(cell.set(x, y, z));
                    if (before.isAir() || !before.getFluidState().isEmpty() || !patch.disk.target().test(this, cell)) continue;
                    if (laid[at] == null) Arrays.fill(laid[at] = new int[DEPTH_BLOCKS], ClientColumnSample.NO_BLOCK);
                    laid[at][top - y] = patch.block;
                }
            }
        }

        private void finish() {
            // Neighbours of one kind keep sharing one object, as they came.
            var shared = new HashMap<ClientColumnSample, ClientColumnSample>();
            for (int i = 0; i < samples.length; i++) if (laid[i] != null)
                samples[i] = shared.computeIfAbsent(withBed(samples[i], laid[i], true), sample -> sample);
        }

        private int nearest(int x, int z) {
            return Math.clamp(Math.floorDiv(z - firstZ + step / 2, step), 0, grid - 1) * grid
                    + Math.clamp(Math.floorDiv(x - firstX + step / 2, step), 0, grid - 1);
        }

        @Override public boolean atWorldPositions() { return true; }
        @Override public int getMinBuildHeight() { return context.profile().minY(); }
        @Override public int getHeight() { return context.profile().height(); }
        @Override public Holder<Biome> getBiome(BlockPos pos) {
            var biome = context.cacheBiomeHolder(samples[nearest(pos.getX(), pos.getZ())].biomeIndex());
            return biome != null ? biome : context.noiseBiomeForLod(pos.getX() >> 2, pos.getY() >> 2, pos.getZ() >> 2, true);
        }

        @Override public int getHeight(Heightmap.Types type, int x, int z) {
            // Too far from every sample to be seen. The lowest height ends this attempt, unless later ones follow from its radius.
            if (current.shapes != null && (!sampled(x - firstX, 0, current.reach) || !sampled(z - firstZ, 0, current.reach))) return getMinBuildHeight();
            var sample = samples[nearest(x, z)];
            int top = sample.hasSurface() ? sample.surfaceY() : getMinBuildHeight();
            return sample.hasFluid() && type.isOpaque().test(Blocks.WATER.defaultBlockState()) ? Math.max(top, sample.fluidY()) : top;
        }

        @Override public BlockState getBlockState(BlockPos pos) {
            int at = nearest(pos.getX(), pos.getZ()), y = pos.getY();
            var s = samples[at];
            if (y >= s.surfaceY()) return !s.hasFluid() || y >= s.fluidY() ? Blocks.AIR.defaultBlockState()
                    : (s.fluid() == 2 ? Blocks.LAVA : Blocks.WATER).defaultBlockState();
            int depth = s.surfaceY() - 1 - y;
            int block = laid[at] == null || depth >= DEPTH_BLOCKS ? ClientColumnSample.NO_BLOCK : laid[at][depth];
            if (block == ClientColumnSample.NO_BLOCK) {
                if (s.volume() != null && !PredictionExteriorColumns.profiled(s)) {
                    block = s.volume().blockAt(y);
                    if (block == ClientColumnSample.NO_BLOCK) return Blocks.AIR.defaultBlockState();
                } else block = depth == 0 ? s.topBlockIndex() : depth < 4 ? s.underBlockIndex() : s.deepBlockIndex();
            }
            return block == ClientColumnSample.NO_BLOCK ? Blocks.STONE.defaultBlockState() : BuiltInRegistries.BLOCK.byId(block).defaultBlockState();
        }
    }
}
