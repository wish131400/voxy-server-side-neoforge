package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionVoxySource.Tile;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import dev.xantha.vss.compat.VoxyRangeCache;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;

/** Read-only range estimate from the same resident voxel columns that feed Voxy. */
public final class SpyglassPredictionRange {
    private SpyglassPredictionRange() {}

    public static BlockHitResult onMiss(Level level, ClipContext ray, BlockHitResult vanilla) {
        if (vanilla.getType() != HitResult.Type.MISS || !(level instanceof ClientLevel client)
                || !VoxyPredictionBridge.active(client.dimension())) return vanilla;
        var snapshot = ClientPredictionState.renderSnapshot(client.dimension());
        return trace(ray.getFrom(), ray.getTo(), vanilla, (cx, cz) -> {
            if (client.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false) != null) return LOADED;
            if (snapshot == null || ClientPredictionState.hasSettledExactCoverage(client.dimension(), cx, cz))
                return null;
            var terrain = snapshot.coveringTileAtDetail(cx, cz, 0);
            if (terrain == null) return null;
            var features = snapshot.coveringFeatureTileAtDetail(cx, cz, 0);
            return new Tiles(terrain.data().displayTerrain(), features == null ? null : features.data().displayTerrain());
        }, (x, y, z) -> VoxyPredictionBridge.rangeSection(client, x, y, z));
    }

    private static final Tiles LOADED = new Tiles(null, null);
    interface NativeLookup { VoxyRangeCache.Section at(int x, int y, int z); }
    record Tiles(Tile terrain, Tile features) {}
    interface Lookup { Tiles at(int chunkX, int chunkZ); }

    static BlockHitResult trace(Vec3 from, Vec3 to, BlockHitResult miss, Lookup lookup) {
        return trace(from, to, miss, lookup, (x, y, z) -> VoxyRangeCache.UNKNOWN);
    }

    static BlockHitResult trace(Vec3 from, Vec3 to, BlockHitResult miss, Lookup lookup, NativeLookup nativeLookup) {
        Probe probe = new Probe(lookup, nativeLookup);
        BlockHitResult result = BlockGetter.traverseBlocks(from, to, probe, (p, pos) ->
                p.solid(pos) ? Shapes.block().clip(from, to, pos) : null, ignored -> miss);
        return probe.pending ? miss : result;
    }

    private static final class Probe {
        private final Lookup lookup;
        private final IntArrayList hits = new IntArrayList();
        private int chunkX = Integer.MIN_VALUE, chunkZ;
        private Tiles tiles;

        private final NativeLookup nativeLookup;
        private VoxyRangeCache.Section section;
        private int sectionY = Integer.MIN_VALUE;
        private boolean pending;

        Probe(Lookup lookup, NativeLookup nativeLookup) {
            this.lookup = lookup;
            this.nativeLookup = nativeLookup;
        }

        boolean solid(BlockPos pos) {
            int x = pos.getX(), y = pos.getY(), z = pos.getZ();
            if (chunkX != x >> 4 || chunkZ != z >> 4) {
                chunkX = x >> 4;
                chunkZ = z >> 4;
                tiles = lookup.at(chunkX, chunkZ);
                sectionY = Integer.MIN_VALUE;
            }
            if (tiles == LOADED) return false;
            if (sectionY != y >> 5) {
                sectionY = y >> 5;
                section = nativeLookup.at(x, y, z);
            }
            if (section == null) {
                pending = true;
                return false;
            }
            int nativeHit = section.sample(x, y, z);
            if (nativeHit >= 0) return nativeHit == 1;
            if (tiles == null) return false;
            Tile tile = tiles.terrain();
            int col = (z - tile.baseZ()) / tile.step() * tile.axis() + (x - tile.baseX()) / tile.step();
            var runs = tile.columns()[col].runs();
            for (int i = 0; i < runs.size(); i++) {
                var run = runs.get(i);
                if (y >= run.bottom() && y < run.top() && solidBlock(run.state())) return true;
            }
            // City boxes belong to the terrain owner. A parent can retain its trees
            // while a more detailed child's surface is still being prepared.
            return boxes(tile, x, y, z, true) || boxes(tiles.features(), x, y, z, false);
        }

        private boolean boxes(Tile tile, int x, int y, int z, boolean city) {
            if (tile == null || (city ? tile.cityFeatures() == 0 : !tile.hasVegetation())) return false;
            x -= tile.baseX();
            z -= tile.baseZ();
            tile.featureIndex().intersect(x, y, z, x + 1, y + 1, z + 1, hits);
            for (int i = 0; i < hits.size(); i++) {
                int index = hits.getInt(i);
                if ((index < tile.cityFeatures()) == city && solidBlock(tile.boxes().state(index))) return true;
            }
            return false;
        }

        // The range overlay uses ClipContext.Fluid.NONE. Waterlogged blocks still have outlines.
        private static boolean solidBlock(BlockState state) {
            return !state.isAir() && !(state.getBlock() instanceof LiquidBlock);
        }
    }
}
