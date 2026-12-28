package dev.xantha.vss.client.prediction;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Worker-only authoritative fallback. Immutable columns and area mips share a bounded decode cache. */
final class PredictionCapturedTerrain {
    static final int LEVELS = 12;
    static final long MAX_BYTES = 16L * 1024 * 1024;
    static final int MAX_ENTRIES = 4096;
    private final PredictionDiskCache disk;
    private final boolean fullColumns;
    private final int minY;
    private final long limit;
    private final Map<PredictionDiskCache.Key, Node> cache = new LinkedHashMap<>(128, .75F, true);
    private final Map<PredictionDiskCache.Key, Boolean> regions = new LinkedHashMap<>(32, .75F, true);
    private final Map<PredictionDiskCache.Key, java.util.concurrent.CompletableFuture<Node>> decoding = new java.util.HashMap<>();
    private volatile boolean available;
    private long bytes;
    private long updates, reads, evictions, coalescedReads, generation, refusedBatches;

    PredictionCapturedTerrain(PredictionDiskCache disk) { this(disk, MAX_BYTES); }
    PredictionCapturedTerrain(PredictionDiskCache disk, long limit) { this(disk, limit, null); }
    PredictionCapturedTerrain(PredictionDiskCache disk, long limit, ClientTerrainSampler sampler) {
        fullColumns = sampler != null && sampler.providesFullColumns();
        minY = fullColumns ? sampler.profile().minY() : 0;
        this.disk = disk; this.limit = limit; this.available = disk != null && disk.hasCapturedTerrain();
    }

    /** Exact integer totals avoid accumulating rounding error through repeated mip reductions. */
    record Summary(long count, long surface, long fluid, long wet, long solid, ClientColumnSample material) {
        static Summary of(ClientColumnSample sample) {
            return new Summary(1, sample.surfaceY(), sample.fluidY(), sample.hasFluid() ? 1 : 0,
                    sample.hasSurface() ? 1 : 0, material(sample));
        }
        private static ClientColumnSample material(ClientColumnSample s) {
            return material(s, s);
        }
        private static ClientColumnSample material(ClientColumnSample s, ClientColumnSample liquid) {
            return new ClientColumnSample(s.surfaceY(), Math.max(s.fluidY(), liquid.fluidY()), s.biomeIndex(), s.topBlockIndex(), 0, 0, 0, 0,
                    liquid.fluid(), (s.flags() & (ClientColumnSample.FLAG_SNOW | ClientColumnSample.FLAG_ICE
                            | ClientColumnSample.FLAG_NO_SURFACE)) | ClientColumnSample.FLAG_CAPTURED
                            | (liquid.flags() & ClientColumnSample.FLAG_ICE) | ClientColumnSample.FLAG_SURFACE_ONLY, 0, s.underBlockIndex(), s.deepBlockIndex(),
                    ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN,
                    ClientColumnSample.NO_SPAN);
        }
        static Summary combine(Summary[] values) {
            long count = 0, surface = 0, fluid = 0, wet = 0, solid = 0;
            ClientColumnSample material = null;
            ClientColumnSample liquid = null;
            for (Summary value : values) if (value != null) {
                count += value.count; surface += value.surface; fluid += value.fluid;
                wet += value.wet; solid += value.solid;
                if (material == null || value.material.surfaceY() < material.surfaceY()) material = value.material;
                if (liquid == null && value.wet > 0 && value.material.fluid() != 0) liquid = value.material;
            }
            return count == 0 ? null : new Summary(count, surface, fluid, wet, solid,
                    liquid == null ? material : material(material, liquid));
        }
        static Summary columns(ClientColumnSample[] columns) {
            long surface=0,fluid=0,wet=0,solid=0;
            ClientColumnSample material=null,liquid=null;
            for(var sample:columns) {
                surface+=sample.surfaceY();fluid+=sample.fluidY();
                wet+=sample.hasFluid()?1:0;solid+=sample.hasSurface()?1:0;
                if(material==null || sample.surfaceY()<material.surfaceY())material=sample;
                if(liquid==null && sample.hasFluid() && sample.fluid()!=0)liquid=sample;
            }
            return material==null?null:new Summary(columns.length,surface,fluid,wet,solid,
                    material(material,liquid==null?material:liquid));
        }
        ClientColumnSample sample(ClientColumnSample fallback, long area) {
            long missing = Math.max(0, area - count);
            int y = (int) Math.floorDiv(surface + missing * fallback.surfaceY() + area / 2, area);
            int waterY = (int) Math.floorDiv(fluid + missing * fallback.fluidY() + area / 2, area);
            boolean water = wet + (fallback.hasFluid() ? missing : 0) > area / 2;
            boolean ground = solid + (fallback.hasSurface() ? missing : 0) != 0;
            var source = material.hasSurface() || missing == 0 ? material : fallback;
            int flags = ClientColumnSample.FLAG_CAPTURED | ClientColumnSample.FLAG_SURFACE_ONLY
                    | ClientColumnSample.FLAG_CAPTURE_MIP | (ground ? 0 : ClientColumnSample.FLAG_NO_SURFACE);
            if (water && source.ice()) flags |= ClientColumnSample.FLAG_ICE;
            return new ClientColumnSample(y, water ? Math.max(y, waterY) : y, source.biomeIndex(),
                    ground ? source.topBlockIndex() : ClientColumnSample.NO_BLOCK, 0, 0, 0, 0,
                    water ? (source.fluid() == 0 ? fallback.fluid() : source.fluid()) : 0, flags, 0,
                    source.underBlockIndex(), source.deepBlockIndex(), ClientColumnSample.NO_SPAN,
                    ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN, ClientColumnSample.NO_SPAN);
        }
    }

