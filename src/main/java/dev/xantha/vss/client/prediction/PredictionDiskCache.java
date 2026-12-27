package dev.xantha.vss.client.prediction;

import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSClientConfig;
import java.util.Map;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

/** Compressed generation results. Deferred snapshots are bounded and encoded on the serial IO worker. */
final class PredictionDiskCache implements AutoCloseable {
    private static final int MAGIC = 0x56535044, SCHEMA = 6;
    private static final int MAX_COLUMNS = 66 * 66, MAX_BLOCKS = 262_144;
    private static final ThreadPoolExecutor COMMITS = new ThreadPoolExecutor(1, 1, 0L,
            TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(), task -> {
        Thread thread = new Thread(task, "vss-prediction-disk");
        thread.setDaemon(true);
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        return thread;
    });
    // Header reads must not queue behind encoding, commits or invalidations.
    // Each cache submits only one bounded batch at a time to this shared lane.
    private static final ExecutorService PROBES = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "vss-prediction-cache-probe");
        thread.setDaemon(true);
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        return thread;
    });
    private static final ScheduledExecutorService COMPACTIONS = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "vss-prediction-compaction");
        thread.setDaemon(true);
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        return thread;
    });
    private static final ConcurrentMap<Path, Shared> ROOTS = new ConcurrentHashMap<>();
    private static final class Shared {
        volatile PredictionDiskCache owner;
        PredictionRegionStorage regions;
        PredictionVoxelStorage voxels;
        final Set<Key> migrations = new HashSet<>();
        boolean maintenanceQueued;
        long maintenanceRetryAt;
        final Map<Key, Entry> active = new HashMap<>();
        final Map<Key, Long> invalidations = new HashMap<>();
        // Surface settings are namespaces, not dependencies. One source coordinate
        // invalidates every persisted settings identity without expanding 256 keys.
        final Map<Long, Long> surfaceInvalidations = new HashMap<>();
        long revision;
        boolean deleting;
        PredictionDeletionJournal deletions;
        // False while the journal of an earlier process could not be read: any record may be out of date.
        boolean deletionsKnown;
    }
    private static final class Entry { volatile boolean valid = true; int users; long hintRevision; }
    record Key(int kind, int x, int z, int detail) {
        @Override public int hashCode() { return PredictionKeyHash.hash(x,z,detail) ^ it.unimi.dsi.fastutil.HashCommon.mix(kind); }
        static Key terrain(int x, int z, int lod) { return new Key(0, x, z, lod); }
        static Key surface(int x, int z, int settings) { return new Key(1, x, z, settings); }
        static Key voxels(int x, int z, int lod) { return new Key(4, x, z, lod); }
    }
    // A journal key for the surfaces of one source column in every settings namespace.
    private static final int SURFACE_COLUMN = -1;
    // Schema 3 includes surface features from their actual decoration stages.
    // Old empty/vegetation-only surface entries must regenerate; terrain stays reusable.
    private int schema(Key key) { return key.kind == 4 ? PredictionVoxelCache.VERSION
            : (key.kind == 0 || key.kind == 3) ? SCHEMA : templateIdentity == null ? 5 : 7; }
    final class Lease implements AutoCloseable {
        final Key key;
        final Entry entry;
        final boolean readable;
        private volatile boolean released;
        Lease(Key key, Entry entry, boolean readable) { this.key = key; this.entry = entry; this.readable = readable; }
        boolean valid() { return !released && entry.valid && !closed && shared.owner == PredictionDiskCache.this; }
        @Override public void close() {
            synchronized (shared) {
                if (released) return;
                released = true;
                if (--entry.users == 0) shared.active.remove(key, entry);
            }
        }
    }
    private final Path root;
    private final long fingerprint;
    private final PredictionCacheMappings mappings;
    private final PredictionBlockMappings blockMappings;
    private final byte[] templateIdentity;
    private final Shared shared;
    private volatile boolean closed;
    private volatile boolean finishing;
    private final CompletableFuture<Void> finished = new CompletableFuture<>();
    private volatile long lastDemandNanos = System.nanoTime();
    private final LongAdder terrainRepairs = new LongAdder();
    static final long MAINTENANCE_IDLE_NANOS = TimeUnit.SECONDS.toNanos(15);
    private final LongAdder hits = new LongAdder(), misses = new LongAdder(), writes = new LongAdder(), errors = new LongAdder();
    // P2-12: one counter could not tell "no file yet" (normal on first visit)
    // from "file present but rejected" (a fingerprint or format bug). These
    // split the same misses so a low hit rate can be explained rather than
    // guessed at.
    private final LongAdder voxelSettingsMiss = new LongAdder(), voxelIdentityMiss = new LongAdder();
    private final LongAdder voxelRequests = new LongAdder(), voxelCommits = new LongAdder(),
            voxelFailures = new LongAdder(), voxelHits = new LongAdder(), sqliteFailures = new LongAdder(),
            voxelBytesRead = new LongAdder(), voxelBytesWritten = new LongAdder(), voxelRejected = new LongAdder();
    private final java.util.concurrent.atomic.AtomicBoolean warnedStorage = new java.util.concurrent.atomic.AtomicBoolean();

    Map<String, Object> voxelStorageStats() {
        return Map.of("backend", shared.voxels.canWrite() ? "sqlite" : shared.voxels.regionOnly() ? "isolated-region" : "region",
                "requests", voxelRequests.sum(), "commits", voxelCommits.sum(), "writeErrors", voxelFailures.sum(),
                "sqliteWriteErrors", sqliteFailures.sum(), "readHits", voxelHits.sum(), "decodeRejected", Map.of("settings", voxelSettingsMiss.sum(), "identity", voxelIdentityMiss.sum(), "invalid", voxelRejected.sum()),
                "payloadBytesRead", voxelBytesRead.sum(), "payloadBytesWritten", voxelBytesWritten.sum(), "cacheErrors", errors.sum());
    }

    private final LongAdder missAbsent = new LongAdder(), missStale = new LongAdder(),
            missCorrupt = new LongAdder(), missIdentity = new LongAdder(), missRaced = new LongAdder();
    private final Map<String, BlockState> decodedStates = new LinkedHashMap<>(64, .75F, true);
    private final Map<BlockState, String> encodedStates = new LinkedHashMap<>(64, .75F, true);
    private final LongAdder stateDecodes = new LongAdder();
    static final int MAX_PENDING_TERRAIN_WRITES = 64;
    static final long MAX_PENDING_TERRAIN_BYTES = 32L * 1024 * 1024;
    private static final java.util.concurrent.atomic.AtomicInteger TERRAIN_PENDING = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicLong TERRAIN_PENDING_BYTES = new java.util.concurrent.atomic.AtomicLong();
    private final LongAdder terrainWriteDeferrals = new LongAdder();
    private static final Object WRITE_BUDGET = new Object();
    private final Object pendingLock = new Object();
    private final Map<Key, PendingWrite> pendingWrites = new HashMap<>();
    private PendingWrite activeWrite;
    private final Map<Key, Integer> terrainWriteColumns = new LinkedHashMap<>(256, .75F, true);
    private record VoxelIdentity(int settings, String content) { }
    private final Map<Key, VoxelIdentity> voxelWriteIdentities = new LinkedHashMap<>(256, .75F, true);
    private static final class VoxelWrite {
        final VoxelIdentity identity;
        final java.lang.ref.WeakReference<PredictionVoxelData> payload;
        final java.lang.ref.WeakReference<PredictionTileManager.PredictionTile> tile;
        volatile byte[] savedContent;
        final CompletableFuture<Boolean> result;
        VoxelWrite(VoxelIdentity identity, byte[] content, PredictionTileManager.PredictionTile tile, CompletableFuture<Boolean> result) {
            this.identity=identity; this.savedContent=content;
            this.tile=new java.lang.ref.WeakReference<>(tile);
            this.payload=new java.lang.ref.WeakReference<>(tile==null?null:tile.data()); this.result=result;
        }
        byte[] content() {
            var value=payload.get(); return value != null && value.cacheContentIdentity != null
                    ? value.cacheContentIdentity : savedContent;
        }
    }
    private final Map<Key,VoxelWrite> voxelWrites = new LinkedHashMap<>(256,.75F,true);
    private final LongAdder unchangedVoxelWrites = new LongAdder();

    private void rememberVoxelIdentity(Key key, int settings, byte[] identity) {
        var next = new VoxelIdentity(settings,java.util.HexFormat.of().formatHex(identity));
        if (!next.equals(voxelWriteIdentities.put(key,next))) terrainWriteColumns.remove(key);
        while (voxelWriteIdentities.size() > 32768)
            voxelWriteIdentities.remove(voxelWriteIdentities.keySet().iterator().next());
    }
    private final LongAdder coalescedWrites = new LongAdder(), deferredEncodes = new LongAdder(), deferredEncodeNanos = new LongAdder();
    private final class PendingWrite {
        final Lease lease;
        final int version;
        final Encoder encoder;
        final long bytes;
        int quality;
        VoxelIdentity namespace;
        final CompletableFuture<Boolean> result = new CompletableFuture<>();
        PendingWrite(Lease lease, int version, Encoder encoder, long bytes) {
            this.lease = lease; this.version = version; this.encoder = encoder; this.bytes = bytes;
        }
    }
    private final java.util.concurrent.atomic.AtomicBoolean loggedError = new java.util.concurrent.atomic.AtomicBoolean();
    private final Map<Key, Integer> terrainHints = new LinkedHashMap<>(256, .75F, true);
    private final ArrayDeque<Key> probeQueue = new ArrayDeque<>();
    private final Map<Key, Long> pendingProbes = new HashMap<>();
    private boolean probing;
    private volatile long readyProbeRevision;
    private CompletableFuture<Void> probesFinished = CompletableFuture.completedFuture(null);
    private record TerrainProbe(Lease lease, long revision) { }

    /** Header-only batch lookup; hints never replace the validated read or its lease. */
    void probeTerrain(Collection<Key> candidates) {
        synchronized (shared) {
            if (closed || shared.owner != this) return;
            int count = 0;
            for (Key key : candidates) {
                if (key.kind == 0 && !terrainHints.containsKey(key) && pendingProbes.size() < 32768
                        && pendingProbes.putIfAbsent(key, System.nanoTime()) == null) probeQueue.add(key);
                if (++count >= 32768) break;
            }
            if (!probeQueue.isEmpty() && probesFinished.isDone()) probesFinished = new CompletableFuture<>();
            probeNextBatch();
        }
    }

    private void probeNextBatch() {
        List<TerrainProbe> batch = new ArrayList<>();
        synchronized (shared) {
            if (closed || shared.owner != this) {
                probeQueue.clear(); pendingProbes.clear(); probesFinished.complete(null);
                return;
            }
            if (probing) return;
            while (!probeQueue.isEmpty()) {
                Key key = probeQueue.removeFirst();
                if (key.kind != 0 || terrainHints.containsKey(key) || shared.invalidations.containsKey(key)) {
                    pendingProbes.remove(key); continue;
                }
                Lease lease = lease(key);
                batch.add(new TerrainProbe(lease, lease.entry.hintRevision));
                if (batch.size() == PredictionVoxelStorage.HEADER_BATCH_SIZE) break;
            }
            if (batch.isEmpty()) { probesFinished.complete(null); return; }
            probing = true;
        }
        PROBES.execute(() -> {
            boolean found = false;
            try {
                byte[][] voxelHeaders;
                try {
                    voxelHeaders = shared.voxels.headers(batch.stream().map(probe -> probe.lease.key).toList());
                } catch (IOException | RuntimeException failure) {
                    error(failure);
                    voxelHeaders = null;
                }
                var legacyKeys = new ArrayList<Key>();
                int[] axes = new int[batch.size()];
                for (int i = 0; i < batch.size(); i++) {
                    var lease = batch.get(i).lease;
                    if (!lease.valid() || !lease.readable) continue;
                    byte[] header = voxelHeaders == null ? null : voxelHeaders[i];
                    axes[i] = voxelHeaderAxis(lease.key, header);
                    if (axes[i] < VssLodLayout.TILE_QUADS) {
                        // A database record shadows its old voxel copy. Legacy terrain
                        // may still have a higher sampling axis than a saved preview.
                        if (header == null) legacyKeys.add(Key.voxels(lease.key.x, lease.key.z, lease.key.detail));
                        legacyKeys.add(lease.key);
                    }
                }
                var legacyHeaders = shared.regions.headers(legacyKeys);
                for (int i = 0; i < batch.size(); i++) {
                    var probe = batch.get(i);
                    var lease = probe.lease;
                    if (!lease.valid() || !lease.readable) continue;
                    int axis = axes[i];
                    if (axis < VssLodLayout.TILE_QUADS) {
                        axis = Math.max(axis, voxelHeaderAxis(lease.key,
                                legacyHeaders.get(Key.voxels(lease.key.x, lease.key.z, lease.key.detail))));
                        axis = Math.max(axis, terrainHeaderAxis(lease.key, legacyHeaders.get(lease.key)));
                    }
                    synchronized (shared) {
                        // A commit may have replaced the header while this reader was in flight.
                        if (lease.valid() && lease.entry.hintRevision == probe.revision && !terrainHints.containsKey(lease.key)) {
                            rememberTerrain(lease.key, axis);
                            found |= axis > 0;
                        }
                    }
                }
            } finally {
                synchronized (shared) {
                    for (var probe : batch) { probe.lease.close(); pendingProbes.remove(probe.lease.key); }
                    if (found) readyProbeRevision++;
                    probing = false;
                    // Yield between caches, without waiting for a planner tick.
                    probeNextBatch();
                }
            }
        });
    }

    long readyProbeRevision() { return readyProbeRevision; }

    private int terrainHeaderAxis(Key key, byte[] header) {
        try {
            if (header != null) try (var input = new DataInputStream(new ByteArrayInputStream(header))) {
                int magic = input.readInt(), version = input.readInt();
                if (magic == MAGIC && version >= 1 && version <= SCHEMA && input.readLong() == fingerprint
                        && input.readInt() == 0 && input.readInt() == key.x
                        && input.readInt() == key.z && input.readInt() == key.detail) {
                    int count = input.readInt(), axis = (int) Math.sqrt(count) - 2;
                    if (axis > 0 && axis <= 64 && (axis & (axis - 1)) == 0 && (axis + 2) * (axis + 2) == count)
                        return axis;
                }
            }
        } catch (IOException | RuntimeException ignored) { }
        return 0;
    }

    boolean terrainProbePending(Key key) {
        synchronized (shared) { return !closed && shared.owner == this && pendingProbes.containsKey(key); }
    }

    boolean terrainProbesPending() {
        synchronized (shared) { return !pendingProbes.isEmpty(); }
    }

    boolean terrainKnownMissing(Key key) {
        synchronized (shared) {
            return !closed && shared.owner == this && terrainHints.getOrDefault(key, -1) == 0;
        }
    }

    /** An optional cache lookup cannot indefinitely hold back the first terrain. */
    boolean terrainProbePending(Key key, long maximumWaitNanos) {
        synchronized (shared) {
            Long started = pendingProbes.get(key);
            return !closed && shared.owner == this && started != null
                    && System.nanoTime() - started < maximumWaitNanos;
        }
    }

    /** Discard only probes that have not started. In-flight leases and reusable hints stay valid. */
    void resetTerrainProbes() {
        synchronized (shared) {
            for (Key key : probeQueue) pendingProbes.remove(key);
            probeQueue.clear();
        }
    }

    private int voxelHeaderAxis(Key terrain, byte[] header) {
        Key key = Key.voxels(terrain.x,terrain.z,terrain.detail);
        synchronized (shared) { if (shared.invalidations.containsKey(key)) return 0; }
        try {
            if (header != null) try (var input = new DataInputStream(new ByteArrayInputStream(header))) {
                int magic=input.readInt(), version=input.readInt();
                if (magic == MAGIC && (PredictionVoxelCache.templateVersion(version) || version == PredictionVoxelCache.VERSION || version == 11 || version == 10)
                        && input.readLong() == fingerprint && input.readInt() == 4
                        && input.readInt() == key.x && input.readInt() == key.z && input.readInt() == key.detail) {
                    int axis = input.readInt();
                    if (axis > 0 && axis <= 64 && (axis & (axis-1)) == 0) return axis;
                }
            }
        } catch (IOException | RuntimeException ignored) { }
        return 0;
    }

    PredictionVoxelCache.Data readVoxels(Lease lease, PredictionTileManager.PredictionTileKey key,
                                        int settings, byte[] identity) {
        return readVoxels(lease,key,settings,identity,false);
    }

    PredictionVoxelCache.Data readVoxels(Lease lease, PredictionTileManager.PredictionTileKey key,
                                        int settings, byte[] identity, boolean templatesOnly) {
        VoxelWrite observed;
        synchronized(shared){observed=voxelWrites.get(lease.key);}
        // Track the actual stored quality and digest, not a terrain-only view requested
        // by a reader. Otherwise a later checkpoint can overwrite the complete record.
        var data = read(lease, (input, version) -> PredictionVoxelCache.read(input,key,settings,identity,templateIdentity,this,version));
        synchronized (shared) {
            if(!lease.valid())return null;
            if (data != null) {
                voxelHits.increment();
                rememberVoxelIdentity(lease.key,settings,identity);
                rememberWriteColumns(lease.key,PredictionVoxelCache.quality(data));
                var namespace=new VoxelIdentity(settings,java.util.HexFormat.of().formatHex(identity));
                voxelWrites.putIfAbsent(lease.key,new VoxelWrite(namespace,data.cacheIdentity(),null,CompletableFuture.completedFuture(true)));
                while(voxelWrites.size()>32768)voxelWrites.remove(voxelWrites.keySet().iterator().next());
            } else if(observed!=null && observed.result.isDone()) {
                voxelWrites.remove(lease.key,observed);
            }
        }
        return data == null ? null : data.forMode(templatesOnly);
    }

    CompletableFuture<Boolean> writeVoxelsLater(Lease lease, PredictionTileManager.PredictionTile tile,
                                                int settings, byte[] identity) {
        return writeVoxelsLater(lease,tile,settings,identity,()->true);
    }
    CompletableFuture<Boolean> writeVoxelsLater(Lease lease, PredictionTileManager.PredictionTile tile,
                                                int settings, byte[] identity, java.util.function.BooleanSupplier current) {
        voxelRequests.increment();
        var voxels = tile.data().voxyTile;
        if (voxels.features().size() > PredictionVoxelCache.MAX_FEATURES) return CompletableFuture.completedFuture(false);
        long bytes = tile.retainedHeapBytes();
        byte[] content=tile.data().cacheContentIdentity;
        var namespace=new VoxelIdentity(settings,java.util.HexFormat.of().formatHex(identity));
        final byte[] digest=content;
        synchronized (pendingLock) {
            synchronized (shared) {
                if(!lease.valid() || finishing || !current.getAsBoolean()) return CompletableFuture.completedFuture(false);
                var previous=voxelWrites.get(lease.key);
                if(previous!=null && previous.identity.equals(namespace) && (previous.payload.get() == tile.data() || PredictionVoxelCache.sameContent(previous.tile.get(),tile) || digest != null && Arrays.equals(previous.content(),digest))) {
                    unchangedVoxelWrites.increment(); return previous.result;
                }
                rememberVoxelIdentity(lease.key,settings,identity);
            }
            int quality = PredictionVoxelCache.quality(tile);
            int stride = PredictionSurfaceRefinement.QUALITY_STRIDE * 2;
            int gridColumns = (tile.cellAxis() + 2) * (tile.cellAxis() + 2);
            int checkpointAdvance = (quality % stride) / 2 < gridColumns
                    ? PredictionSurfaceRefinement.checkpointColumns(gridColumns) * 2 : 0;
            var result = defer(lease, bytes, quality, stride, checkpointAdvance, () -> {
                var snapshot = PredictionVoxelCache.Data.snapshot(tile);
                return new PendingWrite(retain(lease),snapshot.completedTemplates() ? PredictionVoxelCache.TEMPLATE_VERSION : PredictionVoxelCache.VERSION,
                        output -> PredictionVoxelCache.writeAndDigest(output,snapshot,settings,identity,templateIdentity,this,tile.data()),bytes);
            });
            var stamp=new VoxelWrite(namespace,digest,tile,result);
            synchronized(shared) {
                if(lease.valid()) {
                    voxelWrites.put(lease.key,stamp);
                    while(voxelWrites.size()>32768)voxelWrites.remove(voxelWrites.keySet().iterator().next());
                }
            }
            result.thenAccept(written->{
                if(written)stamp.savedContent=tile.data().cacheContentIdentity;
                else synchronized(shared){voxelWrites.remove(lease.key,stamp);}
            });
            return result;
        }
    }

    int cachedTerrainAxis(Key key) {
        synchronized (shared) {
            return closed || shared.owner != this || shared.invalidations.containsKey(key)
                    ? 0 : terrainHints.getOrDefault(key, 0);
        }
    }

    void forgetTerrain(Key key) { synchronized (shared) { rememberTerrain(key, 0); } }

    private void rememberTerrain(Key key, int axis) {
        if (closed || shared.owner != this) return;
        terrainHints.put(key, axis);
        while (terrainHints.size() > 32768) terrainHints.remove(terrainHints.keySet().iterator().next());
    }

    PredictionDiskCache(Path root, long fingerprint) {
        this(root, fingerprint, null);
    }

    PredictionDiskCache(Path root, long fingerprint, PredictionCacheMappings mappings) {
        this(root, fingerprint, mappings, null);
    }

    PredictionDiskCache(Path root, long fingerprint, PredictionCacheMappings mappings, String catalog) {
        this.root = root.toAbsolutePath().normalize();
        this.fingerprint = fingerprint;
        this.mappings = mappings;
        this.blockMappings = mappings == null ? PredictionBlockMappings.capture() : mappings.blocks;
        this.templateIdentity = catalog == null ? null : java.util.HexFormat.of().parseHex(catalog);
        if (templateIdentity != null && templateIdentity.length != 32)
            throw new IllegalArgumentException("Invalid surface template identity");
        shared = ROOTS.computeIfAbsent(this.root, ignored -> new Shared());
        // Opening a world happens on the profile worker. Let the prior session's
        // accepted writes finish before transferring ownership of this directory.
        var previous = shared.owner;
        if (previous != null && previous.finishing) previous.finished.join();
        synchronized (shared) {
            if (shared.voxels == null) shared.voxels = new PredictionVoxelStorage(this.root);
            else shared.voxels.reopen();
            if (shared.regions == null) shared.regions = new PredictionRegionStorage(this.root, shared.voxels.regionOnly());
            if (shared.deletions == null) shared.deletions = new PredictionDeletionJournal(this.root);
            readDeletions();
            shared.active.values().forEach(entry -> entry.valid = false);
            shared.active.clear();
            maintenanceAtOpen = shared.regions.compactionStats();
            shared.owner = this;
        }
        // Inspect existing regions after the initial world load, without adding to login latency.
        COMPACTIONS.schedule(() -> {
            if (!maintenanceCurrent()) return;
            try { shared.regions.discoverMaintenance(this::maintenanceCurrent, this::error); }
            catch (IOException | RuntimeException failure) { error(failure); }
            scheduleMaintenance();
        }, 30, TimeUnit.SECONDS);
        // Try again what an earlier session or process could not delete.
        synchronized (shared) {
            deleteLater();
            if (!shared.deletionsKnown) readDeletionsLater(DELETION_READ_ATTEMPTS);
        }
    }

    private static final int DELETION_READ_ATTEMPTS = 30;
    private static final long DELETION_READ_RETRY_SECONDS = 1;

    /** Another program may hold the journal for a moment, just as a world opens. Without it no record can be used. */
    private void readDeletionsLater(int attempts) {
        COMPACTIONS.schedule(() -> {
            synchronized (shared) { if (closed || shared.owner != this || shared.deletionsKnown) return; }
            readDeletions();
            synchronized (shared) {
                if (closed || shared.owner != this) return;
                if (shared.deletionsKnown) deleteLater();
                else if (attempts > 1) readDeletionsLater(attempts - 1);
            }
        }, DELETION_READ_RETRY_SECONDS, TimeUnit.SECONDS);
    }

    private void readDeletions() {
        synchronized (shared) { if (shared.deletionsKnown) return; }
        List<Key> keys;
        try { keys = shared.deletions.load(); }
        catch (IOException failure) {
            error(failure);
            warnStorage("VSS prediction cache cannot tell which of its records are out of date; it stays unused until it can: " + failure);
            return;
        }
        synchronized (shared) {
            // Another thread may have read, and since then changed, the list.
            if (shared.deletionsKnown) return;
            for (Key key : keys) {
                if (key.kind == SURFACE_COLUMN) shared.surfaceInvalidations.putIfAbsent(surfaceColumn(key), ++shared.revision);
                else shared.invalidations.putIfAbsent(key, ++shared.revision);
            }
            shared.deletionsKnown = true;
        }
    }

    /**
     * Notes in the journal what is out of date and not deleted yet.
     * @param keep whether some of it could not be deleted
     * @return whether the next process will know
     */
    private boolean noteDeletions(boolean keep) {
        var keys = new ArrayList<Key>();
        synchronized (shared) {
            if (!shared.deletionsKnown) return false;
            keys.addAll(shared.invalidations.keySet());
            for (long column : shared.surfaceInvalidations.keySet())
                keys.add(new Key(SURFACE_COLUMN, (int) (column >> 32), (int) column, 0));
        }
        if (!Files.isDirectory(root)) return true; // Nothing was ever stored.
        try {
            shared.deletions.store(keys, keep);
            return true;
        } catch (IOException failure) {
            error(failure);
            return false;
        }
    }

    /** Called under the shared monitor. */
    private void deleteLater() {
        if (shared.deleting || shared.deletionsKnown && shared.invalidations.isEmpty() && shared.surfaceInvalidations.isEmpty()) return;
        shared.deleting = true;
        COMMITS.execute(this::drainInvalidations);
    }

    PredictionCacheMappings mappings() { return mappings; }

    Lease lease(Key key) {
        lastDemandNanos = System.nanoTime();
        synchronized (shared) {
            Entry entry = shared.active.computeIfAbsent(key, ignored -> new Entry());
            entry.users++;
            return new Lease(key, entry, !invalidated(key));
        }
    }

    private static long surfaceColumn(Key key) { return (long) key.x << 32 | key.z & 0xffffffffL; }
    /** Called under the shared monitor, including commit/read admission. */
    private boolean invalidated(Key key) {
        // Captured terrain (kind 3) is replaced, never invalidated.
        return !shared.deletionsKnown && key.kind != 3
                || shared.invalidations.containsKey(key)
                || key.kind == 1 && shared.surfaceInvalidations.containsKey(surfaceColumn(key));
    }

    boolean hasCapturedTerrain() { return Files.isDirectory(root.resolve("3-0")); }
    boolean hasCapturedRegion(Key key) { return Files.isRegularFile(shared.regions.path(key)); }

    PredictionCapturedTerrain.Node readCapturedNode(Lease lease) {
        return read(lease, (input, version) -> {
            var node = PredictionCapturedTerrain.Node.read(input, mappings, blockMappings);
            if ((lease.key.detail() == 0) != (node.columns != null)) throw new IOException("capture node level");
            return node;
        });
    }

    /** Captured nodes encoded for one commit. Closing it ends their leases, and with them a commit that has not begun. */
    final class CapturedRecords implements AutoCloseable {
        private final List<Lease> leases = new ArrayList<>();
        private final List<PredictionRegionStorage.Payload> mips = new ArrayList<>(), leaves = new ArrayList<>();
        boolean valid() { return leases.stream().allMatch(Lease::valid); }
        @Override public void close() { leases.forEach(Lease::close); }
    }

    /** Encodes on the calling worker. The caller closes the result after {@link #commitCaptured}. */
    CapturedRecords encodeCaptured(Map<Key, PredictionCapturedTerrain.Node> nodes) {
        var records = new CapturedRecords();
        try {
            for (var entry : nodes.entrySet()) {
                Lease lease = lease(entry.getKey());
                records.leases.add(lease);
                var bytes = new ByteArrayOutputStream();
                encode(lease, 6, output -> entry.getValue().write(output, mappings, blockMappings), bytes);
                (lease.key.detail == 0 ? records.leaves : records.mips)
                        .add(new PredictionRegionStorage.Payload(lease.key, bytes.toByteArray()));
            }
            return records;
        } catch (IOException | RuntimeException failure) {
            records.close();
            error(failure);
            throw new IllegalStateException("capture persistence failed", failure);
        }
    }

    /**
     * Blocks the calling worker until the commit thread has stored the records. The leaves go last: a column is complete
     * once its leaf is stored, and a commit that ends before that leaves at most mips, which the column's next put keeps.
     *
     * @return whether all records are stored
     */
    boolean commitCaptured(CapturedRecords records) {
        if (!records.valid() || Thread.currentThread().isInterrupted()) return false;
        var result = new CompletableFuture<Boolean>();
        COMMITS.execute(() -> {
            boolean committed = false;
            try {
                committed = shared.regions.writeAll(records.mips, records.leaves, () -> acceptsCaptured(records));
                if (committed) for (Lease lease : records.leases) committed(lease.key);
            } catch (IOException | RuntimeException failure) { error(failure); }
            finally { result.complete(committed); }
        });
        try { return result.get(); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        catch (ExecutionException failure) { error(failure); }
        return false;
    }

    private boolean acceptsCaptured(CapturedRecords records) {
        synchronized (shared) {
            // A closing manager cannot tell the stored tiles about new ground any more. Without its leaf the column
            // counts as new in the next session, which does.
            return !finishing && records.valid() && records.leases.stream().noneMatch(lease -> invalidated(lease.key));
        }
    }

    record TerrainData(ClientColumnSample[] samples, long colorFingerprint,
                       int[] surfaceTints, int[] foliageTints, int[] waterTints) {
        int cellAxis() { return (int) Math.sqrt(samples.length) - VssLodLayout.SAMPLE_MARGIN * 2; }
        boolean colorsMatch(long fingerprint) {
            return fingerprint != Long.MIN_VALUE && fingerprint == colorFingerprint
                    && surfaceTints != null && foliageTints != null && waterTints != null
                    && surfaceTints.length == samples.length && foliageTints.length == samples.length
                    && waterTints.length == samples.length;
        }
    }

    ClientColumnSample[] readTerrain(Lease lease, int count) {
        TerrainData data = readTerrainData(lease, count);
        return data == null ? null : data.samples();
    }

    TerrainData readTerrainData(Lease lease, int count) {
        TerrainData data = read(lease, (input, version) -> decodeTerrain(input, version, count));
        if (data != null && Arrays.stream(data.samples()).anyMatch(ClientColumnSample::cityGround)) {
            // Only contaminated terrain is rebuilt; captures and decoration
            // records stay intact. Do not let its old fine grid block repair.
            synchronized (shared) { terrainWriteColumns.remove(lease.key); }
            terrainRepairs.increment();
            return null;
        }
        if (data != null) synchronized (shared) {
            if (lease.valid()) {
                rememberWriteColumns(lease.key, PredictionSurfaceRefinement.quality(data.samples()));
                rememberTerrain(lease.key, (int)Math.sqrt(data.samples().length)-2);
            }
        }
        return data;
    }

    /**
     * Decode a terrain record that is the rest of the stream.
     * @param count expected number of samples, or 0 for any
     */
    TerrainData decodeTerrain(DataInputStream stream, int version, int count) throws IOException {
        var input = new PredictionRecordInput(stream, null);
        var data = decodeTerrain(input, version, count);
        if (!input.ended()) { missCorrupt.increment(); throw new IOException("trailing cache data"); }
        return data;
    }

    TerrainData decodeTerrain(PredictionRecordInput input, int version, int count) throws IOException {
        int size = bounded(input.readInt(), MAX_COLUMNS);
        if (count > 0 && size != count) throw new IOException("grid size changed");
        int paletteSize = bounded(input.readInt(), MAX_COLUMNS * 3);
        int[] palette = new int[paletteSize];
        for (int i = 0; i < paletteSize; i++) {
            palette[i] = blockMappings.id(input.readUTF());
        }
        int[] biomes = null;
        if (version >= 6) {
            if (mappings == null) throw new IOException("Biome mapping unavailable");
            int biomeCount = bounded(input.readInt(), MAX_COLUMNS);
            biomes = new int[biomeCount];
            for (int i = 0; i < biomeCount; i++) biomes[i] = mappings.biomeId(input.readUTF());
        }
        ClientColumnSample[] samples = new ClientColumnSample[size];
        int[] intervals = new int[0];
        for (int i = 0; i < size; i++) {
            int y = input.readInt(), fluidY = input.readInt(), biome = input.readInt();
            biome = biomes != null ? biomes[index(biome, biomes.length)]
                    : mappings == null ? biome : mappings.legacyBiome(biome);
            int top = palette[index(input.readInt(), palette.length)];
            int structure = input.readInt(), tree = input.readInt(), density = input.readInt(), height = input.readInt();
            int fluid = input.readInt(), flags = input.readInt(), ground = input.readInt();
            int under = palette[index(input.readInt(), palette.length)], deep = palette[index(input.readInt(), palette.length)];
            int bottom = input.readInt(), lowerTop = input.readInt(), lowerBottom = input.readInt(), floor = input.readInt();
            PredictionColumnVolume volume = null;
            if (version >= 3 && input.readBoolean()) {
                int runs = bounded(input.readInt(), PredictionColumnVolume.MAX_RUNS);
                int words = runs * 4;
                if (intervals.length < words) intervals = new int[words];
                for (int r = 0; r < words; r += 4) {
                    intervals[r] = input.readInt(); intervals[r + 1] = input.readInt();
                    intervals[r + 2] = palette[index(input.readInt(), palette.length)];
                    intervals[r + 3] = input.readUnsignedByte();
                }
                volume = words == 0 ? PredictionColumnVolume.empty() : new PredictionColumnVolume(intervals, words);
            }
            samples[i] = new ClientColumnSample(y, fluidY, biome, top, structure, tree, density, height, fluid, flags,
                    ground, under, deep, bottom, lowerTop, lowerBottom, floor, volume);
        }
        long colors = Long.MIN_VALUE;
        int[] surface = null, foliage = null, water = null;
        if (version >= 2) {
            colors = input.readLong();
            if (input.readBoolean()) {
                surface=new int[size];foliage=new int[size];water=new int[size];
                for(int i=0;i<size;i++) {surface[i]=input.readInt();foliage[i]=input.readInt();water[i]=input.readInt();}
            }
        }
        return new TerrainData(samples, colors, surface, foliage, water);
    }

    boolean writeTerrain(Lease lease, ClientColumnSample[] samples) {
        return writeTerrain(lease, new TerrainData(samples, Long.MIN_VALUE, null, null, null));
    }

    boolean writeTerrain(Lease lease, TerrainData terrain) {
        if (terrain.samples().length > MAX_COLUMNS
                || Arrays.stream(terrain.samples()).anyMatch(ClientColumnSample::cityGround)) return false;
        boolean volumes = java.util.Arrays.stream(terrain.samples()).anyMatch(sample -> sample.volume() != null);
        return write(lease, mappings != null ? 6 : volumes ? 3 : 2, terrainEncoder(terrain));
    }

    CompletableFuture<Boolean> writeTerrainLater(Lease lease, TerrainData terrain) {
        if (terrain.samples().length > MAX_COLUMNS
                || Arrays.stream(terrain.samples()).anyMatch(ClientColumnSample::cityGround))
            return CompletableFuture.completedFuture(false);
        long bytes = bytesOf(terrain);
        boolean colors = terrain.colorsMatch(terrain.colorFingerprint());
        int quality = PredictionSurfaceRefinement.quality(terrain.samples());
        int stride = PredictionSurfaceRefinement.QUALITY_STRIDE;
        int checkpointAdvance = quality % stride < terrain.samples().length
                ? PredictionSurfaceRefinement.checkpointColumns(terrain.samples().length) : 0;
        return defer(lease, bytes, quality, stride, checkpointAdvance, () -> {
            var snapshot = new TerrainData(terrain.samples().clone(), terrain.colorFingerprint(),
                    colors ? terrain.surfaceTints().clone() : null, colors ? terrain.foliageTints().clone() : null,
                    colors ? terrain.waterTints().clone() : null);
            boolean volumes = Arrays.stream(snapshot.samples()).anyMatch(sample -> sample.volume() != null);
            return new PendingWrite(retain(lease), mappings != null ? 6 : volumes ? 3 : 2, terrainEncoder(snapshot), bytes);
        });
    }

    private static long bytesOf(TerrainData terrain) {
        long bytes = 128L + terrain.samples().length * 112L;
        for (var sample : terrain.samples()) if (sample.volume() != null) bytes += sample.volume().bytes();
        if (terrain.colorsMatch(terrain.colorFingerprint())) bytes += 48L + terrain.samples().length * 12L;
        return bytes;
    }

    private Encoder terrainEncoder(TerrainData terrain) {
        return output -> encodeTerrain(output, terrain);
    }

    void encodeTerrain(DataOutputStream output, TerrainData terrain) throws IOException {
        ClientColumnSample[] samples = terrain.samples();
        boolean volumes = mappings != null || java.util.Arrays.stream(samples).anyMatch(sample -> sample.volume() != null);
        Map<Integer, Integer> palette = new LinkedHashMap<>();
        for (var sample : samples) for (int block : new int[]{sample.topBlockIndex(), sample.underBlockIndex(), sample.deepBlockIndex()}) {
            palette.computeIfAbsent(block, ignored -> palette.size());
        }
        for (var sample : samples) if (sample.volume() != null) {
            for (int i = 0; i < sample.volume().size(); i++)
                palette.computeIfAbsent(sample.volume().block(i), ignored -> palette.size());
        }
        output.writeInt(samples.length);
        output.writeInt(palette.size());
        for (int block : palette.keySet()) output.writeUTF(blockMappings.name(block));
        Map<Integer, Integer> biomes = new LinkedHashMap<>();
        if (mappings != null) {
            for (var sample : samples) biomes.computeIfAbsent(sample.biomeIndex(), ignored -> biomes.size());
            output.writeInt(biomes.size());
            for (int biome : biomes.keySet()) output.writeUTF(mappings.biomeName(biome));
        }
        for (var sample : samples) {
            output.writeInt(sample.surfaceY()); output.writeInt(sample.fluidY());
            output.writeInt(mappings == null ? sample.biomeIndex() : biomes.get(sample.biomeIndex()));
            output.writeInt(palette.get(sample.topBlockIndex())); output.writeInt(sample.structureIndex());
            output.writeInt(sample.treeKind()); output.writeInt(sample.treeDensity()); output.writeInt(sample.treeHeight());
            output.writeInt(sample.fluid()); output.writeInt(sample.flags()); output.writeInt(sample.groundFeatureKind());
            output.writeInt(palette.get(sample.underBlockIndex())); output.writeInt(palette.get(sample.deepBlockIndex()));
            output.writeInt(sample.surfaceBottom()); output.writeInt(sample.lowerTop()); output.writeInt(sample.lowerBottom()); output.writeInt(sample.spanFloor());
            var volume = sample.volume();
            if (volumes) output.writeBoolean(volume != null);
            if (volume != null) {
                output.writeInt(volume.size());
                for (int i = 0; i < volume.size(); i++) {
                    output.writeInt(volume.bottom(i)); output.writeInt(volume.top(i));
                    output.writeInt(palette.get(volume.block(i))); output.writeByte(volume.fluid(i));
                }
            }
        }
        output.writeLong(terrain.colorFingerprint());
        boolean colors=terrain.colorsMatch(terrain.colorFingerprint());
        output.writeBoolean(colors);
        if(colors)for(int i=0;i<samples.length;i++) {
            output.writeInt(terrain.surfaceTints()[i]);output.writeInt(terrain.foliageTints()[i]);output.writeInt(terrain.waterTints()[i]);
        }
    }

    Map<BlockPos, BlockState> readSurface(Lease lease) {
        SurfaceData data = readSurfaceData(lease);
        return data == null ? null : data.blocks();
    }

    record SurfaceData(Map<BlockPos, BlockState> blocks, boolean canonical, boolean weatherChecked) { }

    SurfaceData readSurfaceData(Lease lease) {
        return read(lease, (input, version) -> {
            int count = bounded(input.readInt(), MAX_BLOCKS);
            int paletteSize = bounded(input.readInt(), MAX_BLOCKS);
            BlockState[] palette = new BlockState[paletteSize];
            for (int i = 0; i < paletteSize; i++) palette[i] = decodeState(input.readUTF());
            Map<BlockPos, BlockState> blocks = new HashMap<>();
            for (int i = 0; i < count; i++) {
                BlockPos pos = new BlockPos(input.readInt(), input.readInt(), input.readInt());
                blocks.put(pos, palette[index(input.readInt(), palette.length)]);
            }
            return new SurfaceData(Map.copyOf(blocks), version >= 4 && version != 8, version >= 5 && version != 8);
        });
    }

    boolean writeSurface(Lease lease, Map<BlockPos, BlockState> blocks) {
        return writeSurface(lease, blocks, false);
    }

    boolean writeSurface(Lease lease, Map<BlockPos, BlockState> blocks, boolean canonical) {
        if (blocks.size() > MAX_BLOCKS) return false;
        return write(lease, canonical ? 5 : 3, surfaceEncoder(blocks));
    }

    CompletableFuture<Boolean> writeSurfaceLater(Lease lease, Map<BlockPos, BlockState> blocks, boolean canonical) {
        if (blocks.size() > MAX_BLOCKS) return CompletableFuture.completedFuture(false);
        long bytes = 128L + blocks.size() * 112L;
        return defer(lease, bytes, 0, 1, 0, () -> {
            Map<BlockPos, BlockState> snapshot = new LinkedHashMap<>();
            blocks.forEach((pos, state) -> snapshot.put(pos.immutable(), state));
            return new PendingWrite(retain(lease), canonical ? 5 : 3, surfaceEncoder(snapshot), bytes);
        });
    }

    private Lease retain(Lease lease) {
        synchronized (shared) {
            lease.entry.users++;
            return new Lease(lease.key, lease.entry, lease.readable);
        }
    }

    private CompletableFuture<Boolean> defer(Lease lease, long bytes, int columns,
                                             int stride, int checkpointAdvance,
                                             java.util.function.Supplier<PendingWrite> snapshot) {
        PendingWrite superseded = null;
        try {
            synchronized (pendingLock) {
                synchronized (shared) {
                    if (!lease.valid() || finishing || Thread.currentThread().isInterrupted())
                        return CompletableFuture.completedFuture(false);
                    int previousQuality = Math.max(terrainWriteColumns.getOrDefault(lease.key, 0),
                            Math.max(pendingQuality(pendingWrites.get(lease.key), lease), pendingQuality(activeWrite, lease)));
                    if (columns > 0 && columns < previousQuality) return CompletableFuture.completedFuture(false);
                    boolean decorationCompleted = lease.key.kind == 4 && (previousQuality & 1) == 0 && (columns & 1) == 1;
                    if (checkpointAdvance > 0 && previousQuality > 0 && columns / stride == previousQuality / stride
                            && columns - previousQuality < checkpointAdvance && !decorationCompleted)
                        return CompletableFuture.completedFuture(false);
                }
                PendingWrite previous = pendingWrites.get(lease.key);
                int count = previous == null ? 1 : 0;
                if (!reserveWrites(count, bytes)) {
                    terrainWriteDeferrals.increment();
                    return CompletableFuture.completedFuture(false);
                }
                PendingWrite write = null;
                boolean accepted = false;
                try {
                    // Samples, states and volumes are immutable; only their mutable containers need copying.
                    // This lock belongs to the writer queue, so snapshotting never holds the cache metadata lock.
                    write = snapshot.get();
                    synchronized (shared) {
                        if (!write.lease.valid()) return CompletableFuture.completedFuture(false);
                        write.quality = columns;
                        write.namespace = voxelWriteIdentities.get(lease.key);
                    }
                    pendingWrites.put(lease.key, write);
                    if (previous != null) {
                        previous.lease.close();
                        superseded = previous;
                        releaseWrites(0, previous.bytes);
                        coalescedWrites.increment();
                    } else {
                        Key key = lease.key;
                        COMMITS.execute(() -> drainWrite(key));
                    }
                    accepted = true;
                    return write.result;
                } finally {
                    if (!accepted) {
                        if (write != null) pendingWrites.remove(lease.key, write);
                        if (write != null) write.lease.close();
                        releaseWrites(count, bytes);
                    }
                }
            }
        } catch (RuntimeException failure) {
            error(failure);
            return CompletableFuture.completedFuture(false);
        } finally { if (superseded != null) superseded.result.complete(false); }
    }

    // Called with both queue and metadata locks held.
    private int pendingQuality(PendingWrite write, Lease lease) {
        return write != null && write.lease.key.equals(lease.key) && write.lease.entry == lease.entry
                && Objects.equals(write.namespace, voxelWriteIdentities.get(lease.key)) ? write.quality : 0;
    }

    private void rememberWriteColumns(Key key, int columns) {
        terrainWriteColumns.merge(key, columns, Math::max);
        while (terrainWriteColumns.size() > 32768)
            terrainWriteColumns.remove(terrainWriteColumns.keySet().iterator().next());
    }

    private static boolean reserveWrites(int count, long bytes) {
        synchronized (WRITE_BUDGET) {
            if (TERRAIN_PENDING.get() + count > MAX_PENDING_TERRAIN_WRITES
                    || TERRAIN_PENDING_BYTES.get() + bytes > MAX_PENDING_TERRAIN_BYTES) return false;
            TERRAIN_PENDING.addAndGet(count);
            TERRAIN_PENDING_BYTES.addAndGet(bytes);
            return true;
        }
    }

    private static void releaseWrites(int count, long bytes) {
        synchronized (WRITE_BUDGET) {
            TERRAIN_PENDING.addAndGet(-count);
            TERRAIN_PENDING_BYTES.addAndGet(-bytes);
        }
    }

    private void drainWrite(Key key) {
        PendingWrite write;
        synchronized (pendingLock) {
            write = pendingWrites.get(key);
            if (write == null) return;
            synchronized (shared) {
                // A new capture may replace an invalid queued write before its tombstone is drained.
                // Keep the latest snapshot and put it behind the already queued deletion.
                if (write.lease.valid() && shared.deleting && invalidated(key)) {
                    COMMITS.execute(() -> drainWrite(key));
                    return;
                }
            }
            pendingWrites.remove(key);
            activeWrite = write;
        }
        if (write == null) return;
        boolean committed = false;
        Path temporary = null;
        try (write.lease) {
            if (!write.lease.valid()) return;
            long started = System.nanoTime();
            deferredEncodes.increment();
            try {
                if (key.kind == 4) {
                    var bytes = new ByteArrayOutputStream();
                    encode(write.lease, write.version, write.encoder, bytes);
                    committed = commitVoxel(write.lease, bytes.toByteArray());
                    if (committed) {
                        voxelCommits.increment();
                        voxelBytesWritten.add(bytes.size());
                    }
                } else temporary = encodeTemporary(write.lease, write.version, write.encoder);
            }
            finally { deferredEncodeNanos.add(System.nanoTime() - started); }
            if (temporary != null) committed = commit(write.lease, temporary);
            if (committed && write.quality > 0) {
                synchronized (shared) {
                    if (write.lease.valid() && Objects.equals(write.namespace, voxelWriteIdentities.get(key)))
                        rememberWriteColumns(key, write.quality);
                }
            }
        } catch (IOException | RuntimeException failure) {
            if (key.kind == 4) {
                voxelFailures.increment();
                warnStorage("VSS prediction voxel write failed; some tiles may need regeneration");
            }
            error(failure);
        } finally {
            deleteTemporary(temporary);
            synchronized (pendingLock) {
                activeWrite = null;
            }
            releaseWrites(1, write.bytes);
            write.result.complete(committed);
        }
    }

    private Encoder surfaceEncoder(Map<BlockPos, BlockState> blocks) {
        return output -> {
            Map<BlockState, Integer> palette = new LinkedHashMap<>();
            blocks.values().forEach(state -> palette.computeIfAbsent(state, ignored -> palette.size()));
            output.writeInt(blocks.size()); output.writeInt(palette.size());
            for (var state : palette.keySet()) output.writeUTF(encodeState(state));
            for (var entry : blocks.entrySet()) {
                BlockPos p = entry.getKey();
                output.writeInt(p.getX()); output.writeInt(p.getY()); output.writeInt(p.getZ()); output.writeInt(palette.get(entry.getValue()));
            }
        };
    }

    BlockState decodeState(String json) {
        synchronized (decodedStates) {
            BlockState state = decodedStates.get(json);
            if (state != null) return state;
            state = BlockState.CODEC.parse(JsonOps.INSTANCE, JsonParser.parseString(json)).getOrThrow();
            stateDecodes.increment();
            if (decodedStates.size() >= 4096) decodedStates.remove(decodedStates.keySet().iterator().next());
            if (!closed) decodedStates.put(json, state);
            return state;
        }
    }

    String encodeState(BlockState state) {
        synchronized (encodedStates) {
            String json = encodedStates.get(state);
            if (json != null) return json;
            json = BlockState.CODEC.encodeStart(JsonOps.INSTANCE, state).getOrThrow().toString();
            if (encodedStates.size() >= 4096) encodedStates.remove(encodedStates.keySet().iterator().next());
            if (!closed) encodedStates.put(state, json);
            return json;
        }
    }

    long stateDecodes() { return stateDecodes.sum(); }

    private <T> T read(Lease lease, Decoder<T> decoder) {
        if (!lease.readable || !lease.valid()) { missStale.increment(); misses.increment(); return null; }
        // Buffer decompressed bytes too: DataInputStream.readInt otherwise
        // enters the inflater once per byte for every column field.
        try {
            var record = readRecord(lease.key);
            if (record == null) { missAbsent.increment(); misses.increment(); return null; }
            try (var input = new DataInputStream(new BufferedInputStream(
                    new InflaterInputStream(new ByteArrayInputStream(record.bytes())), 32 * 1024))) {
            if (input.readInt() != MAGIC) { missCorrupt.increment(); throw new IOException("cache magic mismatch"); }
            int version=input.readInt();
            boolean templateRecord = (lease.key.kind == 1 || lease.key.kind == 2) && templateIdentity != null;
            boolean validVersion = lease.key.kind == 4 ? PredictionVoxelCache.templateVersion(version) || version == PredictionVoxelCache.VERSION || version == 11 || version == 10
                    : templateRecord ? version == 7 || version == 8
                    : version == schema(lease.key) || lease.key.kind == 3 && version == 6 || version == 5 || version == 4 || version == 3
                    || lease.key.kind == 0 && (version == 1 || version == 2);
            if (!validVersion || input.readLong() != fingerprint
                    || input.readInt() != lease.key.kind || input.readInt() != lease.key.x || input.readInt() != lease.key.z
                    || input.readInt() != lease.key.detail) { missIdentity.increment(); throw new IOException("cache identity mismatch"); }
            if (templateRecord && !Arrays.equals(templateIdentity, input.readNBytes(32))) {
                missIdentity.increment();
                throw new IOException("cache template catalog mismatch");
            }
            T result;
            try { result = decoder.read(input, version); }
            catch (IOException | RuntimeException failure) {
                if (lease.key.kind == 4) {
                    if (failure instanceof PredictionVoxelCache.Incompatible incompatible) {
                        if (incompatible.settings) voxelSettingsMiss.increment(); else voxelIdentityMiss.increment();
                        missIdentity.increment();
                        misses.increment();
                        return null;
                    }
                    voxelRejected.increment();
                    missCorrupt.increment();
                }
                throw failure;
            }
            if (lease.key.kind == 4) voxelBytesRead.add(record.bytes().length);
            if (input.read() != -1) { missCorrupt.increment(); throw new IOException("trailing cache data"); } // also validates zlib checksum
            if (!lease.valid()) { missRaced.increment(); misses.increment(); return null; }
            hits.increment();
            if (record.legacy()) migrateLater(lease);
            return result;
            }
        } catch (NoSuchFileException absent) {
            missAbsent.increment();
            misses.increment();
        } catch (IOException | RuntimeException failure) {
            error(failure);
            misses.increment();
        }
        return null;
    }

    PredictionRegionStorage.Record readRecord(Key key) throws IOException {
        if (key.kind == 4) {
            byte[] data = shared.voxels.payload(key);
            if (data != null) return new PredictionRegionStorage.Record(data, false);
        }
        return shared.regions.read(key);
    }

    private boolean write(Lease lease, Encoder encoder) {
        return write(lease, schema(lease.key), encoder);
    }

    private boolean write(Lease lease, int version, Encoder encoder) {
        return write(lease, version, encoder, () -> true);
    }

    private boolean write(Lease lease, int version, Encoder encoder, java.util.function.BooleanSupplier current) {
        if (!lease.valid() || Thread.currentThread().isInterrupted() || !current.getAsBoolean()) return false;
        Path temporary = null;
        try {
            temporary = encodeTemporary(lease, version, encoder);
            Path completed = temporary;
            var result = new CompletableFuture<Boolean>();
            COMMITS.execute(() -> {
                boolean committed = false;
                try { committed = commit(lease, completed, current); }
                catch (IOException | RuntimeException failure) { error(failure); }
                finally { deleteTemporary(completed); result.complete(committed); }
            });
            temporary = null;
            return result.get();
        }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        catch (ExecutionException failure) { error(failure); }
        catch (IOException | RuntimeException failure) { error(failure); }
        finally { deleteTemporary(temporary); }
        return false;
    }

    private Path encodeTemporary(Lease lease, int version, Encoder encoder) throws IOException {
        Path temporary = null;
        try {
            Path target = file(lease.key);
            if (!Files.isDirectory(target.getParent())) Files.createDirectories(target.getParent());
            temporary = Files.createTempFile(target.getParent(), "pending-", ".tmp");
            encode(lease, version, encoder, new BufferedOutputStream(Files.newOutputStream(temporary)));
            Path completed = temporary;
            temporary = null;
            return completed;
        } finally { deleteTemporary(temporary); }
    }

    private void encode(Lease lease, int version, Encoder encoder, OutputStream target) throws IOException {
        boolean templateRecord = (lease.key.kind == 1 || lease.key.kind == 2) && templateIdentity != null;
        if (templateRecord) version = version >= 5 ? 7 : 8;
        // Batch primitive writes before crossing into zlib. Voxel and decoration
        // records favor reload throughput, while the other schemas retain their compression policy.
        var compressor = new java.util.zip.Deflater(lease.key.kind == 2 || lease.key.kind == 4 ? 1 : java.util.zip.Deflater.DEFAULT_COMPRESSION);
        try (var output = new DataOutputStream(new BufferedOutputStream(new DeflaterOutputStream(target, compressor), 32 * 1024))) {
            output.writeInt(MAGIC); output.writeInt(version); output.writeLong(fingerprint);
            output.writeInt(lease.key.kind); output.writeInt(lease.key.x); output.writeInt(lease.key.z); output.writeInt(lease.key.detail);
            if (templateRecord) output.write(templateIdentity);
            encoder.write(output);
        } finally { compressor.end(); }
    }

    private void warnStorage(String message) {
        if (warnedStorage.compareAndSet(false, true)) VSSLogger.warn(message);
    }

    private void fallbackVoxels(IOException failure) throws IOException {
        sqliteFailures.increment();
        // A failure that passes must not strand a healthy database.
        if (!shared.voxels.unusable(failure)) throw failure;
        isolateVoxels(failure);
    }

    private void isolateVoxels(IOException failure) throws IOException {
        shared.voxels.isolate(shared.regions);
        synchronized (shared) {
            voxelWrites.clear();
            terrainWriteColumns.keySet().removeIf(key -> key.kind == 4);
            terrainHints.clear();
        }
        warnStorage("VSS prediction SQLite unavailable; using isolated region files until the next start clears the voxel cache.");
        error(failure);
    }

    private boolean commitVoxel(Lease token, byte[] bytes) throws IOException {
        synchronized (shared) {
            if (!token.valid() || invalidated(token.key)) return false;
        }
        boolean usedVoxels = shared.voxels.canWrite();
        if (usedVoxels) {
            try { shared.voxels.write(token.key, bytes); }
            catch (IOException failure) {
                fallbackVoxels(failure);
                usedVoxels = false;
            }
        }
        if (!usedVoxels) {
            Files.createDirectories(root);
            Path temporary = Files.createTempFile(root, "pending-voxel-", ".tmp");
            try {
                Files.write(temporary, bytes);
                shared.regions.write(token.key, temporary);
            } finally {
                deleteTemporary(temporary);
            }
        }
        if (!token.valid()) {
            if (usedVoxels) shared.voxels.deleteAll(List.of(token.key));
            else shared.regions.delete(token.key);
            return false;
        }
        committed(token.key);
        return token.valid();
    }

    private boolean commit(Lease token, Path completed) throws IOException {
        return commit(token, completed, () -> true);
    }

    private boolean commit(Lease token, Path completed, java.util.function.BooleanSupplier current) throws IOException {
        synchronized (shared) {
            if (!token.valid() || invalidated(token.key) || !current.getAsBoolean()) return false;
        }
        shared.regions.write(token.key, completed);
        if (!token.valid() || !current.getAsBoolean()) {
            shared.regions.delete(token.key);
            return false;
        }
        committed(token.key);
        return token.valid();
    }

    private void committed(Key key) {
        writes.increment();
        synchronized (shared) {
            Key hint = key.kind == 4 ? Key.terrain(key.x, key.z, key.detail) : key;
            terrainHints.remove(hint);
            Entry probingEntry = shared.active.get(hint);
            if (probingEntry != null) probingEntry.hintRevision++;
        }
        scheduleMaintenance();
    }

    private void deleteTemporary(Path temporary) {
        if (temporary != null) try { Files.deleteIfExists(temporary); } catch (IOException failure) { error(failure); }
    }

    /** Marks leases immediately; deletions coalesce on the IO thread. */
    void invalidate(Collection<Key> keys) {
        invalidate(keys, Set.of());
    }

    private void invalidate(Collection<Key> keys, Set<Long> surfaces) {
        synchronized (shared) {
            if (closed || shared.owner != this) return;
            var expanded = new HashSet<>(keys);
            for (Key key : keys) if (key.kind == 0) expanded.add(Key.voxels(key.x,key.z,key.detail));
            for (Key key : expanded) {
                terrainHints.remove(key);
                if (key.kind == 4) {
                    Key terrain = Key.terrain(key.x,key.z,key.detail);
                    terrainHints.remove(terrain);
                    Entry probingEntry = shared.active.get(terrain);
                    if (probingEntry != null) probingEntry.hintRevision++;
                }
                terrainWriteColumns.remove(key);
                voxelWriteIdentities.remove(key);
                voxelWrites.remove(key);
                Entry entry = shared.active.remove(key);
                if (entry != null) entry.valid = false;
                shared.invalidations.put(key, ++shared.revision);
            }
            for (long column : surfaces) shared.surfaceInvalidations.put(column, ++shared.revision);
            if (!surfaces.isEmpty()) shared.active.entrySet().removeIf(item -> {
                if (item.getKey().kind != 1 || !surfaces.contains(surfaceColumn(item.getKey()))) return false;
                item.getValue().valid = false;
                return true;
            });
            deleteLater();
        }
    }

    private void drainInvalidations() {
        Map<Key, Long> pending;
        Map<Long, Long> surfaces;
        readDeletions();
        synchronized (shared) {
            pending = new HashMap<>(shared.invalidations);
            surfaces = new HashMap<>(shared.surfaceInvalidations);
        }
        boolean noted = noteDeletions(false);
        var failures = shared.regions.deleteAll(pending.keySet());
        var voxelKeys = pending.keySet().stream().filter(key -> key.kind == 4 && !failures.containsKey(key)).toList();
        try { shared.voxels.deleteAll(voxelKeys); }
        catch (IOException failure) {
            // Unlike a failed write this leaves rows that must not be read again. The journal holds them back,
            // and without it only giving up the database does.
            IOException kept = failure;
            if (!noted || shared.voxels.unusable(failure)) {
                try { isolateVoxels(failure); kept = null; }
                catch (IOException unavailable) { kept = unavailable; }
            }
            if (kept != null) for (Key key : voxelKeys) failures.put(key, kept);
        }
        var surfaceFailures = shared.regions.deleteSurfaces(surfaces.keySet());
        for (var entry : pending.entrySet()) {
            IOException failure = failures.get(entry.getKey());
            if (failure == null) {
                synchronized (shared) { shared.invalidations.remove(entry.getKey(), entry.getValue()); }
            } else {
                // Leave a tombstone in memory and in the journal: a failed deletion must not let
                // stale data re-enter this world or the next session. No hot retry loop.
                error(failure);
            }
        }
        for (var entry : surfaces.entrySet()) {
            IOException failure = surfaceFailures.get(entry.getKey());
            if (failure == null) {
                synchronized (shared) { shared.surfaceInvalidations.remove(entry.getKey(), entry.getValue()); }
            } else error(failure); // Keep the coordinate tombstone on failed deletion, without a hot retry.
        }
        boolean failed = !failures.isEmpty() || !surfaceFailures.isEmpty();
        noted = noteDeletions(failed);
        if (failed) warnStorage(noted ? "VSS prediction cache could not delete some out-of-date records; they stay unused until it can"
                : "VSS prediction cache could neither delete some out-of-date records nor note them; the next start may show them");
        synchronized (shared) {
            shared.deleting = false;
            boolean newWork = shared.invalidations.entrySet().stream().anyMatch(entry -> !Objects.equals(pending.get(entry.getKey()), entry.getValue()))
                    || shared.surfaceInvalidations.entrySet().stream().anyMatch(entry -> !Objects.equals(surfaces.get(entry.getKey()), entry.getValue()));
            if (newWork) { shared.deleting = true; COMMITS.execute(this::drainInvalidations); }
        }
        scheduleMaintenance();
    }

    private void migrateLater(Lease lease) {
        synchronized (shared) {
            if (!lease.valid() || shared.migrations.size() >= 32 || !shared.migrations.add(lease.key)) return;
            Entry token = lease.entry;
            long revision = shared.revision;
            Key key = lease.key;
            COMMITS.execute(() -> {
                try {
                    synchronized (shared) {
                        if (closed || shared.owner != this || !token.valid || shared.revision != revision
                                || invalidated(key)) return;
                    }
                    shared.regions.migrate(key);
                } catch (IOException failure) { error(failure); }
                finally { synchronized (shared) { shared.migrations.remove(key); } }
            });
        }
    }

    private static final long MAINTENANCE_RETRY_NANOS = TimeUnit.SECONDS.toNanos(5);
    private volatile boolean maintenanceStopped;
    private final PredictionRegionStorage.CompactionStats maintenanceAtOpen;

    private boolean maintenanceCurrent() {
        return !maintenanceStopped && !closed && shared.owner == this;
    }

    private void scheduleMaintenance() {
        if (!maintenanceCurrent() || !shared.regions.hasMaintenance() && !shared.voxels.hasMaintenance()) return;
        synchronized (shared) {
            if (shared.maintenanceQueued || !maintenanceCurrent()) return;
            shared.maintenanceQueued = true;
            long now = System.nanoTime();
            long delay = Math.max(TimeUnit.SECONDS.toNanos(1), shared.maintenanceRetryAt - now);
            if (!shared.regions.hasMaintenance())
                delay = Math.max(delay, MAINTENANCE_IDLE_NANOS - (now - lastDemandNanos));
            COMPACTIONS.schedule(() -> {
                boolean complete = true;
                try {
                    if (!maintenanceCurrent()) return;
                    shared.regions.inspectColdMaintenance(this::maintenanceCurrent, this::error);
                    if (maintenanceIdle()) shared.voxels.maintain();
                    if (shared.regions.hasActiveMaintenance())
                        complete = shared.regions.compactOne(this::maintenanceCurrent, true, this::error);
                    else if (maintenanceIdle())
                        complete = shared.regions.compactOne(this::maintenanceIdle, false, this::error);
                } catch (IOException | RuntimeException failure) {
                    complete = false;
                    error(failure);
                } finally {
                    PredictionDiskCache next;
                    synchronized (shared) {
                        shared.maintenanceQueued = false;
                        if (!complete && shared.owner == this)
                            shared.maintenanceRetryAt = System.nanoTime() + MAINTENANCE_RETRY_NANOS;
                        next = shared.owner;
                    }
                    if (next != null) next.scheduleMaintenance();
                }
            }, delay, TimeUnit.NANOSECONDS);
        }
    }

    private boolean maintenanceIdle() {
        return maintenanceCurrent() && System.nanoTime() - lastDemandNanos >= MAINTENANCE_IDLE_NANOS
                && COMMITS.getActiveCount() == 0 && COMMITS.getQueue().isEmpty();
    }

    private static void addAffectedTerrain(Set<Key> keys, int chunkX, int chunkZ, boolean capture) {
        for (int lod = 0; lod <= PredictionTileManager.MAX_LOD_LEVEL; lod++) {
            long spacing = 1L << lod, span = 64 * spacing, margin = Math.max(16, span / 8);
            for (long z = Math.floorDiv(chunkZ * 16L - margin, span); z <= Math.floorDiv(chunkZ * 16L + 15 + margin, span); z++) {
                for (long x = Math.floorDiv(chunkX * 16L - margin, span); x <= Math.floorDiv(chunkX * 16L + 15 + margin, span); x++) {
                    Key key = Key.terrain((int) x, (int) z, lod);
                    if (!capture || captureIntersects(key, chunkX, chunkZ)) {
                        keys.add(key);
                        keys.add(Key.voxels((int)x,(int)z,lod));
                    }
                }
            }
        }
    }

    static Set<Key> affected(int chunkX, int chunkZ) {
        return affected(it.unimi.dsi.fastutil.longs.LongSets.singleton((long) chunkX << 32 | chunkZ & 0xFFFFFFFFL));
    }

    static Set<Key> affected(it.unimi.dsi.fastutil.longs.LongSet columns) {
        Set<Key> keys = new HashSet<>();
        var sources = new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
        // Decoration can read 32 blocks beyond its source chunk and place
        // into neighbors. Invalidate every source whose bounded reads overlap.
        for (long column : columns) {
            int chunkX = (int) (column >> 32), chunkZ = (int) column;
            addAffectedTerrain(keys, chunkX, chunkZ, false);
            for (int z = chunkZ - 2; z <= chunkZ + 2; z++) for (int x = chunkX - 2; x <= chunkX + 2; x++)
                sources.add((long) x << 32 | z & 0xFFFFFFFFL);
        }
        for (long source : sources) {
            int x = (int) (source >> 32), z = (int) source;
            // Bit 2 separates reusable visual trees from exact feature replay.
            for (int settings = 0; settings < 32; settings++) {
                // Include today's identity directly; historical variants remain below.
                int current = settings | PredictionVegetation.runtimeSettings();
                int currentEnd = current | PredictionVegetation.END_CLIMATE_SETTINGS_VERSION;
                keys.add(Key.surface(x, z, current));
                keys.add(Key.surface(x, z, current | 96));
                keys.add(Key.surface(x, z, currentEnd));
                keys.add(Key.surface(x, z, currentEnd | 96));
                keys.add(Key.surface(x, z, settings));
                keys.add(Key.surface(x, z, settings | 96));
                // Corrected predicate semantics have a separate surface identity.
                keys.add(Key.surface(x, z, settings | PredictionVegetation.PREDICATE_SETTINGS_VERSION));
                keys.add(Key.surface(x, z, settings | 96 | PredictionVegetation.PREDICATE_SETTINGS_VERSION));
                // New pool/dimension semantics must still respond to world edits.
                for (int generation = 0; generation < 2; generation++) {
                    int context = generation == 0 ? 0 : PredictionVegetation.REGISTRY_CONTEXT_SETTINGS_VERSION;
                    int runtime = settings | PredictionVegetation.STRUCTURE_RUNTIME_SETTINGS_VERSION | context;
                    keys.add(Key.surface(x, z, runtime));
                    keys.add(Key.surface(x, z, runtime | 96));
                    keys.add(Key.surface(x, z, runtime | PredictionVegetation.PREDICATE_SETTINGS_VERSION));
                    keys.add(Key.surface(x, z, runtime | 96 | PredictionVegetation.PREDICATE_SETTINGS_VERSION));
                    int end = runtime | PredictionVegetation.END_CLIMATE_SETTINGS_VERSION;
                    keys.add(Key.surface(x, z, end));
                    keys.add(Key.surface(x, z, end | 96));
                    keys.add(Key.surface(x, z, end | PredictionVegetation.PREDICATE_SETTINGS_VERSION));
                    keys.add(Key.surface(x, z, end | 96 | PredictionVegetation.PREDICATE_SETTINGS_VERSION));
                }
            }
        }
        return keys;
    }

    void invalidateChunk(int x, int z) {
        invalidateChunks(it.unimi.dsi.fastutil.longs.LongSets.singleton((long)x << 32 | z & 0xffffffffL));
    }

    void invalidateChunks(it.unimi.dsi.fastutil.longs.LongSet columns) {
        var terrain = new HashSet<Key>();
        var surfaces = new HashSet<Long>();
        for (long column : columns) {
            int x = (int)(column >> 32), z = (int)column;
            addAffectedTerrain(terrain,x,z,false);
            for (int dz=-2;dz<=2;dz++) for (int dx=-2;dx<=2;dx++)
                surfaces.add((long)(x+dx) << 32 | (z+dz) & 0xffffffffL);
        }
        invalidate(terrain,surfaces);
    }

    void invalidateCapture(int x, int z) {
        invalidateCaptures(it.unimi.dsi.fastutil.longs.LongSets.singleton((long) x << 32 | z & 0xFFFFFFFFL));
    }

    void invalidateCaptures(it.unimi.dsi.fastutil.longs.LongSet columns) {
        Set<Key> keys = new HashSet<>();
        // Area mips include captures between grid points. Persisted ancestors follow the same dependency.
        for (long column : columns)
            addAffectedTerrain(keys, (int) (column >> 32), (int) column, false);
        invalidate(keys);
    }

    private static boolean captureIntersects(Key key, int x, int z) {
        int spacing = 1 << key.detail, span = VssLodLayout.BASE_TILE_BLOCKS << key.detail;
        return PredictionTileManager.captureIntersectsAxis(x * 16L, key.x * (long) span, span, spacing)
                && PredictionTileManager.captureIntersectsAxis(z * 16L, key.z * (long) span, span, spacing);
    }
    Path file(Key key) {
        return shared.regions.legacy(key);
    }
    String diagnostics() { return "disk={hits=" + hits.sum() + ",misses=" + misses.sum() + ",writes=" + writes.sum()
            + ",terrainPending=" + TERRAIN_PENDING.get() + ",terrainPendingBytes=" + TERRAIN_PENDING_BYTES.get()
            + ",terrainWriteDeferrals=" + terrainWriteDeferrals.sum()
            + ",terrainRepairs=" + terrainRepairs.sum()
            + ",coalescedWrites=" + coalescedWrites.sum() + ",deferredEncodes=" + deferredEncodes.sum()
            + ",unchangedVoxelWrites=" + unchangedVoxelWrites.sum()
            + ",deferredEncodeMs=" + deferredEncodeNanos.sum() / 1_000_000
            + ",stateDecodes=" + stateDecodes.sum() + ",errors=" + errors.sum() + "}"
            // Why the misses happened. `absent` is the healthy case (nothing
            // written yet); `identity`/`corrupt` mean a stored entry was
            // rejected, which is the state that silently destroys a warm cache.
            + ",missReason={absent=" + missAbsent.sum() + ",stale=" + missStale.sum()
            + ",identity=" + missIdentity.sum() + ",corrupt=" + missCorrupt.sum()
            + ",raced=" + missRaced.sum() + "}"; }
    Map<String, Long> missReasons() {
        return Map.of("absent", missAbsent.sum(), "stale", missStale.sum(), "identity",
                missIdentity.sum(), "corrupt", missCorrupt.sum(), "raced", missRaced.sum());
    }

    Path root() { return root; }
    long hits() { return hits.sum(); }
    void flush() {
        List<CompletableFuture<Boolean>> pending;
        synchronized (pendingLock) { pending = pendingWrites.values().stream().map(write -> write.result).toList(); }
        try {
            COMMITS.submit(() -> { }).get();
            for (var result : pending) result.get();
            CompletableFuture<Void> probes;
            synchronized (shared) { probes = probesFinished; }
            probes.get();
        }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        catch (ExecutionException failure) { error(failure); }
    }
    /** Stop new snapshots now, drain accepted commits on IO, then release the cache. */
    void finishWrites() {
        maintenanceStopped = true;
        synchronized (pendingLock) {
            if (closed || finishing) return;
            finishing = true;
            COMMITS.execute(this::finishPendingWrites);
        }
    }

    private void finishPendingWrites() {
        synchronized (pendingLock) {
            // A replacement write can have yielded to a queued invalidation.
            // Stay behind its rescheduled drain instead of cancelling it.
            if (!pendingWrites.isEmpty()) {
                COMMITS.execute(this::finishPendingWrites);
                return;
            }
        }
        close();
    }

    @Override public void close() {
        maintenanceStopped = true;
        List<PendingWrite> cancelled;
        synchronized (pendingLock) {
            if (closed) return;
            finishing = true;
            closed = true;
            cancelled = new ArrayList<>(pendingWrites.values());
            pendingWrites.clear();
        }
        for (PendingWrite write : cancelled) {
            write.lease.close();
            releaseWrites(1, write.bytes);
            write.result.complete(false);
        }
        synchronized (decodedStates) { decodedStates.clear(); }
        synchronized (encodedStates) { encodedStates.clear(); }
        synchronized (shared) {
            terrainHints.clear(); pendingProbes.clear(); probeQueue.clear();
            if (!probing) probesFinished.complete(null);
            terrainWriteColumns.clear();
            voxelWriteIdentities.clear();
            voxelWrites.clear();
            probeQueue.clear();
            if (shared.owner == this) {
                shared.active.values().forEach(entry -> entry.valid = false);
                shared.active.clear();
                shared.owner = null;
                shared.maintenanceRetryAt = 0;
                var stats = shared.regions.compactionStats();
                VSSLogger.info(String.format(Locale.ROOT, "VSS prediction cache: compacted %d regions, reclaimed %.2f MiB",
                        stats.regions() - maintenanceAtOpen.regions(), (stats.bytes() - maintenanceAtOpen.bytes()) / 1048576.0));
                probesFinished.thenRun(() -> COMMITS.execute(() -> {
                    // All accepted header reads have ended before handles can close.
                    // Storage methods synchronize with builders and a newly opened session.
                    synchronized (shared) {
                        if (shared.owner != null) return;
                        try { shared.regions.close(); } catch (IOException failure) { error(failure); }
                        try { shared.voxels.close(); } catch (IOException failure) { error(failure); }
                        try { shared.deletions.close(); } catch (IOException failure) { error(failure); }
                    }
                }));
            }
        }
        finished.complete(null);
    }
    private void error(Throwable failure) {
        errors.increment();
        if (VSSClientConfig.CONFIG.debugLogging && loggedError.compareAndSet(false, true)) VSSLogger.debug("VSS prediction disk cache miss/write failure: " + failure);
    }
    private static int bounded(int value, int max) throws IOException { if (value < 0 || value > max) throw new IOException("cache count out of range"); return value; }
    private static int index(int value, int size) throws IOException { if (value < 0 || value >= size) throw new IOException("cache palette index out of range"); return value; }
    @FunctionalInterface private interface Decoder<T> { T read(DataInputStream input, int version) throws IOException; }
    @FunctionalInterface private interface Encoder { void write(DataOutputStream output) throws IOException; }
}
