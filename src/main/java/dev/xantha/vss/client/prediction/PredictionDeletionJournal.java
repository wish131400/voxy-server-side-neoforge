package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.VSSLogger;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.zip.CRC32;

/**
 * The cache records that are out of date but may still be on disk. The list is stored before the first deletion and
 * again after the last, so a process that ends in between, or cannot delete, tells the next one what not to read.
 * The file gets its full size when it is created and is overwritten in place from then on, which also works on a full
 * disk. Its two halves take turns: an interrupted store leaves the list before it.
 */
final class PredictionDeletionJournal implements AutoCloseable {
    static final String FILE_NAME = "deletions-v1.bin";
    static final int MAX_KEYS = 32_768;
    private static final int MAGIC = 0x56534431, HEADER_BYTES = 24, KEY_BYTES = 16;
    private static final int HALF_BYTES = HEADER_BYTES + MAX_KEYS * KEY_BYTES;
    private final Path path;
    private FileChannel file;
    private long generation;
    private boolean empty = true, kept;

    PredictionDeletionJournal(Path root) { path = root.resolve(FILE_NAME); }

    /** The list of the newest complete store. Throws when the file is there but cannot be read. */
    synchronized List<PredictionDiskCache.Key> load() throws IOException {
        List<PredictionDiskCache.Key> newest = List.of();
        long latest = 0;
        boolean written = false;
        try (var in = FileChannel.open(path, StandardOpenOption.READ)) {
            for (int half = 0; half < 2; half++) {
                var header = read(in, (long) half * HALF_BYTES, HEADER_BYTES);
                // A half that was never stored to is all zero.
                if (header == null || header.equals(ByteBuffer.allocate(HEADER_BYTES))) continue;
                written = true;
                if (header.getInt() != MAGIC) continue;
                int count = header.getInt();
                long stored = header.getLong();
                int checksum = header.getInt();
                if (count < 0 || count > MAX_KEYS || stored <= latest) continue;
                var body = read(in, (long) half * HALF_BYTES + HEADER_BYTES, count * KEY_BYTES);
                if (body == null || checksum(count, stored, body.duplicate()) != checksum) continue;
                var keys = new ArrayList<PredictionDiskCache.Key>(count);
                for (int i = 0; i < count; i++)
                    keys.add(new PredictionDiskCache.Key(body.getInt(), body.getInt(), body.getInt(), body.getInt()));
                latest = stored;
                newest = keys;
            }
        } catch (NoSuchFileException none) { return List.of(); }
        if (written && latest == 0)
            VSSLogger.warn("VSS prediction cache lost its list of out-of-date records, because the file is damaged; some old terrain may show: " + path);
        generation = latest;
        empty = newest.isEmpty();
        kept = !empty;
        return newest;
    }

    /**
     * Replaces the list. {@link #load} comes first.
     * @param keep whether it must also outlast a power cut, because these records could not be deleted
     */
    synchronized void store(Collection<PredictionDiskCache.Key> keys, boolean keep) throws IOException {
        if (keys.isEmpty() && empty) return;
        if (keys.size() > MAX_KEYS) throw new IOException("too many cache deletions to note: " + keys.size());
        var body = ByteBuffer.allocate(keys.size() * KEY_BYTES);
        for (var key : keys) body.putInt(key.kind()).putInt(key.x()).putInt(key.z()).putInt(key.detail());
        body.flip();
        long next = generation + 1;
        var bytes = ByteBuffer.allocate(HEADER_BYTES + body.remaining());
        bytes.putInt(MAGIC).putInt(keys.size()).putLong(next)
                .putInt(checksum(keys.size(), next, body.duplicate())).putInt(0).put(body).flip();
        try {
            if (file == null) file = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
            if (file.size() < 2L * HALF_BYTES) {
                write(ByteBuffer.allocate(2 * HALF_BYTES - (int) file.size()), file.size());
                file.force(true);
            }
            write(bytes, (next & 1) * HALF_BYTES);
            // The store after this one overwrites the half that holds a kept list.
            if (keep || kept) file.force(false);
        } catch (IOException failure) {
            try { close(); } catch (IOException closing) { failure.addSuppressed(closing); }
            throw failure;
        }
        generation = next;
        empty = keys.isEmpty();
        kept = keep && !empty;
    }

    private static int checksum(int count, long generation, ByteBuffer body) {
        var crc = new CRC32();
        crc.update(ByteBuffer.allocate(12).putInt(count).putLong(generation).flip());
        crc.update(body);
        return (int) crc.getValue();
    }

    /** Null when the file ends before that. */
    private static ByteBuffer read(FileChannel in, long offset, int length) throws IOException {
        var bytes = ByteBuffer.allocate(length);
        while (bytes.hasRemaining()) if (in.read(bytes, offset + bytes.position()) < 0) return null;
        return bytes.flip();
    }

    private void write(ByteBuffer bytes, long offset) throws IOException {
        for (long end = offset + bytes.remaining(); bytes.hasRemaining(); ) file.write(bytes, end - bytes.remaining());
    }

    @Override public synchronized void close() throws IOException {
        var closing = file;
        file = null;
        if (closing != null) closing.close();
    }
}
