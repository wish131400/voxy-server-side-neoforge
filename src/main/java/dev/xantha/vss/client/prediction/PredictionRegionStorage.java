package dev.xantha.vss.client.prediction;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.util.*;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import java.util.zip.InflaterInputStream;

/** Bounded region cache. Calls perform IO on builders/commit worker, never the renderer.
 * A 32x32 region has a fixed, checksummed index followed by independent zlib records.
 * Replacing an entry appends its payload before publishing its index slot. A torn slot
 * is a miss, never a reason to resurrect a legacy file. All returned bytes are detached
 * from the file so reclamation cannot invalidate a decoder already in flight.
 */
final class PredictionRegionStorage implements AutoCloseable {
    static final int SLOTS = 1024, ENTRY_BYTES = 64, HEADER_BYTES = 16;
    static final int DATA_START = HEADER_BYTES + SLOTS * ENTRY_BYTES;
    static final int MAX_RECORD_BYTES = 32 * 1024 * 1024;
    private static final int MAGIC = 0x56535052, VERSION = 1, MAX_OPEN = 32;
    private static final long MIB = 1L << 20;
    private static final long IDLE_WASTE = 4 * MIB, ACTIVE_WASTE = 8 * MIB, LARGE_WASTE = 64 * MIB;
    private static final long UNPACED_COPY_BYTES = 8 * MIB;
    private static final int COPY_BUFFER_BYTES = 128 * 1024;
    static final long MAINTENANCE_BACKOFF_NANOS = TimeUnit.SECONDS.toNanos(30);
    private static final long MAX_MAINTENANCE_BACKOFF_NANOS = TimeUnit.MINUTES.toNanos(5);
    private static final int MAX_MAINTENANCE = 4096;
    static final int MAX_PATHS = 256;
    private final Path root;
    private boolean isolatedVoxels;
    private final LongSupplier maintenanceClock;
    private final Map<RegionAddress, RegionPaths> paths = new LinkedHashMap<>(16, .75F, true);
    private volatile RegionPaths lastPaths;
    private final LinkedHashMap<Path, Region> open = new LinkedHashMap<>(16, .75F, true);
    private final Map<Path, Integer> activePins = new HashMap<>();
    private final Object[] mutations = new Object[64];
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock(true);
    private final Map<Path, Candidate> maintenance = new LinkedHashMap<>();
    private final Map<Path, Retry> retries = new HashMap<>();
    private FileTime orphanCutoff = FileTime.from(Instant.now());
    private volatile boolean closing;
    private long compactedRegions, reclaimedBytes;
    private volatile long regionCreationRevision;
    private long deletionDirectoryScans, deletionRegionGroups, deletionForces;

    record Record(byte[] bytes, boolean legacy) { }
    record CompactionStats(long regions, long bytes) { }

    synchronized CompactionStats compactionStats() { return new CompactionStats(compactedRegions, reclaimedBytes); }
    private record Entry(long offset, int length, byte[] header, boolean deleted) { }
    private static final Entry TOMBSTONE = new Entry(0,0,new byte[36],true);
    private record RegionAddress(int kind, int detail, int x, int z) { }
    private record RegionPaths(RegionAddress address, Path region, Path legacyDirectory) {
        boolean matches(PredictionDiskCache.Key key) {
            return address.kind == key.kind() && address.detail == key.detail()
                    && address.x == key.x() >> 5 && address.z == key.z() >> 5;
        }
    }

    PredictionRegionStorage(Path root) {
        this(root, false);
    }

    PredictionRegionStorage(Path root, boolean isolatedVoxels) {
        this(root, isolatedVoxels, System::nanoTime);
    }

    // A supplied clock lets maintenance tests advance retry deadlines directly.
    PredictionRegionStorage(Path root, boolean isolatedVoxels, LongSupplier maintenanceClock) {
        this.root = root;
        this.isolatedVoxels = isolatedVoxels;
        this.maintenanceClock = maintenanceClock;
        Arrays.setAll(mutations, ignored -> new Object());
    }

    private Object mutationLock(Path path) { return mutations[path.hashCode() & (mutations.length - 1)]; }

    Path legacy(PredictionDiskCache.Key key) {
        return regionPaths(key).legacyDirectory.resolve(key.x() + "_" + key.z() + ".vpd");
    }

    Path path(PredictionDiskCache.Key key) {
        return regionPaths(key).region;
    }

    void isolateVoxels() {
        synchronized (paths) {
            isolatedVoxels = true;
            paths.clear();
            lastPaths = null;
        }
    }

    private RegionPaths regionPaths(PredictionDiskCache.Key key) {
        RegionPaths previous = lastPaths;
        if (previous != null && previous.matches(key)) return previous;
        var address = new RegionAddress(key.kind(), key.detail(), key.x() >> 5, key.z() >> 5);
        synchronized (paths) {
            RegionPaths cached = paths.get(address);
            if (cached == null) {
                String namespace = isolatedVoxels && key.kind() == 4 ? "4-fallback-" : key.kind() + "-";
                Path directory = root.resolve(namespace + key.detail());
                String name = address.x + "_" + address.z;
                cached = new RegionPaths(address, directory.resolve(name + ".vpr"), directory.resolve(name));
                paths.put(address, cached);
                if (paths.size() > MAX_PATHS) paths.remove(paths.keySet().iterator().next());
            }
            lastPaths = cached;
            return cached;
        }
    }

    private static int slot(PredictionDiskCache.Key key) { return (key.x() & 31) + ((key.z() & 31) << 5); }

