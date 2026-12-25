package dev.xantha.vss.networking.server.compat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DcSharpTicketsTest {
    @TempDir Path dir;

    public static class Config {
        public List<String> allowedTicketTypes = List.of("chunky");
    }

    private static final String SAMPLE = "{\r\n\tperformance: {\r\n\t\t// accept\r\n\t\tallowed_ticket_types: [\r\n"
            + "\t\t\t\"chunky\"\r\n\t\t],\r\n\t\tother: 4\r\n\t}\r\n}\r\n";

    @Test void updatesLiveListAndOnlyTargetArrayOnce() throws Exception {
        var config = new Config();
        var bridge = new DcSharpTickets(config);
        var path = Files.writeString(dir.resolve("dcsharp.json5"), SAMPLE);
        assertFalse(bridge.allowed());
        var backup = bridge.install(path);
        assertEquals(SAMPLE, Files.readString(backup));
        assertEquals(SAMPLE.replace("\"chunky\"", "\"vss_generation\",\r\n\t\t\t\"chunky\""), Files.readString(path));
        assertEquals(List.of("vss_generation", "chunky"), config.allowedTicketTypes);
        assertTrue(bridge.allowed());
        assertNull(bridge.install(path));
        try (var files = Files.list(dir)) { assertEquals(2, files.count()); }
    }

    @Test void substringAlreadyAllowsTicketWithoutTouchingDisk() throws Exception {
        var config = new Config();
        config.allowedTicketTypes = List.of("vss_");
        assertNull(new DcSharpTickets(config).install(dir.resolve("absent")));
    }

    @Test void refusesStaleAndUnrecognizedConfigsWithoutMutation() throws Exception {
        var config = new Config();
        var old = config.allowedTicketTypes;
        var bridge = new DcSharpTickets(config);
        for (String bad : List.of(SAMPLE.replace("chunky", "portal"), SAMPLE.replace("allowed_ticket_types", "other_types"),
                "{not a config", SAMPLE.replace("other: 4", "other: {\nallowed_ticket_types: []}"))) {
            Path path = Files.writeString(dir.resolve("dcsharp.json5"), bad);
            assertThrows(Exception.class, () -> bridge.install(path));
            assertSame(old, config.allowedTicketTypes);
            assertEquals(bad, Files.readString(path));
        }
        assertThrows(IOException.class, () -> bridge.install(dir));
        assertThrows(NoSuchFieldException.class, () -> new DcSharpTickets(new Object()));
    }

    @Test void emptyListAndQuotedKey() throws Exception {
        String input = "{performance: {\n\"allowed_ticket_types\": []}}";
        assertEquals(input.replace("[]", "[\n\t\"vss_generation\"]"), DcSharpTickets.patched(input, List.of()));
    }
}
