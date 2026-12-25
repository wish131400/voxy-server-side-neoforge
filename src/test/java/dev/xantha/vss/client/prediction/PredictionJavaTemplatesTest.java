package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CancellationException;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class PredictionJavaTemplatesTest {
    @BeforeAll static void bootstrap() throws Exception {
        TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
    }

    static PredictionVoxySource.Tile forest(int step) {
        int axis = 64 / step;
        var key = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, -3, 4, 0);
        var columns = new PredictionVoxySource.Column[axis * axis];
        var soil = new PredictionVoxySource.Run(0, 64, Blocks.GRASS_BLOCK.defaultBlockState());
        Arrays.fill(columns, new PredictionVoxySource.Column(List.of(soil), "minecraft:forest"));
        return new PredictionVoxySource.Tile(key, -192, 256, 64, axis, step, columns, List.of(), 1024, false, 0);
    }

    @Test void forestUsesResidentGroundWithoutNativeTerrain() throws Exception {
        try (var backend = mockStatic(RustWorldgenBackend.class);
             var terrain = spy(PredictionFarDecorationNativeTest.javaSampler(Biomes.FOREST, 42))) {
            assertFalse(RustWorldgenBackend.available());
            assertTrue(PredictionFarDecorations.supported(terrain));
            var service = new PredictionFarDecorations(terrain);
            var base = forest(1);
            var preview = service.preview(base, null, true, k -> false, () -> true);
            assertTrue(preview.approximateDecorations());
            assertFalse(preview.surfaceComplete());
            var boxes = preview.features();
            assertTrue(boxes.stream().anyMatch(b -> PredictionPlantSupport.trunk(b.state())));
            assertTrue(boxes.stream().anyMatch(b -> PredictionVegetationTraits.groundCover(b.state())));
            assertEquals(boxes, new PredictionFarDecorations(terrain)
                    .preview(base, null, true, k -> false, () -> true).features());
            assertTrue(service.preview(base, null, true, k -> true, () -> true).features().isEmpty());
            assertTrue(service.preview(base, null, false, k -> false, () -> true).features().isEmpty());
            assertThrows(CancellationException.class, () -> service.preview(base, null, true, k -> false, () -> false));
            verify(terrain, never()).sampleDisplay(anyInt(), anyInt());
            var complete = service.templatesOnly(base, null, true, k -> false, () -> true);
            assertTrue(complete.surfaceComplete());
            assertEquals(boxes, complete.features().subList(0, complete.templateFeatures()));
        }
    }

    @Test void javaDispatchRespectsPreloadAndUserSettings() throws Exception {
        var config = VSSClientConfig.CONFIG;
        boolean enabled = config.predictionFarDecorations, decorations = config.predictionDecorations;
        int distance = config.predictionDistanceBlocks, exact = config.predictionExactDistanceBlocks;
        try {
            config.predictionFarDecorations = config.predictionDecorations = true;
            config.predictionDistanceBlocks = 8192;
            config.predictionExactDistanceBlocks = 1024;
            var terrain = PredictionFarDecorationNativeTest.javaSampler(Biomes.FOREST, 42);
            var profile = terrain.profile();
            assertFalse(PredictionFarDecorations.supported(ClientTerrainSampler.custom(42, profile, (x,z) -> 64)));
            assertFalse(PredictionFarDecorations.supported(ClientTerrainSampler.withSurfaceOverride(terrain, (x,z) -> 64)));
            var interior = spy(terrain);
            doReturn(true).when(interior).interiorTerrain();
            assertFalse(PredictionFarDecorations.supported(interior));
            var wrapped = new PredictionSurfaceTerrainSampler(terrain);
            try (var manager = new PredictionTileManager(Level.OVERWORLD, wrapped, PredictionMemoryBudget.SHARED, null)) {
                var near = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, 0, 0, 0);
                var far = new PredictionTileManager.PredictionTileKey(Level.OVERWORLD, 64, 0, 0);
                assertFalse(manager.templatesOnly());
                assertFalse(manager.farRegion(near));
                assertTrue(manager.farRegion(far));
                manager.setNearPreload(0, 0, 16);
                assertTrue(manager.templatesOnly());
                assertTrue(manager.farRegion(near));
                config.predictionFarDecorations = false;
                assertFalse(manager.templatesOnly());
                assertFalse(manager.farRegion(far));
                assertFalse(manager.restoreTemplates());
            }
        } finally {
            config.predictionFarDecorations = enabled;
            config.predictionDecorations = decorations;
            config.predictionDistanceBlocks = distance;
            config.predictionExactDistanceBlocks = exact;
        }
    }
}