    /** Null denotes absent/deleted data; damaged records still throw. */
    Record read(PredictionDiskCache.Key key) throws IOException {
        lifecycle.readLock().lock();
        try {
            Region region = region(path(key), false);
            try {
                Entry entry;
                synchronized (this) { entry = region == null ? null : region.entries[slot(key)]; }
                if (entry != null && entry.deleted) return null;
                if (entry != null) {
                    byte[] bytes = new byte[entry.length];
                    readFully(region.file, ByteBuffer.wrap(bytes), entry.offset);
                    return new Record(bytes, false);
                }
            } finally { release(region); }
            Path old = legacy(key);
            if (!Files.isRegularFile(old)) return null;
            try {
                long size = Files.size(old);
                if (size <= 0 || size > MAX_RECORD_BYTES) throw new IOException("legacy cache size");
                return new Record(Files.readAllBytes(old), true);
            } catch (NoSuchFileException raced) { return null; }
        } finally { lifecycle.readLock().unlock(); }
    }

    Map<PredictionDiskCache.Key, byte[]> headers(Collection<PredictionDiskCache.Key> keys) {
        var groups = new LinkedHashMap<RegionPaths, List<PredictionDiskCache.Key>>();
        for (var key : keys) groups.computeIfAbsent(regionPaths(key), ignored -> new ArrayList<>()).add(key);
        var result = new HashMap<PredictionDiskCache.Key, byte[]>();
        for (var group : groups.entrySet()) {
            var absent = new ArrayList<PredictionDiskCache.Key>();
            lifecycle.readLock().lock();
            try {
                Region region = region(group.getKey().region(), false);
                try {
                    synchronized (this) {
                        for (var key : group.getValue()) {
                            Entry entry = region == null ? null : region.entries[slot(key)];
                            if (entry == null) absent.add(key);
                            else if (!entry.deleted) result.put(key, entry.header.clone());
                        }
                    }
                } finally { release(region); }
                for (var key : absent) {
                    try {
                        byte[] header = legacyHeader(key);
                        if (header != null) result.put(key, header);
                    } catch (IOException | RuntimeException ignored) { }
                }
            } catch (IOException | RuntimeException ignored) { }
            finally { lifecycle.readLock().unlock(); }
        }
        return result;
    }

    byte[] header(PredictionDiskCache.Key key) throws IOException {
        lifecycle.readLock().lock();
        try {
            Region region = region(path(key), false);
            try {
                Entry entry;
                synchronized (this) { entry = region == null ? null : region.entries[slot(key)]; }
                if (entry != null) return entry.deleted ? null : entry.header.clone();
            } finally { release(region); }
            return legacyHeader(key);
        } finally { lifecycle.readLock().unlock(); }
    }

    private byte[] legacyHeader(PredictionDiskCache.Key key) throws IOException {
        Path old = legacy(key);
        if (!Files.isRegularFile(old)) return null;
        try (var in = new InflaterInputStream(new BufferedInputStream(Files.newInputStream(old)))) {
            byte[] bytes = in.readNBytes(36);
            if (bytes.length != 36) throw new EOFException("legacy cache header");
            return bytes;
        } catch (NoSuchFileException raced) { return null; }
    }

    /** Source is a completed private staging file; data is durable before slot publication. */
    void write(PredictionDiskCache.Key key, Path source) throws IOException {
        lifecycle.readLock().lock();
        try {
            synchronized (mutationLock(path(key))) { writeRecord(key, source); }
        } finally { lifecycle.readLock().unlock(); }
    }

    private void writeRecord(PredictionDiskCache.Key key, Path source) throws IOException {
        long size = Files.size(source);
        if (size <= 0 || size > MAX_RECORD_BYTES) throw new IOException("region record size");
        byte[] header;
        try (var in = new InflaterInputStream(new BufferedInputStream(Files.newInputStream(source)))) {
            header = in.readNBytes(36);
            if (header.length != 36) throw new EOFException("record header");
        }
        Region region = region(path(key), true);
        try {
            long offset = region.length;
            long destination = offset;
            try (var in = Files.newInputStream(source)) {
                byte[] buffer = new byte[32 * 1024];
                for (int n; (n = in.read(buffer)) != -1;) {
                    writeFully(region.file, ByteBuffer.wrap(buffer, 0, n), destination);
                    destination += n;
                }
            }
            if (destination - offset != size) throw new IOException("changed region staging file");
            region.file.force(true);
            publish(region, slot(key), new Entry(offset, (int) size, header, false));
            synchronized (this) { region.length = destination; considerMaintenance(region); }
        } catch (IOException failure) {
            discard(region);
            throw failure;
        } finally { release(region); }
        // The region now shadows legacy data even if deleting it fails.
        deleteLegacyIfPresent(legacy(key));
    }

    /** One complete zlib record. */
    record Payload(PredictionDiskCache.Key key, byte[] bytes) { }

    /**
     * Stores records that belong together. Each region is forced once for its payloads and once for its slots, however
     * many records it gets. Every payload is durable before the first slot is written, and the slots of {@code first}
     * before those of {@code last}: a write that ends early, by a failure, a crash or {@code current} turning false,
     * leaves no record of {@code last} without all of {@code first}.
     *
     * @return false when {@code current} ended the write
     */
    boolean writeAll(List<Payload> first, List<Payload> last, BooleanSupplier current) throws IOException {
        lifecycle.readLock().lock();
        // Pinned until the end: compaction must not replace a region between its payloads and its slots.
        var pinned = new ArrayList<Region>();
        try {
            for (var part : List.of(append(first, pinned), append(last, pinned))) {
                if (!current.getAsBoolean()) return false;
                for (var region : part.entrySet()) publishAll(region.getKey(), region.getValue());
            }
            for (var part : List.of(first, last)) for (var record : part) deleteLegacyIfPresent(legacy(record.key()));
            return true;
        } finally {
            try { releaseAll(pinned); }
            finally { lifecycle.readLock().unlock(); }
        }
    }

