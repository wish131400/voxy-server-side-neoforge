package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.*;
import net.minecraft.world.level.biome.*;
import net.minecraft.world.level.levelgen.*;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.*;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.core.Holder;
import net.minecraft.world.level.chunk.ProtoChunk;

/** Offline upper-bound experiment. No runtime protocol, game files or network required. */
class PredictionBiomeReplayTest {
    @BeforeAll static void bootstrap(){PredictionNetherDecorationTest.bootstrap();}
    @AfterAll static void restore(){PredictionNetherDecorationTest.restore();}

    private static ClientTerrainSampler context() {
        var lookup=PredictionNetherDecorationTest.lookup;
        var settings=lookup.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(NoiseGeneratorSettings.OVERWORLD);
        var key=ResourceKey.create(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST,Level.OVERWORLD.location());
        var preset=lookup.lookupOrThrow(Registries.MULTI_NOISE_BIOME_SOURCE_PARAMETER_LIST).getOrThrow(key);
        var generator=new NoiseBasedChunkGenerator(MultiNoiseBiomeSource.createFromPreset(preset),settings);
        var random=RandomState.create(settings.value(),lookup.lookupOrThrow(Registries.NOISE),42);
        var profile=new DimensionProfile(Level.OVERWORLD.location(),42,-64,384,"noise","minecraft:overworld",1);
        return new ClientTerrainSampler(42,profile,generator,random,LevelHeightAccessor.create(-64,384),63,null,PredictionNetherDecorationTest.access);
    }
    private static PredictionSurfaceStage stage(ClientTerrainSampler context, AtomicReference<ProtoChunk> captured) {
        return new PredictionSurfaceStage(context,(pos,chunk)->{
            captured.set(chunk);
            for(int y=32;y<76;y++)for(int z=0;z<16;z++)for(int x=0;x<16;x++) {
                int top=54+(x+z*3)%22;
                if(y<top || y<63)chunk.getSection(chunk.getSectionIndex(y)).setBlockState(x,y&15,z,
                        (y<top ? Blocks.STONE : Blocks.WATER).defaultBlockState());
            }
        });
    }
    private static PredictionBiomePages pages(PredictionSurfaceStage stage)throws Exception {
        var f=PredictionSurfaceStage.class.getDeclaredField("biomePages");f.setAccessible(true);
        return (PredictionBiomePages)f.get(stage);
    }
    @Test void replayPrecomputedQuartsPreservesSurfaceAndVolume() throws Exception {
        var cpu = java.lang.management.ManagementFactory.getThreadMXBean();
        boolean timed = cpu.isCurrentThreadCpuTimeSupported() && cpu.isThreadCpuTimeEnabled();
        java.util.function.LongSupplier clock = timed ? cpu::getCurrentThreadCpuTime : () -> 0L;
        long cold = 0, warm = 0, bytes = 0, raw = 0;
        var chunks = new ProtoChunk[24];
        var frames = new BiomePageFixture.Frame[24];
        int differentQuarts = 0, affectedPages = 0;
        var captured = new AtomicReference<ProtoChunk>();
        var replayed = new AtomicReference<ProtoChunk>();
        try (var producer = context(); var direct = context(); var receiver = context();
             var original = stage(direct, captured); var replay = stage(receiver, replayed)) {
            var localPages = pages(original);
            var receivedPages = pages(replay);
            for (int n = -4; n < 24; n++) {
                int cx = n*23-128, cz = n*17+56, x = cx*16, z = cz*16;
                long start = clock.getAsLong();
                original.column(x, z);
                long afterCold = clock.getAsLong();
                var frame = BiomePageFixture.encode(captured.get(), direct.profile());
                boolean installed = BiomePageFixture.replay(frame.compressed(), receiver.profile(), cx, cz, receivedPages);
                long afterDecode = clock.getAsLong();
                replay.column(x, z);
                long end = clock.getAsLong();
                assertTrue(installed);
                assertNotSame(captured.get(), replayed.get());
                if (n >= 0) {
                    cold += afterCold-start;
                    chunks[n] = captured.get();
                    frames[n] = frame;
                    warm += end-afterDecode;
                    bytes += frame.compressed().length;
                    raw += frame.rawBytes();
                }
                var page = localPages.begin(cx, cz);
                var restored = receivedPages.begin(cx, cz);
                assertNotSame(page, restored);
                int diff = 0;
                for (int i = 0; i < BiomePageFixture.COUNT; i++) {
                    int qx = cx*4+(i&3), qy = (i>>4)-16, qz = cz*4+((i>>2)&3);
                    var key = captured.get().getNoiseBiome(qx,qy,qz).unwrapKey().orElseThrow();
                    assertEquals(key, page.resolve(null,qx,qy,qz).unwrapKey().orElseThrow());
                    assertEquals(key, restored.resolve(null,qx,qy,qz).unwrapKey().orElseThrow());
                    assertEquals(key, replayed.get().getNoiseBiome(qx,qy,qz).unwrapKey().orElseThrow());
                    // A second climate traversal is not a substitute for the captured keys.
                    if (!producer.noiseBiome(qx,qy,qz).unwrapKey().orElseThrow().equals(key)) diff++;
                }
                if (n >= 0 && diff > 0) { differentQuarts += diff; affectedPages++; }
                for (int i = 0; i < 256; i++) {
                    int bx = x+(i&15), bz = z+(i>>4);
                    assertEquals(original.column(bx,bz), replay.column(bx,bz));
                    assertEquals(original.sample(bx,bz).biomeIndex(), replay.sample(bx,bz).biomeIndex());
                }
            }
            assertEquals(0, original.failures());
            assertEquals(0, replay.failures());
            assertEquals(28L, replay.performanceSnapshot().get("biomePageRestores"));
            assertTrue(bytes > 0 && bytes < raw);
            // Windows thread CPU time can advance in 15.625 ms steps. Time whole batches, then
            // normalize to one 24-page pass. Never benchmark an already-published receiver page.
            int repeats = 64;
            long sizeCheck = 0, installedCount = 0;
            long start = clock.getAsLong();
            for (int rep = 0; rep < repeats; rep++) for (var chunk : chunks)
                sizeCheck += BiomePageFixture.encode(chunk, direct.profile()).compressed().length;
            long split = clock.getAsLong();
            for (int rep = 0; rep < repeats; rep++) {
                var fresh = new PredictionBiomePages(-16, 79, 65536);
                for (int n = 0; n < frames.length; n++) {
                    var pos = chunks[n].getPos();
                    if (BiomePageFixture.replay(frames[n].compressed(), receiver.profile(),
                            pos.getMinBlockX() >> 4, pos.getMinBlockZ() >> 4, fresh)) installedCount++;
                }
            }
            long encode = (split-start)/repeats, decode = (clock.getAsLong()-split)/repeats;
            assertEquals(bytes*repeats, sizeCheck);
            assertEquals(frames.length*repeats, installedCount);
            System.out.println("BIOME_REPLAY chunks=24 warmup=4 source=ProtoChunk cpuAvailable=" + timed
                    + " codecRepeats=" + repeats
                    + " coldCpuNs=" + (timed ? cold : -1) + " seededCpuNs=" + (timed ? warm : -1)
                    + " encodeCpuNs=" + (timed ? encode : -1) + " decodeInstallCpuNs=" + (timed ? decode : -1)
                    + " receiverCpuNs=" + (timed ? warm+decode : -1) + " rawBytes=" + raw + " compressedBytes=" + bytes
                    + " independentDifferentQuarts=" + differentQuarts + " independentAffectedPages=" + affectedPages);
        }
    }

