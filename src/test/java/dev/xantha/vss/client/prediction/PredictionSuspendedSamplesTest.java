package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.client.prediction.PredictionSuspendedSamples.Identity;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import java.util.Arrays;
import java.util.Set;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class PredictionSuspendedSamplesTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    private final PredictionTileKey key = new PredictionTileKey(Level.OVERWORLD, 3, 0, 1);
    private final PredictionSuspendedSamples cache = new PredictionSuspendedSamples();
    private final Identity fine = new Identity(1, 2, 64, false);
    private final ClientColumnSample point = PredictionVoxelFixtures.sample(64);

    @Test void passingWindowSkipsSeedsAndTinySlicesButKeepsUsefulWork() {
        var grid = new ClientColumnSample[66 * 66];
        Arrays.fill(grid, 0, 100, point);
        cache.keep(key, fine, grid, 100, 0, false);
        cache.keep(key, fine, grid, 99, 0, true);
        assertNull(cache.take(key, fine));
        cache.keep(key, fine, grid, 36, 0, true);
        assertSame(grid, cache.take(key, fine));
        assertNull(cache.take(key, fine));
        assertEquals(0L, cache.statistics().get("bytes").longValue());
    }

    @Test void previewDoesNotDestroyFinerWorkAndCaptureInvalidationDoes() {
        var grid = new ClientColumnSample[66 * 66];
        Arrays.fill(grid, 0, 100, point);
        cache.keep(key, fine, grid, 0, 0, false);
        var preview = new Identity(1, 2, 16, true);
        assertNull(cache.take(key, preview));
        var coarse = new ClientColumnSample[18 * 18];
        Arrays.fill(coarse, point);
        cache.keep(key, preview, coarse, 0, 0, false);
        assertSame(grid, cache.take(key, fine));
        cache.keep(key, fine, grid, 0, 0, false);
        assertNull(cache.take(key, new Identity(1, 3, 64, false)));
        assertNull(cache.take(key, fine));
        cache.keep(key, fine, grid, 0, 0, false);
        cache.discardAll(Set.of(key));
        assertNull(cache.take(key, fine));
        assertEquals(0L, cache.statistics().get("bytes").longValue());
    }

    @Test void passingWindowDoesNotSaveAnAlmostEntirelySeededGrid() {
        var grid = new ClientColumnSample[66 * 66];
        Arrays.fill(grid, point);
        cache.keep(key, fine, grid, grid.length - 1, 0, true);
        assertNull(cache.take(key, fine));
        assertEquals(0L, cache.statistics().get("bytes").longValue());
        cache.keep(key, fine, grid, grid.length - 1, 0, false);
        assertSame(grid, cache.take(key, fine));
    }

    @Test void completedSurfaceHooksCountEvenOnFullySeededGrid() {
        var grid = new ClientColumnSample[66 * 66];
        Arrays.fill(grid, PredictionSurfaceRefinement.basic(point));
        grid[0] = point;
        cache.keep(key, fine, grid, grid.length, grid.length, true);
        assertSame(grid, cache.take(key, fine));
    }
}
