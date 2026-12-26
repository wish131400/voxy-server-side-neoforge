package dev.xantha.vss.networking.client;

import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.common.PositionUtil;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.compat.ModCompat;
import dev.xantha.vss.compat.VoxyStorageRun;
import dev.xantha.vss.networking.payloads.RegionPresenceC2SPayload;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;

final class ClientLodPresenceCache {
    private static final int FILE_MAGIC = 0x56535043;
    // Before 6, numeric block ids could change. Before 7, a crash could leave a receipt for an unflushed column.
    private static final int FILE_VERSION = 7;
    private static final int MAX_SCOPES = 64;
    private static final int MAX_DIMENSIONS_PER_SCOPE = 16;
    private static final int MAX_REGIONS_PER_DIMENSION = 262_144;
    private static final int MAX_COLUMNS_PER_DIMENSION = 1_000_000;
    private static final int SAVE_UPDATE_THRESHOLD = 512;
    private static final long SAVE_INTERVAL_NANOS = 10_000_000_000L;
    private static final long POST_INGEST_VERIFY_DELAY_NANOS = 5_000_000_000L;
    private static final long MISSING_CONFIRMATION_DELAY_NANOS = 2_000_000_000L;
    private static final String CACHE_FILE = "vss-lod-presence.dat";
    // Ids of closed VoxyStorageRuns, eight bytes each. Separate, because a closing storage can neither wait for this
    // class's lock nor rewrite every column.
    private static final String CLOSED_RUNS_FILE = "vss-lod-presence.closed";
    private static final Object CLOSED_RUNS_LOCK = new Object();
    /** Guarded by CLOSED_RUNS_LOCK. The file on disk may still list columns that have been forgotten since. */
    private static boolean saveFailed;

    private static final Map<String, ScopeCache> scopes = new HashMap<>();
    private static boolean loaded;
    private static boolean dirty;
    private static int updatesSinceSave;
    private static long lastSaveNanos;
    private static ExecutorService saveExecutor;
    private static Future<?> saveFuture;
    private static boolean saveQueued;
    /** Runs whose columns the loaded file still listed as unconfirmed; the next saved file no longer does. */
    private static Set<Long> obsoleteClosedRuns = Set.of();

    static {
        VoxyStorageRun.onClose(run -> appendClosedRun(cachePath().resolveSibling(CLOSED_RUNS_FILE), run));
    }

    private ClientLodPresenceCache() {
    }