    static final class Node {
        final ClientColumnSample[] columns;
        final Summary[] children;
        final Summary summary;
        final long bytes;
        Node(ClientColumnSample[] columns, Summary[] children) {
            this.columns = columns; this.children = children;
            if (columns != null) {
                long size = 64L + columns.length * 112L;
                for (var column : columns) {
                    if (column.volume() != null) size += column.volume().bytes();
                }
                summary = Summary.columns(columns); bytes = size;
            } else { summary = Summary.combine(children); bytes = 1024; }
        }
        void write(DataOutputStream output, PredictionCacheMappings mappings, PredictionBlockMappings blockMappings) throws IOException {
            output.writeBoolean(columns != null);
            ClientColumnSample[] samples = columns != null ? columns
                    : Arrays.stream(children).filter(java.util.Objects::nonNull).map(Summary::material)
                            .toArray(ClientColumnSample[]::new);
            writeSamples(output, samples, mappings, blockMappings);
            if (columns == null) for (Summary child : children) {
                output.writeBoolean(child != null);
                if (child != null) {
                    output.writeLong(child.count); output.writeLong(child.surface); output.writeLong(child.fluid);
                    output.writeLong(child.wet); output.writeLong(child.solid);
                }
            }
        }
        static Node read(DataInputStream input, PredictionCacheMappings mappings, PredictionBlockMappings blockMappings) throws IOException {
            boolean leaf = input.readBoolean();
            ClientColumnSample[] columns = readSamples(input, mappings, blockMappings);
            if (leaf) {
                if (columns.length != 256) throw new IOException("capture column count");
                return new Node(columns, null);
            }
            if (columns.length > 4) throw new IOException("capture children count");
            Summary[] children = new Summary[4];
            int index = 0;
            for (int i = 0; i < 4; i++) if (input.readBoolean()) {
                if (index >= columns.length) throw new IOException("capture child palette");
                long count = input.readLong(), y = input.readLong(), water = input.readLong();
                long wet = input.readLong(), solid = input.readLong();
                if (count <= 0 || count > (256L << (LEVELS * 2)) || wet < 0 || wet > count
                        || solid < 0 || solid > count || Math.abs(y) > count * 1_000_000L
                        || Math.abs(water) > count * 1_000_000L) throw new IOException("capture summary range");
                children[i] = new Summary(count, y, water, wet, solid, columns[index++]);
            }
            if (index != columns.length) throw new IOException("capture child count");
            return new Node(null, children);
        }
    }

