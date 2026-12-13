package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.ProtoChunk;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class PredictionSurfaceBiomeReuseTest {
    @BeforeAll static void bootstrap() { PredictionNetherDecorationTest.bootstrap(); }
    @AfterAll static void restore() { PredictionNetherDecorationTest.restore(); }

    private record Payload(long bytes) implements PredictionSurfaceCache.Sized { }

    @Test void repeatedGridsSurviveScansWithinBothLimits() {
        var cache = new PredictionSurfaceCache<Payload>(100, 6);
        var value = new Payload(20);
        cache.put(-1, value);
        assertSame(value, cache.get(-1, true));
        for (int i = 0; i < 100; i++) {
            cache.put(i, value);
            cache.get(i, false);
            assertTrue(cache.size() <= 6 && cache.bytes() <= 100);
        }
        assertSame(value, cache.get(-1, true));
        assertNull(cache.get(0, true));
        cache.put(0, value);
        assertEquals(1, cache.rebuilds());
        assertEquals(2, cache.hotSize());
        cache.put(101, new Payload(120));
        assertNull(cache.get(101, false));
        cache.clear();
        assertEquals(0, cache.bytes());
        assertEquals(0, cache.size());
    }

    @Test void completeBiomePageRestoresWithoutRepeatingNoiseOrPublishingHoles() {
        var pages = new PredictionBiomePages(-1, 1, 512);
        var input = org.mockito.Mockito.mock(ClientTerrainSampler.class);
        var context = PredictionNetherDecorationTest.sampler(Biomes.CRIMSON_FOREST, false);
        try {
            var expected = context.noiseBiome(-1,0,0);
            var page = pages.begin(-1, 0);
            page.resolve(context,-1,0,0);
            pages.publish(page);
            assertEquals(0, pages.bytes());
            for (int y=-1;y<=1;y++) for (int z=0;z<4;z++) for (int x=-4;x<0;x++)
                assertSame(expected, page.resolve(context,x,y,z));
            pages.publish(page);
            var restored = pages.begin(-1, 0);
            assertSame(expected, restored.resolve(input,-1,0,0));
            org.mockito.Mockito.verifyNoInteractions(input);
            pages.publish(restored);
            assertEquals(1L, pages.restores.sum());
            var neighbors = pages.neighbors(0,0);
            assertSame(expected, pages.neighbor(neighbors,-1,0,-1,0,0));
            assertNull(pages.neighbor(neighbors,-1,0,-1,2,0));
            assertNull(pages.neighbor(neighbors,1,0,4,0,0));
            pages.close();
            assertEquals(0, pages.bytes());
        } finally { context.close(); }
    }

    @Test void filledPaletteFeedsHooksAndSamplesWhileOtherQuartsUseTheOriginalSource() {
        var context = PredictionNetherDecorationTest.sampler(Biomes.CRIMSON_FOREST, false);
        var built = new AtomicReference<ProtoChunk>();
        try (var stage = new PredictionSurfaceStage(context, (pos, chunk) -> {
            built.set(chunk);
            for (int y = 0; y < 56; y++) {
                var section = chunk.getSection(chunk.getSectionIndex(y));
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        section.setBlockState(x, y & 15, z, Blocks.NETHERRACK.defaultBlockState());
                    }
                }
            }
        })) {
            assertNotNull(stage.column(-1, 0));
            var chunk = built.get();
            assertEquals(0, stage.failures());
            var expected = context.noiseBiome(-1, 13, 0);
            // Transformed hooks may read the ProtoChunk directly.
            assertSame(expected, chunk.getNoiseBiome(-1, 13, 0));
            var manager = stage.biomeManager(chunk);
            var before = stage.performanceSnapshot();
            assertSame(expected, manager.getNoiseBiomeAtQuart(-1, 13, 0));
            assertSame(context.noiseBiome(0, 13, 0), manager.getNoiseBiomeAtQuart(0, 13, 0));
            assertSame(context.noiseBiome(-1, -1, 0), manager.getNoiseBiomeAtQuart(-1, -1, 0));
            var replaced = manager.withDifferentSource((x,y,z) -> null);
            assertNull(replaced.getNoiseBiomeAtQuart(-1, 13, 0));
            var sample = stage.sample(-1, 0);
            assertEquals(56, sample.surfaceY());
            assertEquals(context.captureBiomeIndex(expected, -1), sample.biomeIndex());
            var after = stage.performanceSnapshot();
            assertEquals(before.get("biomeHits") + 1, after.get("biomeHits"));
            assertEquals(before.get("biomeFallbacks") + 2, after.get("biomeFallbacks"));
            assertEquals(1L, after.get("biomeSampleHits"));
            assertEquals(1L, after.get("chunkAllocations"));
            assertEquals(1L, after.get("hits"));

            assertTrue(after.get("sharedVolumes") > 0);
            for (int step : new int[]{2, 4, 8}) {
                int grid = 16 / step + 2;
                var samples = new ClientColumnSample[grid * grid];
                var captured = new ClientColumnSample(73, 73, 0, 0, 0, 0, 0, 0, 0,
                        ClientColumnSample.FLAG_CAPTURED, 0, 0, 0, 0, 0, 0, 0);
                samples[grid + 1] = captured;
                if (step <= 4) samples[grid + 2] = PredictionSurfaceRefinement.basic(sample);
                long start = stage.performanceSnapshot().get("reusedGridColumns");
                stage.reuseGrid(-16, 0, step, grid, samples, () -> true);
                stage.reuseGrid(-16, 0, step, grid, samples, () -> true);
                assertSame(captured, samples[grid + 1]);
                for (int z = 0; z < grid; z++) for (int x = 0; x < grid; x++) {
                    var value = samples[z * grid + x];
                    if (z == 0 || x == 0 || z == grid - 1 || x == grid - 1) assertNull(value);
                    else if (value != captured) {
                        assertFalse(value.surfacePending());
                        assertSame(stage.column(-16 + (x-1)*step, (z-1)*step), value.volume());
                    }
                }
                assertEquals(start + (grid-2)*(grid-2) - 1, stage.performanceSnapshot().get("reusedGridColumns"));
                assertEquals(1L, stage.builds());
            }
        } finally {
            context.close();
        }
    }
}