    /** Appends the records to their regions; the returned entries are not published yet. */
    private Map<Region, Map<Integer, Entry>> append(List<Payload> records, List<Region> pinned) throws IOException {
        var groups = new LinkedHashMap<Path, List<Payload>>();
        for (var record : records) groups.computeIfAbsent(path(record.key()), ignored -> new ArrayList<>()).add(record);
        var appended = new LinkedHashMap<Region, Map<Integer, Entry>>();
        for (var group : groups.entrySet()) synchronized (mutationLock(group.getKey())) {
            Region region = region(group.getKey(), true);
            pinned.add(region);
            var entries = new LinkedHashMap<Integer, Entry>();
            try {
                long end = region.length;
                for (var record : group.getValue()) {
                    byte[] bytes = record.bytes();
                    if (bytes.length == 0 || bytes.length > MAX_RECORD_BYTES) throw new IOException("region record size");
                    entries.put(slot(record.key()), new Entry(end, bytes.length, recordHeader(bytes), false));
                    writeFully(region.file, ByteBuffer.wrap(bytes), end);
                    end += bytes.length;
                }
                region.file.force(true);
                synchronized (this) { region.length = end; }
            } catch (IOException failure) {
                discard(region);
                throw failure;
            }
            appended.put(region, entries);
        }
        return appended;
    }

    private void publishAll(Region region, Map<Integer, Entry> entries) throws IOException {
        synchronized (mutationLock(region.path)) {
            synchronized (this) { if (region.retired) throw new IOException("prediction region replaced during a write"); }
            try {
                for (var entry : entries.entrySet()) publish(region, entry.getKey(), entry.getValue(), false);
                region.file.force(false);
            } catch (IOException failure) {
                discard(region);
                throw failure;
            }
            synchronized (this) { considerMaintenance(region); }
        }
    }

    private void releaseAll(List<Region> regions) throws IOException {
        IOException failure = null;
        for (Region region : regions) try { release(region); }
        catch (IOException error) { failure = error; }
        if (failure != null) throw failure;
    }

    private static byte[] recordHeader(byte[] record) throws IOException {
        try (var in = new InflaterInputStream(new ByteArrayInputStream(record))) {
            byte[] header = in.readNBytes(36);
            if (header.length != 36) throw new EOFException("record header");
            return header;
        }
    }

    /** A persisted tombstone shadows legacy files across sessions and interrupted deletion. */
    void delete(PredictionDiskCache.Key key) throws IOException {
        IOException failure = deleteAll(List.of(key)).get(key);
        if (failure != null) throw failure;
    }

    /** Presence is inventoried only for this batch; writes and external legacy arrivals stay observable. */
    Map<PredictionDiskCache.Key, IOException> deleteAll(Collection<PredictionDiskCache.Key> keys) {
        var failures = new HashMap<PredictionDiskCache.Key, IOException>();
        if (keys.isEmpty()) return failures;
        lifecycle.readLock().lock();
        try {
            long inventoryRevision = regionCreationRevision;
            Set<String> directories;
            try { directories = deletionEntries(root); }
            catch (IOException failure) { for (var key : keys) failures.put(key, failure); return failures; }
            var groups = new LinkedHashMap<RegionPaths, List<PredictionDiskCache.Key>>();
            for (var key : keys) groups.computeIfAbsent(regionPaths(key), ignored -> new ArrayList<>()).add(key);
            var inventories = new HashMap<Path, Set<String>>();
            var inventoryFailures = new HashMap<Path, IOException>();
            for (var group : groups.entrySet()) {
                RegionPaths paths = group.getKey();
                try {
                    synchronized (mutationLock(paths.region())) {
                        // A concurrent writer may have created a previously absent region
                        // while this batch waited for its mutation lock.
                        if (inventoryRevision != regionCreationRevision) {
                            inventoryRevision = regionCreationRevision;
                            directories = deletionEntries(root);
                            inventories.clear(); inventoryFailures.clear();
                        }
                        Path directory = paths.region().getParent();
                        if (!directories.contains(directory.getFileName().toString())) continue;
                        if (!inventories.containsKey(directory) && !inventoryFailures.containsKey(directory)) {
                            try { inventories.put(directory, deletionEntries(directory)); }
                            catch (IOException failure) { inventoryFailures.put(directory, failure); }
                        }
                        IOException inventoryFailure = inventoryFailures.get(directory);
                        if (inventoryFailure != null) throw inventoryFailure;
                        deleteRegion(paths, group.getValue(), inventories.get(directory));
                    }
                } catch (IOException failure) {
                    // Keep every affected in-memory invalidation if the group's force/delete failed.
                    for (var key : group.getValue()) failures.put(key, failure);
                }
            }
        } finally { lifecycle.readLock().unlock(); }
        return failures;
    }

    /** The serial commit worker calls this while surface-coordinate leases are blocked.
     * Discover only real namespaces; never cache absence across batches or sessions. */
    Map<Long, IOException> deleteSurfaces(Set<Long> columns) {
        var failures = new HashMap<Long, IOException>();
        if (columns.isEmpty()) return failures;
        var keys = new ArrayList<PredictionDiskCache.Key>();
        try {
            for (String directory : deletionEntries(root)) {
                if (!directory.startsWith("1-")) continue;
                int settings;
                try { settings = Integer.parseInt(directory.substring(2)); }
                catch (NumberFormatException ignored) { continue; }
                if (!directory.equals("1-" + settings)) continue;
                for (long column : columns)
                    keys.add(PredictionDiskCache.Key.surface((int)(column >> 32),(int)column,settings));
            }
            for (var entry : deleteAll(keys).entrySet()) {
                var key = entry.getKey();
                failures.put((long)key.x() << 32 | key.z() & 0xffffffffL,entry.getValue());
            }
        } catch (IOException failure) {
            for (long column : columns) failures.put(column,failure);
        }
        return failures;
    }