    /** One complete chunk of captured columns, row by row from its north-west corner. */
    record Column(int chunkX, int chunkZ, ClientColumnSample[] samples) {
        Column {
            if (samples.length != 256 || Arrays.stream(samples).anyMatch(s -> s == null || !s.captured()))
                throw new IllegalArgumentException("complete authoritative capture required");
        }
    }
    /** What putAhead has stored and put has not reported yet, by leaf. */
    private record Ahead(ClientColumnSample[] samples, boolean changed) { }
    private final Map<PredictionDiskCache.Key, Ahead> ahead = new java.util.HashMap<>();

    /**
     * One serialized capture lane calls this. No manager/render lock is held during IO.
     * Returns after the column is stored whole; true when that changed its ground or an area mip.
     */
    boolean put(int chunkX, int chunkZ, ClientColumnSample[] samples) {
        Ahead stored;
        synchronized (this) { stored = ahead.remove(key(chunkX, chunkZ, 0)); }
        if (stored != null && stored.samples == samples) return stored.changed;
        return store(List.of(new Column(chunkX, chunkZ, samples)))[0];
    }

    /** Stores several columns with one commit. Each of them still gets its own {@link #put}, which reports it. */
    void putAhead(List<Column> columns) {
        boolean[] changed;
        try { changed = store(columns); }
        catch (RuntimeException refused) {
            // Nothing is visible yet. The put of each column now stores it alone, meets the cause again and reports it.
            synchronized (this) { refusedBatches++; }
            return;
        }
        synchronized (this) {
            for (int i = 0; i < changed.length; i++) {
                var column = columns.get(i);
                ahead.put(key(column.chunkX, column.chunkZ, 0), new Ahead(column.samples, changed[i]));
            }
        }
    }

    private boolean[] store(List<Column> columns) {
        available = true;
        var nodes = new LinkedHashMap<PredictionDiskCache.Key, Node>();
        var changed = new boolean[columns.size()];
        for (int i = 0; i < changed.length; i++) changed[i] = stage(nodes, columns.get(i));
        save(nodes);
        synchronized (this) { for (boolean one : changed) if (one) updates++; }
        return changed;
    }

    /** Adds the nodes that a column changes. A mip it shares with an earlier column of the batch is replaced, not repeated. */
    private boolean stage(Map<PredictionDiskCache.Key, Node> nodes, Column column) {
        if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
        int chunkX = column.chunkX, chunkZ = column.chunkZ;
        var key = key(chunkX, chunkZ, 0);
        Node node = staged(nodes, key);
        boolean changed = node == null || !Arrays.equals(node.columns, column.samples);
        if (changed) nodes.put(key, node = new Node(column.samples.clone(), null));
        for (int level = 1; level <= LEVELS; level++) {
            int child = ((chunkX >> (level - 1)) & 1) | (((chunkZ >> (level - 1)) & 1) << 1);
            key = key(chunkX >> level, chunkZ >> level, level);
            Node parent = staged(nodes, key);
            if (parent != null && java.util.Objects.equals(parent.children[child], node.summary)) {
                node = parent;
                continue;
            }
            Summary[] children = parent == null ? new Summary[4] : parent.children.clone();
            children[child] = node.summary;
            nodes.put(key, node = new Node(null, children)); changed = true;
        }
        return changed;
    }

    private Node staged(Map<PredictionDiskCache.Key, Node> nodes, PredictionDiskCache.Key key) {
        Node node = nodes.get(key);
        return node == null ? get(key) : node;
    }

    // One grid worker walks contiguous runs of the same immutable capture. Cache misses too.
    // Publish invalidation after each leaf write, including writes during an in-flight read.
    private volatile long leafRevision;
    final class GridReader {
        private long revision = -1;
        private int chunkX, chunkZ;
        private Node leaf;

