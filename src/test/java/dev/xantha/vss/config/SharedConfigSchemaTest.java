package dev.xantha.vss.config;

import com.google.gson.JsonParser;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class SharedConfigSchemaTest {
    @TempDir Path directory;

    @Test void newFilesShareVersionAndChineseDescriptions() throws Exception {
        var store = new JsonConfigStore(directory);
        store.load(VSSClientConfig.class, "vss-client-config.json");
        store.load(VSSServerConfig.class, "vss-server-config.json");
        for (String file : new String[]{"vss-client-config.json", "vss-server-config.json"}) {
            var json = JsonParser.parseString(Files.readString(directory.resolve(file))).getAsJsonObject();
            assertEquals(JsonConfig.CURRENT_CONFIG_VERSION, json.get("configVersion").getAsString());
            var help = json.getAsJsonObject("_help");
            assertEquals(JsonConfig.VERSION_HELP, help.get("configVersion").getAsString());
            help.entrySet().forEach(entry -> assertTrue(entry.getValue().getAsString().codePoints()
                    .anyMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN), entry.getKey()));
        }
    }

    @Test void upgradingLastServerSchemaKeepsTunedValuesAndBacksUpOnce() throws Exception {
        var store = new JsonConfigStore(directory);
        var file = directory.resolve("vss-server-config.json");
        String previous = """
                {"configVersion":"v0.2.14","enableChunkGeneration":false,"enableTerrainHints":false,
                 "generationConcurrencyLimitGlobal":8,"totalBandwidthBytesPerSecond":500000,
                 "persistentColumnCacheMaxMiB":1024,"persistentColumnCacheMaxEntries":250000,
                 "_help":{"serverIdentity":"Old help"}}
                """;
        Files.writeString(file, previous);
        for (int i = 0; i < 2; i++) {
            var server = store.load(VSSServerConfig.class, file.getFileName().toString());
            assertEquals(JsonConfig.CURRENT_CONFIG_VERSION, server.configVersion);
            assertFalse(server.enableChunkGeneration);
            assertFalse(server.enableTerrainHints);
            assertFalse(server.takeGenerationNotice());
            assertEquals(8, server.generationConcurrencyLimitGlobal);
            assertEquals(500000, server.totalBandwidthBytesPerSecond);
            assertEquals(1024, server.persistentColumnCacheMaxMiB);
            assertEquals(250000, server.persistentColumnCacheMaxEntries);
        }
        assertFalse(Files.readString(file).contains("Old help"));
        try (var files = Files.list(directory)) {
            var backups = files.filter(path -> path.toString().endsWith(".bak")).toList();
            assertEquals(1, backups.size());
            assertEquals(previous, Files.readString(backups.get(0)));
        }
    }
}