    private Set<String> deletionEntries(Path directory) throws IOException {
        deletionDirectoryScans++;
        var entries = new HashSet<String>();
        try (var stream = Files.newDirectoryStream(directory)) {
            for (Path entry : stream) entries.add(entry.getFileName().toString());
        } catch (NoSuchFileException absent) { }
        catch (DirectoryIteratorException failure) { throw failure.getCause(); }
        return entries;
    }

    private void deleteRegion(RegionPaths paths, List<PredictionDiskCache.Key> keys, Set<String> directory) throws IOException {
        Region region = null;
        synchronized (this) {
            region = open.get(paths.region());
            if (region != null) pin(region);
        }
        if (region == null && directory.contains(paths.region().getFileName().toString())) {
            // Deletion needs only the requested slots. Do not populate/evict the
            // 32-handle read cache or decode 1024 entries for a few tombstones.
            if (deleteColdRegion(paths,keys,directory)) return;
            try { region = region(paths.region(), false); }
            catch (CorruptRegionException corrupt) { region = region(paths.region(), true); }
        }
        deletionRegionGroups++;
        var legacyDeletes = new ArrayList<Path>();
        boolean changed = false;
        try {
            Set<String> legacyFiles = directory.contains(paths.legacyDirectory().getFileName().toString())
                    ? deletionEntries(paths.legacyDirectory()) : Set.of();
            for (var key : keys) {
                String name = key.x() + "_" + key.z() + ".vpd";
                boolean legacy = legacyFiles.contains(name);
                Entry entry = region == null ? null : region.entries[slot(key)];
                if (entry == null && !legacy) continue;
                if (region == null) region = region(paths.region(), true);
                if (entry == null || !entry.deleted) {
                    publish(region, slot(key), new Entry(0, 0, new byte[36], true), false);
                    changed = true;
                }
                if (legacy) legacyDeletes.add(paths.legacyDirectory().resolve(name));
            }
            // Persist all tombstones before deleting any legacy file.
            if (changed) { region.file.force(false); deletionForces++; }
            for (Path old : legacyDeletes) Files.deleteIfExists(old);
            if (region != null) synchronized (this) { considerMaintenance(region); }
        } catch (IOException failure) {
            if (region != null) discard(region);
            throw failure;
        } finally { release(region); }
    }

    private boolean deleteColdRegion(RegionPaths paths, List<PredictionDiskCache.Key> keys,
                                     Set<String> directory) throws IOException {
        try (var file = FileChannel.open(paths.region(),StandardOpenOption.READ,StandardOpenOption.WRITE)) {
            var header = ByteBuffer.allocate(HEADER_BYTES);
            long size = file.size();
            if (size < DATA_START) return false; // Use the existing corrupt-region repair path.
            readFully(file,header,0);header.flip();
            if (header.getInt()!=MAGIC || header.getInt()!=VERSION || header.getInt()!=SLOTS
                    || header.getInt()!=ENTRY_BYTES) return false;
            Set<String> legacy = directory.contains(paths.legacyDirectory().getFileName().toString())
                    ? deletionEntries(paths.legacyDirectory()) : Set.of();
            var oldFiles = new ArrayList<Path>();
            byte[] bytes = new byte[ENTRY_BYTES];
            var buffer = ByteBuffer.wrap(bytes);
            var crc = new CRC32();
            boolean changed = false;
            deletionRegionGroups++;
            for (var key : keys) {
                int slot = slot(key);
                buffer.clear();readFully(file,buffer,HEADER_BYTES+(long)slot*ENTRY_BYTES);
                Entry entry = decode(slot,bytes,0,size,buffer,crc);
                String name = key.x()+"_"+key.z()+".vpd";
                boolean hasLegacy = legacy.contains(name);
                if ((entry!=null && !entry.deleted) || entry==null && hasLegacy) {
                    writeFully(file,ByteBuffer.wrap(encode(slot,TOMBSTONE)),HEADER_BYTES+(long)slot*ENTRY_BYTES);
                    changed = true;
                }
                if (hasLegacy) oldFiles.add(paths.legacyDirectory().resolve(name));
            }
            if (changed) { file.force(false);deletionForces++; }
            for (var old : oldFiles) Files.deleteIfExists(old);
            if (changed && size - DATA_START >= IDLE_WASTE) synchronized (this) {
                rememberCandidate(paths.region(), Candidate.PROBE);
            }
            return true;
        }
    }

    boolean migrate(PredictionDiskCache.Key key) throws IOException {
        lifecycle.readLock().lock();
        try {
            synchronized (mutationLock(path(key))) {
                Region region = region(path(key), false);
                try { if (region != null && region.entries[slot(key)] != null) return false; }
                finally { release(region); }
                Path old = legacy(key);
                if (!Files.isRegularFile(old)) return false;
                writeRecord(key, old);
                return true;
            }
        } finally { lifecycle.readLock().unlock(); }
    }

    private void publish(Region region, int slot, Entry entry) throws IOException {
        publish(region, slot, entry, true);
    }
    private void publish(Region region, int slot, Entry entry, boolean force) throws IOException {
        writeFully(region.file, ByteBuffer.wrap(encode(slot, entry)), HEADER_BYTES + (long) slot * ENTRY_BYTES);
        if (force) region.file.force(false);
        synchronized (this) {
            Entry previous = region.entries[slot];
            if (previous != null && !previous.deleted) region.liveBytes -= previous.length;
            if (!entry.deleted) region.liveBytes += entry.length;
            region.entries[slot] = entry;
        }
    }

