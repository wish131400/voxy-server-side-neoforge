package dev.xantha.vss.networking.server.compat;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Optional DCSharp bridge. Called only on the logical server thread, never from ticket admission. */
public final class DcSharpTickets {
    public static final String TICKET = "vss_generation";
    private static final String KEY = "allowed_ticket_types";
    private static final Pattern ARRAY = Pattern.compile("(?m)^([\\t ]*)[\"']?allowed_ticket_types[\"']?\\s*:\\s*\\[");
    private final Object performance;
    private final Field field;

    static DcSharpTickets current() throws ReflectiveOperationException {
        Class<?> type = Class.forName("com.bawnorton.dcsharp.config.DCSharpConfig");
        Object config = type.getMethod("get").invoke(null);
        return new DcSharpTickets(type.getField("performance").get(config));
    }

    DcSharpTickets(Object performance) throws ReflectiveOperationException {
        this.performance = performance;
        field = performance.getClass().getField("allowedTicketTypes");
        if (field.getType() != List.class) throw new NoSuchFieldException("allowedTicketTypes: List");
    }

    @SuppressWarnings("unchecked")
    private List<String> entries() throws IllegalAccessException {
        List<?> entries = (List<?>) field.get(performance);
        for (Object entry : entries) {
            if (!(entry instanceof String)) throw new IllegalStateException("Unknown DCSharp ticket type");
        }
        return (List<String>) entries;
    }

    boolean allowed() throws IllegalAccessException {
        // DistanceManagerMixin uses ticket.toString().toLowerCase().contains(entry).
        return entries().stream().anyMatch(TICKET::contains);
    }

    private static JsonArray tickets(JsonObject root) {
        return root.getAsJsonObject("performance").getAsJsonArray(KEY);
    }

    // DCSharp.save() reserializes the entire config. Only splice into the known JSON5 array;
    // reject unfamiliar syntax, stale in-memory values and ambiguous matches instead of guessing.
    static String patched(String original, List<String> live) throws IOException {
        JsonObject expected = JsonParser.parseString(original).getAsJsonObject();
        JsonArray old = tickets(expected);
        JsonArray values = new JsonArray();
        live.forEach(values::add);
        if (!values.equals(old)) throw new IOException("DCSharp config changed on disk");
        Matcher matcher = ARRAY.matcher(original);
        if (!matcher.find()) throw new IOException("Missing DCSharp ticket list");
        int at = matcher.end();
        String indent = matcher.group(1);
        if (matcher.find()) throw new IOException("Ambiguous DCSharp ticket list");
        String eol = original.contains("\r\n") ? "\r\n" : "\n";
        String updated = original.substring(0, at) + eol + indent + "\t\"" + TICKET + "\""
                + (live.isEmpty() ? "" : ",") + original.substring(at);
        JsonArray replacement = new JsonArray();
        replacement.add(TICKET);
        live.forEach(replacement::add);
        expected.getAsJsonObject("performance").add(KEY, replacement);
        if (!expected.equals(JsonParser.parseString(updated))) throw new IOException("Unexpected DCSharp edit");
        return updated;
    }

    private static void replace(Path path, String before, String after) throws IOException {
        Path temp = Files.createTempFile(path.getParent(), "dcsharp-", ".tmp");
        try {
            Files.writeString(temp, after);
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !before.equals(Files.readString(path))) {
                throw new IOException("DCSharp config was modified externally");
            }
            Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    Path install(Path path) throws IOException, IllegalAccessException {
        if (allowed()) return null;
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 2_097_152) {
            throw new IOException("Unsupported DCSharp config file");
        }
        List<String> old = entries();
        List<String> next = new ArrayList<>(old);
        String original = Files.readString(path);
        String updated = patched(original, next);
        Path backup = Files.createTempFile(path.getParent(), "dcsharp.json5.vss-", ".bak");
        Files.writeString(backup, original);
        if (!original.equals(Files.readString(backup))) throw new IOException("DCSharp backup verification failed");
        if (!next.equals(entries())) throw new IOException("DCSharp runtime changed");
        next.add(0, TICKET);
        boolean written = false;
        field.set(performance, next);
        try {
            if (!allowed()) throw new IOException("DCSharp runtime did not accept ticket");
            replace(path, original, updated);
            written = true;
            if (!updated.equals(Files.readString(path))) throw new IOException("DCSharp write verification failed");
            return backup;
        } catch (IOException | RuntimeException | IllegalAccessException failure) {
            field.set(performance, old);
            if (written) replace(path, updated, original);
            throw failure;
        }
    }
}
