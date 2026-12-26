package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.MobSpawnSettings;
import org.junit.jupiter.api.Test;

class PredictionHillSnowTest {
    private static Biome climate(boolean precipitation) {
        return new Biome.BiomeBuilder().hasPrecipitation(precipitation).temperature(.23f).downfall(.8f)
                .specialEffects(new BiomeSpecialEffects.Builder().fogColor(0).waterColor(0).waterFogColor(0).skyColor(0).build())
                .mobSpawnSettings(MobSpawnSettings.EMPTY).generationSettings(BiomeGenerationSettings.EMPTY).build();
    }

    @Test void hillUsesWorldgenClimateWhenLivePrecipitationIsNone() {
        ClientTerrainSamplerTest.bootstrapMinecraft();
        var taiga = spy(climate(true));
        doReturn(Biome.Precipitation.NONE).when(taiga).getPrecipitationAt(any(BlockPos.class));
        var dry = climate(false);
        var sampler = new ClientTerrainSampler(42, PredictionDecorationQueryTest.PROFILE) {
            @Override Holder<Biome> cacheBiomeHolder(int index) {
                return index == 0 ? Holder.direct(taiga) : index == 1 ? Holder.direct(dry) : null;
            }
        };
        var high = new BlockPos(-22190, 153, 6694);
        assertTrue(sampler.snowAt(0, new BlockPos(-22190, 148, 6678)));
        assertTrue(sampler.snowAt(0, high));
        assertFalse(sampler.snowAt(0, new BlockPos(-22173, 137, 6638)));
        assertFalse(sampler.snowAt(1, high), "dry climate");
        assertFalse(sampler.snowAt(-1, high), "missing holder");
    }
}
