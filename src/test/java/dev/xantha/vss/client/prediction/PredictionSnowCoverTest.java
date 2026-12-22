package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class PredictionSnowCoverTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    @Test void staleOrInterruptedWorkNeverTouchesSampler() {
        var sampler = mock(ClientTerrainSampler.class);
        var raw = tile();
        var samples = samples();
        assertThrows(CancellationException.class, () -> PredictionSnowCover.preview(raw, samples, sampler, () -> false));
        Thread.currentThread().interrupt();
        try {
            assertThrows(CancellationException.class, () -> PredictionSnowCover.preview(raw, samples, sampler));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        verifyNoInteractions(sampler);
    }

    @Test void cancellationInsideLookupStopsSameRowAndDiscardsPartialCover() {
        var raw = tile();
        var original = raw.columns().clone();
        var samples = samples();
        var current = new AtomicBoolean(true);
        var sampler = mock(ClientTerrainSampler.class);
        when(sampler.cacheBiomeIndices()).thenReturn(Map.of("test:cold", 7));
        when(sampler.snowAt(eq(7), any())).thenAnswer(inv -> {
            current.set(false);
            return true;
        });
        assertThrows(CancellationException.class, () -> PredictionSnowCover.preview(raw, samples, sampler, current::get));
        verify(sampler, times(1)).snowAt(eq(7), any());
        assertArrayEquals(original, raw.columns());
    }

    @Test void lastLookupCannotReturnStalePreview() {
        var samples = samples();
        Arrays.fill(samples, 0, 4, null);
        var sampler = mock(ClientTerrainSampler.class);
        var current = new AtomicBoolean(true);
        when(sampler.cacheBiomeIndices()).thenReturn(Map.of("test:cold", 7));
        when(sampler.snowAt(eq(7), any())).thenAnswer(inv -> {
            current.set(false);
            return false;
        });
        assertThrows(CancellationException.class, () -> PredictionSnowCover.preview(tile(), samples, sampler, current::get));
        verify(sampler).snowAt(eq(7), eq(new net.minecraft.core.BlockPos(-2, 64, 8)));
    }

    private static ClientColumnSample[] samples() {
        var samples = new ClientColumnSample[9];
        Arrays.fill(samples, PredictionVoxelFixtures.sample(64));
        return samples;
    }

    private static PredictionVoxySource.Tile tile() {
        var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, -1, 2, 0);
        var columns = new PredictionVoxySource.Column[4];
        Arrays.fill(columns, new PredictionVoxySource.Column(List.of(new PredictionVoxySource.Run(60, 64,
                Blocks.GRASS_BLOCK.defaultBlockState())), "test:cold"));
        return new PredictionVoxySource.Tile(key, -4, 6, 4, 2, 2, columns, List.of(), 512);
    }
}
