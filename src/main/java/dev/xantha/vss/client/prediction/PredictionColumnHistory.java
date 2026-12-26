package dev.xantha.vss.client.prediction;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.CRC32C;

/**
 * One per live prediction context. Store stable registry names, never runtime IDs.
 * A previous match only suggests a new trial. A failed audit overrides all stored matches.
 * Load on the profile decoder and coalesce updates off the sampling threads.
 */
final class PredictionColumnHistory {
    enum Hint { UNKNOWN, RECHECK, REJECT }
    private record Key(String biome, int step) {}
    private static final int MAGIC = 0x56534201; // VSB, format 1
    static final int MAX_GROUPS = 2048;
    private static final int MAX_NAME = 255;
    private static final int MAX_BYTES = 4 + 66 + 4 + MAX_GROUPS * (2 + MAX_NAME + 4 + 1) + 4;
    private static final Pattern BIOME = Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");
    private final Map<Key, Hint> hints = new LinkedHashMap<>();
    private final Path file;
    private final String identity;
    private Map<Key, Hint> previous = Map.of();
    private boolean dirty;

    static PredictionColumnHistory open(Path world, ClientTerrainSampler sampler) {
        String namespace = sampler.predictionCacheNamespace();
        if (namespace == null || !PredictionVoxelCache.CONTENT_ROUTE.matcher(namespace).matches()
                || sampler.terrainBackendOverride() != null || sampler.profile().generatorRawSize() <= 0) return null;
        var mods = net.neoforged.fml.ModList.get().getMods().stream().map(mod -> mod.getModId() + "=" + mod.getVersion())
                .sorted().toList();
        if (mods.isEmpty() || mods.stream().anyMatch(mod -> mod.startsWith("=") || mod.endsWith("="))) return null;
        String id = fingerprint(world.toAbsolutePath().normalize().toString(), sampler.profile().dimension().toString(),
                HexFormat.of().formatHex(PredictionVoxelCache.identity(sampler)),
                new com.google.gson.Gson().toJson(mods), namespace, "staged-columns-v1-neoforge");
        return load(world.resolve("column-history.bin"), id);
    }

    private PredictionColumnHistory(Path file, String identity) {
        this.file = file;
        this.identity = identity;
    }

    /** Include seed/world identity, generator settings, mod and ordered pack content fingerprints.
     * Unknown or incomplete inputs must be passed as null. Do not substitute a default profile. */
    static String fingerprint(String world, String dimension, String generator,
                              String mods, String packs, String algorithm) {
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            for (String part : new String[]{world, dimension, generator, mods, packs, algorithm}) {
                if (part == null || part.isBlank()) return null;
                byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
                hash.update(ByteBuffer.allocate(4).putInt(bytes.length).array());
                hash.update(bytes);
            }
            return HexFormat.of().formatHex(hash.digest());
        } catch (NoSuchAlgorithmException unavailable) {
            return null;
        }
    }

    static PredictionColumnHistory load(Path file, String fingerprint) {
        if (file == null || fingerprint == null || !fingerprint.matches("[0-9a-f]{64}"))
            return new PredictionColumnHistory(null, null);
        PredictionColumnHistory store = new PredictionColumnHistory(file, fingerprint);
        try (var in = Files.newInputStream(file)) {
            byte[] bytes = in.readNBytes(MAX_BYTES + 1);
            if (bytes.length <= MAX_BYTES && bytes.length >= 78 && store.decode(bytes)) {
                store.previous = Map.copyOf(store.hints);
                return store;
            }
        } catch (IOException | SecurityException ignored) {
            // A missing, inaccessible or truncated cache contributes no evidence.
        }
        return new PredictionColumnHistory(file, fingerprint);
    }

    private boolean decode(byte[] bytes) throws IOException {
        int end = bytes.length - 4;
        CRC32C crc = new CRC32C();
        crc.update(bytes, 0, end);
        if ((int) crc.getValue() != ByteBuffer.wrap(bytes, end, 4).getInt()) return false;
        var in = new DataInputStream(new ByteArrayInputStream(bytes, 0, end));
        if (in.readInt() != MAGIC || !identity.equals(in.readUTF())) return false;
        int count = in.readInt();
        if (count < 0 || count > MAX_GROUPS) return false;
        for (int i = 0; i < count; i++) {
            String biome = in.readUTF();
            int step = in.readInt();
            int value = in.readUnsignedByte();
            if (!valid(biome, step) || value > 1) return false;
            if (hints.put(new Key(biome, step), value == 0 ? Hint.REJECT : Hint.RECHECK) != null)
                return false;
        }
        return in.available() == 0;
    }

    private static boolean valid(String biome, int step) {
        return step > 0 && biome != null && biome.length() <= MAX_NAME && BIOME.matcher(biome).matches();
    }

    Hint hint(String biome, int step) {
        return previous.getOrDefault(new Key(biome, step), Hint.UNKNOWN);
    }

    synchronized void record(String biome, int step, boolean matched) {
        if (file == null || !valid(biome, step)) return;
        Key key = new Key(biome, step);
        Hint previous = hints.get(key);
        if (previous == Hint.REJECT || previous == Hint.RECHECK && matched) return;
        if (previous == null && hints.size() >= MAX_GROUPS) {
            // Evict only a positive hint. Unknown groups always require a fresh validation.
            if (matched || !hints.values().remove(Hint.RECHECK)) return;
        }
        hints.put(key, matched ? Hint.RECHECK : Hint.REJECT);
        dirty = true;
    }

    private boolean queued;

    synchronized void schedule() {
        if (queued || !dirty) return;
        queued = true;
        try {
            java.util.concurrent.CompletableFuture.runAsync(() -> {
                while (true) {
                    boolean saved = save();
                    synchronized (this) {
                        if (!saved || !dirty) {
                            queued = false;
                            return;
                        }
                    }
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException unavailable) {
            queued = false;
        }
    }

    boolean save() {
        if (file == null) return false;
        Map<Key, Hint> snapshot;
        synchronized (this) {
            if (!dirty) return true;
            snapshot = new LinkedHashMap<>(hints);
            dirty = false;
        }
        Path staging = null;
        try {
            var buffer = new ByteArrayOutputStream();
            var out = new DataOutputStream(buffer);
            out.writeInt(MAGIC);
            out.writeUTF(identity);
            out.writeInt(snapshot.size());
            for (var entry : snapshot.entrySet()) {
                out.writeUTF(entry.getKey().biome());
                out.writeInt(entry.getKey().step());
                out.writeByte(entry.getValue() == Hint.REJECT ? 0 : 1);
            }
            CRC32C crc = new CRC32C();
            crc.update(buffer.toByteArray());
            out.writeInt((int) crc.getValue());
            Path parent = file.toAbsolutePath().getParent();
            if (parent == null) return false;
            if (!Files.isDirectory(parent)) return false;
            staging = Files.createTempFile(parent, "vss-biome-", ".tmp");
            Files.write(staging, buffer.toByteArray());
            Files.move(staging, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            staging = null;
            return true;
        } catch (IOException | SecurityException | UnsupportedOperationException failure) {
            synchronized (this) { dirty = true; }
            return false;
        } finally {
            if (staging != null) {
                try { Files.deleteIfExists(staging); }
                catch (IOException | SecurityException ignored) {}
            }
        }
    }
}
