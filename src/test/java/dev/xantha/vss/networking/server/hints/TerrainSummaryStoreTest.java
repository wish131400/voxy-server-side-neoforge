package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.common.processing.EncodedColumnData;
import dev.xantha.vss.networking.server.hints.TerrainHintIndex.Key;
import dev.xantha.vss.testutil.ColumnFilterFixtures;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import net.minecraft.world.level.Level;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

class TerrainSummaryStoreTest {
    @TempDir Path root;
    @BeforeAll static void bootstrap() { ColumnFilterFixtures.biomes(); }

    private static TerrainHintIndex.Entry warm(Path root, TerrainBatchSampler sampler, EncodedColumnData data) {
        var index = new TerrainHintIndex();
        var k = new Key(Level.OVERWORLD, data.chunkX(), data.chunkZ());
        index.observe(k, data.columnStamp(), false, data);
        var entry = index.pollWarm();
        sampler.warmAt(index, entry, ColumnFilterFixtures.biomes(), root);
        assertNull(entry.source);
        assertEquals(0xffff, entry.sampled);
        assertFalse(entry.failed);
        return entry;
    }

    @Test void freshSamplerAndIndexRestoreOnlyMatchingRealBytes() throws Exception {
        var data = EncodedColumnData.encode(ColumnFilterFixtures.source(-9), 21);
        var first = warm(root, new TerrainBatchSampler(), data);
        assertNotNull(first.samples[0]);
        var restarted = new TerrainBatchSampler();
        var restored = warm(root, restarted, EncodedColumnData.encode(ColumnFilterFixtures.source(-9), 21));
        assertArrayEquals(first.samples, restored.samples);
        assertEquals(1, restarted.summaryHits.sum());
        assertEquals(0, restarted.generated.sum());
        assertNull(TerrainSummaryStore.open(root.resolve("other"), restored, data).read());
        byte[] changed = data.encodedBytes().clone();
        changed[0] ^= 1;
        var different = new EncodedColumnData(-9, 7, data.compression(), data.rawSize(), changed,
                21, EncodedColumnData.SCHEMA_VERSION, true);
        assertNull(TerrainSummaryStore.open(root, restored, different).read());
        changed[0] ^= 1;
        assertNull(TerrainSummaryStore.open(root, restored, different)); // stale CRC
        var newer = EncodedColumnData.encode(ColumnFilterFixtures.source(-9), 22);
        assertNull(TerrainSummaryStore.open(root, restored, newer));
        warm(root, restarted, newer);
        assertEquals(1, restarted.generated.sum());
    }

    @Test void noProbeForForecastMissUnknownOrRetiredWork() throws Exception {
        var index = new TerrainHintIndex();
        var key = new Key(Level.OVERWORLD, 9, 7);
        var data = EncodedColumnData.encode(ColumnFilterFixtures.source(9), 21);
        assertNull(TerrainSummaryStore.open(root, index.forecast(key), data));
        index.observe(key, 21, true, null);
        assertNull(TerrainSummaryStore.open(root, index.get(key), data));
        index.observe(key, 21, false, null);
        var indexed = index.get(key);
        assertNull(TerrainSummaryStore.open(root, indexed, null));
        assertNull(TerrainSummaryStore.open(root, indexed, new EncodedColumnData(9, 7, 0, 1,
                new byte[]{1}, 21, EncodedColumnData.SCHEMA_VERSION - 1, true)));
        assertNull(TerrainSummaryStore.open(root, indexed, new EncodedColumnData(9, 7, 0, 1,
                new byte[]{1}, 21, EncodedColumnData.SCHEMA_VERSION, false)));
        index.remove(key);
        assertFalse(index.install(indexed, List.of()));
        assertEquals(0, indexed.sampled);
        try (var files = Files.list(root)) { assertEquals(0, files.count()); }
    }

    @Test void slotCollisionCannotSubstituteAnotherColumnWithIdenticalBytesAndStamp() throws Exception {
        // (25,7) and (74,7) share slot 45328. Fixture section data does not encode chunk coordinates.
        var a = EncodedColumnData.encode(ColumnFilterFixtures.source(25), 21);
        var b = EncodedColumnData.encode(ColumnFilterFixtures.source(74), 21);
        assertArrayEquals(a.encodedBytes(), b.encodedBytes());
        var sampler = new TerrainBatchSampler();
        var original = warm(root, sampler, a);
        var replacement = warm(root, sampler, b);
        assertEquals(2, sampler.generated.sum());
        assertNull(TerrainSummaryStore.open(root, original, a).read());
        assertNotNull(TerrainSummaryStore.open(root, replacement, b).read());
    }

    @Test void boundedFileAndDamagedOrUnwritableCacheFallBackToExtraction() throws Exception {
        var data = EncodedColumnData.encode(ColumnFilterFixtures.source(9), 21);
        var sampler = new TerrainBatchSampler();
        var entry = warm(root, sampler, data);
        Path file;
        try (var files = Files.list(root)) { file = files.findFirst().orElseThrow(); }
        assertTrue(Files.size(file) <= TerrainSummaryStore.MAX_BYTES);
        try (var out = new java.io.RandomAccessFile(file.toFile(), "rw")) {
            out.seek(out.length() - 1);
            int last = out.read();
            out.seek(out.length() - 1);
            out.write(last ^ 1);
        }
        assertNull(TerrainSummaryStore.open(root, entry, data).read());
        warm(root, sampler, data);
        Files.write(file, new byte[]{1});
        warm(root, sampler, data);
        warm(file, sampler, data);
        assertEquals(4, sampler.generated.sum());
        assertEquals(0, sampler.summaryHits.sum());
    }
}
