package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.PositionUtil;
import dev.xantha.vss.networking.payloads.TerrainBatchS2CPayload;
import dev.xantha.vss.networking.payloads.TerrainDemandC2SPayload;
import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload;
import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload.Point;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import dev.xantha.vss.testutil.MinecraftTestBootstrap;
import io.netty.buffer.Unpooled;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PredictionTerrainHintsTest {
    private static final ResourceLocation DIM = ResourceLocation.parse("minecraft:overworld");
    private static final ResourceLocation PLAINS = ResourceLocation.parse("minecraft:plains");
    private static Point point(int i) { return new Point(i, 60, 63, 1, ResourceLocation.parse("minecraft:stone"), PLAINS); }
    @AfterEach void reset() { PredictionTerrainHints.clear(); }
    @Test void wideRegionWindowTracksAnchorWithoutWideningLegacyDemand() {
        PredictionTerrainHints.tick(DIM, 0, 0, 128, 1L, p -> fail());
        PredictionTerrainHints.tickRegions(true, false, 2L, p -> fail());
        assertFalse(PredictionTerrainHints.regionFits(DIM, 4096, 0, 64, 8));
        PredictionTerrainHints.tickRegions(true, true, 3L, p -> fail());
        assertTrue(PredictionTerrainHints.regionFits(DIM, 4096, 0, 128, 8));
        assertFalse(PredictionTerrainHints.intersects(DIM, 4096, 0, 64, 8));
        PredictionTerrainHints.tick(DIM, 4096, 0, 128, 4L, p -> fail());
        assertFalse(PredictionTerrainHints.regionFits(DIM, 4096, 0, 128, 8));
        assertTrue(PredictionTerrainHints.regionFits(DIM, 4096 * 16 + 4096, 0, 128, 8));
        PredictionTerrainHints.tickRegions(true, false, 5L, p -> fail());
        assertFalse(PredictionTerrainHints.regionFits(DIM, 4096 * 16 + 4096, 0, 64, 8));
    }
    @Test void gridLeaseNeedsActualTrafficAndNeverRenewsOnFragments() {
        var sent = new ArrayList<TerrainDemandC2SPayload>();
        PredictionTerrainHints.tick(DIM, 0, 0, 128, 1L, sent::add);
        var ticket = PredictionTerrainHints.anticipateGrid(DIM, 512, 512, 4, 8, 2L);
        assertNotNull(ticket);
        assertFalse(ticket.outstanding(3L));
        for (int i = 0; i < 2; i++) PredictionTerrainHints.tick(DIM, 0, 0, 128, 4L + i, sent::add);
        assertEquals(4, sent.size());
        assertTrue(ticket.outstanding(6L));
        assertNull(PredictionTerrainHints.anticipateGrid(DIM, 512, 512, 4, 8, 7L));
        var first = sent.getFirst();
        for (int i = 0; i < 4; i++) PredictionTerrainHints.accept(DIM, first.x(), first.z(), 4, List.of(point(i)), 8L);
        assertTrue(ticket.outstanding(ticket.deadline - 1));
        assertFalse(ticket.outstanding(ticket.deadline));
        for (var packet : sent.subList(1, 4)) PredictionTerrainHints.accept(DIM, packet.x(), packet.z(), 4, List.of(), 9L);
        assertTrue(ticket.complete());
        assertFalse(ticket.outstanding(10L));
    }

    @Test void slowPeerCannotOvercommitGridTailsAndExpiryRestoresAdmission() {
        tick(1);
        var first = PredictionTerrainHints.anticipateGrid(DIM, 512, 512, 4, 16, 2L);
        assertNotNull(first);
        tick(3); tick(4); tick(5);
        assertEquals(9, sent.size());
        assertNull(PredictionTerrainHints.anticipateGrid(DIM, 1024, 512, 4, 8, 6L));
        assertNotNull(PredictionTerrainHints.anticipateGrid(DIM, 1024, 512, 4, 8, first.deadline));
    }

    @Test void fragmentedGridWaitsForLastBitWithoutExtendingDeadline() {
        tick(1);
        var ticket = PredictionTerrainHints.anticipateGrid(DIM, 512, 512, 4, 8, 2L);
        tick(3);
        assertEquals(4, sent.size());
        for (int n = 3; n >= 0; --n) {
            var page = sent.get(n);
            PredictionTerrainHints.accept(DIM, page.x(), page.z(), 4, IntStream.range(0,64)
                    .filter(i -> (page.mask() & (1L << i)) != 0 && !(i == 0 && page.x() == 508 && page.z() == 508))
                    .mapToObj(PredictionTerrainHintsTest::point).toList(), 4L);
        }
        assertFalse(ticket.complete());
        assertFalse(ticket.outstanding(ticket.deadline));
        PredictionTerrainHints.accept(DIM, 508, 508, 4, List.of(point(0)), 5L);
        assertTrue(ticket.complete());
        assertEquals(1, PredictionTerrainHints.Gate.GRID_DELIVERED.count.sum());
    }

    @Test void optionalChannelHasPublicClientDispatch() throws Exception {
        assertNotNull(dev.xantha.vss.networking.client.VSSClientPacketHandlers.class
                .getMethod("handleTerrainHint", TerrainHintS2CPayload.class));
    }
    @Test void compressedRoundTripAndBoundedDecode() throws Exception {
        var points = IntStream.range(0, 16).mapToObj(PredictionTerrainHintsTest::point).toList();
        var payload = TerrainHintS2CPayload.pack(DIM, -1, -1, points);
        assertEquals(1, payload.method());
        var buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            TerrainHintS2CPayload.encode(payload, buf);
            assertTrue(buf.readableBytes() + 25 <= payload.wireBudget());
            assertEquals(points, TerrainHintS2CPayload.decode(buf).unpack());
            assertFalse(buf.isReadable());
        } finally { buf.release(); }
        assertThrows(IllegalArgumentException.class, () -> TerrainHintS2CPayload.pack(DIM, 0, 0, List.of(point(1), point(1))));
        assertThrows(IllegalArgumentException.class, () -> new TerrainHintS2CPayload(DIM, 0, 0, 1, 4097, new byte[10]));
        assertThrows(IllegalArgumentException.class, () -> new TerrainHintS2CPayload(DIM, Integer.MIN_VALUE, 0, 0, 0, new byte[0]));
    }
    @Test void exactLatticeOnlyAndExpiryRevokeDirtyAndSessionClear() {
        var payload = TerrainHintS2CPayload.pack(DIM, -1, -1, List.of(point(15)));
        PredictionTerrainHints.accept(payload);
        long now = System.nanoTime();
        assertEquals(point(15), PredictionTerrainHints.lookup(DIM, -4, -4, now));
        assertNull(PredictionTerrainHints.lookup(PLAINS, -4, -4, now));
        assertNull(PredictionTerrainHints.lookup(DIM, -3, -4, now));
        assertNull(PredictionTerrainHints.lookup(DIM, -8, -4, now));
        assertNull(PredictionTerrainHints.lookup(DIM, -4, -4, now + 61_000_000_000L));
        PredictionTerrainHints.invalidate(PositionUtil.packPosition(-1, -1));
        assertNull(PredictionTerrainHints.lookup(DIM, -4, -4, now));
        PredictionTerrainHints.accept(payload);
        PredictionTerrainHints.accept(TerrainHintS2CPayload.pack(DIM, -1, -1, List.of()));
        assertNull(PredictionTerrainHints.lookup(DIM, -4, -4, now));
        PredictionTerrainHints.accept(payload);
        PredictionTerrainHints.clear();
        assertNull(PredictionTerrainHints.lookup(DIM, -4, -4, now));
    }
    @Test void tileManagerSkipsExactlyOnePreviewAndFallsBackAfterDirty() throws Exception {
        MinecraftTestBootstrap.initialize();
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var profile = new DimensionProfile(DIM, -64, 384, "noise", "overworld", 1);
        var sampler = new ClientTerrainSampler(42, profile) {
            @Override java.util.List<String> cacheBiomes() { return List.of(PLAINS.toString()); }
            @Override public ClientColumnSample samplePreview(int x, int z, int step) {
                calls.incrementAndGet();
                return PredictionVoxelFixtures.sample(80);
            }
        };
        try (var manager = new PredictionTileManager(net.minecraft.world.level.Level.OVERWORLD, sampler,
                new PredictionMemoryBudget(512L * PredictionMemoryBudget.MIB, 0, () -> Long.MAX_VALUE, System::nanoTime, 1),
                null, PredictionCpuBudget.fixed(1))) {
            var method = PredictionTileManager.class.getDeclaredMethod("sampleGridFast", int.class, int.class, int.class,
                    int.class, ClientColumnSample[].class, boolean.class, boolean.class, boolean.class, boolean.class,
                    java.util.function.BooleanSupplier.class);
            method.setAccessible(true);
            PredictionTerrainHints.accept(TerrainHintS2CPayload.pack(DIM, 20, 20, List.of(point(0))));
            var grid = new ClientColumnSample[16];
            method.invoke(manager, 320, 320, 16, 4, grid, true, false, false, true, (java.util.function.BooleanSupplier) () -> true);
            assertEquals(15, calls.get());
            assertTrue(PredictionTerrainHints.containsHint(grid));
            PredictionTerrainHints.invalidate(PositionUtil.packPosition(20, 20));
            method.invoke(manager, 320, 320, 16, 4, new ClientColumnSample[16], true, false, false, true,
                    (java.util.function.BooleanSupplier) () -> true);
            assertEquals(31, calls.get());
        }
    }
    @Test void previewSkipsLocalSampleButCannotBecomeRealOrExact() {
        MinecraftTestBootstrap.initialize();
        var sampler = new ClientTerrainSampler(0, new DimensionProfile(DIM, -64, 384, "noise", "overworld", 1)) {
            @Override java.util.List<String> cacheBiomes() { return List.of(PLAINS.toString()); }
            @Override public ClientColumnSample samplePreview(int x, int z, int step) { throw new AssertionError(); }
        };
        PredictionTerrainHints.accept(TerrainHintS2CPayload.pack(DIM, 20, 20, List.of(point(0))));
        var grid = new ClientColumnSample[4];
        PredictionTerrainHints.seedGrid(sampler, 320, 320, 8, 2, grid, true);
        var sample = grid[0];
        assertTrue(PredictionTerrainHints.containsHint(grid));
        assertTrue(sample.surfacePending());
        assertNull(grid[1]);
        PredictionTerrainHints.seedGrid(sampler, 320, 320, 8, 2, grid, true);
        assertSame(sample, grid[0]);
        assertTrue(sample.approximate());
        assertFalse(sample.captured());
        assertFalse(sample.reusableForDisplay());
        assertFalse(sample.reusableFor(false));
        assertTrue(sample.reusableFor(true));
        assertNull(PredictionTerrainHints.preview(sampler, 324, 320));
        assertEquals(1L, PredictionTerrainHints.hits());
        PredictionTerrainHints.clear();
        assertEquals(0L, PredictionTerrainHints.hits());
        assertEquals(0L, PredictionTerrainHints.metrics().get("previewHits"));
    }
    private final List<TerrainDemandC2SPayload> sent = new ArrayList<>();
    private void tick(long now) { PredictionTerrainHints.tick(DIM, 0, 0, 512, now, sent::add); }

    @Test void demandEnabledTracksAnchorWindowNotCachedHints() {
        PredictionTerrainHints.clear();
        assertFalse(PredictionTerrainHints.demandEnabled());
        tick(0);
        assertTrue(PredictionTerrainHints.demandEnabled());
        PredictionTerrainHints.tick(false, 0, 0, 512);
        assertFalse(PredictionTerrainHints.demandEnabled());
        tick(1);
        PredictionTerrainHints.clear();
        assertFalse(PredictionTerrainHints.demandEnabled());
    }

    @Test void realBatchCodecFillsOnlySolicitedPreviewPoints() {
        MinecraftTestBootstrap.initialize();
        tick(System.nanoTime());
        PredictionTerrainHints.anticipate(net.minecraft.world.level.Level.OVERWORLD, -512, 512, 4, 32);
        assertEquals(16, PredictionTerrainHints.metrics().get("queued"));
        tick(System.nanoTime());
        var batch = TerrainBatchS2CPayload.pack(DIM, -512, 512, 4, List.of(point(0), point(63)));
        PredictionTerrainHints.accept(batch);
        long now = System.nanoTime();
        assertEquals(point(0), PredictionTerrainHints.lookup(DIM, -512, 512, now));
        assertEquals(point(63), PredictionTerrainHints.lookup(DIM, -484, 540, now));
        assertNull(PredictionTerrainHints.lookup(DIM, -508, 512, now));
        PredictionTerrainHints.accept(batch);
        assertEquals(2L, PredictionTerrainHints.metrics().get("mergedPoints"));
        assertEquals(1L, PredictionTerrainHints.metrics().get("rejectedBatches"));
    }

    @Test void firstDemandNeedsNoHintsAndUsesNegativeBlockOriginsWithoutHalo() {
        tick(0);
        for (int step : new int[]{4, 8, 16, 32, 64}) {
            int x = -2044, z = -1020;
            PredictionTerrainHints.anticipate(DIM, x, z, step, 16, 1);
            PredictionTerrainHints.anticipate(DIM, x, z, step, 16, 2);
            tick(3);
            assertEquals(2, sent.size());
            tick(4);
            assertEquals(4, sent.size());
            for (int i = 0; i < 4; i++) {
                var packet = sent.get(i);
                assertEquals(DIM, packet.dimension());
                assertEquals(x + (i % 2) * 8 * step, packet.x());
                assertEquals(z + (i / 2) * 8 * step, packet.z());
                assertEquals(step, packet.step());
                assertEquals(-1L, packet.mask());
            }
            sent.clear();
        }
        assertEquals(20L, PredictionTerrainHints.metrics().get("deduplicated"));
        assertEquals(1280L, PredictionTerrainHints.metrics().get("requestedPoints"));
    }

    @Test void latestAnchorCutsBothEdgesAndSkipsCachedCellsIncludingSignedBit() {
        tick(0);
        PredictionTerrainHints.anticipate(DIM, -320, 0, 8, 8, 1);
        PredictionTerrainHints.accept(TerrainHintS2CPayload.pack(DIM, -19, 0, List.of(point(0))));
        PredictionTerrainHints.tick(DIM, 0, 0, 19, 2, sent::add);
        assertEquals(1, sent.size());
        long expected = 0;
        for (int i = 0; i < 64; i++) {
            int x = -320 + (i & 7) * 8;
            int distance = Math.abs(Math.floorDiv(x, 16));
            if (i != 2 && distance > 16 && distance <= 19) expected |= 1L << i;
        }
        assertEquals(expected, sent.getFirst().mask());
        PredictionTerrainHints.anticipate(DIM, -288, 0, 4, 8, 3);
        PredictionTerrainHints.tick(DIM, -18, 0, 19, 4, sent::add);
        assertEquals(1, sent.size(), "relocated to real coverage before send");
    }

    @Test void partialResponsesMergePerPointWithoutRenewingOldOrDirtySamples() {
        tick(0);
        PredictionTerrainHints.anticipate(DIM, -320, -320, 4, 8, 1);
        tick(2);
        PredictionTerrainHints.accept(DIM, -320, -320, 4, List.of(point(0), point(63)), 3);
        PredictionTerrainHints.accept(DIM, -320, -320, 4, List.of(point(1)), 100);
        assertEquals(point(63), PredictionTerrainHints.lookup(DIM, -292, -292, 101));
        assertEquals(point(0), PredictionTerrainHints.lookup(DIM, -320, -320, 101));
        assertNull(PredictionTerrainHints.lookup(DIM, -320, -320, 60_000_000_004L));
        assertEquals(point(1), PredictionTerrainHints.lookup(DIM, -316, -320, 60_000_000_004L));
        PredictionTerrainHints.invalidate(PositionUtil.packPosition(-20, -20));
        PredictionTerrainHints.accept(DIM, -320, -320, 4, List.of(point(2), point(4)), 102);
        assertNull(PredictionTerrainHints.lookup(DIM, -312, -320, 103));
        assertEquals(point(4), PredictionTerrainHints.lookup(DIM, -304, -320, 103));
        PredictionTerrainHints.anticipate(DIM, -320, -320, 4, 8, 104);
        tick(105);
        assertEquals(1, sent.size());
        PredictionTerrainHints.anticipate(DIM, -320, -320, 4, 8, 4_000_000_000L);
        tick(4_000_000_001L);
        assertEquals(~((1L << 63) | (1L << 4)), sent.getLast().mask());
        assertEquals(4L, PredictionTerrainHints.metrics().get("mergedPoints"));
    }

    @Test void disabledExpiredOrWrongDimensionDemandCannotSendOrRepopulate() {
        tick(0);
        PredictionTerrainHints.anticipate(PLAINS, 512, 512, 4, 8, 1);
        PredictionTerrainHints.anticipate(DIM, 513, 512, 4, 8, 1);
        PredictionTerrainHints.anticipate(DIM, 512, 512, 2, 8, 1);
        PredictionTerrainHints.anticipate(DIM, 512, 512, 4, 12, 1);
        PredictionTerrainHints.anticipate(DIM, 512, 512, 4, 8, 1);
        tick(3_000_000_000L);
        assertTrue(sent.isEmpty());
        assertEquals(1L, PredictionTerrainHints.metrics().get("expired"));
        PredictionTerrainHints.anticipate(DIM, 512, 512, 4, 16, 3_000_000_001L);
        tick(3_000_000_002L);
        assertEquals(2, sent.size());
        PredictionTerrainHints.tick(false, 0, 0, 512);
        tick(3_000_000_003L);
        PredictionTerrainHints.accept(DIM, 512, 512, 4, List.of(point(0)), 3_000_000_004L);
        assertNull(PredictionTerrainHints.lookup(DIM, 512, 512, 3_000_000_005L));
        assertEquals(2, sent.size());
        PredictionTerrainHints.clear();
        assertEquals(0, PredictionTerrainHints.metrics().get("queued"));
        assertEquals(0, PredictionTerrainHints.metrics().get("recent"));
    }

    @Test void submissionIsBoundedAndSendFailureDoesNotReserveTheBatch() {
        tick(0);
        for (int i = 0; i < 6; i++) PredictionTerrainHints.anticipate(DIM, 512 + i * 256, 512, 4, 64, 1);
        assertEquals(256, PredictionTerrainHints.metrics().get("queued"));
        assertEquals(128L, PredictionTerrainHints.metrics().get("dropped"));
        PredictionTerrainHints.tick(DIM, 0, 0, 512, 2, ignored -> { throw new IllegalStateException(); });
        assertEquals(1L, PredictionTerrainHints.metrics().get("sendFailures"));
        assertEquals(0, PredictionTerrainHints.metrics().get("recent"));
        tick(3);
        assertEquals(2, sent.size());
    }

    @Test void confirmedReadMissCoalescesOnlyKnownBitsAndDoesNotCompeteWithPreview() {
        tick(0);
        PredictionTerrainHints.backend(true);
        for (int x : new int[]{-24, -23, -22, 0, 600})
            PredictionTerrainHints.noteReadMiss(PositionUtil.packPosition(x, -1), 1);
        PredictionTerrainHints.invalidate(PositionUtil.packPosition(-23,-1));
        PredictionTerrainHints.anticipate(DIM, 512, 512, 4, 8, 2);
        tick(3);
        assertEquals(2, sent.size());
        assertEquals(4, sent.getFirst().step());
        var fallback = sent.getLast();
        assertEquals(16, fallback.step());
        assertEquals(-384, fallback.x());
        assertEquals(-128, fallback.z());
        assertEquals(5L << 56, fallback.mask());
        assertEquals(1L, PredictionTerrainHints.metrics().get("missBatches"));
        PredictionTerrainHints.noteReadMiss(PositionUtil.packPosition(32, 32), 4);
        tick(5);
        assertEquals(2, sent.size());
        PredictionTerrainHints.tick(false, 0, 0, 512);
        tick(300_000_000L);
        assertEquals(2, sent.size());
    }

    @Test void staleMissingColumnsAndUnsupportedBackendsCannotGenerateTraffic() {
        tick(0);
        PredictionTerrainHints.noteReadMiss(PositionUtil.packPosition(42, 42), 1);
        PredictionTerrainHints.backend(true);
        tick(2);
        assertTrue(sent.isEmpty());
        PredictionTerrainHints.noteReadMiss(PositionUtil.packPosition(42, 42), 3);
        PredictionTerrainHints.tick(DIM, 42, 42, 512, 4, sent::add);
        assertTrue(sent.isEmpty());
        PredictionTerrainHints.noteReadMiss(PositionUtil.packPosition(0, 0), 5);
        tick(3_000_000_000L);
        assertTrue(sent.isEmpty());
    }

    @Test void singleRegionSeedsAll324PointsWithoutCreatingRealEvidence() {
        MinecraftTestBootstrap.initialize();
        var sampler = new ClientTerrainSampler(0, new DimensionProfile(DIM, -64, 384, "noise", "overworld", 1)) {
            @Override java.util.List<String> cacheBiomes() { return List.of(PLAINS.toString()); }
        };
        var packets = new ArrayList<dev.xantha.vss.networking.payloads.TerrainRegionC2SPayload>();
        long now = System.nanoTime();
        PredictionTerrainHints.tick(DIM, 0, 0, 128, now, p -> fail());
        PredictionTerrainHints.tickRegions(true, now, packets::add);
        var ticket = PredictionTerrainHints.anticipateGrid(DIM, -1024, 512, 8, 16, now);
        PredictionTerrainHints.tickRegions(true, now, packets::add);
        assertEquals(1, packets.size());
        var points = IntStream.range(0, 324).mapToObj(i -> new Point(0, 64 + i % 18, 64 + i % 18, 0, null, PLAINS)).toList();
        PredictionTerrainHints.acceptRegion(dev.xantha.vss.networking.payloads.TerrainRegionS2CPayload.pack(packets.get(0).id(), points), now);
        assertTrue(ticket.complete());
        var grid = new ClientColumnSample[324];
        assertTrue(PredictionTerrainHints.seedGrid(sampler, -1032, 504, 8, 18, grid, false));
        for (int i = 0; i < grid.length; i++) {
            assertEquals(64 + i % 18, grid[i].surfaceY());
            assertTrue(grid[i].terrainHint());
            assertFalse(grid[i].captured());
            assertFalse(grid[i].reusableFor(false));
        }
        assertNull(PredictionTerrainHints.lookup(DIM, -1024, 512, now));
    }

    @Test void wholePreviewIncludesHaloAndAdjacentGridStillCompletes() {
        MinecraftTestBootstrap.initialize();
        var sampler = new ClientTerrainSampler(0, new DimensionProfile(DIM, -64, 384, "noise", "overworld", 1)) {
            @Override java.util.List<String> cacheBiomes() { return List.of(PLAINS.toString()); }
        };
        tick(System.nanoTime());
        for (int base : new int[]{-1024, -896}) {
            sent.clear();
            PredictionTerrainHints.anticipateGrid(DIM, base, 512, 8, 16, System.nanoTime());
            for (int i = 0; i < 5; i++) tick(System.nanoTime());
            assertEquals(base == -1024 ? 324 : 288, sent.stream().mapToInt(r -> Long.bitCount(r.mask())).sum());
            for (var r : sent) PredictionTerrainHints.accept(TerrainBatchS2CPayload.pack(DIM, r.x(), r.z(), 8,
                    IntStream.range(0,64).filter(i -> (r.mask() & (1L << i)) != 0)
                            .mapToObj(PredictionTerrainHintsTest::point).toList()));
            var grid = new ClientColumnSample[324];
            assertTrue(PredictionTerrainHints.seedGrid(sampler, base-8, 504, 8, 18, grid, false));
            for (var s : grid) assertTrue(s.terrainHint());
        }
        PredictionTerrainHints.invalidate(PositionUtil.packPosition(-57,31));
        assertFalse(PredictionTerrainHints.seedGrid(sampler,-904,504,8,18,new ClientColumnSample[324],false));
    }

    @Test void fullTileReceivedBeforePreviewSkipsAllInteriorSamples() {
        MinecraftTestBootstrap.initialize();
        PredictionTerrainHints.clear();
        var sampler = new ClientTerrainSampler(0, new DimensionProfile(DIM, -64, 384, "noise", "overworld", 1)) {
            @Override java.util.List<String> cacheBiomes() { return List.of(PLAINS.toString()); }
        };
        tick(System.nanoTime());
        PredictionTerrainHints.anticipate(DIM, 512, 512, 4, 16, System.nanoTime());
        tick(System.nanoTime()); tick(System.nanoTime());
        assertEquals(4, sent.size());
        for (var req : sent) PredictionTerrainHints.accept(TerrainBatchS2CPayload.pack(DIM, req.x(), req.z(), 4,
                IntStream.range(0, 64).mapToObj(PredictionTerrainHintsTest::point).toList()));
        var samples = new ClientColumnSample[256];
        PredictionTerrainHints.seedGrid(sampler,512,512,4,16,samples,false);
        assertEquals(256L, PredictionTerrainHints.hits());
        assertEquals(1L, PredictionTerrainHints.Gate.FULLY_SEEDED.count.sum());
        PredictionTerrainHints.invalidate(PositionUtil.packPosition(32,32));
        PredictionTerrainHints.seedGrid(sampler,512,512,4,16,new ClientColumnSample[256],false);
        assertEquals(496L, PredictionTerrainHints.hits());
        assertEquals(1L, PredictionTerrainHints.Gate.FULLY_SEEDED.count.sum());
    }
}
