package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.api.column.ColumnFilters;
import dev.xantha.vss.common.processing.EncodedColumnData;
import dev.xantha.vss.config.VSSServerConfig;
import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload;
import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload.Point;
import dev.xantha.vss.networking.server.hints.TerrainHintIndex.Entry;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.zip.CRC32C;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;

/** Worker-only, direct-mapped derivative cache. Never use a slot to discover a column.
 * Collisions replace one record; torn writes are misses. No scan, write queue or open world handles. */
final class TerrainSummaryStore {
    private static final int FORMAT = 0x54530101; // bump for changes to extraction or point encoding
    private static final int SLOT = 1024;
    static final int SLOTS = 65536;
    static final long MAX_BYTES = (long) SLOT * SLOTS;
    private static final Semaphore IO = new Semaphore(1);
    private final Path file;
    private final long offset;
    private final byte[] identity;
    private final TerrainHintIndex.Key key;

    static Path root(MinecraftServer server) {
        // Terrain hints are disabled in filtered namespaces. Never populate the full cache from one.
        if (server == null || server.isSameThread() || !VSSServerConfig.CONFIG.enablePersistentColumnCache
                || !ColumnFilters.snapshot().isEmpty()) return null;
        return server.getWorldPath(LevelResource.ROOT).resolve("data").resolve("vss-column-cache");
    }

    static TerrainSummaryStore open(Path root, Entry e, EncodedColumnData data) {
        if (root == null || e.key.dimension() != Level.OVERWORLD || e.version <= 0 || !e.matches(data)
                || data.schemaVersion() != EncodedColumnData.SCHEMA_VERSION
                || data.encodedSize() > 65536 || !data.hasValidEncodedCrc32c()) return null;
        return new TerrainSummaryStore(root, e, data);
    }

    private TerrainSummaryStore(Path root, Entry e, EncodedColumnData data) {
        file = root.resolve("terrain-overworld.bin");
        key = e.key;
        int hash = key.x() * 0x9e3779b1 ^ key.z() * 0x85ebca77;
        offset = (long) ((hash ^ (hash >>> 16)) & (SLOTS - 1)) * SLOT;
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(ByteBuffer.allocate(32).putInt(FORMAT).putInt(data.schemaVersion())
                    .putInt(key.x()).putInt(key.z()).putLong(e.version)
                    .putInt(data.compression()).putInt(data.rawSize()).array());
            identity = digest.digest(data.encodedBytes());
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static int checksum(ByteBuffer record) {
        var crc = new CRC32C();
        crc.update(record.array(), 0, SLOT - Integer.BYTES);
        return (int) crc.getValue();
    }

    List<Point> read() {
        if (!IO.tryAcquire()) return null;
        try {
            if (Files.isSymbolicLink(file.getParent())) return null;
            var record = ByteBuffer.allocate(SLOT);
            try (var channel = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                if (channel.size() > MAX_BYTES || channel.read(record, offset) != SLOT) return null;
            }
            record.flip();
            if (record.getInt() != FORMAT || record.getInt(SLOT - 4) != checksum(record)) return null;
            for (byte b : identity) if (record.get() != b) return null;
            int method = record.get(), raw = record.getShort(), length = record.getShort();
            if (length <= 0 || length > record.remaining() - 4) return null;
            byte[] body = new byte[length];
            record.get(body);
            var points = new TerrainHintS2CPayload(key.dimension().location(), key.x(), key.z(), method, raw, body).unpack();
            if (points.isEmpty() || points.stream().anyMatch(p -> p.block() == null)) return null;
            return points;
        } catch (IOException | RuntimeException ignored) {
            return null;
        } finally { IO.release(); }
    }

    void write(List<Point> points) {
        if (points.isEmpty() || !IO.tryAcquire()) return;
        try {
            var payload = TerrainHintS2CPayload.pack(key.dimension().location(), key.x(), key.z(), points);
            var record = ByteBuffer.allocate(SLOT);
            byte[] body = payload.body();
            record.putInt(FORMAT).put(identity).put((byte) payload.method()).putShort((short) payload.rawSize());
            if (body.length > record.remaining() - 6) return;
            record.putShort((short) body.length).put(body);
            record.putInt(SLOT - 4, checksum(record)).rewind();
            Files.createDirectories(file.getParent());
            if (Files.isSymbolicLink(file.getParent())) return;
            try (var channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    LinkOption.NOFOLLOW_LINKS)) {
                if (channel.size() <= MAX_BYTES) channel.write(record, offset);
            }
        } catch (IOException | RuntimeException ignored) {
            // A failed derivative write must not poison a successfully extracted real column.
        } finally { IO.release(); }
    }
}
