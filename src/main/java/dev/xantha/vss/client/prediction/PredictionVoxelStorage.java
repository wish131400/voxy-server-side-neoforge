package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.VSSLogger;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.zip.InflaterInputStream;

/** One compressed snapshot per key, with independent SQLite reader and writer connections. */
final class PredictionVoxelStorage implements AutoCloseable {
    static final String FILE_NAME = "voxels.sqlite3";
    static final int HEADER_BATCH_SIZE = 128;
    private static final int HEADER_BYTES = 36;
    private final Path path;
    private volatile boolean regionOnly;
    private final boolean nativeAvailable;
    private final Object reads = new Object();
    private long reader;
    private long writer;
    private volatile boolean available;
    private volatile boolean maintenance;
    private volatile boolean open = true;

    PredictionVoxelStorage(Path root) {
        path = root.resolve(FILE_NAME);
        nativeAvailable = RustWorldgenBackend.available();
        Path fallback = root.resolve("voxels.region-only");
        if (Files.exists(fallback)) startOver(root, fallback);
        boolean databaseExists = Files.exists(path);
        // Old region records may have been shadowed by newer SQLite records.
        // Persist the backend choice before allowing any replacement or deletion.
        if (databaseExists && !nativeAvailable && !Files.exists(fallback)) {
            try {
                Files.createDirectories(fallback);
            } catch (IOException failure) {
                throw new java.io.UncheckedIOException("selecting voxel region fallback", failure);
            }
        }
        regionOnly = Files.exists(fallback);
        // A failed WAL initialization can leave an empty file. Let the first
        // writer initialize it in place; a cold read must not create a schema.
        available = databaseExists && !regionOnly && !emptyDatabase(path);
        maintenance = available;
    }

    // Neither the database nor the shared regions saw the edits since the switch, so no voxel record is kept.
    // The marker goes last: until then the isolated regions stay in use and the next process tries again.
    private void startOver(Path root, Path fallback) {
        try {
            for (String suffix : List.of("", "-wal", "-shm")) Files.deleteIfExists(path.resolveSibling(FILE_NAME + suffix));
            try (var directories = Files.newDirectoryStream(root, "4-*")) {
                for (Path directory : directories) try (var files = Files.walk(directory)) {
                    for (Path file : files.sorted(Comparator.reverseOrder()).toList()) Files.delete(file);
                }
            }
            Files.delete(fallback);
            VSSLogger.warn("VSS prediction voxel cache was cleared, because its database was out of use; tiles will be generated again");
        } catch (IOException | UncheckedIOException | DirectoryIteratorException failure) {
            VSSLogger.warn("VSS prediction voxel cache could not be cleared; still using isolated region files: " + failure);
        }
    }

    private static boolean emptyDatabase(Path file) {
        try { return Files.size(file) == 0; }
        catch (IOException unavailable) { return false; } // Do not treat an inaccessible DB as absent.
    }

    byte[][] headers(List<PredictionDiskCache.Key> keys) throws IOException {
        if (keys.size() > HEADER_BATCH_SIZE) throw new IllegalArgumentException("voxel header batch size");
        if (available && !keys.isEmpty()) {
            synchronized (reads) {
                if (open && available) return readHeaders(reader(), packKeys(keys));
            }
        }
        return new byte[keys.size()][];
    }

    byte[] payload(PredictionDiskCache.Key key) throws IOException {
        if (!available) return null;
        synchronized (reads) {
            if (!open || !available) return null;
            return readPayload(reader(), key.detail(), key.x(), key.z(), PredictionRegionStorage.MAX_RECORD_BYTES);
        }
    }

    private long reader() throws IOException {
        if (reader == 0) reader = connect(false);
        return reader;
    }

    boolean canWrite() {
        return nativeAvailable && !regionOnly;
    }

    boolean regionOnly() {
        return regionOnly;
    }

    synchronized void write(PredictionDiskCache.Key key, byte[] bytes) throws IOException {
        if (!canWrite()) throw new IOException("native voxel database unavailable");
        if (bytes.length == 0 || bytes.length > PredictionRegionStorage.MAX_RECORD_BYTES)
            throw new IOException("voxel database record size");
        byte[] header;
        try (var input = new InflaterInputStream(new ByteArrayInputStream(bytes))) {
            header = input.readNBytes(HEADER_BYTES);
            if (header.length != HEADER_BYTES) throw new IOException("voxel database record header");
        }
        upsert(writer(), key.detail(), key.x(), key.z(), header, bytes);
        maintenance = true;
    }

