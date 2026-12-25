package dev.xantha.vss.compat;

import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;

/** Small, immutable snapshots of native occupancy for the spyglass. Never keep a WorldSection. */
public final class VoxyRangeCache {
    private static final ThreadPoolExecutor WORKER = new ThreadPoolExecutor(0, 1, 15, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(48), job -> {
                Thread t = new Thread(job, "vss-spyglass");
                t.setDaemon(true);
                t.setPriority(Thread.NORM_PRIORITY - 1);
                return t;
            });
    public static final Section UNKNOWN = new Section(new BitSet(), 0);

    public static final class Section {
        private final BitSet solid;
        private final int known;
        Section(BitSet solid, int known) { this.solid = solid; this.known = known; }

        /** Positive for a solid hit, zero for authoritative empty/fluid, negative for unknown. */
        public int sample(int x, int y, int z) {
            int i = (y & 31) << 10 | (z & 31) << 5 | (x & 31);
            if (solid.get(i)) return 1;
            return (known & VoxyPredictionBridge.octantBit(i)) == 0 ? -1 : 0;
        }
    }

    interface States { BlockState get(int id) throws ReflectiveOperationException; }
    interface Loader { Section read(long key) throws ReflectiveOperationException; }

    static Section decode(VoxyRenderAccess.Voxels voxels, States states, VoxyPredictionBridge.RealColumn coverage,
                          int sx, int sy, int sz) throws ReflectiveOperationException {
        int mask = 0;
        for (int i = 0; i < 8; i++)
            if (coverage.containsSectionAtLod(sx * 2 + (i & 1), sy * 2 + (i >> 2), sz * 2 + (i >> 1 & 1), 0))
                mask |= 1 << i;
        BitSet solid = new BitSet();
        if (voxels != null) {
            Map<Integer, Boolean> palette = new HashMap<>();
            int count = voxels.data() == null ? 1 : 32768;
            for (int i = 0; i < count; i++) {
                int id = (int)(voxels.get(i) >>> 27) & 0xfffff;
                if (id == 0) continue;
                mask |= count == 1 ? 255 : VoxyPredictionBridge.octantBit(i);
                Boolean hit = palette.get(id);
                if (hit == null) {
                    BlockState block = states.get(id);
                    hit = block != null && !block.isAir() && !(block.getBlock() instanceof LiquidBlock);
                    palette.put(id, hit);
                }
                if (hit) solid.set(i, count == 1 ? 32768 : i + 1);
            }
        }
        return mask == 0 ? UNKNOWN : new Section(solid, mask);
    }

    private final Loader loader;
    private final LinkedHashMap<Long, Section> cache = new LinkedHashMap<>(128, .75f, true);
    private final Map<Long, Object> pending = new HashMap<>();

    VoxyRangeCache(Loader loader) { this.loader = loader; }

    private volatile boolean used;
    boolean used() { return used; }
    synchronized void clear() { pending.clear(); cache.clear(); used = false; }
    synchronized void invalidate(long key) { pending.remove(key); cache.remove(key); }

    // Null means pending. Do not shoot through a closer unread section into a distant hill.
    synchronized Section lookup(long key) {
        used = true;
        Section value = cache.get(key);
        if (value != null || pending.containsKey(key)) return value;
        Object ticket = new Object();
        pending.put(key, ticket);
        try {
            WORKER.execute(() -> {
                Section result = UNKNOWN;
                try { result = loader.read(key); }
                catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) { }
                synchronized (this) {
                    if (!pending.remove(key, ticket)) return;
                    cache.put(key, result);
                    if (cache.size() > 128) cache.remove(cache.keySet().iterator().next());
                }
            });
        } catch (RejectedExecutionException full) { pending.remove(key); }
        return null;
    }
}
