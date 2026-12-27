package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Column;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Run;
import dev.xantha.vss.client.prediction.PredictionVoxySource.Tile;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** How finished columns of water with a sheet of ice are drawn and planted on. */
class PredictionIceColumnsTest {
    private static final int BED = 50, SEA = 63;

    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    private static final VoxyPredictionBridge.Mapper MAPPER = (state, biome) ->
            state.is(Blocks.WATER) ? 2L << 27 : state.is(Blocks.ICE) ? 3L << 27 : 1L << 27;

    private static Tile sea(int axis, int step, boolean ice) { return sea(axis, step, ice, SEA); }

    private static Tile sea(int axis, int step, boolean ice, int level) {
        var bed = new Run(-64, BED, Blocks.STONE.defaultBlockState());
        var water = new Run(BED, level, Blocks.WATER.defaultBlockState());
        return sea(axis, step, new Column(ice ? List.of(bed, water, new Run(level - 1, level, Blocks.ICE.defaultBlockState()))
                : List.of(bed, water), "minecraft:ocean"));
    }

    private static Tile sea(int axis, int step, Column column) {
        var columns = new Column[axis * axis];
        Arrays.fill(columns, column);
        return new Tile(new PredictionTileKey(Level.OVERWORLD, 0, 0, 3), 0, 0, axis * step, axis, step, columns, List.of(), 1024);
    }

    // A full column already has water in its volume when terrain adds the surface fluid.
    private static Tile fullSea(int level, boolean ice) {
        int stone = BuiltInRegistries.BLOCK.getId(Blocks.STONE);
        int water = BuiltInRegistries.BLOCK.getId(Blocks.WATER);
        var volume = PredictionColumnVolume.ofRuns(new int[]{-64, BED, stone, 0, BED, level, water, 1});
        int none = ClientColumnSample.NO_SPAN;
        var sample = new ClientColumnSample(BED, level, 0, stone, 0, 0, 0, 0, 1, ice ? ClientColumnSample.FLAG_ICE : 0,
                0, stone, stone, none, none, none, none, volume);
        var runs = new ArrayList<Run>();
        PredictionVoxySource.terrain(runs, sample, 1, -64);
        return sea(64, 1, new PredictionVoxyColumns().column(runs, "minecraft:ocean"));
    }

    /** Voxy reduces a frozen sea of real chunks to ice at two blocks and to water from four blocks on. */
    @Test void coarseCellsShowTheWaterUnderTheIce() {
        for (int spacing : new int[]{1, 4, 16}) try (var frozen = new PredictionVoxySource(); var open = new PredictionVoxySource()) {
            frozen.put(sea(64 / spacing, spacing, true));
            open.put(sea(64 / spacing, spacing, false));
            for (int lod = 0; lod <= 4; lod++) {
                int top = SEA - 1 >> lod;
                long pos = VoxyPredictionBridge.position(lod, 0, top >> 5, 0);
                long[] cells = frozen.section(pos, MAPPER);
                assertEquals(lod < 2 ? 3 : 2, cells[(top & 31) << 10] >>> 27 & 0xfffff, "spacing " + spacing + " lod " + lod);
                if (lod < 2) continue;
                assertArrayEquals(open.section(pos, MAPPER), cells);
                for (int face = 0; face < 6; face++) assertArrayEquals(open.face(pos, MAPPER, face), frozen.face(pos, MAPPER, face));
            }
        }
    }

    /** Such a sheet shares no cell with its water before Voxy loses it, and the water keeps its height. */
    @Test void iceAtTheBottomOfItsCellShowsTheWaterBelow() {
        try (var frozen = new PredictionVoxySource(); var open = new PredictionVoxySource()) {
            frozen.put(fullSea(65, true));
            open.put(fullSea(64, false));
            long pos = VoxyPredictionBridge.position(2, 0, 0, 0);
            assertArrayEquals(open.section(pos, MAPPER), frozen.section(pos, MAPPER), "full column at level 65");
            for (int face = 0; face < 6; face++)
                assertArrayEquals(open.face(pos, MAPPER, face), frozen.face(pos, MAPPER, face), "full column face " + face);
        }
        for (int level : new int[]{65, 69}) for (int spacing : new int[]{1, 4, 16}) try (var frozen = new PredictionVoxySource(); var open = new PredictionVoxySource()) {
            frozen.put(sea(64 / spacing, spacing, true, level));
            open.put(sea(64 / spacing, spacing, false, level - 1));
            for (int lod = 2; lod <= 4; lod++) for (int y = level - 2 >> lod + 5; y <= level - 1 >> lod + 5; y++) {
                long pos = VoxyPredictionBridge.position(lod, 0, y, 0);
                String where = "level " + level + " spacing " + spacing + " lod " + lod + " section " + y;
                assertArrayEquals(open.section(pos, MAPPER), frozen.section(pos, MAPPER), where);
                for (int face = 0; face < 6; face++)
                    assertArrayEquals(open.face(pos, MAPPER, face), frozen.face(pos, MAPPER, face), where + " face " + face);
            }
        }
    }

    @Test void nothingIsPlantedOnTheIce() {
        for (boolean ice : new boolean[]{false, true}) {
            var ground = new PredictionPreviewGround(sea(8, 8, ice), List.of("minecraft:ocean")).sample(20, 20);
            assertEquals(BED, ground.surfaceY());
            assertEquals(SEA, ground.fluidY());
            assertTrue(ground.hasFluid());
        }
    }
}
