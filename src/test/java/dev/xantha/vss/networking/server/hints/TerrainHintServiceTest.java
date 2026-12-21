package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.common.processing.EncodedColumnData;
import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload;
import dev.xantha.vss.testutil.ColumnFilterFixtures;
import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TerrainHintServiceTest {
    @Test void forecastNeverClaimsAbsenceAndIsSupersededByWorldEvidence() {
        var index = new TerrainHintIndex();
        var k = new TerrainHintIndex.Key(Level.OVERWORLD, -98, 17);
        var e = index.forecast(k);
        assertNull(index.get(k));
        assertFalse(e.absent);
        assertTrue(e.needsNoise());
        assertSame(e, index.forecast(k));
        index.observe(k, 1, true, null);
        assertNotSame(e, index.preview(k));
        assertTrue(index.get(k).absent);
        index.observe(k, 2, false, null);
        assertFalse(index.forecast(k).needsNoise());
        index.remove(k);
        assertNull(index.preview(k));
        index.forecast(k);
        index.clear();
        assertNull(index.preview(k));
    }

    @BeforeAll static void bootstrap() { ColumnFilterFixtures.biomes(); }
    @Test void legacyPredictionAloneDoesNotOptIn() {
        var player = new dev.xantha.vss.networking.server.state.PlayerRequestState();
        int prediction = dev.xantha.vss.common.VSSConstants.CAPABILITY_PREDICTIVE_WORLDGEN;
        int hints = dev.xantha.vss.common.VSSConstants.CAPABILITY_TERRAIN_HINTS;
        player.setClientCapabilities(prediction);
        assertFalse(player.supportsTerrainHints());
        player.setClientCapabilities(hints);
        assertFalse(player.supportsTerrainHints());
        player.setClientCapabilities(hints | prediction);
        assertTrue(player.supportsTerrainHints());
        assertFalse(player.supportsTerrainBatches());
        player.setClientCapabilities(hints | prediction | dev.xantha.vss.common.VSSConstants.CAPABILITY_TERRAIN_BATCHES);
        assertTrue(player.supportsTerrainBatches());
    }
    @Test void noiseOnlyEstimateUsesNoWorldAndReturnsBiomeAnchor() throws Exception {
        var lookup = net.minecraft.data.registries.VanillaRegistries.createLookup();
        var biome = lookup.lookupOrThrow(net.minecraft.core.registries.Registries.BIOME)
                .getOrThrow(net.minecraft.world.level.biome.Biomes.PLAINS);
        var settings = lookup.lookupOrThrow(net.minecraft.core.registries.Registries.NOISE_SETTINGS)
                .getOrThrow(net.minecraft.world.level.levelgen.NoiseGeneratorSettings.OVERWORLD);
        var random = net.minecraft.world.level.levelgen.RandomState.create(settings.value(),
                lookup.lookupOrThrow(net.minecraft.core.registries.Registries.NOISE), 42);
        var gen = new net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator(
                new net.minecraft.world.level.biome.FixedBiomeSource(biome), settings);
        var heights = net.minecraft.world.level.LevelHeightAccessor.create(-64, 384);
        var point = TerrainHintSampler.estimate(-320, 512, gen, random, heights).getFirst();
        assertNull(point.block());
        assertEquals(0, point.slot());
        assertEquals("minecraft:plains", point.biome().toString());
        assertEquals(gen.getBaseHeight(-320, 512, net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR_WG,
                heights, random), point.floor());
        var index = new TerrainHintIndex();
        var key = new TerrainHintIndex.Key(Level.OVERWORLD, -20, 32);
        index.observe(key, 0, true, null);
        var queue = new TerrainDemandQueue(0, 0);
        var grid = new TerrainDemandQueue.Grid(-320, 512, 4);
        var sampler = new TerrainBatchSampler();
        long remaining = (1L << 27) | 1L;
        for (int n = 0; remaining != 0 && n < 2; n++) {
            var targets = new java.util.ArrayList<TerrainBatchSampler.Target>();
            for (long bits = remaining; bits != 0; bits &= bits - 1)
                targets.add(new TerrainBatchSampler.Target(Long.numberOfTrailingZeros(bits), index.get(key)));
            var result = sampler.sample(index, queue, grid, targets, null, null, gen, random, heights);
            for (var sample : result.payload().unpack()) {
                assertNull(sample.block());
                assertEquals(gen.getBaseHeight(grid.blockX(sample.slot()), grid.blockZ(sample.slot()),
                        net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR_WG, heights, random), sample.floor());
                remaining &= ~(1L << sample.slot());
            }
        }
        assertEquals(0, remaining);
        assertEquals(2, sampler.estimates.sum());
        assertEquals(0x8001, index.get(key).sampled);
    }
    @Test void completeForecastPageSurvivesSlicingAndSecondPlayerReusesEveryPoint() throws Exception {
        var lookup = net.minecraft.data.registries.VanillaRegistries.createLookup();
        var biome = lookup.lookupOrThrow(net.minecraft.core.registries.Registries.BIOME)
                .getOrThrow(net.minecraft.world.level.biome.Biomes.PLAINS);
        var settings = lookup.lookupOrThrow(net.minecraft.core.registries.Registries.NOISE_SETTINGS)
                .getOrThrow(net.minecraft.world.level.levelgen.NoiseGeneratorSettings.OVERWORLD);
        var random = net.minecraft.world.level.levelgen.RandomState.create(settings.value(),
                lookup.lookupOrThrow(net.minecraft.core.registries.Registries.NOISE), 42);
        var gen = new net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator(
                new net.minecraft.world.level.biome.FixedBiomeSource(biome), settings);
        var heights = net.minecraft.world.level.LevelHeightAccessor.create(-64, 384);
        var sampler = new TerrainBatchSampler();
        var index = new TerrainHintIndex();
        var grid = new TerrainDemandQueue.Grid(-516, 508, 8);
        var targets = new java.util.ArrayList<TerrainBatchSampler.Target>();
        for (int slot = 0; slot < 64; slot++) {
            var key = new TerrainHintIndex.Key(Level.OVERWORLD, grid.blockX(slot) >> 4, grid.blockZ(slot) >> 4);
            targets.add(new TerrainBatchSampler.Target(slot, index.forecast(key)));
            assertNull(index.get(key));
        }
        for (int player = 0; player < 2; player++) {
            var queue = new TerrainDemandQueue(0, 0);
            TerrainBatchSampler.Result result = null;
            for (int slice = 0; slice < 64; slice++) {
                result = sampler.sample(index, queue, grid, targets, null, null, gen, random, heights);
                if (result.payload() != null) break;
                assertEquals(0, result.processed());
            }
            assertNotNull(result.payload());
            assertEquals(-1L, result.processed());
            assertEquals(64, result.payload().unpack().size());
            assertEquals(64, sampler.estimates.sum());
            assertEquals(0, sampler.failures.sum());
        }
        assertEquals(1, sampler.packetHits.sum());
    }

    @Test void detachedHeightMaterialAndLiquidAreExclusive() throws Exception {
        var section = ColumnFilterFixtures.stone();
        section.setBlockState(0, 1, 0, Blocks.WATER.defaultBlockState());
        section.setBlockState(0, 2, 0, Blocks.WATER.defaultBlockState());
        var b = new FriendlyByteBuf(Unpooled.buffer());
        try {
            b.writeVarInt(1).writeByte(-1);
            section.write(b);
            b.writeBoolean(false).writeBoolean(false);
            byte[] bytes = new byte[b.readableBytes()];
            b.readBytes(bytes);
            var data = new EncodedColumnData(1, 1, 0, bytes.length, bytes, 10, 5, true);
            var points = TerrainHintSampler.generated(data, ColumnFilterFixtures.biomes());
            assertEquals(1, points.size());
            var p = points.getFirst();
            assertEquals(-15, p.floor());
            assertEquals(-13, p.liquidY());
            assertEquals(1, p.fluid());
            assertEquals("minecraft:stone", p.block().toString());
            bytes[0] = 0;
            assertTrue(TerrainHintSampler.generated(data, ColumnFilterFixtures.biomes()).isEmpty());
        } finally { b.release(); }
    }
    @Test void highestSectionWinsAndAirIsUnknown() throws Exception {
        var data = EncodedColumnData.encode(ColumnFilterFixtures.source(9), 21);
        var points = TerrainHintSampler.generated(data, ColumnFilterFixtures.biomes());
        assertEquals(1, points.size());
        assertEquals(17, points.getFirst().floor());
        assertEquals(0, points.getFirst().fluid());
    }
    @Test void negativeRegionsNeverAliasAndRealWinsOverAbsent() {
        var index = new TerrainHintIndex();
        var k = new TerrainHintIndex.Key(Level.OVERWORLD, -1, -1);
        assertEquals(1023, k.slot());
        assertEquals(-1, k.region().x());
        index.observe(k, 0, true, null);
        var stale = index.next();
        assertTrue(stale.absent);
        index.observe(k, 4, false, null);
        index.observe(k, 0, true, null);
        assertFalse(index.get(k).absent);
        assertNotSame(stale, index.get(k));
        assertNull(index.get(new TerrainHintIndex.Key(Level.OVERWORLD, 31, 31)));
        index.remove(k);
        assertNull(index.next());
    }
    @Test void sameStampSameManifestChangedBytesDiscardSharedSamples() {
        var index = new TerrainHintIndex();
        var k = new TerrainHintIndex.Key(Level.OVERWORLD, 1, 1);
        var first = new EncodedColumnData(1, 1, 0, 1, new byte[]{1}, 10, 5, true);
        index.observe(k, 10, false, first);
        var a = index.get(k);
        a.samples[0] = new TerrainHintS2CPayload.Point(0, 64, 64, 0, null, Level.OVERWORLD.location());
        index.observe(k, 10, false, first);
        assertSame(a.samples[0], index.next().samples[0]);
        index.observe(k, 9, false, null);
        assertSame(a, index.get(k));
        index.observe(k, 10, false, new EncodedColumnData(1, 1, 0, 1, new byte[]{2}, 10, 5, true));
        assertNull(index.get(k).samples[0]);
        assertNotEquals(a.serial, index.get(k).serial);
    }
    @Test void rangeOverflowAndCreditAndMsptAreFailClosed() {
        assertFalse(TerrainHintService.inRange(Integer.MIN_VALUE, 0, 1, 0, 200));
        assertFalse(TerrainHintService.inRange(16, 0, 0, 0, 200));
        assertTrue(TerrainHintService.inRange(-17, 0, 0, 0, 20));
        assertFalse(TerrainHintService.inRange(21, 0, 0, 0, 20));
        assertTrue(TerrainHintService.spare(8500, 8500, 300, 29_000_000, 30));
        assertFalse(TerrainHintService.spare(8500, 8500, 300, 30_000_000, 30));
        assertFalse(TerrainHintService.spare(8500, 8500, 300, 40_000_000, 0));
        assertFalse(TerrainHintService.spare(8500, 8491, 300, 0, 0));
        assertFalse(TerrainHintService.spare(8491, 8500, 300, 0, 0));
    }
}