    static synchronized String currentScope() {
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.getSingleplayerServer() != null) {
            try {
                return "singleplayer:" + minecraft.getSingleplayerServer().getWorldData().getLevelName();
            } catch (Exception ignored) {
                return "singleplayer";
            }
        }
        try {
            var serverData = minecraft.getCurrentServer();
            if (serverData != null) {
                ClientConnectionIdentity.updateSession(serverData);
            }
        } catch (Exception ignored) {
        }
        String connectionScope = ClientConnectionIdentity.currentPresenceScope();
        return connectionScope != null ? connectionScope : ClientConnectionIdentity.ensurePresenceScope();
    }

    static synchronized void recordColumn(
            String scopeKey,
            ResourceKey<Level> dimension,
            long packed,
            long timestamp,
            int[] replacementSectionYs) {
        if (timestamp <= 0L) {
            return;
        }
        ensureLoaded();
        DimensionCache dimensionCache = dimensionCache(scopeKey, dimension, true);
        if (dimensionCache == null) {
            return;
        }

        int cx = PositionUtil.unpackX(packed);
        int cz = PositionUtil.unpackZ(packed);
        RegionPresence region = dimensionCache.region(regionKey(Math.floorDiv(cx, RegionPresenceC2SPayload.REGION_SIZE),
                Math.floorDiv(cz, RegionPresenceC2SPayload.REGION_SIZE)), true);
        if (region == null) {
            return;
        }
        int slot = localSlot(cx, cz);
        long previous = region.timestamp(slot);
        byte[] sectionManifest = encodeSectionManifest(replacementSectionYs);
        VoxyStorageRun run = VoxyStorageRun.current();
        if (previous == timestamp && Arrays.equals(region.sectionManifest(slot), sectionManifest)
                && (run.closed() || region.runs[slot] == run)) {
            region.markRecentlyAccepted(slot, System.nanoTime() + POST_INGEST_VERIFY_DELAY_NANOS);
            return;
        }
        region.put(
                slot,
                timestamp,
                sectionManifest,
                true,
                System.nanoTime() + POST_INGEST_VERIFY_DELAY_NANOS,
                run);
        dimensionCache.columnCount += previous <= 0L ? 1 : 0;
        trimDimension(dimensionCache);
        markDirty();
    }

    static synchronized void removeColumn(String scopeKey, ResourceKey<Level> dimension, long packed) {
        ensureLoaded();
        DimensionCache dimensionCache = dimensionCache(scopeKey, dimension, false);
        if (dimensionCache == null) {
            return;
        }

        int cx = PositionUtil.unpackX(packed);
        int cz = PositionUtil.unpackZ(packed);
        long regionKey = regionKey(Math.floorDiv(cx, RegionPresenceC2SPayload.REGION_SIZE),
                Math.floorDiv(cz, RegionPresenceC2SPayload.REGION_SIZE));
        RegionPresence region = dimensionCache.regions.get(regionKey);
        if (region == null) {
            return;
        }
        if (region.remove(localSlot(cx, cz))) {
            dimensionCache.columnCount = Math.max(0, dimensionCache.columnCount - 1);
            if (region.count == 0) {
                dimensionCache.regions.remove(regionKey);
            }
            markDirty();
        }
    }

    static synchronized ScopeClearResult clearScopeWithDimensions(String scopeKey) {
        if (scopeKey == null) {
            return ScopeClearResult.EMPTY;
        }
        ensureLoaded();
        ScopeCache removed = scopes.remove(scopeKey);
        if (removed == null) {
            return ScopeClearResult.EMPTY;
        }
        int columns = 0;
        for (DimensionCache dimension : removed.dimensions.values()) {
            columns += dimension.columnCount;
        }
        markDirty();
        return new ScopeClearResult(columns, Set.copyOf(removed.dimensions.keySet()));
    }

    record ScopeClearResult(int columns, Set<String> dimensions) {
        private static final ScopeClearResult EMPTY = new ScopeClearResult(0, Set.of());
    }

    static synchronized byte[] sectionManifest(
            String scopeKey,
            ResourceKey<Level> dimension,
            long packed) {
        if (scopeKey == null || dimension == null) {
            return null;
        }
        ensureLoaded();
        DimensionCache dimensionCache = dimensionCache(scopeKey, dimension, false);
        if (dimensionCache == null) {
            return null;
        }
        int cx = PositionUtil.unpackX(packed);
        int cz = PositionUtil.unpackZ(packed);
        RegionPresence region = dimensionCache.regions.get(regionKey(
                Math.floorDiv(cx, RegionPresenceC2SPayload.REGION_SIZE),
                Math.floorDiv(cz, RegionPresenceC2SPayload.REGION_SIZE)));
        if (region == null) {
            return null;
        }
        int slot = localSlot(cx, cz);
        if (region.timestamp(slot) <= 0L) {
            return null;
        }
        byte[] manifest = region.sectionManifest(slot);
        return Arrays.copyOf(manifest, manifest.length);
    }

    static synchronized RegionReconciliation reconcileRegion(
            String scopeKey,
            ResourceKey<Level> dimension,
            int regionX,
            int regionZ,
            Level level) {
        ensureLoaded();
        DimensionCache dimensionCache = dimensionCache(scopeKey, dimension, false);
        if (dimensionCache == null) {
            return RegionReconciliation.complete(emptyRegionEntry(regionX, regionZ));
        }
        long key = regionKey(regionX, regionZ);
        RegionPresence region = dimensionCache.regions.get(key);
        if (region == null) {
            return RegionReconciliation.complete(emptyRegionEntry(regionX, regionZ));
        }

        boolean verifyVoxy = ModCompat.isVoxyLoaded() && level != null;
        int[] slots = new int[Math.max(0, region.count)];
        long[] entryTimestamps = new long[Math.max(0, region.count)];
        long[] copiedBitmap = new long[RegionPresenceC2SPayload.REGION_BITMAP_LONGS];
        long[] missingColumns = new long[Math.max(0, region.count)];
        int count = 0;
        int missingCount = 0;
        boolean complete = true;
        long nowNanos = System.nanoTime();
        int baseX = regionX * RegionPresenceC2SPayload.REGION_SIZE;
        int baseZ = regionZ * RegionPresenceC2SPayload.REGION_SIZE;
        for (int slot = 0; slot < RegionPresenceC2SPayload.REGION_SLOT_COUNT; slot++) {
            long timestamp = region.timestamp(slot);
            if (timestamp <= 0L) {
                continue;
            }

            int cx = baseX + (slot & (RegionPresenceC2SPayload.REGION_SIZE - 1));
            int cz = baseZ + (slot >>> 5);
            if (verifyVoxy && !region.isVerified(slot, nowNanos)) {
                ModCompat.LocalColumnState state = ModCompat.getVoxyLocalColumnState(
                        level,
                        cx,
                        cz);
                if (state == ModCompat.LocalColumnState.MISSING) {
                    if (!region.confirmMissing(slot, nowNanos)) {
                        complete = false;
                        continue;
                    }
                    if (region.remove(slot)) {
                        missingColumns[missingCount++] = PositionUtil.packPosition(cx, cz);
                    }
                    continue;
                }
                if (state != ModCompat.LocalColumnState.PRESENT) {
                    complete = false;
                    continue;
                }
                region.markVerified(slot);
                region.clearMissingConfirmation(slot);
            }

            copiedBitmap[slot >>> 6] |= 1L << (slot & 63);
            slots[count] = slot;
            entryTimestamps[count] = timestamp;
            count++;
        }
        if (missingCount > 0) {
            dimensionCache.columnCount = Math.max(0, dimensionCache.columnCount - missingCount);
            markDirty();
        }
        if (region.count == 0) {
            dimensionCache.regions.remove(key);
        }

        RegionPresenceC2SPayload.RegionEntry entry = new RegionPresenceC2SPayload.RegionEntry(
                regionX,
                regionZ,
                copiedBitmap,
                Arrays.copyOf(slots, count),
                Arrays.copyOf(entryTimestamps, count),
                count);
        return new RegionReconciliation(
                entry,
                Arrays.copyOf(missingColumns, missingCount),
                complete);
    }

    private static RegionPresenceC2SPayload.RegionEntry emptyRegionEntry(int regionX, int regionZ) {
        return new RegionPresenceC2SPayload.RegionEntry(
                regionX,
                regionZ,
                new long[RegionPresenceC2SPayload.REGION_BITMAP_LONGS],
                new int[0],
                new long[0],
                0);
    }

    static void flush() {
        waitForScheduledSaves();
        CacheSnapshot snapshot = null;
        synchronized (ClientLodPresenceCache.class) {
            ensureLoaded();
            if (dirty) {
                snapshot = snapshotLocked(cachePath());
                dirty = false;
                updatesSinceSave = 0;
                lastSaveNanos = System.nanoTime();
            }
        }
        if (snapshot != null && !writeSnapshot(snapshot)) {
            synchronized (ClientLodPresenceCache.class) {
                dirty = true;
            }
        }
    }

    private static DimensionCache dimensionCache(String scopeKey, ResourceKey<Level> dimension, boolean create) {
        String dimensionKey = dimension.location().toString();
        ScopeCache scope = scopes.get(scopeKey);
        if (scope == null) {
            if (!create || scopes.size() >= MAX_SCOPES) {
                return null;
            }
            scope = new ScopeCache();
            scopes.put(scopeKey, scope);
        }

        DimensionCache dimensionCache = scope.dimensions.get(dimensionKey);
        if (dimensionCache == null && create) {
            if (scope.dimensions.size() >= MAX_DIMENSIONS_PER_SCOPE) {
                return null;
            }
            dimensionCache = new DimensionCache();
            scope.dimensions.put(dimensionKey, dimensionCache);
        }
        return dimensionCache;
    }

    private static void trimDimension(DimensionCache dimensionCache) {
        while (dimensionCache.columnCount > MAX_COLUMNS_PER_DIMENSION && !dimensionCache.regions.isEmpty()) {
            Iterator<Map.Entry<Long, RegionPresence>> iterator = dimensionCache.regions.entrySet().iterator();
            if (!iterator.hasNext()) {
                return;
            }
            Map.Entry<Long, RegionPresence> removed = iterator.next();
            dimensionCache.columnCount = Math.max(0, dimensionCache.columnCount - removed.getValue().count);
            iterator.remove();
        }
    }

    private static void ensureLoaded() {
        if (loaded) {
            return;
        }
        loaded = true;
        lastSaveNanos = System.nanoTime();
        readCache(cachePath());
    }

    private static void readCache(Path path) {
        if (!Files.isRegularFile(path)) {
            return;
        }
        try (InputStream fileIn = Files.newInputStream(path);
             DataInputStream in = new DataInputStream(new BufferedInputStream(fileIn))) {
            int magic = in.readInt();
            int fileVersion = in.readInt();
            if (magic != FILE_MAGIC || fileVersion != FILE_VERSION) {
                return;
            }
            long openRun = in.readLong();
            Set<Long> closedRuns = readClosedRuns(path.resolveSibling(CLOSED_RUNS_FILE));
            boolean confirmed = openRun == 0L || closedRuns.contains(openRun);
            int unconfirmed = 0;
            int scopeCount = Math.min(Math.max(0, in.readInt()), MAX_SCOPES);
            for (int s = 0; s < scopeCount; s++) {
                String scopeKey = in.readUTF();
                ScopeCache scope = new ScopeCache();
                int dimensionCount = Math.min(Math.max(0, in.readInt()), MAX_DIMENSIONS_PER_SCOPE);
                for (int d = 0; d < dimensionCount; d++) {
                    String dimensionKey = in.readUTF();
                    DimensionCache dimension = new DimensionCache();
                    int regionCount = Math.min(Math.max(0, in.readInt()), MAX_REGIONS_PER_DIMENSION);
                    for (int r = 0; r < regionCount; r++) {
                        long key = in.readLong();
                        RegionPresence region = new RegionPresence();
                        int columnCount = Math.min(Math.max(0, in.readInt()), RegionPresenceC2SPayload.REGION_SLOT_COUNT);
                        for (int c = 0; c < columnCount; c++) {
                            int slot = in.readUnsignedShort();
                            long timestamp = in.readLong();
                            int sectionCount = in.readUnsignedShort();
                            if (sectionCount > VSSConstants.MAX_COLUMN_SECTIONS) {
                                throw new IllegalArgumentException("Invalid cached section manifest length");
                            }
                            byte[] sectionManifest = new byte[sectionCount];
                            in.readFully(sectionManifest);
                            if (!isValidSectionManifest(sectionManifest)) {
                                throw new IllegalArgumentException("Invalid cached section manifest ordering");
                            }
                            if (in.readBoolean() && !confirmed) {
                                unconfirmed++;
                                continue;
                            }
                            if (slot < RegionPresenceC2SPayload.REGION_SLOT_COUNT && timestamp > 0L) {
                                long previous = region.timestamp(slot);
                                region.put(slot, timestamp, sectionManifest, false, 0L, null);
                                if (previous <= 0L) {
                                    dimension.columnCount++;
                                }
                            }
                        }
                        if (region.count > 0) {
                            dimension.regions.put(key, region);
                        }
                    }
                    trimDimension(dimension);
                    scope.dimensions.put(dimensionKey, dimension);
                }
                scopes.put(scopeKey, scope);
            }
            obsoleteClosedRuns = closedRuns;
            dirty |= unconfirmed > 0 || !closedRuns.isEmpty();
            if (unconfirmed > 0) {
                VSSLogger.info("Voxy did not close its storage in the last session; requesting the " + unconfirmed
                        + " LOD columns received in it again");
            }
        } catch (Exception e) {
            scopes.clear();
            VSSLogger.debug("Failed to load VSS LOD presence cache: " + e.getMessage());
        }
    }

    private static Set<Long> readClosedRuns(Path path) throws IOException {
        synchronized (CLOSED_RUNS_LOCK) {
            if (!Files.isRegularFile(path)) {
                return Set.of();
            }
            ByteBuffer bytes = ByteBuffer.wrap(Files.readAllBytes(path));
            Set<Long> runs = new HashSet<>();
            while (bytes.remaining() >= Long.BYTES) {
                runs.add(bytes.getLong());
            }
            return runs;
        }
    }

    private static void appendClosedRun(Path path, long run) {
        synchronized (CLOSED_RUNS_LOCK) {
            if (saveFailed) {
                VSSLogger.warn("The LOD presence cache could not be saved; this session's columns may be requested again");
                return;
            }
            try {
                Files.write(path, ByteBuffer.allocate(Long.BYTES).putLong(run).array(),
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException failure) {
                throw new java.io.UncheckedIOException(failure);
            }
        }
    }

    /** Until a save succeeds, no run may confirm the file on disk, whether it closes later or has already closed. */
    private static void saveFinished(Path presence, boolean saved) {
        synchronized (CLOSED_RUNS_LOCK) {
            saveFailed = !saved;
            if (saved) {
                return;
            }
            try {
                Files.deleteIfExists(presence.resolveSibling(CLOSED_RUNS_FILE));
            } catch (IOException failure) {
                VSSLogger.warn("Could not withdraw the closed Voxy sessions after a failed LOD presence save", failure);
            }
        }
    }

    /** Only after a presence file without these runs is in place. */
    private static void dropClosedRuns(Path path, Set<Long> obsolete) throws IOException {
        synchronized (CLOSED_RUNS_LOCK) {
            Set<Long> remaining = new HashSet<>(readClosedRuns(path));
            remaining.removeAll(obsolete);
            if (remaining.isEmpty()) {
                Files.deleteIfExists(path);
                return;
            }
            ByteBuffer bytes = ByteBuffer.allocate(remaining.size() * Long.BYTES);
            remaining.forEach(bytes::putLong);
            Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
            Files.write(tmp, bytes.array());
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static synchronized void markDirty() {
        dirty = true;
        updatesSinceSave++;
        long now = System.nanoTime();
        if (updatesSinceSave >= SAVE_UPDATE_THRESHOLD || now - lastSaveNanos >= SAVE_INTERVAL_NANOS) {
            scheduleSaveLocked(now);
        }
    }

    private static void scheduleSaveLocked(long now) {
        if (!dirty || saveQueued) {
            return;
        }
        CacheSnapshot snapshot = snapshotLocked(cachePath());
        dirty = false;
        updatesSinceSave = 0;
        lastSaveNanos = now;
        saveQueued = true;
        saveFuture = saveExecutorLocked().submit(() -> {
            boolean saved = writeSnapshot(snapshot);
            synchronized (ClientLodPresenceCache.class) {
                if (!saved) {
                    dirty = true;
                }
                saveQueued = false;
                if (dirty) {
                    long nextNow = System.nanoTime();
                    if (updatesSinceSave >= SAVE_UPDATE_THRESHOLD || nextNow - lastSaveNanos >= SAVE_INTERVAL_NANOS) {
                        scheduleSaveLocked(nextNow);
                    }
                }
            }
        });
    }

    private static ExecutorService saveExecutorLocked() {
        if (saveExecutor == null || saveExecutor.isShutdown() || saveExecutor.isTerminated()) {
            saveExecutor = Executors.newSingleThreadExecutor(task -> {
                Thread thread = new Thread(task, "VSS-PresenceCacheWriter");
                thread.setDaemon(true);
                return thread;
            });
        }
        return saveExecutor;
    }

    private static void waitForScheduledSaves() {
        while (true) {
            Future<?> pending;
            synchronized (ClientLodPresenceCache.class) {
                if (!saveQueued) {
                    return;
                }
                pending = saveFuture;
            }
            if (pending == null) {
                return;
            }
            try {
                pending.get();
            } catch (Exception e) {
                VSSLogger.debug("Failed while waiting for VSS LOD presence cache save: " + e.getMessage());
                return;
            }
        }
    }

    private static CacheSnapshot snapshotLocked(Path path) {
        // Read before the columns: a run closing meanwhile leaves its id in the closed-runs file. At most one run is open.
        long openRun = VoxyStorageRun.current().id();
        Map<String, ScopeSnapshot> scopeSnapshots = new HashMap<>();
        for (Map.Entry<String, ScopeCache> scopeEntry : scopes.entrySet()) {
            Map<String, DimensionSnapshot> dimensionSnapshots = new HashMap<>();
            ScopeCache scope = scopeEntry.getValue();
            for (Map.Entry<String, DimensionCache> dimensionEntry : scope.dimensions.entrySet()) {
                Map<Long, RegionSnapshot> regionSnapshots = new HashMap<>();
                DimensionCache dimension = dimensionEntry.getValue();
                for (Map.Entry<Long, RegionPresence> regionEntry : dimension.regions.entrySet()) {
                    RegionPresence region = regionEntry.getValue();
                    if (region.count > 0) {
                        regionSnapshots.put(regionEntry.getKey(), new RegionSnapshot(
                                region.count,
                                Arrays.copyOf(region.timestamps, region.timestamps.length),
                                copySectionManifests(region.sectionManifests),
                                region.unconfirmed()));
                    }
                }
                dimensionSnapshots.put(dimensionEntry.getKey(), new DimensionSnapshot(regionSnapshots));
            }
            scopeSnapshots.put(scopeEntry.getKey(), new ScopeSnapshot(dimensionSnapshots));
        }
        return new CacheSnapshot(path, openRun, scopeSnapshots);
    }

    private static boolean writeSnapshot(CacheSnapshot snapshot) {
        Path path = snapshot.path();
        Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
        try {
            Files.createDirectories(path.getParent());
            try (OutputStream fileOut = Files.newOutputStream(tmp);
                 DataOutputStream out = new DataOutputStream(new BufferedOutputStream(fileOut))) {
                out.writeInt(FILE_MAGIC);
                out.writeInt(FILE_VERSION);
                out.writeLong(snapshot.openRun());
                out.writeInt(snapshot.scopes().size());
                for (Map.Entry<String, ScopeSnapshot> scopeEntry : snapshot.scopes().entrySet()) {
                    out.writeUTF(scopeEntry.getKey());
                    ScopeSnapshot scope = scopeEntry.getValue();
                    out.writeInt(scope.dimensions.size());
                    for (Map.Entry<String, DimensionSnapshot> dimensionEntry : scope.dimensions.entrySet()) {
                        out.writeUTF(dimensionEntry.getKey());
                        DimensionSnapshot dimension = dimensionEntry.getValue();
                        out.writeInt(dimension.regions.size());
                        for (Map.Entry<Long, RegionSnapshot> regionEntry : dimension.regions.entrySet()) {
                            out.writeLong(regionEntry.getKey());
                            RegionSnapshot region = regionEntry.getValue();
                            out.writeInt(region.count);
                            long[] timestamps = region.timestamps();
                            byte[][] sectionManifests = region.sectionManifests();
                            for (int slot = 0; slot < timestamps.length; slot++) {
                                long timestamp = timestamps[slot];
                                if (timestamp > 0L) {
                                    out.writeShort(slot);
                                    out.writeLong(timestamp);
                                    byte[] sectionManifest = sectionManifests[slot];
                                    out.writeShort(sectionManifest.length);
                                    out.write(sectionManifest);
                                    out.writeBoolean(region.unconfirmed().get(slot));
                                }
                            }
                        }
                    }
                }
            }
            moveIntoPlace(tmp, path);
            saveFinished(path, true);
            dropObsoleteClosedRuns(path);
            return true;
        } catch (Exception e) {
            VSSLogger.debug("Failed to save VSS LOD presence cache: " + e.getMessage());
            try {
                Files.deleteIfExists(tmp);
            } catch (Exception ignored) {
            }
            saveFinished(path, false);
            return false;
        }
    }

    private static void dropObsoleteClosedRuns(Path presence) {
        Set<Long> obsolete;
        synchronized (ClientLodPresenceCache.class) {
            obsolete = obsoleteClosedRuns;
            obsoleteClosedRuns = Set.of();
        }
        if (obsolete.isEmpty()) {
            return;
        }
        try {
            dropClosedRuns(presence.resolveSibling(CLOSED_RUNS_FILE), obsolete);
        } catch (IOException harmless) {
            // An id that no column refers to any more only costs eight bytes.
            VSSLogger.debug("Could not shorten the closed Voxy session list: " + harmless.getMessage());
        }
    }

    private static void moveIntoPlace(Path tmp, Path path) throws Exception {
        try {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static Path cachePath() {
        return Minecraft.getInstance().gameDirectory.toPath().resolve(CACHE_FILE);
    }

    private static int localSlot(int cx, int cz) {
        return (cx & (RegionPresenceC2SPayload.REGION_SIZE - 1))
                | ((cz & (RegionPresenceC2SPayload.REGION_SIZE - 1)) << 5);
    }

    static byte[] encodeSectionManifest(int[] sectionYs) {
        if (sectionYs == null || sectionYs.length == 0) {
            return new byte[0];
        }
        if (sectionYs.length > VSSConstants.MAX_COLUMN_SECTIONS) {
            throw new IllegalArgumentException("Too many sections in LOD presence manifest");
        }
        int[] sorted = Arrays.copyOf(sectionYs, sectionYs.length);
        Arrays.sort(sorted);
        byte[] encoded = new byte[sorted.length];
        int previous = Integer.MIN_VALUE;
        for (int i = 0; i < sorted.length; i++) {
            int sectionY = sorted[i];
            if (sectionY < Byte.MIN_VALUE || sectionY > Byte.MAX_VALUE || sectionY == previous) {
                throw new IllegalArgumentException("Invalid section Y in LOD presence manifest: " + sectionY);
            }
            encoded[i] = (byte) sectionY;
            previous = sectionY;
        }
        return encoded;
    }

    private static boolean isValidSectionManifest(byte[] sectionYs) {
        for (int i = 1; i < sectionYs.length; i++) {
            if (sectionYs[i - 1] >= sectionYs[i]) {
                return false;
            }
        }
        return true;
    }

    private static byte[][] copySectionManifests(byte[][] source) {
        byte[][] copy = new byte[source.length][];
        for (int i = 0; i < source.length; i++) {
            copy[i] = Arrays.copyOf(source[i], source[i].length);
        }
        return copy;
    }

    static long regionKey(int regionX, int regionZ) {
        return ((long) regionX << 32) ^ (regionZ & 0xFFFFFFFFL);
    }

    static int regionKeyX(long key) {
        return (int) (key >> 32);
    }

    static int regionKeyZ(long key) {
        return (int) key;
    }

    private static final class ScopeCache {
        private final Map<String, DimensionCache> dimensions = new HashMap<>();
    }

    private static final class DimensionCache {
        private final Map<Long, RegionPresence> regions = new HashMap<>();
        private int columnCount;

        private RegionPresence region(long key, boolean create) {
            RegionPresence region = regions.get(key);
            if (region == null && create) {
                region = new RegionPresence();
                regions.put(key, region);
            }
            return region;
        }
    }

    private static final class RegionPresence {
        private final long[] timestamps = new long[RegionPresenceC2SPayload.REGION_SLOT_COUNT];
        private final byte[][] sectionManifests = new byte[RegionPresenceC2SPayload.REGION_SLOT_COUNT][];
        private final boolean[] verified = new boolean[RegionPresenceC2SPayload.REGION_SLOT_COUNT];
        private final long[] verificationDeadlines = new long[RegionPresenceC2SPayload.REGION_SLOT_COUNT];
        private final long[] missingConfirmationDeadlines = new long[RegionPresenceC2SPayload.REGION_SLOT_COUNT];
        /** The run in which a column arrived since the game started; null for columns from the file. */
        private final VoxyStorageRun[] runs = new VoxyStorageRun[RegionPresenceC2SPayload.REGION_SLOT_COUNT];
        private int count;

        private RegionPresence() {
            Arrays.setAll(sectionManifests, ignored -> new byte[0]);
        }

        private BitSet unconfirmed() {
            BitSet slots = new BitSet(runs.length);
            for (int slot = 0; slot < runs.length; slot++) {
                if (runs[slot] != null && !runs[slot].closed()) {
                    slots.set(slot);
                }
            }
            return slots;
        }

        private long timestamp(int slot) {
            return timestamps[slot];
        }

        private byte[] sectionManifest(int slot) {
            return sectionManifests[slot];
        }

        private boolean isVerified(int slot, long nowNanos) {
            long deadline = verificationDeadlines[slot];
            if (deadline > 0L && nowNanos - deadline >= 0L) {
                verificationDeadlines[slot] = 0L;
                verified[slot] = false;
            }
            return verified[slot];
        }

        private void markVerified(int slot) {
            verified[slot] = true;
            verificationDeadlines[slot] = 0L;
        }

        private boolean confirmMissing(int slot, long nowNanos) {
            long deadline = missingConfirmationDeadlines[slot];
            if (deadline <= 0L) {
                missingConfirmationDeadlines[slot] = nowNanos + MISSING_CONFIRMATION_DELAY_NANOS;
                return false;
            }
            return nowNanos - deadline >= 0L;
        }

        private void clearMissingConfirmation(int slot) {
            missingConfirmationDeadlines[slot] = 0L;
        }

        private void markRecentlyAccepted(int slot, long verificationDeadlineNanos) {
            verified[slot] = true;
            verificationDeadlines[slot] = verificationDeadlineNanos;
            missingConfirmationDeadlines[slot] = 0L;
        }

        private void put(
                int slot,
                long timestamp,
                byte[] sectionManifest,
                boolean verified,
                long verificationDeadlineNanos,
                VoxyStorageRun run) {
            if (timestamps[slot] <= 0L) {
                count++;
            }
            timestamps[slot] = timestamp;
            sectionManifests[slot] = Arrays.copyOf(sectionManifest, sectionManifest.length);
            this.verified[slot] = verified;
            runs[slot] = run;
            verificationDeadlines[slot] = verificationDeadlineNanos;
        }

        private boolean remove(int slot) {
            if (timestamps[slot] <= 0L) {
                return false;
            }
            timestamps[slot] = 0L;
            sectionManifests[slot] = new byte[0];
            if (runs[slot] != null) runs[slot].invalidateSnapshot();
            runs[slot] = null;
            verified[slot] = false;
            verificationDeadlines[slot] = 0L;
            missingConfirmationDeadlines[slot] = 0L;
            count = Math.max(0, count - 1);
            return true;
        }
    }

    /** openRun is zero when no run was open; otherwise the unconfirmed columns arrived in it. */
    private record CacheSnapshot(Path path, long openRun, Map<String, ScopeSnapshot> scopes) {
    }

    private record ScopeSnapshot(Map<String, DimensionSnapshot> dimensions) {
    }

    private record DimensionSnapshot(Map<Long, RegionSnapshot> regions) {
    }

    private record RegionSnapshot(int count, long[] timestamps, byte[][] sectionManifests, BitSet unconfirmed) {
    }

    record RegionReconciliation(
            RegionPresenceC2SPayload.RegionEntry entry,
            long[] missingColumns,
            boolean complete) {
        private static RegionReconciliation complete(RegionPresenceC2SPayload.RegionEntry entry) {
            return new RegionReconciliation(entry, new long[0], true);
        }
    }
}
