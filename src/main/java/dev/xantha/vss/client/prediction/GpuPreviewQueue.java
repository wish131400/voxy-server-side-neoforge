package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.config.VSSClientConfig;
import java.util.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import static dev.xantha.vss.client.prediction.GpuTerrainKernel.*;

/** One manager's speculative results. No GL calls or density evaluation under the queue lock. */
final class GpuPreviewQueue {
    record Grid(int x, int z, int step) {
        int blockX(int i) { return x + (i % SIDE - 1) * step; }
        int blockZ(int i) { return z + (i / SIDE - 1) * step; }
    }
    record Ticket(Grid grid, long revision, long created) {}
    final GpuPlantQueue plants;
    final GpuDisplayQueue display = new GpuDisplayQueue();
    private final LongAdder yielded = new LongAdder(), reclaimed = new LongAdder(), stale = new LongAdder();
    private volatile int eighths = 2;
    private int used, lost;
    private volatile long lastDispatch, resumeAt;
    private int pressure, slowBatches;
    private long pauses;
    private volatile int waitingLimit = 6;

    boolean cooling(long now) { return resumeAt != 0 && now - resumeAt < 0; }
    boolean accepting() { return enabled() && !cooling(System.nanoTime()); }

    // Budget the whole device, including the time lost behind other render
    // work. The first slow batch stops new claims. Repeated stalls back off
    // for longer. Ready work is still consumable during the cooldown.
    synchronized void measured(long micros, long frames, long now, int capacity) {
        lastGpuMicros = micros;
        waitingLimit = Math.max(2,capacity);
        slowBatches = micros > 2400 ? slowBatches + 1 : 0;
        if (micros > 5000 || frames > 3 || slowBatches >= 3) {
            pause(now);
        } else if (micros < 2000 && frames <= 2) {
            pressure = Math.max(0,pressure-1);
        }
    }

    private void pause(long now) {
        if (cooling(now)) return;
        resumeAt = now + (2_000_000_000L << pressure);
        pressure = Math.min(4,pressure+1);
        slowBatches = 0;
        eighths = 1;
        pauses++;
        paced();
        waiting.clear();
        display.clear();
        plants.clear();
    }
    private static final long LEASE = 45_000_000L;

    static boolean selected(int x, int z, int lod, int eighths) {
        // A stable partition keeps repeated planning passes from reserving
        // the entire CPU backlog. Include high bits for power-of-two strides.
        int h = x * 0x9e3779b9 ^ z * 0x85ebca6b ^ lod * 0xc2b2ae35;
        return ((h ^ (h >>> 16)) & 7) < eighths;
    }

    private synchronized void feedback(boolean useful) {
        if (useful) used++; else lost++;
        if (used + lost < 24) return;
        if (lost >= 16) pause(System.nanoTime());
        else if (lost >= 8 || lastGpuMicros > 2400) eighths = Math.max(1, eighths / 2);
        else if (lost <= 2 && used >= 22) eighths = Math.min(4, eighths + 1);
        used = lost = 0;
    }

    void dispatching(long now) { lastDispatch = now; }
    void paced() { lastDispatch = 0; }

    boolean yieldToGpu(PredictionTileKey key) {
        if (key.lod() < 2 || !enabled() || owner.dirtyTiles.contains(key)) return false;
        var layout = owner.layout();
        int span = layout.tileBlocks(key.lod());
        int step = span / (SIDE - 2);
        var grid = new Grid(key.tileX() * span, key.tileZ() * span, step);
        boolean near = PredictionWorkOrder.distanceSquared(key, layout, owner.cameraBlockX, owner.cameraBlockZ) < 512*512;
        return reserve(grid, owner.meshRevision.get(), System.nanoTime(), near);
    }

    // Admission only. A deferred candidate goes back to the planner while
    // the worker is still free to start another tile. Never renew on retry.
    synchronized boolean reserve(Grid grid, long epoch, long now, boolean urgent) {
        if (epoch != revision || cooling(now)) return false;
        Ticket t = submitted.get(grid);
        if (t == null) t = waiting.get(grid);
        if (t == null) return false;
        if (!urgent && lastDispatch != 0 && now - lastDispatch < LEASE && now - t.created < LEASE) {
            yielded.increment();
            return true;
        }
        waiting.remove(grid);
        if (submitted.remove(grid) != null) feedback(false);
        reclaimed.increment();
        return false;
    }
    private final PredictionTileManager owner;
    private final LinkedHashMap<Grid, Ticket> waiting = new LinkedHashMap<>();
    private final LinkedHashMap<Grid, int[]> ready = new LinkedHashMap<>();
    private final Map<Grid, Ticket> submitted = new HashMap<>();
    private final LongAdder hits = new LongAdder(), misses = new LongAdder(), checks = new LongAdder(),
            cpuColumns = new LongAdder(), completed = new LongAdder();
    private final LongAdder rustHits = new LongAdder();
    private long revision = -1;
    private volatile boolean verified;
    volatile boolean failed;
    volatile String status = "idle";
    volatile long lastGpuMicros;

