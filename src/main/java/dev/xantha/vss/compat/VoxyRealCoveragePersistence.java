package dev.xantha.vss.compat;

import dev.xantha.vss.common.VSSLogger;
import java.io.*;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.zip.CRC32;

/** Proof of coverage belongs to one saved native image, including its LOD. */
public final class VoxyRealCoveragePersistence {
    private static final Map<Object, State> STORAGES = new WeakHashMap<>();
    private static final Map<Object, Binding> ENGINES = new WeakHashMap<>();
    private static final Map<Object, Batch> BATCHES = new WeakHashMap<>();
    private static volatile long generation;
    private static volatile boolean damageReported;
    private static final ClassValue<Map<String, Field>> FIELDS = new ClassValue<>() {
        @Override protected Map<String, Field> computeValue(Class<?> type) {
            Map<String, Field> fields = new HashMap<>();
            for (Class<?> current = type; current != null; current = current.getSuperclass())
                for (Field field : current.getDeclaredFields())
                    if (Set.of("key", "tracker", "engine", "basePath", "dimension", "biomeSeed").contains(field.getName())
                            && !fields.containsKey(field.getName())) {
                        field.setAccessible(true); fields.put(field.getName(), field);
                    }
            return Map.copyOf(fields);
        }
    };
    private static final ThreadLocal<Token> ACTIVE = new ThreadLocal<>();
    private static final long MAGIC = 0x5653535243500001L;
    private static final int MAX_RECORD = 8192, MAX_REGIONS = 16;
    /** More regions than this are not kept in memory for another attempt after their write failed. */
    private static final int MAX_FAILED_REGIONS = 256;
    /** Lets one write collect the records of many saves. A crash loses the proofs of at most this time and one write. */
    private static final long GATHER_MILLIS = 100;
    /** The only thread that changes journal files, so no lock is held during file access. */
    private static final ScheduledThreadPoolExecutor WRITER = new ScheduledThreadPoolExecutor(1, task -> {
        Thread thread = new Thread(task, "VSS real coverage writer");
        thread.setDaemon(true);
        return thread;
    });
    static { WRITER.setKeepAliveTime(10, TimeUnit.SECONDS); WRITER.allowCoreThreadTimeOut(true); }
    // v1 proofs may claim cubes that an out-of-order save had removed from the native image. They are never read again;
    // ClientLodPresenceCache.FILE_VERSION 7 requests the same columns once more.
    private static final String DIRECTORY = "vss-real-coverage-v2", LOSSY_DIRECTORY = "vss-real-coverage-v1";

    private VoxyRealCoveragePersistence() { }

    /** Called at native client storage creation, before WorldEngine loads any sections. */
    public static void register(Object storage, Object instance, Object identifier) {
        VoxyStorageRun.opened(storage);
        try {
            Object base;
            try { base = instance.getClass().getMethod("getStorageBasePath").invoke(instance); }
            catch (NoSuchMethodException ignored) { base = field(instance, "basePath"); }
            String world = (String) identifier.getClass().getMethod("getWorldId").invoke(identifier);
            if (!(base instanceof Path path) || !world.matches("[a-zA-Z0-9_-]{1,128}")) return;
            String identity = path.toAbsolutePath().normalize() + "|" + world + "|"
                    + field(identifier, "key") + "|" + field(identifier, "dimension") + "|"
                    + field(identifier, "biomeSeed");
            register(storage, path.resolve(world).resolve(DIRECTORY), identity);
        } catch (ReflectiveOperationException | RuntimeException failure) {
            VSSLogger.warn("VSS real coverage storage identity unavailable: " + failure.getClass().getSimpleName());
        }
    }