        private Node read(int x, int z) {
            if (!available) return null;
            long stamp = leafRevision;
            if (revision != stamp || chunkX != x >> 4 || chunkZ != z >> 4) {
                Node current = get(key(x >> 4, z >> 4, 0));
                chunkX = x >> 4;
                chunkZ = z >> 4;
                leaf = current;
                revision = stamp;
            }
            return leaf;
        }

        ClientColumnSample exact(int x, int z) {
            Node node = read(x, z);
            return node == null ? null : node.columns[(z & 15) * 16 + (x & 15)];
        }
    }

    /** The stored samples of a chunk, in the order of {@link Column}, or null. Shared: never modify them. */
    ClientColumnSample[] column(int chunkX, int chunkZ) {
        Node node = get(key(chunkX, chunkZ, 0));
        return node == null ? null : node.columns;
    }

    ClientColumnSample exact(int x, int z) {
        if (!available) return null;
        Node node = get(key(Math.floorDiv(x, 16), Math.floorDiv(z, 16), 0));
        return node == null ? null : node.columns[Math.floorMod(z, 16) * 16 + Math.floorMod(x, 16)];
    }

    /** Area ownership follows the mesher's north-west column, including negative coordinates. */
    ClientColumnSample sample(int x, int z, int step, ClientColumnSample fallback) {
        return sample(x, z, step, fallback, null);
    }

    /** A non-null seed suppresses the provider's query, so apply the same test on final overlay. */
    ClientColumnSample gridSeed(ClientColumnSample s) {
        if (!fullColumns || s == null || PredictionExteriorColumns.interiorVolume(s)) return s;
        if (s.floating() && (s.flags() & (PredictionWallEvidence.CHECKED | PredictionExteriorColumns.CHECKED)) == 0)
            return s;
        // An empty capture without runs cannot distinguish an island's void from missing ground.
        if ((s.flags() & PredictionWallEvidence.CAPTURED_OCCUPANCY) == 0
                || (s.hasLowerSpan() ? s.lowerBottom() : s.surfaceBottom()) <= minY) return null;
        // The occupancy walk stops after the second span. Only a profile reaching the
        // dimension floor can rule out another stratum below those two ledges.
        if (s.hasLowerSpan()) {
            if (s.spanFloor() != minY || (s.flags() & PredictionExteriorColumns.CHECKED) == 0) return null;
            // Retained spans keep the checked floor after the profile itself is removed.
            if (s.volume() != null && s.volume().size() != 2) return null;
        }
        // Keep the measured spans, dropping the cliff profile's assumed rock below its probe.
        return PredictionExteriorColumns.profiled(s) ? PredictionExteriorColumns.withProfile(s, null, minY) : s;
    }

    ClientColumnSample sample(int x, int z, int step, ClientColumnSample fallback, GridReader reader) {
        if (!available) return fallback;
        if ((fallback.flags() & ClientColumnSample.FLAG_CAPTURE_MIP) != 0) return fallback;
        if (step <= 1) {
            var exact = gridSeed(reader == null ? exact(x, z) : reader.exact(x, z));
            return exact == null ? fallback : exact;
        }
        if ((step & (step - 1)) != 0 || step > (16 << LEVELS)) return fallback;
        long area = (long) step * step;
        Summary summary;
        if (step < 16) {
            Node leaf = reader == null ? get(key(x >> 4, z >> 4, 0)) : reader.read(x, z);
            if (leaf == null) return fallback;
            int sx = Math.floorMod(Math.floorDiv(x, step) * step, 16);
            int sz = Math.floorMod(Math.floorDiv(z, step) * step, 16);
            long y = 0, water = 0, wet = 0, solid = 0;
            ClientColumnSample material = leaf.columns[sz * 16 + sx];
            if (fullColumns) {
                var anchor = gridSeed(material);
                return anchor == null ? fallback : anchor;
            }
            ClientColumnSample liquid = null;
            for (int dz = 0; dz < step; dz++) for (int dx = 0; dx < step; dx++) {
                var s = leaf.columns[(sz + dz) * 16 + sx + dx];
                y += s.surfaceY(); water += s.fluidY(); wet += s.hasFluid() ? 1 : 0; solid += s.hasSurface() ? 1 : 0;
                if (s.surfaceY() < material.surfaceY()) material = s;
                if (liquid == null && s.hasFluid()) liquid = s;
            }
            summary = new Summary(area, y, water, wet, solid,
                    Summary.material(material, liquid == null ? material : liquid));
        } else {
            // Whole-chunk summaries contain heights only and would fill the air under islands.
            if (fullColumns) return fallback;
            int level = Integer.numberOfTrailingZeros(step) - 4;
            Node node = get(key(Math.floorDiv(x, step), Math.floorDiv(z, step), level));
            summary = node == null ? null : node.summary;
        }
        return summary == null ? fallback : summary.sample(fallback, area);
    }