    GpuPreviewQueue(PredictionTileManager owner) { this.owner = owner; plants = new GpuPlantQueue(owner); }

    static boolean useGpu(String mode) {
        return "gpu".equals(mode) || "max".equals(mode) || "auto".equals(mode);
    }

    boolean enabled() {
        var config = VSSClientConfig.CONFIG;
        return !failed && !owner.closed && !owner.paused && owner.generationReady()
                && useGpu(config.predictionGpuMode)
                && config.isPredictionLoadingEnabled()
                && net.minecraft.world.level.Level.OVERWORLD.equals(owner.dimension);
    }

    void offer(Iterable<PredictionTileKey> keys) {
        if (!accepting()) return;
        int left = 256;
        for (var key : keys) {
            if (left-- == 0) break;
            offerShared(key);
        }
    }

    void offerShared(PredictionTileKey key) {
        if (selected(key.tileX(), key.tileZ(), key.lod(), eighths)) offer(key);
    }

    void offer(PredictionTileKey key) {
        if (key.lod() < 2 || !accepting() || owner.pending.contains(key) || owner.ready.containsKey(key) || owner.dirtyTiles.contains(key)) return;
        var layout = owner.layout();
        if (key.lod() >= layout.levelCount() || owner.sampler().initialTerrainCellAxis(key.lod()) != SIDE-2
                || PredictionWorkOrder.distanceSquared(key, layout, owner.cameraBlockX, owner.cameraBlockZ) < 512*512) return;
        int span = layout.tileBlocks(key.lod()), step = span / (SIDE-2);
        long x = (long) key.tileX() * span, z = (long) key.tileZ() * span;
        if (Math.abs(x)+span+step > 29_999_990 || Math.abs(z)+span+step > 29_999_990) return;
        enqueue(new Grid((int)x,(int)z,step), owner.meshRevision.get());
    }

    synchronized void enqueue(Grid grid, long epoch) {
        if (epoch != owner.meshRevision.get()) return;
        if (epoch != revision) {
            clearPreviews();
            revision = epoch;
        }
        if (waiting.size() >= waitingLimit || ready.containsKey(grid) || submitted.containsKey(grid)) return;
        waiting.putIfAbsent(grid, new Ticket(grid,epoch,System.nanoTime()));
    }

    long epoch() { return owner.meshRevision.get(); }
    synchronized boolean previewsPending() { return !waiting.isEmpty(); }
    synchronized boolean pending() { return !waiting.isEmpty() || display.pending() || plants.pending(); }

    synchronized List<Ticket> take(int limit) {
        var result = new ArrayList<Ticket>(limit);
        var it = waiting.values().iterator();
        while (it.hasNext() && result.size() < limit) {
            var ticket = it.next();
            it.remove();
            if (ticket.revision != owner.meshRevision.get() || System.nanoTime()-ticket.created >= LEASE) {
                stale.increment();
                continue;
            }
            submitted.put(ticket.grid, ticket);
            result.add(ticket);
        }
        return result;
    }

    synchronized void finish(List<Ticket> batch, int[] output) {
        for (int i=0; i<batch.size(); i++) {
            Ticket t = batch.get(i);
            if (submitted.get(t.grid) != t) { stale.increment(); continue; }
            submitted.remove(t.grid);
            if (t.revision != owner.meshRevision.get()) { stale.increment(); continue; }
            if (ready.size() >= 128) {
                ready.remove(ready.keySet().iterator().next());
                feedback(false);
            }
            ready.put(t.grid, Arrays.copyOfRange(output,i*AREA,(i+1)*AREA));
            completed.increment();
        }
    }

    private synchronized int[] consume(Grid grid, long epoch) {
        if (revision != epoch) return null;
        waiting.remove(grid);
        if (submitted.remove(grid) != null) feedback(false);
        return ready.remove(grid);
    }

    synchronized void clear() {
        resumeAt = 0;
        pressure = slowBatches = 0;
        paced();
        display.clear();
        plants.clear();
        clearPreviews();
    }

    private void clearPreviews() {
        used = lost = 0;
        eighths = 2;
        waiting.clear();
        submitted.clear();
        ready.clear();
        verified = false;
    }