    /** Returned handles are pinned; no file IO runs while holding the open-handle monitor. */
    private Region region(Path path, boolean create) throws IOException {
        synchronized (this) {
            Region existing = open.get(path);
            if (existing != null) { pin(existing); return existing; }
        }
        synchronized (mutationLock(path)) {
            synchronized (this) {
                Region existing = open.get(path);
                if (existing != null) { pin(existing); return existing; }
            }
            Region loaded = loadRegion(path, create);
            if (loaded == null) return null;
            List<Region> retired;
            synchronized (this) {
                open.put(path, loaded);
                pin(loaded);
                considerMaintenance(loaded);
                retired = trimOpen();
            }
            try { closeRetired(retired); }
            catch (IOException failure) { release(loaded); throw failure; }
            return loaded;
        }
    }

    private Region loadRegion(Path path, boolean create) throws IOException {
        if (!Files.exists(path)) {
            if (!create) return null;
            if (!Files.isDirectory(path.getParent())) Files.createDirectories(path.getParent());
            Path temporary = Files.createTempFile(path.getParent(), "region-init-", ".tmp");
            try {
                try (var f = new RandomAccessFile(temporary.toFile(), "rw")) { initialize(f); f.getChannel().force(true); }
                // A partial initial index must never be published as an empty region.
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE);
                synchronized (this) { regionCreationRevision++; }
            } finally { Files.deleteIfExists(temporary); }
        }
        Region loaded;
        try { loaded = new Region(path); }
        catch (CorruptRegionException corrupt) {
            if (!create) throw corrupt;
            synchronized (this) { if (activePins.containsKey(path)) throw corrupt; }
            Path replacement = Files.createTempFile(path.getParent(), "region-repair-", ".tmp");
            try {
                try (var file = new RandomAccessFile(replacement.toFile(), "rw")) {
                    initialize(file);
                    // Unknown entries must not fall back to legacy data invalidated previously.
                    for (int slot = 0; slot < SLOTS; slot++) file.write(encode(slot,
                            new Entry(0, 0, new byte[36], true)));
                    file.getChannel().force(true);
                }
                Files.move(replacement, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(replacement); }
            loaded = new Region(path);
        }
        return loaded;
    }

    private void pin(Region region) {
        region.pins++;
        activePins.merge(region.path, 1, Integer::sum);
    }

    private void release(Region region) throws IOException {
        if (region == null) return;
        List<Region> retired;
        boolean close;
        synchronized (this) {
            region.pins--;
            close = region.pins == 0 && region.retired;
            if (!close) unpinPath(region.path);
            retired = trimOpen();
        }
        try {
            if (close) closePinnedHandle(region);
        } finally { closeRetired(retired); }
    }

    private void unpinPath(Path path) {
        int remaining = activePins.get(path) - 1;
        if (remaining == 0) activePins.remove(path);
        else activePins.put(path, remaining);
    }

    private void closePinnedHandle(Region region) throws IOException {
        try { region.file.close(); }
        finally { synchronized (this) { unpinPath(region.path); } }
    }

    private void retireUnpinned(Region region) {
        region.retired = true;
        // An evicted handle still belongs to this path until its OS handle is closed.
        activePins.merge(region.path, 1, Integer::sum);
    }

    private List<Region> trimOpen() {
        if (open.size() <= MAX_OPEN) return List.of();
        var retired = new ArrayList<Region>();
        for (var iterator = open.values().iterator(); open.size() > MAX_OPEN && iterator.hasNext();) {
            Region region = iterator.next();
            if (region.pins != 0) continue;
            iterator.remove();
            retireUnpinned(region);
            retired.add(region);
        }
        return retired;
    }

    private void closeRetired(List<Region> regions) throws IOException {
        IOException failure = null;
        for (Region region : regions) try { closePinnedHandle(region); }
        catch (IOException error) { failure = error; }
        if (failure != null) throw failure;
    }

    private static void initialize(RandomAccessFile file) throws IOException {
        file.setLength(DATA_START);
        file.seek(0);
        file.writeInt(MAGIC); file.writeInt(VERSION); file.writeInt(SLOTS); file.writeInt(ENTRY_BYTES);
    }

    private static void readFully(FileChannel file, ByteBuffer buffer, long offset) throws IOException {
        while (buffer.hasRemaining()) {
            int count = file.read(buffer, offset);
            if (count <= 0) throw new EOFException("truncated prediction region record");
            offset += count;
        }
    }

    private static void writeFully(FileChannel file, ByteBuffer buffer, long offset) throws IOException {
        while (buffer.hasRemaining()) {
            int count = file.write(buffer, offset);
            if (count <= 0) throw new IOException("incomplete prediction region write");
            offset += count;
        }
    }

    private static byte[] encode(int slot, Entry entry) {
        byte[] bytes = new byte[ENTRY_BYTES];
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        buffer.putInt(slot + 1).putInt(entry.deleted ? 2 : 1).putLong(entry.offset)
                .putInt(entry.length).put(entry.header).putInt(0);
        CRC32 crc = new CRC32(); crc.update(bytes, 0, ENTRY_BYTES - 4);
        buffer.putInt((int) crc.getValue());
        return bytes;
    }

    private static Entry decode(int slot, byte[] bytes, int start, long fileSize, ByteBuffer buffer, CRC32 crc) {
        boolean empty = true;
        for (int i=start;i<start+ENTRY_BYTES;i++) if (bytes[i] != 0) { empty = false; break; }
        if (empty) return null;
        crc.reset();crc.update(bytes, start, ENTRY_BYTES - 4);
        buffer.position(start);
        int id = buffer.getInt(), state = buffer.getInt();
        long offset = buffer.getLong(); int length = buffer.getInt();
        if (id != slot + 1 || (int) crc.getValue() != buffer.getInt(start+ENTRY_BYTES - 4)) return TOMBSTONE;
        if (state == 2) return TOMBSTONE;
        if (state != 1 || offset < DATA_START || length <= 0 || length > MAX_RECORD_BYTES
                || offset > fileSize - length) return TOMBSTONE;
        byte[] header = Arrays.copyOfRange(bytes,start+20,start+56);
        return new Entry(offset, length, header, false);
    }

