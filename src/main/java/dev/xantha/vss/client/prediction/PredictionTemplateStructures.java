package dev.xantha.vss.client.prediction;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.function.LongPredicate;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.structure.StructureStart;

/** Isolated surface pieces for the fine, final template pass. No biome decorations,
 * tree placement, chunk tickets or writes to the authoritative world. */
final class PredictionTemplateStructures {
    private final ClientTerrainSampler terrain, context;
    private final PredictionSurfaceStructures structures;
    private final VssLodSampleCache columns;
    private final PredictionSharedCache<Long, Map<BlockPos, BlockState>> chunks =
            new PredictionSharedCache<>(2048, 16L << 20, blocks -> 96L + 88L * blocks.size());
    final LongAdder structureBlocks = new LongAdder();

    PredictionTemplateStructures(ClientTerrainSampler terrain) {
        this.terrain = terrain;
        context = terrain.decorationContext();
        structures = new PredictionSurfaceStructures(context);
        columns = new VssLodSampleCache(terrain.interiorTerrain() ? 512 : 32768);
    }

    void invalidate(int x, int z) {
        columns.removeChunk(x, z);
        // Placement can read up to two neighbor chunks. Starts depend on the
        // generator, not player edits, so keep the world-owned start index.
        for (int dz = -2; dz <= 2; dz++) for (int dx = -2; dx <= 2; dx++)
            chunks.invalidate(PredictionVegetationDisplayCache.chunkKey(x + dx, z + dz));
    }

    static boolean eligible(int span, int step) {
        // The 512-block parent bridges the real-preload frontier. A later
        // refinement regenerates the template partition, including its structures.
        return span <= 512 && step <= 8;
    }

    PredictionVegetation.Tile tile(PredictionVoxySource.Tile base, LongPredicate captured, BooleanSupplier current) {
        if (!structures.available()) return PredictionVegetation.Tile.EMPTY;
        var sources = new ArrayList<PredictionVegetationDisplayCache.Source>();
        Runnable check = () -> {
            if (Thread.currentThread().isInterrupted() || !current.getAsBoolean()) throw new CancellationException();
        };
        var session = PredictionFarDecoration.current();
        boolean previous = session.structures;
        session.structures = true;
        try {
            // Discover neighboring starts once per tile, not once for each of up to
            // 1024 chunks. Preserve seeded start order within every clipped column.
            int left = base.baseX() >> 4, top = base.baseZ() >> 4;
            int right = (base.baseX() + base.span() - 1) >> 4, bottom = (base.baseZ() + base.span() - 1) >> 4;
            var byChunk = new java.util.TreeMap<Long, List<StructureStart>>();
            for (var start : structures.touchingSurface(left, top, right, bottom, check)) {
                var anchor = start.getChunkPos();
                var bounds = start.getBoundingBox();
                int x0 = Math.max(left, Math.max(anchor.x - 8, bounds.minX() >> 4));
                int z0 = Math.max(top, Math.max(anchor.z - 8, bounds.minZ() >> 4));
                int x1 = Math.min(right, Math.min(anchor.x + 8, bounds.maxX() >> 4));
                int z1 = Math.min(bottom, Math.min(anchor.z + 8, bounds.maxZ() >> 4));
                for (int z = z0; z <= z1; z++) for (int x = x0; x <= x1; x++) {
                    long key = PredictionVegetationDisplayCache.chunkKey(x, z);
                    if (!captured.test(key) && PredictionDecorationRange.placementChunk(x, z))
                        byChunk.computeIfAbsent(key, ignored -> new ArrayList<>()).add(start);
                }
            }
            for (var entry : byChunk.entrySet()) {
                long key = entry.getKey();
                var blocks = chunks.get(key, () -> generate((int)(key >> 32), (int)key, entry.getValue()), check);
                if (!blocks.isEmpty()) sources.add(new PredictionVegetationDisplayCache.Source(key, blocks));
            }
        } finally { session.structures = previous; }
        if (sources.isEmpty()) return PredictionVegetation.Tile.EMPTY;
        return PredictionVegetationDisplayCache.merge(base.baseX(), base.baseZ(), base.span(), 1, true, sources,
                pos -> captured.test(PredictionVegetationDisplayCache.chunkKey(pos.getX() >> 4, pos.getZ() >> 4)));
    }

    private Map<BlockPos, BlockState> generate(int x, int z, List<StructureStart> starts) {
        var level = new PredictionDecorationLevel(terrain, context, context.decorationAccess(), x, z, columns);
        level.useDisplayTerrain(false);
        var random = new WorldgenRandom(new XoroshiroRandomSource(0));
        long seed = random.setDecorationSeed(terrain.profile().seed(), x * 16, z * 16);
        structures.placeSurface(level, x, z, seed, starts);
        var result = Map.copyOf(level.placed());
        structureBlocks.add(result.size());
        return result;
    }
}
