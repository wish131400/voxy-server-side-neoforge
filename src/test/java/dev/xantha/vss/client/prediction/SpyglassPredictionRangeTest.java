package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import dev.xantha.vss.client.prediction.SpyglassPredictionRange.Tiles;
import java.util.Arrays;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SpyglassPredictionRangeTest {
    @BeforeAll static void setup() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    private static Tile tile(int chunkX, List<Box> boxes, int cityCount) {
        var columns = new Column[16];
        var stone = Blocks.STONE.defaultBlockState();
        var ground = new Column(List.of(new Run(-64, 60, stone),
                new Run(60, 64, Blocks.WATER.defaultBlockState())), "minecraft:river");
        Arrays.fill(columns, ground);
        columns[2] = new Column(List.of(new Run(-64, 60, stone), new Run(70, 74, stone)), "minecraft:plains");
        var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, chunkX, 0, 0);
        return new Tile(key, chunkX * 16, 0, 16, 4, 4, columns, boxes, 256, true, cityCount);
    }

    private static BlockHitResult miss(Vec3 to) {
        return BlockHitResult.miss(to, Direction.NORTH, BlockPos.containing(to));
    }

    @Test void doNotReportTerrainBehindPendingSection() {
        var tiles = new Tiles(tile(-20, List.of(), 0), null);
        var to = new Vec3(-512, 71, 1);
        var vanilla = miss(to);
        assertSame(vanilla, SpyglassPredictionRange.trace(new Vec3(0, 71, 1), to, vanilla,
                (cx, cz) -> cx == -20 && cz == 0 ? tiles : null,
                (x, y, z) -> x >> 5 == -3 ? null : dev.xantha.vss.compat.VoxyRangeCache.UNKNOWN));
    }

    @Test void realHitIsUntouched() {
        var result = new BlockHitResult(new Vec3(1, 3, 4), Direction.UP, BlockPos.ZERO, false);
        assertSame(result, SpyglassPredictionRange.onMiss(null, null, result));
    }

    @Test void distantHorizontalRayHitsNegativeCoordinateAndSkipsUnloadedGaps() {
        var tiles = new Tiles(tile(-20, List.of(), 0), null);
        var to = new Vec3(-512, 71, 1);
        var result = SpyglassPredictionRange.trace(new Vec3(0, 71, 1), to, miss(to),
                (cx, cz) -> cx == -20 && cz == 0 ? tiles : null);
        assertEquals(HitResult.Type.BLOCK, result.getType());
        assertEquals(-308, result.getLocation().x, 1e-6);
        assertEquals(Direction.EAST, result.getDirection());
    }

    @Test void ignoreWaterAndPreserveAirUnderFloatingRockAndSkyMiss() {
        var tiles = new Tiles(tile(0, List.of(), 0), null);
        var bottom = new Vec3(4, 30, 1);
        var result = SpyglassPredictionRange.trace(new Vec3(4, 100, 1), bottom, miss(bottom), (x,z) -> tiles);
        assertEquals(60, result.getLocation().y, 1e-6);
        for (int y : new int[]{67, 80}) {
            var to = new Vec3(15, y, 1);
            var vanilla = miss(to);
            assertSame(vanilla, SpyglassPredictionRange.trace(new Vec3(1, y, 1), to, vanilla, (x,z) -> tiles));
        }
    }

    @Test void separateTerrainAndFeatureOwnershipAndRayEnd() {
        var city = new Box(5, 60, 1, 7, 71, 2, Blocks.BRICKS.defaultBlockState());
        var tree = new Box(10, 60, 1, 11, 71, 2, Blocks.OAK_LOG.defaultBlockState());
        var tiles = new Tiles(tile(0, List.of(city), 1), tile(0, List.of(tree), 0));
        var start = new Vec3(1, 67, 1.5);
        var end = new Vec3(15, 67, 1.5);
        assertEquals(5, SpyglassPredictionRange.trace(start, end, miss(end), (x,z) -> tiles).getLocation().x, 1e-6);
        assertEquals(11, SpyglassPredictionRange.trace(end, start, miss(start), (x,z) -> tiles).getLocation().x, 1e-6);
        var shortRay = new Vec3(4.9, 67, 1.5);
        var vanilla = miss(shortRay);
        assertSame(vanilla, SpyglassPredictionRange.trace(start, shortRay, vanilla, (x,z) -> tiles));
    }
}