    private static PredictionDiskCache.Key key(int x, int z, int level) {
        return new PredictionDiskCache.Key(3, x, z, level);
    }
    private Node get(PredictionDiskCache.Key key) {
        if (!available) return null;
        synchronized (this) { if (cache.containsKey(key)) return cache.get(key); }
        // An absent region proves all its 1024 cells absent. Do not fill the node
        // cache with thousands of redundant misses and evict actual captures.
        if (disk == null || !regionPresent(key)) return null;
        java.util.concurrent.CompletableFuture<Node> flight;boolean owner=false;long stamp;
        synchronized (this) {
            if (cache.containsKey(key)) return cache.get(key);
            stamp=generation;flight=decoding.get(key);
            if(flight==null) {flight=new java.util.concurrent.CompletableFuture<>();decoding.put(key,flight);owner=true;}
            else coalescedReads++;
        }
        if(!owner)return flight.join();
        try {
            Node value;
            try(var lease=disk.lease(key)) {value=disk.readCapturedNode(lease);}
            synchronized(this) {
                if(stamp!=generation)value=null;
                else if(flight.isDone())value=flight.getNow(null); // a newer capture wins even after eviction
                else if(cache.containsKey(key))value=cache.get(key);
                else {reads++;retain(key,value);}
                flight.complete(value);
            }
            return value;
        } catch(Throwable failure) {flight.completeExceptionally(failure);throw failure;}
        finally {synchronized(this) {decoding.remove(key,flight);}}
    }
    /** Stores all nodes or throws; readers see none of them before all are durable. */
    private void save(Map<PredictionDiskCache.Key, Node> nodes) {
        // Persist before eviction: dropping a decoded leaf must not drop the only real copy.
        if (disk != null && !nodes.isEmpty()) try (var records = disk.encodeCaptured(nodes)) {
            if (!disk.commitCaptured(records)) {
                // Closing the tile manager interrupts this worker and releases the cache's leases mid-write.
                if (Thread.currentThread().isInterrupted() || !records.valid())
                    throw new java.util.concurrent.CancellationException("capture persistence cancelled");
                throw new IllegalStateException("capture persistence failed");
            }
        }
        synchronized (this) {
            for (var entry : nodes.entrySet()) {
                var key = entry.getKey();
                regions.put(regionKey(key), true);
                trimRegions();
                retain(key, entry.getValue());
                if (key.detail() == 0) leafRevision++;
                var flight=decoding.get(key);
                if(flight!=null)flight.complete(entry.getValue());
            }
        }
    }
    private static PredictionDiskCache.Key regionKey(PredictionDiskCache.Key key) {
        return key(key.x() >> 5, key.z() >> 5, key.detail());
    }
    private boolean regionPresent(PredictionDiskCache.Key key) {
        var region = regionKey(key);
        synchronized (this) { if (regions.containsKey(region)) return regions.get(region); }
        boolean found = disk.hasCapturedRegion(key);
        synchronized (this) {
            // A capture can create the file while a reader probes it.
            if (Boolean.TRUE.equals(regions.get(region))) return true;
            regions.put(region, found); trimRegions();
        }
        return found;
    }
    private void trimRegions() {
        while (regions.size() > 256) regions.remove(regions.keySet().iterator().next());
    }
    private void retain(PredictionDiskCache.Key key, Node node) {
        Node old = cache.put(key, node);
        bytes += (node == null ? 0 : node.bytes) - (old == null ? 0 : old.bytes);
        while (bytes > limit || cache.size() > MAX_ENTRIES) {
            var iterator = cache.entrySet().iterator();
            var entry = iterator.next();
            bytes -= entry.getValue() == null ? 0 : entry.getValue().bytes;
            iterator.remove(); evictions++;
        }
    }
    synchronized long bytes() { return bytes; }
    synchronized String diagnostics() {
        return "captures={bytes=" + bytes + ",entries=" + cache.size() + ",updates=" + updates
                + ",reads=" + reads + ",evictions=" + evictions + ",coalescedReads="+coalescedReads+",decoding="+decoding.size()
                + ",refusedBatches=" + refusedBatches + "}";
    }
    synchronized void clear() { generation++; cache.clear(); leafRevision++; regions.clear();decoding.clear(); ahead.clear(); bytes = 0; }

