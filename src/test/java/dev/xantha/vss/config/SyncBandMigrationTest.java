package dev.xantha.vss.config;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SyncBandMigrationTest {
    private static final String FILE = "vss-server-config.json";
    private static final String MASK = "legacyDisabledSyncBands";
    @TempDir Path dir;

    @Test void onlyExplicitNonNearZerosSurviveAndReloadWithoutAnotherBackup() throws Exception {
        var store = new JsonConfigStore(dir);
        for (int mask = 0; mask <= 7; mask++) {
            var file = dir.resolve(FILE);
            var original = new JsonObject();
            original.addProperty("configVersion", VSSServerConfig.CURRENT_CONFIG_VERSION);
            original.addProperty("diskReaderThreads", 1);
            original.addProperty("nearSyncRateLimitPerTick", 0);
            original.addProperty("midSyncRateLimitPerTick", (mask & 1) == 0 ? 8 : 0);
            original.addProperty("farSyncRateLimitPerTick", (mask & 2) == 0 ? 4 : 0);
            original.addProperty("distantSyncRateLimitPerTick", (mask & 4) == 0 ? 2 : 0);
            Files.writeString(file, original.toString());
            var config = store.load(VSSServerConfig.class, FILE);
            assertEquals(mask, config.disabledSyncBands());
            assertEquals(1, config.diskReaderThreads);
            String saved = Files.readString(file);
            assertFalse(saved.contains("SyncRateLimitPerTick"));
            var json = JsonParser.parseString(saved).getAsJsonObject();
            if (mask == 0) {
                assertFalse(saved.contains(MASK));
            } else {
                assertEquals(mask, json.get(MASK).getAsInt());
                assertTrue(json.getAsJsonObject("_help").get(MASK).getAsString().contains("删除"));
            }
            assertEquals(mask, store.load(VSSServerConfig.class, FILE).disabledSyncBands());
            assertEquals(saved, Files.readString(file));
        }
        try (var files = Files.list(dir)) {
            assertEquals(8, files.filter(f -> f.toString().endsWith(".bak")).count());
        }
    }

    @Test void partialLegacyFileRespectsEarlierMigrationMarkersAndAllowsRecovery() throws Exception {
        var store = new JsonConfigStore(dir);
        var file = dir.resolve(FILE);
        Files.writeString(file, """
                {"storageThroughputDefaultsApplied":true,"diskReaderThreads":1,
                 "pregenCacheDefaultsApplied":true,"persistentColumnCacheMaxMiB":1024,
                 "nearSyncRateLimitPerTick":5,"farSyncRateLimitPerTick":0,"legacyDisabledSyncBands":4}
                """);
        var config = store.load(VSSServerConfig.class, FILE);
        assertEquals(6, config.disabledSyncBands());
        assertEquals(1, config.diskReaderThreads);
        assertEquals(1024, config.persistentColumnCacheMaxMiB);
        var json = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        json.remove(MASK);
        Files.writeString(file, json.toString());
        assertEquals(0, store.load(VSSServerConfig.class, FILE).disabledSyncBands());
        assertFalse(Files.readString(file).contains(MASK));
    }

    @Test void defaultAndClearedMasksLeaveNoConfigOrHelpEntry() throws Exception {
        var store = new JsonConfigStore(dir);
        var file = dir.resolve(FILE);
        for (String input : new String[]{null, "0", "8", "-1"}) {
            if (input != null) Files.writeString(file, "{\"legacyDisabledSyncBands\":" + input + "}");
            assertEquals(0, store.load(VSSServerConfig.class, FILE).disabledSyncBands());
            String saved = Files.readString(file);
            assertFalse(saved.contains(MASK));
            assertFalse(saved.contains("SyncRateLimitPerTick"));
        }
    }
}