    synchronized void deleteAll(Collection<PredictionDiskCache.Key> keys) throws IOException {
        if (!available || keys.isEmpty()) return;
        // Legacy entries are invalidated before this transaction removes their shadows.
        maintenance |= deleteKeys(writer(), packKeys(keys));
    }

    boolean hasMaintenance() {
        return maintenance;
    }

    synchronized void maintain() throws IOException {
        if (!open || !maintenance) return;
        try {
            maintenance = reclaim(writer());
        } catch (IOException failure) {
            maintenance = false;
            throw failure;
        }
    }

    private long writer() throws IOException {
        if (!open) throw new IOException("voxel database closed");
        if (writer == 0) {
            Files.createDirectories(path.getParent());
            writer = connect(true);
            available = true;
        }
        return writer;
    }

    static String databasePath(Path path) {
        String absolute = path.toAbsolutePath().normalize().toString();
        // SQLite also opens -journal, -wal and -shm. Use the same name for
        // both connections, including when only the sidecars exceed MAX_PATH.
        if (java.io.File.separatorChar != '\\' || absolute.length() < 240
                || absolute.startsWith("\\\\?\\") || absolute.startsWith("\\\\.\\")) return absolute;
        return absolute.startsWith("\\\\") ? "\\\\?\\UNC\\" + absolute.substring(2) : "\\\\?\\" + absolute;
    }

    /**
     * Whether no later write can succeed either. A full disk, a lock or another failed access passes, and changing the
     * authority for it would give up a healthy cache.
     */
    boolean unusable(IOException failure) {
        String reason = String.valueOf(failure.getMessage());
        return reason.equals("database disk image is malformed") || reason.equals("file is not a database")
                || reason.equals("voxel database requires WAL") || failure.getCause() instanceof LinkageError
                // Another program that holds the file gives the same message.
                || reason.startsWith("unable to open database file") && Files.exists(path)
                    && !(Files.isRegularFile(path) && Files.isWritable(path));
    }

    // Only the serialized commit worker may change authority. Never expose
    // an older region record previously shadowed by a SQLite update.
    synchronized void isolate(PredictionRegionStorage regions) throws IOException {
        synchronized (reads) {
            Files.createDirectories(path.resolveSibling("voxels.region-only"));
            regions.isolateVoxels();
            regionOnly = true;
            maintenance = false;
            available = false;
        }
    }

    private long connect(boolean writable) throws IOException {
        if (!RustWorldgenBackend.available()) throw new IOException("native voxel database unavailable");
        try {
            return openDatabase(databasePath(path), writable);
        } catch (LinkageError failure) {
            throw new IOException("loading native voxel database", failure);
        }
    }

    private static int[] packKeys(Collection<PredictionDiskCache.Key> keys) {
        int[] packed = new int[keys.size() * 3];
        int index = 0;
        for (var key : keys) {
            packed[index++] = key.detail();
            packed[index++] = key.x();
            packed[index++] = key.z();
        }
        return packed;
    }

    synchronized void reopen() {
        open = true;
    }

    @Override
    public synchronized void close() throws IOException {
        open = false;
        try {
            synchronized (reads) {
                long closing = reader;
                reader = 0;
                if (closing != 0) closeDatabase(closing);
            }
        } finally {
            long closing = writer;
            writer = 0;
            if (closing != 0) closeDatabase(closing);
        }
    }

    private static native long openDatabase(String path, boolean writable) throws IOException;
    private static native byte[][] readHeaders(long connection, int[] keys) throws IOException;
    private static native byte[] readPayload(long connection, int lod, int x, int z, int maxBytes) throws IOException;
    private static native void upsert(long connection, int lod, int x, int z, byte[] header, byte[] payload) throws IOException;
    private static native boolean deleteKeys(long connection, int[] keys) throws IOException;
    private static native boolean reclaim(long connection) throws IOException;
    private static native void closeDatabase(long connection) throws IOException;
}