    // Package access keeps threshold tests from having to allocate large regions.
    record Candidate(long waste, long live) {
        private static final Candidate PROBE = new Candidate(-1, 0);
        boolean idle() { return waste >= IDLE_WASTE && waste >= live / 4; }
        boolean active() { return waste >= LARGE_WASTE || waste >= ACTIVE_WASTE && waste >= live; }
    }

    private void considerMaintenance(Region region) {
        rememberCandidate(region.path, new Candidate(region.length - DATA_START - region.liveBytes, region.liveBytes));
    }

    private void rememberCandidate(Path path, Candidate entry) {
        if (entry == Candidate.PROBE || entry.idle() || entry.active()) {
            if (maintenance.size() < MAX_MAINTENANCE || maintenance.containsKey(path)) maintenance.put(path, entry);
        } else forgetCandidate(path);
    }

    private void forgetCandidate(Path path) {
        maintenance.remove(path);
        retries.remove(path);
    }

    private record Retry(long at, long delay) { }

    private void defer(Path path) {
        long now = maintenanceClock.getAsLong();
        synchronized (this) {
            if (!maintenance.containsKey(path)) return;
            Retry previous = retries.get(path);
            long delay = previous == null ? MAINTENANCE_BACKOFF_NANOS
                    : Math.min(MAX_MAINTENANCE_BACKOFF_NANOS, previous.delay * 2);
            retries.put(path, new Retry(now + delay, delay));
        }
    }

    private boolean eligible(Path path, long now) {
        Retry retry = retries.get(path);
        return retry == null || now - retry.at >= 0;
    }

    synchronized boolean hasMaintenance() { return !maintenance.isEmpty(); }

    boolean hasActiveMaintenance() {
        long now = maintenanceClock.getAsLong();
        synchronized (this) {
            return maintenance.entrySet().stream().anyMatch(entry -> entry.getValue().active() && eligible(entry.getKey(), now));
        }
    }

    private static Candidate inspect(Path path) throws IOException {
        try (var file = FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            var index = readIndex(file);
            return new Candidate(index.size - DATA_START - index.liveBytes, index.liveBytes);
        } catch (NoSuchFileException | CorruptRegionException missing) { return new Candidate(0, 0); }
    }

    void discoverMaintenance() throws IOException {
        var failures = new ArrayList<Exception>();
        discoverMaintenance(() -> true, failures::add);
        throwFirstFailure(failures);
    }

