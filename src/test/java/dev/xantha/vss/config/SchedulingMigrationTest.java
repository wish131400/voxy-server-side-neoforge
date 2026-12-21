package dev.xantha.vss.config;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SchedulingMigrationTest {
    @TempDir Path dir;

    @Test void upgradeIsBackedUpOnceAndDoesNotReplayTuning() throws Exception {
        var store = new JsonConfigStore(dir);
        var file = dir.resolve("vss-server-config.json");
        String original = """
                {"configVersion":"v0.2.13","enableChunkGeneration":false,"generationConcurrencyLimitGlobal":8,
                 "enablePersistentColumnCompression":false,"pregenCacheDefaultsApplied":true,
                 "persistentColumnCacheMaxMiB":1024,"obsolete":true}
                """;
        Files.writeString(file, original);
        var config = store.load(VSSServerConfig.class, file.getFileName().toString());
        assertFalse(config.enableChunkGeneration);
        assertTrue(config.takeGenerationNotice());
        assertFalse(config.takeGenerationNotice());
        assertEquals(8, config.generationConcurrencyLimitGlobal);
        assertEquals(1024, config.persistentColumnCacheMaxMiB);
        String migrated = Files.readString(file);
        for (String name : new String[]{"obsolete", "enablePersistentColumnCompression", "pregenCacheDefaultsApplied", "generationNotice"})
            assertFalse(migrated.contains(name));
        assertFalse(store.load(VSSServerConfig.class, file.getFileName().toString()).takeGenerationNotice());
        assertEquals(migrated, Files.readString(file));
        try (var files = Files.list(dir)) {
            var backups = files.filter(f -> f.toString().endsWith(".bak")).toList();
            assertEquals(1, backups.size());
            assertEquals(original, Files.readString(backups.get(0)));
        }
    }

    @Test void preservePreviousClientChoicesAndDropStaleHelp() throws Exception {
        var file = dir.resolve("vss-client-config.json");
        Files.writeString(file, """
                {"configVersion":"v0.2.19","enableXaeroMapBridge":false,"predictionFarDecorations":false,
                 "predictionExactDistanceBlocks":4096,"predictionDistanceBlocks":4096,"_help":{"obsolete":"old"}}
                """);
        var config = new JsonConfigStore(dir).load(VSSClientConfig.class, file.getFileName().toString());
        assertFalse(config.enableXaeroMapBridge);
        assertFalse(config.predictionFarDecorations);
        assertEquals(4096, config.predictionDistanceBlocks);
        assertEquals(4096, config.predictionExactDistanceBlocks);
        var saved = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
        assertFalse(saved.getAsJsonObject("_help").has("obsolete"));
        assertEquals(VSSClientConfig.CURRENT_CONFIG_VERSION, saved.get("configVersion").getAsString());
    }
}