    public static void register(Object storage, Path directory, String identity) {
        Objects.requireNonNull(storage); Objects.requireNonNull(directory); Objects.requireNonNull(identity);
        byte[] id = digest(ByteBuffer.wrap(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        boolean closeObserved = VoxyStorageRun.closeObserved(storage);
        synchronized (STORAGES) {
            STORAGES.computeIfAbsent(storage, ignored -> new State(directory.resolve(HexFormat.of().formatHex(id)), id, closeObserved));
        }
    }

    /** Called while Voxy closes this storage. Nothing uses its journals afterwards; false if they lack any proof. */
    static boolean finishWriting(Object storage) {
        State state;
        synchronized (STORAGES) { state = STORAGES.get(storage); }
        if (state == null || state.finishWriting()) return true;
        state.giveUpUnwritten();
        return false;
    }

    /** Identity keys are weak; state never retains its engine or storage. No disk access. */
    public static boolean bind(Object engine, Object storage) {
        if (engine == null || storage == null) return false;
        synchronized (STORAGES) {
            State state = STORAGES.get(storage);
            if (state == null) return false;
            Binding existing = ENGINES.get(engine);
            if (existing == null || existing.state != state || existing.generation != generation)
                ENGINES.put(engine, new Binding(state, generation));
            return true;
        }
    }

    /** Called only AFTER successful WorldUpdater insertion. Returned LOD bits need a native save. */
    public static int committed(Object engine, int cx, int cy, int cz) {
        Binding binding = binding(engine);
        if (binding == null) return 0;
        int changed = 0;
        for (int lod = 0; lod <= 4; lod++) {
            long key = key(lod, cx >> (lod + 1), cy >> (lod + 1), cz >> (lod + 1));
            int bit = bit(cx, cy, cz, lod);
            Node node = binding.nodes.computeIfAbsent(key, ignored -> new Node());
            synchronized (node) {
                if (!node.runtime.get(bit) && !node.restored.get(bit)) changed |= 1 << lod;
                node.runtime.set(bit);
            }
        }
        return changed;
    }

    /** Only restored proof; fresh runtime coverage remains owned by VoxyRealCoverage. No IO. */
    public static boolean contains(Object engine, int cx, int cy, int cz, int lod) {
        Binding binding = binding(engine);
        return binding != null && binding.contains(cx, cy, cz, lod);
    }

    public static int coverageMask(Object engine, int cx, int firstY, int cz, int count, int lod) {
        Binding binding = binding(engine);
        return binding == null ? 0 : binding.coverageMask(cx, firstY, cz, count, lod);
    }

    public static void reset() {
        synchronized (STORAGES) {
            // Old engines may still save during native shutdown. Retain their weakly
            // keyed masks for those saves, but revoke all query/load publication epochs.
            generation++;
        }
    }

    static Binding binding(Object engine) {
        synchronized (STORAGES) {
            Binding binding = ENGINES.get(engine);
            return binding == null || binding.generation != generation ? null : binding;
        }
    }

    /** The wrapper holds this stripe across native serialization/write or read/deserialization. */
    public static Object begin(Object storage, Object section, boolean saving) {
        State state;
        synchronized (STORAGES) { state = STORAGES.get(storage); }
        if (state == null) return null;
        Token token = null;
        try {
            long key = ((Number) field(section, "key")).longValue();
            int lod = (int) (key >>> 60);
            if (lod > 4) return null;
            Object tracker = field(section, "tracker");
            if (tracker == null) return null;
            Object engine = field(tracker, "engine");
            Binding binding;
            synchronized (STORAGES) {
                binding = ENGINES.get(engine);
                if (binding == null) { binding = new Binding(state, generation); ENGINES.put(engine, binding); }
            }
            if (binding.state != state) return null;
            Region region = saving ? null : state.region(key);
            if (region != null) region.load();
            token = new Token(binding, storage, section, key, saving, ACTIVE.get());
            token.lock.lock();
            if (saving) {
                Node node = binding.nodes.get(key);
                if (node != null) synchronized (node) {
                    token.mask = (BitSet) node.runtime.clone(); token.mask.or(node.restored);
                }
            } else {
                token.proof = region.get(key);
            }
            ACTIVE.set(token);
            return token;
        } catch (ReflectiveOperationException | IOException | RuntimeException failure) {
            if (token != null && token.lock.isHeldByCurrentThread()) token.lock.unlock();
            state.warn(failure);
            return null;
        }
    }

    /** Consumes the exact native serialized image immediately, never retains a native buffer. */
    public static void capture(Object memory, Object storage, Object section) {
        Token token = ACTIVE.get();
        if (token != null && token.storage == storage && token.section == section) capture(memory);
    }

    /** Only the codec invocation belonging to this native IO may supply its image. */
    public static void captureCodec(Object memory, Object section, boolean saving) {
        Token token = ACTIVE.get();
        if (token != null && token.section == section && token.saving == saving) capture(memory);
    }

    public static void capture(Object memory) {
        Token token = ACTIVE.get();
        if (token == null || memory == null || token.saving && (token.mask == null || token.mask.isEmpty())
                || !token.saving && token.proof == null) return;
        try {
            ByteBuffer bytes = memory instanceof ByteBuffer buffer ? buffer.duplicate()
                    : ((ByteBuffer) memory.getClass().getMethod("asByteBuffer").invoke(memory)).duplicate();
            token.length = bytes.remaining();
            token.hash = digest(bytes);
        } catch (ReflectiveOperationException | RuntimeException failure) {
            token.hash = null;
            token.state.warn(failure);
        }
    }

    /** Native failure is never turned into authority. Hook errors never replace native exceptions. */
    public static void finish(Object object, boolean success) {
        if (!(object instanceof Token token)) return;
        boolean published = false;
        try {
            if (!token.saving && token.binding.generation == generation) {
                Node node = token.binding.nodes.get(token.key);
                if (node != null) node.restored = new BitSet();
            }
            if (success && token.hash != null) {
                if (token.saving) {
                    if (token.mask != null && !token.mask.isEmpty()) {
                        token.state.publish(new Proof(token.key, token.length, token.hash, token.mask));
                        published = true;
                    }
                } else {
                    Proof proof = token.proof;
                    if (token.binding.generation == generation && proof != null && proof.length == token.length && MessageDigest.isEqual(proof.hash, token.hash)) {
                        Node node = token.binding.nodes.computeIfAbsent(token.key, ignored -> new Node());
                        synchronized (node) {
                            node.restored = (BitSet) proof.mask.clone();
                        }
                        int lod = (int) (token.key >>> 60), width = 1 << (lod + 1);
                        int x = VoxySectionPosition.x(token.key) * width;
                        int z = VoxySectionPosition.z(token.key) * width;
                        BitSet columns = new BitSet(width * width);
                        int columnCount = 0;
                        for (int bit = proof.mask.nextSetBit(0); bit >= 0; bit = proof.mask.nextSetBit(bit + 1)) {
                            int cell = bit & (width * width - 1);
                            if (!columns.get(cell)) {
                                columns.set(cell);
                                columnCount++;
                                token.binding.restoredColumns.add(column(x + (cell & (width - 1)), z + (cell >> (lod + 1))));
                            }
                            if (columnCount == width * width) break;
                        }
                    }
                }
            }
        } catch (RuntimeException failure) {
            token.state.warn(failure);
        } finally {
            if (ACTIVE.get() == token) {
                if (token.previous == null) ACTIVE.remove(); else ACTIVE.set(token.previous);
            }
            token.lock.unlock();
        }
        if (published) token.state.requestWrite();
    }

    public static boolean loadedSuccessfully(int status) { return status == 0; }

    /** Keeps native batching intact; only compact image proofs wait for its commit. */
    public static Object trackBatch(Object batch, Object storage) {
        synchronized (STORAGES) {
            State state = STORAGES.get(storage);
            if (state != null) BATCHES.put(batch, new Batch(storage, state));
        }
        return batch;
    }

    public static Object beginBatch(Object batch, Object section) {
        Batch tracked;
        synchronized (STORAGES) { tracked = BATCHES.get(batch); }
        return tracked == null ? null : begin(tracked.storage, section, true);
    }

    public static void stageBatch(Object batch, Object object, boolean success) {
        if (!(object instanceof Token token)) return;
        // Never retain native buffers/sections or hold multiple stripe locks
        // while the native saver collects a batch in arbitrary section order.
        finish(token, false);
        if (!success || token.hash == null || token.mask == null || token.mask.isEmpty()) return;
        Batch tracked;
        synchronized (STORAGES) { tracked = BATCHES.get(batch); }
        if (tracked != null) synchronized (tracked) {
            tracked.images.put(token.key, new Proof(token.key, token.length, token.hash, token.mask));
        }
    }

    public static void completeBatch(Object batch, boolean success) {
        if (!success) VoxyStorageRun.saveFailed();
        Batch tracked;
        synchronized (STORAGES) { tracked = BATCHES.get(batch); }
        if (tracked == null) return;
        List<Proof> images;
        synchronized (tracked) { images = List.copyOf(tracked.images.values()); tracked.images.clear(); }
        if (!success || images.isEmpty()) return;
        try { images.forEach(tracked.state::publish); }
        catch (RuntimeException failure) { tracked.state.warn(failure); }
        tracked.state.requestWrite();
    }

    private static final class Batch {
        final Object storage; final State state;
        final Map<Long, Proof> images = new HashMap<>();
        Batch(Object storage, State state) { this.storage = storage; this.state = state; }
    }

    private static Object field(Object object, String name) throws ReflectiveOperationException {
        Field field = FIELDS.get(object.getClass()).get(name);
        if (field == null) throw new NoSuchFieldException(name);
        return field.get(object);
    }

    private static byte[] digest(ByteBuffer buffer) {
        try { MessageDigest hash = MessageDigest.getInstance("SHA-256"); hash.update(buffer); return hash.digest(); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    private static int bit(int x, int y, int z, int lod) {
        int width = 1 << (lod + 1), mask = width - 1;
        return (x & mask) | ((z & mask) << (lod + 1)) | ((y & mask) << (2 * (lod + 1)));
    }

    // The factor is odd, so each column keeps its own key. Without it the hash of a column is only x ^ z.
    private static long column(int x, int z) { return ((long) x << 32 | z & 0xffffffffL) * 0x9E3779B97F4A7C15L; }

    private static long key(int lod, int x, int y, int z) {
        return VoxySectionPosition.key(lod, x, y, z);
    }

    private static final class Node {
        final BitSet runtime = new BitSet();
        volatile BitSet restored = new BitSet(); // immutable after publication
    }

    private static final class Token {
        final State state; final Binding binding; final Object storage, section;
        final long key; final boolean saving; final Token previous; final ReentrantLock lock;
        BitSet mask; byte[] hash; int length; Proof proof;
        Token(Binding binding, Object storage, Object section, long key, boolean saving, Token previous) {
            this.storage = storage; this.section = section;
            this.binding = binding; this.state = binding.state; this.key = key; this.saving = saving; this.previous = previous;
            // Orders the saves and loads of one section; neighbouring sections get different locks.
            this.lock = state.locks[Long.hashCode(key) * 0x9E3779B9 >>> 26];
        }
    }

    static final class Binding {
        final State state; final long generation;
        final ConcurrentHashMap<Long, Node> nodes = new ConcurrentHashMap<>();
        final Set<Long> restoredColumns = ConcurrentHashMap.newKeySet();
        Binding(State state, long generation) { this.state = state; this.generation = generation; }

        boolean hasRestoredNode(int sx, int sy, int sz, int lod) {
            if (generation != VoxyRealCoveragePersistence.generation) return false;
            Node node = nodes.get(key(lod, sx, sy, sz));
            return node != null && !node.restored.isEmpty();
        }

        boolean contains(int cx, int cy, int cz, int lod) {
            if (generation != VoxyRealCoveragePersistence.generation || lod < 0 || lod > 4
                    || !restoredColumns.contains(column(cx, cz))) return false;
            Node node = nodes.get(key(lod, cx >> (lod + 1), cy >> (lod + 1), cz >> (lod + 1)));
            return node != null && node.restored.get(bit(cx, cy, cz, lod));
        }

        int coverageMask(int cx, int firstY, int cz, int count, int lod) {
            if (generation != VoxyRealCoveragePersistence.generation || lod < 0 || lod > 4 || count <= 0
                    || !restoredColumns.contains(column(cx, cz))) return 0;
            int result = 0, limit = Math.min(32, count), width = 1 << (lod + 1);
            // A mask query often reads 32 cells of the same immutable saved node.
            // Query each node once, including negative and unaligned vertical ranges.
            for (int i = 0; i < limit;) {
                int cy = firstY + i, run = Math.min(limit - i, width - (cy & (width - 1)));
                Node node = nodes.get(key(lod, cx >> (lod + 1), cy >> (lod + 1), cz >> (lod + 1)));
                if (node != null) {
                    BitSet restored = node.restored;
                    for (int j = 0; j < run; j++) if (restored.get(bit(cx, cy + j, cz, lod))) result |= 1 << (i + j);
                }
                i += run;
            }
            return result;
        }
    }

    private static void reportDamage(Path file) {
        if (damageReported) return;
        damageReported = true;
        VSSLogger.warn("VSS real coverage file " + file.getFileName() + " has a damaged header and starts over; others are not reported");
    }

    private static String regionName(long key) {
        int lod = VoxySectionPosition.level(key), x = VoxySectionPosition.x(key);
        int y = VoxySectionPosition.y(key), z = VoxySectionPosition.z(key);
        return lod + "_" + (x >> 2) + "_" + (y >> 2) + "_" + (z >> 2) + ".bin";
    }

    private static final class State {
        final Path directory; final byte[] identity;
        final ReentrantLock[] locks = new ReentrantLock[64];
        final LinkedHashMap<String, Region> regions = new LinkedHashMap<>(16, .75f, true);
        /** Otherwise nothing tells when the last proofs have to be in the files, and every save waits for its own. */
        final boolean closeObserved;
        volatile boolean warned, lossyProofsHandled;
        private boolean writeScheduled;
        private boolean proofsLost; // only the writer uses it
        State(Path directory, byte[] identity, boolean closeObserved) {
            this.directory = directory; this.identity = identity; this.closeObserved = closeObserved;
            Arrays.setAll(locks, ignored -> new ReentrantLock());
        }
        /** No file access. A region with unwritten proofs is never dropped: a second object would not know where its file ends. */
        synchronized Region region(long key) {
            String name = regionName(key);
            Region region = regions.get(name);
            if (region == null) {
                region = new Region(directory.resolve(name), identity);
                for (var eldest = regions.values().iterator(); regions.size() >= MAX_REGIONS && eldest.hasNext();)
                    if (!eldest.next().hasUnwritten()) eldest.remove();
                regions.put(name, region);
            }
            return region;
        }
        /** Only after the native save succeeded. The file follows later, so a proof on disk never precedes its image. */
        synchronized void publish(Proof proof) { region(proof.key).add(proof); }
        /** Follows publish(), without a lock held. */
        void requestWrite() {
            if (!closeObserved) { finishWriting(); return; }
            synchronized (this) {
                if (writeScheduled) return;
                writeScheduled = true;
            }
            WRITER.schedule(this::writeJournals, GATHER_MILLIS, TimeUnit.MILLISECONDS);
        }
        /** Returns once the files are closed; false if any proof published before is not in them. */
        boolean finishWriting() {
            try { return CompletableFuture.supplyAsync(this::writeJournals, WRITER).join(); }
            catch (RuntimeException failure) { warn(failure); return false; }
        }
        synchronized void giveUpUnwritten() { regions.values().forEach(Region::giveUpUnwritten); }
        /** What could not be written is tried again by the next call. */
        private boolean writeJournals() {
            List<Region> changed;
            synchronized (this) {
                writeScheduled = false;
                changed = regions.values().stream().filter(Region::hasUnwritten).toList();
            }
            List<Region> failed = changed.stream().filter(region -> !write(region)).toList();
            if (failed.size() > MAX_FAILED_REGIONS) proofsLost = true;
            if (proofsLost) failed.forEach(Region::giveUpUnwritten);
            return !proofsLost && failed.isEmpty();
        }
        private boolean write(Region region) {
            List<Proof> added = List.of();
            boolean written = false;
            try {
                region.load();
                added = region.unwritten();
                region.append(added);
                written = true;
                removeLossyProofs();
                // Without unwritten proofs the region may be dropped and read again meanwhile. A failure leaves the longer file in use.
                if (!added.isEmpty()) region.compact();
            } catch (Throwable failure) { // the executor would hide it
                warn(failure);
            } finally {
                if (written) region.settle(added);
            }
            return written;
        }
        private void removeLossyProofs() {
            if (lossyProofsHandled) return;
            lossyProofsHandled = true;
            Path root = directory.getParent();
            if (root != null && root.endsWith(DIRECTORY)) VoxyObsoleteCoverage.removeInBackground(root.resolveSibling(LOSSY_DIRECTORY));
        }
        void warn(Throwable failure) {
            if (!warned) { warned = true; VSSLogger.warn("VSS real coverage persistence unavailable: " + failure.getClass().getSimpleName()); }
        }
    }

    private record Proof(long key, int length, byte[] hash, BitSet mask) {
        boolean same(Proof other) {
            return other != null && other.length == length && Arrays.equals(other.hash, hash) && other.mask.equals(mask);
        }
    }

    /** Small region journals: at most 64 native nodes; read before a native load or the first write. */
    private static final class Region {
        final Path path; final byte[] identity;
        /** The newest proof of each section, and those of them that the file does not hold yet. */
        final Map<Long, Proof> proofs = new HashMap<>(), unwritten = new HashMap<>();
        private boolean loaded;
        private long validLength; private int records; // after loading only the writer uses them
        Region(Path path, byte[] identity) { this.path = path; this.identity = identity; }

        /** Reads the file unless that was done before. Threads may read it at the same time; the first result stays. */
        void load() throws IOException {
            synchronized (this) { if (loaded) return; }
            Map<Long, Proof> stored = new HashMap<>();
            long length = 0; int count = 0;
            try (DataInputStream input = new DataInputStream(new BufferedInputStream(Files.newInputStream(path)))) {
                boolean usable = input.readLong() == MAGIC && Arrays.equals(input.readNBytes(32), identity);
                if (usable) length = 40; else reportDamage(path);
                while (usable) {
                    int size;
                    try { size = input.readInt(); } catch (EOFException end) { break; }
                    if (size <= 0 || size > MAX_RECORD) break;
                    byte[] payload = input.readNBytes(size);
                    if (payload.length != size) break;
                    int checksum;
                    try { checksum = input.readInt(); } catch (EOFException end) { break; }
                    if (crc(payload) != checksum) break;
                    Proof proof;
                    try { proof = decode(payload); } catch (IOException invalid) { break; }
                    stored.put(proof.key, proof); count++; length += size + 8L;
                }
            } catch (NoSuchFileException | EOFException unusable) { } // nothing saved yet, or an incomplete header
            // Without a usable header the next write starts the file again.
            synchronized (this) {
                if (loaded) return;
                for (Proof proof : stored.values()) {
                    Proof newer = proofs.putIfAbsent(proof.key, proof);
                    if (proof.same(newer)) unwritten.remove(proof.key);
                }
                validLength = length; records = count; loaded = true;
            }
        }
        synchronized Proof get(long key) { return proofs.get(key); }
        synchronized boolean hasUnwritten() { return !unwritten.isEmpty(); }
        synchronized List<Proof> unwritten() { return List.copyOf(unwritten.values()); }
        synchronized void add(Proof proof) {
            if (proof.same(proofs.get(proof.key))) return;
            proofs.put(proof.key, proof); unwritten.put(proof.key, proof);
        }
        synchronized void settle(List<Proof> written) {
            for (Proof proof : written) if (unwritten.get(proof.key) == proof) unwritten.remove(proof.key);
        }
        /** As if the images of these proofs had none. */
        synchronized void giveUpUnwritten() { proofs.keySet().removeAll(unwritten.keySet()); unwritten.clear(); }
        /** One write for all records. The next one starts at validLength again if this one fails halfway. */
        void append(List<Proof> added) throws IOException {
            if (added.isEmpty()) return;
            byte[] content = encode(validLength == 0, added);
            try (FileChannel channel = open()) {
                channel.truncate(validLength); channel.position(validLength);
                write(channel, ByteBuffer.wrap(content));
            }
            validLength += content.length; records += added.size();
        }
        private FileChannel open() throws IOException {
            try { return FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE); }
            catch (NoSuchFileException noFolder) {
                Files.createDirectories(path.getParent());
                return FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            }
        }
        private byte[] encode(boolean header, List<Proof> proofs) throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream output = new DataOutputStream(bytes)) {
                if (header) { output.writeLong(MAGIC); output.write(identity); }
                for (Proof proof : proofs) {
                    byte[] payload = encode(proof);
                    output.writeInt(payload.length); output.write(payload); output.writeInt(crc(payload));
                }
            }
            return bytes.toByteArray();
        }
        void compact() throws IOException {
            List<Proof> newest;
            synchronized (this) { newest = List.copyOf(proofs.values()); }
            if (records <= 128 || records <= newest.size() * 3) return;
            Path temporary = path.resolveSibling(path.getFileName() + ".tmp");
            byte[] content = encode(true, newest);
            try (FileChannel channel = FileChannel.open(temporary, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                write(channel, ByteBuffer.wrap(content));
                channel.force(false);
            }
            try { Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException unsupported) { Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING); }
            validLength = content.length; records = newest.size();
        }
        private static void write(FileChannel channel, ByteBuffer data) throws IOException { while (data.hasRemaining()) channel.write(data); }
        private static byte[] encode(Proof proof) throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (DataOutputStream output = new DataOutputStream(bytes)) {
                output.writeLong(proof.key); output.writeInt(proof.length); output.write(proof.hash);
                byte[] dense = proof.mask.toByteArray();
                boolean sparse = proof.mask.cardinality() * 2 < dense.length;
                output.writeBoolean(sparse);
                if (sparse) {
                    output.writeInt(proof.mask.cardinality());
                    for (int bit = proof.mask.nextSetBit(0); bit >= 0; bit = proof.mask.nextSetBit(bit + 1)) output.writeShort(bit);
                } else { output.writeInt(dense.length); output.write(dense); }
            }
            return bytes.toByteArray();
        }
        private static Proof decode(byte[] data) throws IOException {
            try (DataInputStream input = new DataInputStream(new ByteArrayInputStream(data))) {
                long key = input.readLong(); int length = input.readInt(); byte[] hash = input.readNBytes(32);
                int lod = (int) (key >>> 60);
                if (lod > 4 || length < 16 || length > 1_048_576 || hash.length != 32) throw new IOException("Invalid coverage record");
                int bits = 1 << (3 * (lod + 1));
                boolean sparse = input.readBoolean(); int count = input.readInt();
                if (count < 0 || count > (sparse ? bits : (bits + 7) / 8)) throw new IOException("Invalid mask size");
                BitSet mask;
                if (sparse) {
                    mask = new BitSet();
                    for (int i = 0; i < count; i++) { int bit = input.readUnsignedShort(); if (bit >= bits) throw new IOException("Invalid coverage bit"); mask.set(bit); }
                } else {
                    byte[] bytes = input.readNBytes(count);
                    if (bytes.length != count) throw new EOFException();
                    mask = BitSet.valueOf(bytes);
                }
                if (mask.length() > bits || input.available() != 0) throw new IOException("Invalid coverage payload");
                return new Proof(key, length, hash, mask);
            }
        }
        private static int crc(byte[] bytes) { CRC32 crc = new CRC32(); crc.update(bytes); return (int) crc.getValue(); }
    }
}