    /** Scans indices without installing read handles. Only temporary files from an earlier storage lifetime are orphans. */
    void discoverMaintenance(BooleanSupplier keepRunning, Consumer<Exception> failed) throws IOException {
        lifecycle.readLock().lock();
        try {
            if (!Files.isDirectory(root)) return;
            try (Stream<Path> files = Files.walk(root, 2)) {
                for (Iterator<Path> paths = files.iterator(); paths.hasNext();) {
                    if (!running(keepRunning)) return;
                    Path path = paths.next();
                    String name = path.getFileName().toString();
                    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
                    if (name.startsWith("region-") && name.endsWith(".tmp")
                            && (name.startsWith("region-compact-") || name.startsWith("region-init-") || name.startsWith("region-repair-"))) {
                        try {
                            if (Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).compareTo(orphanCutoff) < 0)
                                Files.deleteIfExists(path);
                        } catch (NoSuchFileException raced) { /* A producer already removed its staging file. */ }
                        catch (IOException | RuntimeException failure) { failed.accept(failure); }
                    } else if (name.endsWith(".vpr")) {
                        inspectMaintenanceCandidate(path, failed);
                    }
                }
            }
        } finally { lifecycle.readLock().unlock(); }
    }

    /** Index probes share the per-path retry state with compaction. */
    private void inspectMaintenanceCandidate(Path path, Consumer<Exception> failed) {
        long now = maintenanceClock.getAsLong();
        synchronized (this) {
            if (!eligible(path, now)) return;
        }
        Candidate entry;
        try { entry = inspect(path); }
        catch (IOException | RuntimeException failure) {
            synchronized (this) {
                if (!maintenance.containsKey(path)) rememberCandidate(path, Candidate.PROBE);
            }
            defer(path);
            failed.accept(failure);
            return;
        }
        synchronized (this) {
            Region current = open.get(path);
            if (current != null) considerMaintenance(current);
            else if (!maintenance.containsKey(path) || maintenance.get(path) == Candidate.PROBE) {
                rememberCandidate(path, entry);
                retries.remove(path);
            }
        }
    }

    /** Cold tombstones queue a read-only index probe, never an estimate based on physical file length. */
    void inspectColdMaintenance(BooleanSupplier keepRunning, Consumer<Exception> failed) {
        lifecycle.readLock().lock();
        try {
            List<Path> probes;
            synchronized (this) {
                probes = maintenance.entrySet().stream().filter(entry -> entry.getValue() == Candidate.PROBE)
                        .map(Map.Entry::getKey).toList();
            }
            for (Path path : probes) {
                if (!running(keepRunning)) return;
                inspectMaintenanceCandidate(path, failed);
            }
        } finally { lifecycle.readLock().unlock(); }
    }

    void compactOne() throws IOException {
        compactOne(() -> true);
    }

    void compactOne(BooleanSupplier keepRunning) throws IOException {
        var failures = new ArrayList<Exception>();
        inspectColdMaintenance(keepRunning, failures::add);
        compactOne(keepRunning, false, failures::add);
        throwFirstFailure(failures);
    }

    boolean compactOne(BooleanSupplier keepRunning, boolean activeOnly) throws IOException {
        var failures = new ArrayList<Exception>();
        boolean complete = compactOne(keepRunning, activeOnly, failures::add);
        throwFirstFailure(failures);
        return complete;
    }

    private static void throwFirstFailure(List<Exception> failures) throws IOException {
        if (!failures.isEmpty()) {
            Exception failure = failures.get(0);
            if (failure instanceof IOException io) throw io;
            throw (RuntimeException) failure;
        }
    }

    /** The maintenance worker processes at most one healthy candidate per round. */
    boolean compactOne(BooleanSupplier keepRunning, boolean activeOnly, Consumer<Exception> failed) {
        lifecycle.readLock().lock();
        try {
            BooleanSupplier current = () -> running(keepRunning);
            while (current.getAsBoolean()) {
                Path path = largestCandidate(activeOnly);
                if (path == null) return true;
                Exception error = null;
                try {
                    // Avoid copying the entire image again while a long-lived reader still owns the path.
                    CompactionResult result = hasPins(path) ? CompactionResult.DEFERRED : compactRegion(path, current, activeOnly);
                    if (result != CompactionResult.DEFERRED) return result == CompactionResult.COMPLETE;
                } catch (IOException | RuntimeException failure) {
                    error = failure;
                }
                defer(path);
                if (error != null) failed.accept(error);
            }
            return false;
        } finally { lifecycle.readLock().unlock(); }
    }

    private boolean running(BooleanSupplier keepRunning) {
        return !closing && !Thread.currentThread().isInterrupted() && keepRunning.getAsBoolean();
    }

    private Path largestCandidate(boolean activeOnly) {
        long now = maintenanceClock.getAsLong();
        synchronized (this) {
            return maintenance.entrySet().stream()
                    .filter(entry -> eligible(entry.getKey(), now))
                    .filter(entry -> activeOnly ? entry.getValue().active() : entry.getValue().idle() || entry.getValue().active())
                    .max(Comparator.comparingLong(entry -> entry.getValue().waste))
                    .map(Map.Entry::getKey).orElse(null);
        }
    }

    private synchronized boolean hasPins(Path path) { return activePins.containsKey(path); }

    private enum CompactionResult { COMPLETE, DEFERRED, CANCELLED }

    /** The append-only source stays readable while the image catches up and verifies its staged index. */
    private CompactionResult compactRegion(Path path, BooleanSupplier keepRunning, boolean activeOnly) throws IOException {
        Path temp = Files.createTempFile(path.getParent(), "region-compact-", ".tmp");
        try (var input = FileChannel.open(path, StandardOpenOption.READ);
             var output = FileChannel.open(temp, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
            Index initial = readIndex(input);
            Candidate available = new Candidate(initial.size - DATA_START - initial.liveBytes, initial.liveBytes);
            if (activeOnly ? !available.active() : !available.idle() && !available.active()) {
                synchronized (this) { rememberCandidate(path, available); }
                return CompactionResult.COMPLETE;
            }
            long rate = available.waste >= LARGE_WASTE ? (activeOnly ? 32 : 24) * MIB : (activeOnly ? 4 : 8) * MIB;
            var image = new CompactionImage(input, output, keepRunning, rate);
            if (!image.copy(initial.entries, true)) return CompactionResult.CANCELLED;
            Region current = region(path, false);
            if (current == null) {
                synchronized (this) { forgetCandidate(path); }
                return CompactionResult.COMPLETE;
            }
            try {
                Entry[] snapshot;
                long fileSize;
                synchronized (mutationLock(path)) {
                    if (!keepRunning.getAsBoolean()) return CompactionResult.CANCELLED;
                    if (current.retired) return CompactionResult.DEFERRED;
                    snapshot = current.entries.clone();
                    fileSize = current.length;
                }
                if (!image.copy(snapshot, image.deltaBytes(snapshot) > UNPACED_COPY_BYTES)) return CompactionResult.CANCELLED;
                image.seal();
                synchronized (mutationLock(path)) {
                    if (!keepRunning.getAsBoolean()) return CompactionResult.CANCELLED;
                    if (current.retired) return CompactionResult.DEFERRED;
                    // A changing region yields to its peers instead of re-sealing indefinitely.
                    if (fileSize != current.length || !Arrays.equals(snapshot, current.entries))
                        return CompactionResult.DEFERRED;
                    if (!detachForPublication(current)) return CompactionResult.DEFERRED;
                    Region detached = current;
                    current = null;
                    // Only handle closure and the atomic replacement require exclusive access to the path.
                    try {
                        input.close();
                        output.close();
                    } finally { release(detached); }
                    Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    synchronized (this) {
                        forgetCandidate(path);
                        compactedRegions++;
                        reclaimedBytes += fileSize - image.nextOffset;
                    }
                    return CompactionResult.COMPLETE;
                }
            } finally { release(current); }
        } finally { Files.deleteIfExists(temp); }
    }

    private synchronized boolean detachForPublication(Region region) {
        // The compactor owns the only pin. Removing the cached handle prevents fast-path readers from adding another one.
        if (activePins.getOrDefault(region.path, 0) != 1) return false;
        discard(region);
        return true;
    }

    private static boolean sameEntry(Entry a, Entry b) {
        return a == b || a != null && b != null && a.offset == b.offset && a.length == b.length
                && a.deleted == b.deleted && Arrays.equals(a.header, b.header);
    }

    private static final class CompactionImage {
        private final FileChannel input, output;
        private final BooleanSupplier keepRunning;
        private final long rate;
        private final ByteBuffer buffer = ByteBuffer.allocateDirect(COPY_BUFFER_BYTES);
        private final Entry[] entries = new Entry[SLOTS];
        private Entry[] observed = new Entry[SLOTS];
        private long nextOffset = DATA_START;

        CompactionImage(FileChannel input, FileChannel output, BooleanSupplier keepRunning, long rate) {
            this.input = input; this.output = output; this.keepRunning = keepRunning; this.rate = rate;
        }

        long deltaBytes(Entry[] update) {
            long bytes = 0;
            for (int slot = 0; slot < SLOTS; slot++) {
                Entry entry = update[slot];
                if (entry != null && !entry.deleted && !sameEntry(entry, observed[slot])) bytes += entry.length;
            }
            return bytes;
        }

        boolean copy(Entry[] update, boolean pace) throws IOException {
            var changed = new ArrayList<Integer>();
            for (int slot = 0; slot < SLOTS; slot++) {
                Entry entry = update[slot];
                if (sameEntry(entry, observed[slot])) continue;
                if (entry == null || entry.deleted) entries[slot] = entry;
                else changed.add(slot);
            }
            changed.sort(Comparator.comparingLong(slot -> update[slot].offset));
            long start = System.nanoTime(), base = nextOffset;
            for (int slot : changed) {
                Entry entry = update[slot];
                long offset = nextOffset;
                for (int copied = 0; copied < entry.length;) {
                    if (!keepRunning.getAsBoolean()) return false;
                    int bytes = Math.min(buffer.capacity(), entry.length - copied);
                    buffer.clear().limit(bytes);
                    readFully(input, buffer, entry.offset + copied);
                    buffer.flip();
                    writeFully(output, buffer, nextOffset);
                    copied += bytes;
                    nextOffset += bytes;
                    if (pace) {
                        long total = nextOffset - base;
                        long duration = total / rate * 1_000_000_000L + total % rate * 1_000_000_000L / rate;
                        for (long wait; (wait = start + duration - System.nanoTime()) > 0;) {
                            if (!keepRunning.getAsBoolean()) return false;
                            LockSupport.parkNanos(Math.min(wait, 16_000_000L));
                        }
                    }
                }
                entries[slot] = new Entry(offset, entry.length, entry.header, false);
            }
            observed = update;
            return true;
        }

        void seal() throws IOException {
            var index = ByteBuffer.allocate(DATA_START);
            index.putInt(MAGIC).putInt(VERSION).putInt(SLOTS).putInt(ENTRY_BYTES);
            for (int slot = 0; slot < SLOTS; slot++) {
                Entry entry = entries[slot];
                if (entry == null) index.position(index.position() + ENTRY_BYTES);
                else index.put(encode(slot, entry));
            }
            index.flip();
            writeFully(output, index, 0);
            if (!keepRunning.getAsBoolean()) return;
            output.force(true);
            Index staged = readIndex(output);
            if (staged.size != nextOffset) throw new IOException("prediction region compaction length check failed");
            for (int slot = 0; slot < SLOTS; slot++)
                if (!sameEntry(staged.entries[slot], entries[slot]))
                    throw new IOException("prediction region compaction index check failed");
        }
    }

    private record Index(Entry[] entries, long size, long liveBytes) { }

    private static Index readIndex(FileChannel file) throws IOException {
        long size = file.size();
        if (size < DATA_START) throw new CorruptRegionException();
        byte[] bytes = new byte[DATA_START];
        var index = ByteBuffer.wrap(bytes);
        readFully(file, index, 0);
        index.flip();
        if (index.getInt() != MAGIC || index.getInt() != VERSION
                || index.getInt() != SLOTS || index.getInt() != ENTRY_BYTES) throw new CorruptRegionException();
        var entries = new Entry[SLOTS];
        var crc = new CRC32();
        long live = 0;
        for (int slot = 0; slot < SLOTS; slot++) {
            Entry entry = decode(slot, bytes, HEADER_BYTES + slot * ENTRY_BYTES, size, index, crc);
            entries[slot] = entry;
            if (entry != null && !entry.deleted) live += entry.length;
        }
        return new Index(entries, size, live);
    }

    private static void deleteLegacyIfPresent(Path path) throws IOException {
        if (!Files.isRegularFile(path)) return;
        try { Files.deleteIfExists(path); }
        catch (NoSuchFileException raced) { }
    }

    private synchronized void discard(Region region) {
        open.remove(region.path, region);
        region.retired = true;
    }

    @Override public void close() throws IOException {
        closing = true;
        lifecycle.writeLock().lock();
        try {
            List<Region> retired;
            synchronized (this) {
                retired = new ArrayList<>(open.values());
                retired.forEach(this::retireUnpinned);
                open.clear(); maintenance.clear(); retries.clear();
                orphanCutoff = FileTime.from(Instant.now());
            }
            synchronized (paths) { paths.clear(); lastPaths = null; }
            closeRetired(retired);
        } finally {
            closing = false;
            lifecycle.writeLock().unlock();
        }
    }

    private static final class Region {
        final Path path;
        final FileChannel file;
        final Entry[] entries;
        long liveBytes, length;
        int pins;
        boolean retired;
        Region(Path path) throws IOException {
            this.path = path;
            file = FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE);
            try {
                Index data = readIndex(file);
                entries = data.entries;
                liveBytes = data.liveBytes;
                length = data.size;
            } catch (IOException | RuntimeException failure) { file.close(); throw failure; }
        }
    }

    private static final class CorruptRegionException extends IOException {
        CorruptRegionException() { super("invalid or truncated prediction region header"); }
    }
}
