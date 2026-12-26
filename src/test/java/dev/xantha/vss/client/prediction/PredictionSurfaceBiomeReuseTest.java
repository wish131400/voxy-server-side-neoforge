package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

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

    @Test void compactPagesPreserveEveryQuartAndOnlyChargeRetainedBytes() {
        var sampler = org.mockito.Mockito.mock(ClientTerrainSampler.class);
        var holders = new java.util.ArrayList<net.minecraft.core.Holder<net.minecraft.world.level.biome.Biome>>();
        var biome = org.mockito.Mockito.mock(net.minecraft.world.level.biome.Biome.class);
        for (int i=0; i<255; i++) holders.add(net.minecraft.core.Holder.direct(biome));
        int[] count = {1};
        org.mockito.Mockito.when(sampler.noiseBiome(org.mockito.Mockito.anyInt(),org.mockito.Mockito.anyInt(),
                org.mockito.Mockito.anyInt())).thenAnswer(call -> {
            int x = call.getArgument(0), y = call.getArgument(1), z = call.getArgument(2);
            return holders.get(((y+8)*16 + (z&3)*4 + (x&3)) % count[0]);
        });
        for (int n : new int[]{1,2,3,4,5,16,17,255}) {
            count[0] = n;
            var pages = new PredictionBiomePages(-8,7,4096);
            var page = pages.begin(-1,-1);
            for (int i=0;i<256;i++) page.resolve(sampler,-4+(i&3),-8+(i>>4),-4+((i>>2)&3));
            pages.publish(page);
            int bits = n==1 ? 0 : n==2 ? 1 : n<=4 ? 2 : n<=16 ? 4 : 8;
            assertEquals(192L + n*8L + 32L*bits, pages.bytes());
            var restored = pages.begin(-1,-1);
            for (int i=0;i<256;i++) assertSame(holders.get(i%n),
                    restored.resolve(null,-4+(i&3),-8+(i>>4),-4+((i>>2)&3)));
            pages.close();
        }
    }

    @Test void latePaletteExpansionPreservesSparseVisitsAndRepeatedSourceCalls() {
        var pages = new PredictionBiomePages(-1, 0, 1024);
        var page = pages.begin(-1, 0);
        var input = mock(ClientTerrainSampler.class);
        var first = net.minecraft.core.Holder.direct(mock(net.minecraft.world.level.biome.Biome.class));
        var second = net.minecraft.core.Holder.direct(first.value());
        when(input.noiseBiome(anyInt(), anyInt(), anyInt())).thenReturn(first);
        when(input.noiseBiome(-1, 0, 3)).thenReturn(first).thenReturn(second);
        for (int i = 31; i > 0; i--)
            assertSame(first, page.resolve(input, -4 + (i & 3), -1 + (i >> 4), (i >> 2) & 3));
        assertEquals(192 + 8 + 4, page.bytes());
        assertSame(second, page.resolve(input, -1, 0, 3));
        pages.publish(page);
        assertEquals(0, pages.bytes(), "a duplicate must not fill the missing quart");
        page.resolve(input, -4, -1, 0);
        pages.publish(page);
        var restored = pages.begin(-1, 0);
        for (int i = 0; i < 32; i++)
            assertSame(i == 31 ? second : first, restored.resolve(null, -4 + (i & 3), -1 + (i >> 4), (i >> 2) & 3));
    }

    @Test void postHookCaptureReadsFlatChunkOncePerQuartAndTracksVerticalChanges() {
        var input = mock(ClientTerrainSampler.class);
        var chunk = mock(ProtoChunk.class);
        var lower = net.minecraft.core.Holder.direct(mock(net.minecraft.world.level.biome.Biome.class));
        var upper = net.minecraft.core.Holder.direct(mock(net.minecraft.world.level.biome.Biome.class));
        when(chunk.getNoiseBiome(anyInt(), eq(-1), anyInt())).thenReturn(lower);
        when(chunk.getNoiseBiome(-1, 0, -1)).thenReturn(upper);
        when(input.captureBiomeIndex(lower, -1)).thenReturn(-1);
        when(input.captureBiomeIndex(upper, -1)).thenReturn(42);
        var cache = new PredictionSurfaceStage.SurfaceBiomes();
        for (int z = -16; z < 0; z++) for (int x = -16; x < 0; x++)
            assertEquals(-1, cache.capture(input, chunk, x >> 2, -1, z >> 2));
        verify(chunk, times(16)).getNoiseBiome(anyInt(), eq(-1), anyInt());
        verify(input, times(16)).captureBiomeIndex(lower, -1);
        assertEquals(42, cache.capture(input, chunk, -1, 0, -1));
        assertEquals(-1, cache.capture(input, chunk, -1, -1, -1));
        verify(input, never()).noiseBiome(anyInt(), anyInt(), anyInt());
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
                samples[grid + 2] = PredictionSurfaceRefinement.basic(sample);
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
                for (int flag : new int[]{ClientColumnSample.FLAG_CAPTURE_MIP, ClientColumnSample.FLAG_PARENT_LOD,
                        ClientColumnSample.FLAG_CITY_GROUND}) {
                    var protectedPoint = new ClientColumnSample(73, 73, 0, 0, 0, 0, 0, 0, 0,
                            flag | ClientColumnSample.FLAG_SURFACE_PENDING, 0, 0, 0, 0, 0, 0, 0);
                    samples[grid + 2] = protectedPoint;
                    stage.reuseGrid(-16, 0, step, grid, samples, () -> true);
                    assertSame(protectedPoint, samples[grid + 2]);
                }
                assertEquals(1L, stage.builds());
            }
        } finally {
            context.close();
        }
    }

    @Test void trimmedColumnsMatchPostHookBlocksAndReuseIdenticalGridSamples() {
        var context = PredictionNetherDecorationTest.sampler(Biomes.CRIMSON_FOREST, false);
        var built = new AtomicReference<ProtoChunk>();
        try (var stage = new PredictionSurfaceStage(context, (pos, chunk) -> {
            built.set(chunk);
            for (int y : new int[]{17, 18, 56}) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++)
                chunk.getSection(chunk.getSectionIndex(y)).setBlockState(x, y & 15, z, Blocks.NETHERRACK.defaultBlockState());
        })) {
            var samples = new ClientColumnSample[18 * 18];
            stage.refineChunk(-16, 0, 1, 18, samples, 1, 17, 1, 17, () -> true);
            var chunk = built.get();
            assertEquals(0, stage.failures());
            var registry = net.minecraft.core.registries.BuiltInRegistries.BLOCK;
            var cursor = new net.minecraft.core.BlockPos.MutableBlockPos();
            int reused = 0;
            for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                cursor.set(x - 16, 0, z);
                var full = PredictionColumnVolume.sample(chunk.getMinBuildHeight(), chunk.getHeight(), y -> {
                    var state = chunk.getBlockState(cursor.setY(y));
                    return state.isAir() ? -1 : registry.getId(state.getBlock());
                }, id -> {
                    var state = registry.byId(id).defaultBlockState();
                    return state.getFluidState().isEmpty() ? 0 : state.is(Blocks.LAVA) ? 2 : 1;
                });
                int i = (z + 1) * 18 + x + 1;
                assertEquals(full, samples[i].volume());
                assertEquals(stage.sample(x - 16, z), samples[i]);
                if (x > 0 && samples[i] == samples[i - 1]) reused++;
            }
            assertTrue(reused > 0);
        } finally { context.close(); }
    }
}