    private static void writeSamples(DataOutputStream out, ClientColumnSample[] samples,
                                     PredictionCacheMappings mappings, PredictionBlockMappings blockMappings) throws IOException {
        out.writeInt(samples.length);
        Map<Integer, Integer> blocks = new LinkedHashMap<>(), biomes = new LinkedHashMap<>();
        for (var s : samples) {
            biomes.computeIfAbsent(s.biomeIndex(), ignored -> biomes.size());
            for (int b : new int[]{s.topBlockIndex(), s.underBlockIndex(), s.deepBlockIndex()})
                blocks.computeIfAbsent(b, ignored -> blocks.size());
            if (s.volume() != null) for (int i = 0; i < s.volume().size(); i++)
                blocks.computeIfAbsent(s.volume().block(i), ignored -> blocks.size());
        }
        out.writeBoolean(mappings != null); out.writeInt(biomes.size());
        for (int biome : biomes.keySet()) { if (mappings == null) out.writeInt(biome); else out.writeUTF(mappings.biomeName(biome)); }
        out.writeInt(blocks.size());
        for (int block : blocks.keySet()) out.writeUTF(blockMappings.name(block));
        for (var sample : samples) PredictionSampleStore.writeSample(out,
                PredictionSampleStore.remap(sample, biomes::get, blocks::get));
    }
    private static ClientColumnSample[] readSamples(DataInputStream in, PredictionCacheMappings mappings, PredictionBlockMappings blockMappings) throws IOException {
        int count = bound(in.readInt(), 256);
        boolean named = in.readBoolean();
        if (named && mappings == null) throw new IOException("capture biome mapping unavailable");
        int[] biomes = new int[bound(in.readInt(), 256)];
        for (int i = 0; i < biomes.length; i++) biomes[i] = named ? mappings.biomeId(in.readUTF()) : in.readInt();
        int[] blocks = new int[bound(in.readInt(), 65536)];
        for (int i = 0; i < blocks.length; i++) blocks[i] = blockMappings.id(in.readUTF());
        ClientColumnSample[] result = new ClientColumnSample[count];
        PredictionSampleStore.IdMapper biome=id->biomes[index(id,biomes.length)],block=id->blocks[index(id,blocks.length)];
        for (int i = 0; i < count; i++) {
            result[i] = PredictionSampleStore.readSample(in,true,biome,block);
            if (!result[i].captured()) throw new IOException("non-authoritative capture");
        }
        return result;
    }
    private static int bound(int value, int max) throws IOException {
        if (value < 0 || value > max) throw new IOException("capture palette size");
        return value;
    }
    private static int index(int value, int size) throws IOException {
        if (value < 0 || value >= size) throw new IOException("capture palette index");
        return value;
    }
}