    void fail(String message) {
        failed = true;
        status = message;
        clear();
        dev.xantha.vss.common.VSSLogger.warn("VSS GPU preview disabled for this world: " + message);
    }

    static boolean needsCpu(int height) {
        return height == DEFER;
    }

    boolean fill(int x, int z, int step, ClientColumnSample[] samples, boolean staged, BooleanSupplier current) {
        if (!enabled() || samples.length != AREA) return false;
        long epoch = owner.meshRevision.get();
        var grid = new Grid(x,z,step);
        int[] heights = consume(grid, epoch);
        if (heights != null) {
            double dx = Math.max(0, Math.max(x - owner.cameraBlockX, owner.cameraBlockX - (x + 8L*step)));
            double dz = Math.max(0, Math.max(z - owner.cameraBlockZ, owner.cameraBlockZ - (z + 8L*step)));
            if (dx*dx + dz*dz < 512*512) return false;
        }
        if (heights == null) {
            misses.increment();
            return false;
        }
        var sampler = owner.sampler();
        ClientTerrainSampler context = sampler.decorationContext();
        RustTerrainSampler rust = sampler instanceof RustTerrainSampler nativeSampler ? nativeSampler : null;
        boolean audit = !verified;
        int probe = Math.floorMod(Objects.hash(x,z,step, hits.sum()), AREA);
        var draft = samples.clone();
        var materials = rust == null ? context.previewBatch() : null;
        for (int i=0; i<AREA; i++) {
            if (!current.getAsBoolean() || owner.closed || owner.paused || epoch != owner.meshRevision.get()
                    || Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
            int h = heights[i], bx = grid.blockX(i), bz = grid.blockZ(i);
            if (h != DEFER && (h < -64 || h > 320)) {
                fail("invalid height " + h);
                return false;
            }
            if (!audit && samples[i] != null && i != probe) continue;
            if (needsCpu(h) && rust != null) {
                if (samples[i] == null) cpuColumns.increment();
                continue;
            }
            if (audit || i == probe || needsCpu(h)) {
                int reference = context.densitySurfaceY(bx,bz);
                if (!needsCpu(h)) {
                    checks.increment();
                    if (h != reference) {
                        fail("height mismatch " + h + " vs " + reference);
                        return false;
                    }
                } else cpuColumns.increment();
                h = reference;
            }
            if (rust != null || samples[i] != null) continue;
            var sample = context.gpuPreview(bx,bz,h,materials);
            draft[i] = staged ? PredictionSurfaceRefinement.basic(sample) : sample;
        }
        if (rust != null) {
            try {
                rust.sampleHeightGrid(grid, heights, draft, () -> !owner.closed && !owner.paused
                        && epoch == owner.meshRevision.get() && current.getAsBoolean());
            } catch (UnsatisfiedLinkError olderLibrary) {
                fail("native library lacks previewHeightPoints");
                return false;
            } catch (IllegalArgumentException | IllegalStateException failure) {
                if (failure instanceof java.util.concurrent.CancellationException cancelled) throw cancelled;
                fail("native height preview: " + failure.getMessage());
                return false;
            }
            if (staged) for (int i=0; i<AREA; i++)
                if (samples[i] == null) draft[i] = PredictionSurfaceRefinement.basic(draft[i]);
        }
        if (!enabled() || owner.sampler() != sampler || !current.getAsBoolean()
                || epoch != owner.meshRevision.get() || Thread.currentThread().isInterrupted()) return false;
        verified = true;
        System.arraycopy(draft,0,samples,0,AREA);
        if (rust != null) rustHits.increment();
        hits.increment();
        feedback(true);
        return true;
    }

    synchronized Map<String,Object> snapshot() {
        var stats = new LinkedHashMap<String,Object>();
        stats.put("targetShare",cooling(System.nanoTime()) ? 0.0 : eighths / 8.0);
        stats.put("cooldowns",pauses);
        stats.put("consumedShare",hits.sum() / (double)Math.max(1,hits.sum()+misses.sum()));
        stats.put("yielded",yielded.sum());
        stats.put("reclaimed",reclaimed.sum());
        stats.put("stale",stale.sum());
        stats.put("inFlight",submitted.size());
        stats.put("display",display.snapshot());
        stats.put("plants",plants.snapshot());
        stats.putAll(Map.of("status",status,"queued",waiting.size(),"ready",ready.size(),"completed",completed.sum(),
                "hits",hits.sum(),"rustHits",rustHits.sum(),"misses",misses.sum(),"checked",checks.sum(),"cpuColumns",cpuColumns.sum(),
                "lastGpuMicros",lastGpuMicros));
        return stats;
    }
}
