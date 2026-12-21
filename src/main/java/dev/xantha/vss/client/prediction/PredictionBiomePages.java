package dev.xantha.vss.client.prediction;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;

/** Whole quart palettes outlive heavy surface results. Never reorder the biome source's queries. */
final class PredictionBiomePages {
    private final LinkedHashMap<Long, Page> pages = new LinkedHashMap<>(64, .75f, true);
    private final int minY, height;
    private final long budget;
    private long bytes;
    private boolean closed;
    final LongAdder restores = new LongAdder(), neighborHits = new LongAdder();

    PredictionBiomePages(int minY, int maxY, long budget) {
        this.minY = minY;
        height = maxY - minY + 1;
        this.budget = budget;
    }

    private static long key(int cx, int cz) { return (long) cx << 32 | cz & 0xffffffffL; }
    synchronized Page begin(int cx, int cz) {
        var existing = pages.get(key(cx, cz));
        if (existing != null) return existing;
        return new Page(cx, cz, minY, height);
    }
    synchronized void publish(Page page) {
        if (closed) return;
        if (page.ready) { restores.increment(); return; }
        if (page.filled != 16 * page.height || page.overflow) return;
        page.palette = Arrays.copyOf(page.palette, page.used);
        page.compact();
        page.ready = true;
        if (pages.putIfAbsent(key(page.cx, page.cz), page) != null) return;
        bytes += page.bytes();
        while (bytes > budget) bytes -= pages.remove(pages.keySet().iterator().next()).bytes();
    }
    synchronized long bytes() { return bytes; }
    synchronized void close() { closed = true; pages.clear(); bytes = 0; }

    /** One immutable snapshot for each adjacent chunk instead of a lock per surface-rule query. */
    synchronized Page[] neighbors(int cx, int cz) {
        Page[] result = new Page[9];
        for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) {
            if (dx != 0 || dz != 0) result[(dz+1)*3+dx+1] = pages.get(key(cx+dx, cz+dz));
        }
        return result;
    }
    Holder<Biome> neighbor(Page[] pages, int dx, int dz, int x, int y, int z) {
        if (dx < -1 || dx > 1 || dz < -1 || dz > 1 || y < minY || y >= minY + height) return null;
        var page = pages[(dz+1)*3+dx+1];
        if (page == null) return null;
        neighborHits.increment();
        return page.at(x,y,z);
    }

    static final class Page {
        private final int cx, cz, minY, height;
        private byte[] ids;
        private int bits = 8;
        @SuppressWarnings("unchecked")
        private Holder<Biome>[] palette = (Holder<Biome>[]) new Holder<?>[4];
        private int used, filled;
        private boolean overflow, ready;
        Page(int cx, int cz, int minY, int height) {
            this.cx = cx; this.cz = cz; this.minY = minY; this.height = height;
            // One presence bit per quart until a second distinct holder appears.
            ids = new byte[2 * height];
        }
        private void expandPresence() {
            byte[] expanded = new byte[16 * height];
            for (int i = 0; i < ids.length; i++) {
                int mask = ids[i] & 255;
                while (mask != 0) {
                    expanded[i * 8 + Integer.numberOfTrailingZeros(mask)] = 1;
                    mask &= mask - 1;
                }
            }
            ids = expanded;
        }
        long bytes() { return 192L + ids.length + 8L * used; }
        private int index(int x,int y,int z) { return (y-minY)*16 + (z&3)*4 + (x&3); }
        // Until every quart has been visited, zero is the missing sentinel. Once
        // published the page is immutable, so compact palettes can use ID zero.
        private void compact() {
            if (used > 16) return; // Keep the original one-based byte IDs.
            bits = used == 1 ? 0 : used == 2 ? 1 : used <= 4 ? 2 : 4;
            if (bits == 0) {
                ids = EMPTY;
                return;
            }
            byte[] packed = new byte[ids.length * bits / 8]; // 16 quarts per Y
            for (int i=0; i<ids.length; i++) {
                int bit = i * bits;
                packed[bit >>> 3] |= (byte)((ids[i] - 1) << (bit & 7));
            }
            ids = packed;
        }
        private static final byte[] EMPTY = new byte[0];
        private Holder<Biome> at(int x,int y,int z) {
            if (bits == 0) return palette[0];
            int i = index(x,y,z);
            if (bits == 8) return palette[(ids[i] & 255)-1];
            int bit = i * bits;
            return palette[(ids[bit >>> 3] >>> (bit & 7)) & ((1 << bits)-1)];
        }
        Holder<Biome> resolve(ClientTerrainSampler context, int x, int y, int z) {
            if ((x >> 2) != cx || (z >> 2) != cz || y < minY || y >= minY + height)
                return context.noiseBiome(x,y,z);
            if (ready) return at(x,y,z);
            var biome = context.noiseBiome(x,y,z);
            if (overflow || biome == null) return biome;
            int id = 0;
            while (id < used && palette[id] != biome) id++;
            if (id == used) {
                if (used == 1) expandPresence();
                if (used == 255) { overflow = true; return biome; }
                if (used == palette.length) palette = Arrays.copyOf(palette, used * 2);
                palette[used++] = biome;
            }
            int slot = index(x,y,z);
            if (used == 1) {
                int mask = 1 << (slot & 7);
                if ((ids[slot >>> 3] & mask) == 0) filled++;
                ids[slot >>> 3] |= (byte) mask;
                return biome;
            }
            if (ids[slot] == 0) filled++;
            ids[slot] = (byte)(id + 1);
            return biome;
        }
    }
}
