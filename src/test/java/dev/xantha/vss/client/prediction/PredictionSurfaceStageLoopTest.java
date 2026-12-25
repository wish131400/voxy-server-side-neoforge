package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.world.level.biome.Biomes;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class PredictionSurfaceStageLoopTest {
    @BeforeAll static void bootstrap() { PredictionNetherDecorationTest.bootstrap(); }
    @AfterAll static void restore() { PredictionNetherDecorationTest.restore(); }

    @Test void decorationReadsSharePostSurfaceVolumeWithoutBiomeWork() {
        var context = PredictionNetherDecorationTest.sampler(Biomes.CRIMSON_FOREST, false);
        var built = new java.util.concurrent.atomic.AtomicInteger();
        try (var stage = new PredictionSurfaceStage(context, (pos, chunk) -> {
            built.incrementAndGet();
            chunk.setBlockState(new net.minecraft.core.BlockPos(-1,32,-16),
                    net.minecraft.world.level.block.Blocks.STONE.defaultBlockState(), false);
        })) {
            var page=stage.volumePage(-16,-16);
            assertSame(page,stage.volumePage(-1,-2));
            assertEquals(1,built.get());
            assertNotEquals(ClientColumnSample.NO_BLOCK,page.block(-1,32,-16));
            for(int z=-16;z<0;z++)for(int x=-16;x<0;x++){
                var exact=stage.column(x,z);
                for(int y:new int[]{31,32,33})assertEquals(exact.blockAt(y),page.block(x,y,z));
            }
            assertEquals(1,built.get());
        } finally {context.close();}
    }

    @Test void cancellationDuringChunkBuildLeavesGridUntouched() {
        var context = PredictionNetherDecorationTest.sampler(Biomes.CRIMSON_FOREST, false);
        var current = new AtomicBoolean(true);
        try (var stage = new PredictionSurfaceStage(context, (pos, chunk) -> current.set(false))) {
            var samples = new ClientColumnSample[9];
            assertThrows(CancellationException.class, () ->
                    stage.refineChunk(-16, 0, 2, 3, samples, 1, 2, 1, 2, current::get));
            assertFalse(current.get());
            assertNull(samples[4]);
        } finally {
            context.close();
        }
    }

    @Test void partialRowsCrossNegativeChunkBoundariesWithoutTouchingMargins() {
        var context = PredictionNetherDecorationTest.sampler(Biomes.CRIMSON_FOREST, false);
        var chunks = new java.util.ArrayList<String>();
        try (var stage = new PredictionSurfaceStage(context, (pos, chunk) ->
                chunks.add(pos.getMinBlockX() + ":" + pos.getMinBlockZ()))) {
            var samples = new ClientColumnSample[25];
            stage.refineChunk(-5, -3, 3, 5, samples, 2, 4, 1, 3, () -> true);
            assertEquals(java.util.List.of("-16:-16", "0:-16", "-16:0", "0:0"), chunks);
            for (int i = 0; i < samples.length; i++) {
                int x = i % 5, z = i / 5;
                if (x >= 2 && x < 4 && z >= 1 && z < 3)
                    assertEquals(stage.sample(-5 + (x - 1) * 3, -3 + (z - 1) * 3), samples[i]);
                else assertNull(samples[i]);
            }
        } finally {
            context.close();
        }
    }

    @Test void repeatedStrataKeepAirGapsAndBlockChangesAcrossColumns() {
        var context = PredictionNetherDecorationTest.sampler(Biomes.CRIMSON_FOREST, false);
        var gold = net.minecraft.world.level.block.Blocks.GOLD_BLOCK;
        var glass = net.minecraft.world.level.block.Blocks.GLASS;
        var registry = net.minecraft.core.registries.BuiltInRegistries.BLOCK;
        try (var stage = new PredictionSurfaceStage(context, (pos, chunk) -> {
            for (int x = 0; x < 2; x++) for (int y = 8; y < 32; y++) {
                if (y == 17) continue;
                var block = (y < 20) == (x == 0) ? gold : glass;
                chunk.getSection(chunk.getSectionIndex(y)).setBlockState(x, y & 15, 0, block.defaultBlockState());
            }
        })) {
            for (int x = 0; x < 2; x++) {
                var column = stage.column(x, 0);
                assertEquals(registry.getId(x == 0 ? gold : glass), column.blockAt(16));
                assertEquals(ClientColumnSample.NO_BLOCK, column.blockAt(17));
                assertEquals(column.blockAt(16), column.blockAt(18));
                assertEquals(registry.getId(x == 0 ? glass : gold), column.blockAt(20));
            }
        } finally {
            context.close();
        }
    }
}