    @Test void mismatchedPageFallsBackWithoutPublishingPartialQuarts() throws Exception {
        var captured = new AtomicReference<ProtoChunk>();
        var local = new AtomicReference<ProtoChunk>();
        try (var context = context(); var fallback = context(); var source = stage(context, captured);
             var target = stage(fallback, local)) {
            source.column(-16, 32);
            var profile = fallback.profile();
            var cache = pages(target);
            var bytes = BiomePageFixture.encode(captured.get(), profile).compressed();
            var wrong = new DimensionProfile(profile.dimension(),42,-64,384,"noise","minecraft:overworld",2);
            assertFalse(BiomePageFixture.replay(bytes, wrong, -1, 2, cache));
            assertFalse(BiomePageFixture.replay(bytes, profile, -2, 2, cache));
            assertFalse(BiomePageFixture.replay(bytes, profile, -1, 2, cache, key -> null));
            assertFalse(BiomePageFixture.replay(bytes, profile, -1, 2, cache,
                    key -> PredictionNetherDecorationTest.biomes.getHolderOrThrow(Biomes.THE_END)));
            assertFalse(BiomePageFixture.replay(Arrays.copyOf(bytes, bytes.length-1), profile, -1, 2, cache));
            bytes[bytes.length-1] ^= 1;
            assertFalse(BiomePageFixture.replay(bytes, profile, -1, 2, cache));
            assertEquals(0, cache.bytes());
            assertNotNull(target.column(-16,32));
            assertNotNull(local.get().getNoiseBiome(-4,0,8).unwrapKey().orElseThrow());
            assertTrue(cache.bytes() > 0);
            assertEquals(0L, target.performanceSnapshot().get("biomePageRestores"));
            assertEquals(0, target.failures());
        }
    }

    @Test @SuppressWarnings("unchecked")
    void equalFitnessDependsOnTraversalButCapturedKeySurvivesReplay() throws Exception {
        // S22 seed 42: identical climate and two global minima, selected by the previous R-tree leaf.
        int x = -327, y = -16, z = 362;
        var captured = new AtomicReference<ProtoChunk>();
        try (var context = context(); var stage = stage(context, captured)) {
            var source = (MultiNoiseBiomeSource) context.biomeSourceContext();
            var climate = context.randomStateContext().sampler();
            var parameters = MultiNoiseBiomeSource.class.getDeclaredMethod("parameters");
            parameters.setAccessible(true);
            var list = (Climate.ParameterList<Holder<Biome>>) parameters.invoke(source);
            var fitness = Climate.ParameterPoint.class.getDeclaredMethod("fitness", Climate.TargetPoint.class);
            fitness.setAccessible(true);
            var target = climate.sample(x,y,z);
            var nearest = new java.util.HashMap<ResourceKey<Biome>,Long>();
            for (var pair : list.values()) nearest.merge(pair.getSecond().unwrapKey().orElseThrow(),
                    (Long) fitness.invoke(pair.getFirst(), target), Math::min);
            var best = java.util.Collections.min(nearest.values());
            assertEquals(best, nearest.get(Biomes.OCEAN));
            assertEquals(best, nearest.get(Biomes.RIVER));
            var outcomes = new java.util.HashSet<ResourceKey<Biome>>();
            for (int offset = -64; offset <= 64; offset++) {
                source.getNoiseBiome(x+offset,y,z,climate);
                outcomes.add(source.getNoiseBiome(x,y,z,climate).unwrapKey().orElseThrow());
            }
            assertEquals(target, climate.sample(x,y,z));
            assertEquals(java.util.Set.of(Biomes.OCEAN, Biomes.RIVER), outcomes);
            int cx = x >> 2, cz = z >> 2;
            stage.column(cx*16, cz*16);
            var actual = captured.get().getNoiseBiome(x,y,z).unwrapKey().orElseThrow();
            assertTrue(outcomes.contains(actual));
            var frame = BiomePageFixture.encode(captured.get(), context.profile());
            var copy = new PredictionBiomePages(-16, 79, 65536);
            assertTrue(BiomePageFixture.replay(frame.compressed(), context.profile(), cx, cz, copy));
            assertEquals(actual, copy.begin(cx,cz).resolve(null,x,y,z).unwrapKey().orElseThrow());
            System.out.println("BIOME_TIE quart=-327,-16,362 fitness=" + best + " outcomes=" + outcomes + " captured=" + actual);
        }
    }
}
