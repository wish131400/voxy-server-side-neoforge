package dev.xantha.vss.client.prediction;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2LongOpenHashMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongPredicate;
import java.util.function.Supplier;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;

/** Chunk-local fine occupancy weights shared by aligned prediction LODs. */
final class PredictionFarProjection {
    private static final int CHUNK = 16;
    private static final int FINE = 4;
    private static final long CACHE_BYTES = 8L << 20;
    private final PredictionSharedCache<TemplateKey, Geometry> templates =
            new PredictionSharedCache<>(512, CACHE_BYTES, Geometry::bytes);
    private final PredictionSharedCache<OccupancyKey, Occupancy> resolved =
            new PredictionSharedCache<>(4096, CACHE_BYTES, Occupancy::bytes);
    private final PredictionSharedCache<ReductionKey, PredictionVoxyBoxes> reductions =
            new PredictionSharedCache<>(4096, CACHE_BYTES, PredictionVoxyBoxes::bytes);
    private final AtomicLong ids = new AtomicLong();
    private final PredictionSharedCache<Phase, Stencil> stencils =
            new PredictionSharedCache<>(2048, CACHE_BYTES, Stencil::bytes);
    // A collision can only cause early admission or eviction. Cache lookup still compares every placement.
    private final java.util.concurrent.atomic.AtomicIntegerArray seen = new java.util.concurrent.atomic.AtomicIntegerArray(65536);
    private final java.util.concurrent.atomic.LongAdder bypasses = new java.util.concurrent.atomic.LongAdder();

    private boolean repeated(int hash) {
        int mixed = hash * 0x9e3779b9;
        int slot = mixed >>> 16;
        int tag = (mixed & 65535) + 1;
        return seen.get(slot) == tag || seen.getAndSet(slot, tag) == tag;
    }

    private record TemplateKey(PredictionFarDecoration.Template template, int rotation) {
        @Override public boolean equals(Object other) {
            return other instanceof TemplateKey k && template == k.template && rotation == k.rotation;
        }
        @Override public int hashCode() {
            return System.identityHashCode(template) * 31 + rotation;
        }
    }

    /** Sort by horizontal column once, preserving source order within a column. */
    private static final class Geometry {
        final PredictionFarDecoration.Span[] spans;
        final int[] logIndices;
        final int[] logs;
        final int[] stateIds;
        final boolean[] leaves;
        final int minX, minZ, maxX, maxZ;

        Geometry(List<PredictionFarDecoration.Span> source) {
            spans = source.toArray(PredictionFarDecoration.Span[]::new);
            Arrays.sort(spans, Comparator.comparingInt(PredictionFarDecoration.Span::z)
                    .thenComparingInt(PredictionFarDecoration.Span::x));
            int x0 = Integer.MAX_VALUE, z0 = Integer.MAX_VALUE;
            int x1 = Integer.MIN_VALUE, z1 = Integer.MIN_VALUE;
            var groundLogs = new it.unimi.dsi.fastutil.ints.IntArrayList();
            logIndices = new int[spans.length];
            stateIds = new int[spans.length];
            leaves = new boolean[spans.length];
            Arrays.fill(logIndices, -1);
            for (int i = 0; i < spans.length; i++) {
                var s = spans[i];
                stateIds[i] = net.minecraft.world.level.block.Block.getId(s.state());
                leaves[i] = s.state().is(BlockTags.LEAVES);
                x0 = Math.min(x0, s.x());
                x1 = Math.max(x1, s.x());
                z0 = Math.min(z0, s.z());
                z1 = Math.max(z1, s.z());
                if (s.bottom() == 0 && s.state().is(BlockTags.LOGS)) {
                    logIndices[i] = groundLogs.size();
                    groundLogs.add(i);
                }
            }
            logs = groundLogs.toIntArray();
            minX = x0; minZ = z0; maxX = x1; maxZ = z1;
        }

        int start(int z) {
            int low = 0, high = spans.length;
            while (low < high) {
                int middle = (low + high) >>> 1;
                if (spans[middle].z() < z) low = middle + 1;
                else high = middle;
            }
            return low;
        }

        long bytes() { return 96L + spans.length * 64L + logs.length * 4L; }
    }

    /** Exact placement identity after live capture, range and ground checks. */
    private record Placement(TemplateKey template, int x, int y, int z, int[] extensions) {
        @Override public boolean equals(Object other) {
            return other instanceof Placement p && template.equals(p.template) && x == p.x && y == p.y
                    && z == p.z && Arrays.equals(extensions, p.extensions);
        }
        @Override public int hashCode() {
            int hash = ((template.hashCode() * 31 + x) * 31 + y) * 31 + z;
            return hash * 31 + Arrays.hashCode(extensions);
        }
        long bytes() { return 80L + (extensions == null ? 0 : 16L + extensions.length * 4L); }
    }

    private record OccupancyKey(List<Placement> placements) { }
    private record Occupancy(long id, Long2ObjectOpenHashMap<FineCell> cells, long spans, long bytes) { }

    /** A 4x4x4 cell has exactly 64 fine positions. Store ownership per material
     * so both coarsening and finer subdivision use the original voxel union. */
    static final class FineCell {
        long occupied;
        boolean nonLeaves;
        int firstState;
        long firstMask;
        Int2LongOpenHashMap otherMasks;

        void add(int state, boolean leaf, int x, int z, int bottom, int top) {
            nonLeaves |= !leaf;
            int bit = (z * FINE + x) * FINE + bottom;
            long mask = ((1L << (top - bottom)) - 1) << bit;
            merge(state, mask);
        }

        void overlay(FineCell source) {
            nonLeaves |= source.nonLeaves;
            // Even fully hidden non-leaves affect visibility, but cannot change ownership.
            if ((source.occupied & ~occupied) == 0) return;
            if (occupied == 0) {
                occupied = source.occupied;
                firstState = source.firstState;
                firstMask = source.firstMask;
                // Stencils are shared; later overlays must not mutate their material masks.
                if (source.otherMasks != null) otherMasks = source.otherMasks.clone();
                return;
            }
            merge(source.firstState, source.firstMask);
            if (source.otherMasks == null || (source.occupied & ~occupied) == 0) return;
            var entries = source.otherMasks.int2LongEntrySet().fastIterator();
            while (entries.hasNext()) {
                var e = entries.next();
                merge(e.getIntKey(), e.getLongValue());
            }
        }

        void merge(int state, long mask) {
            mask &= ~occupied;
            if (mask == 0) return;
            if (occupied == 0) firstState = state;
            if (state == firstState) firstMask |= mask;
            else {
                if (otherMasks == null) otherMasks = new Int2LongOpenHashMap(2);
                // Clearing occupied above makes addition carry-free, equivalent to OR.
                otherMasks.addTo(state, mask);
            }
            occupied |= mask;
        }

        void vote(PredictionFarDecoration.MaterialVotes votes, long mask) {
            votes.addStateWeight(firstState, Long.bitCount(firstMask & mask));
            if (otherMasks != null) for (var entry : otherMasks.int2LongEntrySet())
                votes.addStateWeight(entry.getIntKey(), Long.bitCount(entry.getLongValue() & mask));
            votes.containsNonLeaves |= nonLeaves;
        }

        int winner(long mask) {
            int chosen = firstState, weight = Long.bitCount(firstMask & mask);
            if (otherMasks != null) for (var entry : otherMasks.int2LongEntrySet()) {
                int state = entry.getIntKey();
                int count = Long.bitCount(entry.getLongValue() & mask);
                if (count > weight || count == weight && state < chosen) {
                    chosen = state;
                    weight = count;
                }
            }
            return chosen;
        }

        long bytes() { return otherMasks == null ? 64L : 160L + otherMasks.size() * 16L; }
    }

    private static long[] subdivisionMasks(int step) {
        int axis = FINE / step;
        var masks = new long[axis * axis * axis];
        for (int z = 0; z < FINE; z++) for (int x = 0; x < FINE; x++) for (int y = 0; y < FINE; y++) {
            int index = ((z / step) * axis + x / step) * axis + y / step;
            masks[index] |= 1L << ((z * FINE + x) * FINE + y);
        }
        return masks;
    }

    private static final long[] MASKS_1 = subdivisionMasks(1);
    private static final long[] MASKS_2 = subdivisionMasks(2);
    private record ReductionKey(long id, int step) { }

    private record Phase(TemplateKey template, int x, int y, int z) { }
    private record Fragment(int x, int y, int z, FineCell cell, int spans) { }
    private record Stencil(Fragment[] fragments, long bytes) { }

    // A 4-block grid divides every chunk. The 64 possible alignments preserve the fine
    // material masks used by all five LODs, even for overlapping trees and clipped crowns.
    private static Stencil project(Phase phase, Geometry geometry, Runnable check) {
        var cells = new Long2ObjectOpenHashMap<FineCell>();
        var counts = new Long2IntOpenHashMap();
        for (int i=0; i<geometry.spans.length; i++) {
            if ((i & 255)==0) check.run();
            var span = geometry.spans[i];
            int x=phase.x+span.x(), z=phase.z+span.z();
            int bottom=phase.y+span.bottom(), top=phase.y+span.top();
            for (int y=bottom & -FINE; y<top; y+=FINE) {
                long pos=BlockPos.asLong(x & -FINE,y,z & -FINE);
                if (y<=bottom) counts.addTo(pos,1);
                var cell=cells.get(pos);
                if (cell==null) cells.put(pos,cell=new FineCell());
                cell.add(geometry.stateIds[i],geometry.leaves[i],x & 3,z & 3,Math.max(y,bottom)-y,Math.min(y+FINE,top)-y);
            }
        }
        var fragments=new Fragment[cells.size()];
        int index=0;
        long bytes=96;
        for (var entry : cells.long2ObjectEntrySet()) {
            long pos=entry.getLongKey();
            fragments[index++]=new Fragment(BlockPos.getX(pos), BlockPos.getY(pos), BlockPos.getZ(pos),
                    entry.getValue(),counts.get(pos));
            bytes+=48+entry.getValue().bytes();
        }
        return new Stencil(fragments,bytes);
    }

    private Occupancy resolve(List<Placement> placements, Map<TemplateKey, Geometry> geometryByTemplate,
                              Map<Phase, Stencil> local, Runnable check, boolean retain) {
        var cells = new Long2ObjectOpenHashMap<FineCell>();
        long spans = 0, bytes = 96;
        for (var placement : placements) {
            check.run();
            if (retain) bytes += placement.bytes();
            var geometry = geometryByTemplate.get(placement.template);
            if (placement.extensions == null && geometry.spans.length >= 8) {
                var phase = new Phase(placement.template, placement.x & 3, placement.y & 3, placement.z & 3);
                var stencil = local.get(phase);
                if (stencil == null) {
                    stencil = stencils.get(phase, () -> project(phase, geometry, check), check);
                    local.put(phase, stencil);
                }
                for (var fragment : stencil.fragments) {
                    int x=(placement.x & -FINE)+fragment.x, z=(placement.z & -FINE)+fragment.z;
                    if (x<0 || x>=CHUNK || z<0 || z>=CHUNK) continue;
                    long pos=BlockPos.asLong(x,(placement.y & -FINE)+fragment.y,z);
                    var cell=cells.get(pos);
                    if (cell==null) cells.put(pos,cell=new FineCell());
                    cell.overlay(fragment.cell);
                    spans+=fragment.spans;
                }
                continue;
            }
            int end = geometry.start(CHUNK - placement.z);
            for (int i = geometry.start(-placement.z); i < end; i++) {
                if ((i & 255) == 0) check.run();
                var span = geometry.spans[i];
                int x = placement.x + span.x(), z = placement.z + span.z();
                if (x < 0 || x >= CHUNK) continue;
                int bottom = placement.y + span.bottom(), top = placement.y + span.top();
                int log = geometry.logIndices[i];
                if (placement.extensions != null && log >= 0) bottom = placement.extensions[log];
                int sx = x / FINE * FINE, sz = z / FINE * FINE;
                int state = geometry.stateIds[i];
                boolean leaf = geometry.leaves[i];
                for (int y = Math.floorDiv(bottom, FINE) * FINE; y < top; y += FINE) {
                    long position = BlockPos.asLong(sx, y, sz);
                    var votes = cells.get(position);
                    if (votes == null) {
                        votes = new FineCell();
                        cells.put(position, votes);
                    }
                    votes.add(state, leaf, x - sx, z - sz, Math.max(y, bottom) - y,
                            Math.min(y + FINE, top) - y);
                }
                spans++;
            }
        }
        if (!retain) return new Occupancy(0, cells, spans, 0);
        // Account for the retained placement identities, hash table and material masks.
        bytes += cells.size() * 32L;
        for (var cell : cells.values()) bytes += cell.bytes();
        return new Occupancy(ids.incrementAndGet(), cells, spans, bytes);
    }

    private PredictionVoxyBoxes reduce(Occupancy occupancy, int step, Runnable check) {
        if (step < FINE) return subdivide(occupancy, step, check);
        var cells = new Long2ObjectOpenHashMap<PredictionFarDecoration.MaterialVotes>();
        int processed = 0;
        for (var entry : occupancy.cells.long2ObjectEntrySet()) {
            if ((processed++ & 63) == 0) check.run();
            long pos = entry.getLongKey();
            int x = BlockPos.getX(pos), y = BlockPos.getY(pos), z = BlockPos.getZ(pos);
            long target = BlockPos.asLong(x / step * step, Math.floorDiv(y, step) * step, z / step * step);
            var votes = cells.get(target);
            if (votes == null) {
                votes = new PredictionFarDecoration.MaterialVotes(step);
                cells.put(target, votes);
            }
            entry.getValue().vote(votes, -1L);
        }
        return PredictionFarDecoration.packVotes(cells, CHUNK, step);
    }

    private PredictionVoxyBoxes subdivide(Occupancy occupancy, int step, Runnable check) {
        var states = new Long2IntOpenHashMap(occupancy.cells.size() * (step == 1 ? 16 : 4));
        int axis = FINE / step;
        long[] masks = step == 1 ? MASKS_1 : MASKS_2;
        int processed = 0;
        for (var entry : occupancy.cells.long2ObjectEntrySet()) {
            if ((processed++ & 63) == 0) check.run();
            long pos = entry.getLongKey();
            int x = BlockPos.getX(pos), y = BlockPos.getY(pos), z = BlockPos.getZ(pos);
            var fine = entry.getValue();
            // Any occupied voxel meets the original leaf threshold at these steps.
            for (int i = 0; i < masks.length; i++) {
                if ((fine.occupied & masks[i]) == 0) continue;
                states.put(BlockPos.asLong(x + i / axis % axis * step, y + i % axis * step,
                        z + i / (axis * axis) * step), fine.winner(masks[i]));
            }
        }
        return PredictionFarDecoration.packStates(states.keySet().toLongArray(),
                p -> net.minecraft.world.level.block.Block.stateById(states.get(p)), CHUNK, step);
    }

    static boolean aligned(int x, int z, int span, int step) {
        return step > 0 && CHUNK % step == 0 && x % CHUNK == 0 && z % CHUNK == 0
                && span % CHUNK == 0;
    }

    final class Build {
        private final int bx, bz, chunks, step;
        private final PredictionVoxySource.Tile ground;
        private final LongPredicate captured;
        private final Runnable check;
        private final Map<Integer, List<Placement>> inputs = new LinkedHashMap<>();
        private final Map<TemplateKey, Geometry> localGeometry = new HashMap<>();
        private final byte[] chunkVisibility;
        private final int[] supports;
        private final boolean[] supportKnown;
        long emitted;

        Build(int bx, int bz, int span, int step, PredictionVoxySource.Tile ground,
              LongPredicate captured, Runnable check) {
            this.bx = bx;
            this.bz = bz;
            this.chunks = span / CHUNK;
            this.step = step;
            this.ground = ground;
            this.captured = captured;
            this.check = check;
            chunkVisibility = new byte[chunks * chunks];
            supports = ground == null ? null : new int[ground.columns().length];
            supportKnown = ground == null ? null : new boolean[ground.columns().length];
        }

        private int support(int x, int z) {
            int cx = Math.min(ground.axis() - 1, x / ground.step());
            int cz = Math.min(ground.axis() - 1, z / ground.step());
            int index = cz * ground.axis() + cx;
            if (!supportKnown[index]) {
                supports[index] = PredictionFarDecoration.solidTop(ground.columns()[index]);
                supportKnown[index] = true;
            }
            return supports[index];
        }

        void add(PredictionFarDecoration.Anchor anchor, int rotation,
                 Supplier<List<PredictionFarDecoration.Span>> rotated) {
            var key = new TemplateKey(anchor.model(), rotation);
            var geometry = localGeometry.computeIfAbsent(key,
                    k -> templates.get(k, () -> new Geometry(rotated.get()), check));
            if (geometry.spans.length == 0) return;
            int ax = anchor.x() - bx, az = anchor.z() - bz;
            int minX = Math.max(0, Math.floorDiv(ax + geometry.minX, CHUNK));
            int minZ = Math.max(0, Math.floorDiv(az + geometry.minZ, CHUNK));
            int maxX = Math.min(chunks - 1, Math.floorDiv(ax + geometry.maxX, CHUNK));
            int maxZ = Math.min(chunks - 1, Math.floorDiv(az + geometry.maxZ, CHUNK));
            for (int z = minZ; z <= maxZ; z++) for (int x = minX; x <= maxX; x++) {
                int index = z * chunks + x;
                if (chunkVisibility[index] == 0) {
                    long worldChunk = (long)(bx / CHUNK + x) << 32 | (bz / CHUNK + z) & 0xffffffffL;
                    chunkVisibility[index] = (byte)(captured.test(worldChunk) ? 2 : 1);
                }
                if (chunkVisibility[index] == 2) continue;
                int px = ax - x * CHUNK, pz = az - z * CHUNK;
                int[] extensions = null;
                if (ground != null) for (int i = 0; i < geometry.logs.length; i++) {
                    var log = geometry.spans[geometry.logs[i]];
                    int lx = px + log.x(), lz = pz + log.z();
                    if (lx < 0 || lx >= CHUNK || lz < 0 || lz >= CHUNK) continue;
                    int top = support(x * CHUNK + lx, z * CHUNK + lz);
                    if (top != Integer.MIN_VALUE && anchor.y() - top <= step && top < anchor.y()) {
                        if (extensions == null) {
                            extensions = new int[geometry.logs.length];
                            Arrays.fill(extensions, anchor.y());
                        }
                        extensions[i] = top;
                    }
                }
                inputs.computeIfAbsent(index, ignored -> new ArrayList<>()).add(
                        new Placement(key, px, anchor.y(), pz, extensions));
            }
        }

        PredictionVoxyBoxes finish() {
            var output = new ArrayList<PredictionVoxySource.Box>();
            var local = new HashMap<Phase, Stencil>();
            for (var entry : inputs.entrySet()) {
                check.run();
                int x = entry.getKey() % chunks * CHUNK, z = entry.getKey() / chunks * CHUNK;
                var placements = entry.getValue();
                PredictionVoxyBoxes boxes;
                if (!repeated(placements.hashCode())) {
                    bypasses.increment();
                    var occupancy = resolve(placements, localGeometry, local, check, false);
                    emitted += occupancy.spans;
                    boxes = reduce(occupancy, step, check);
                } else {
                    var key = new OccupancyKey(List.copyOf(placements));
                    var occupancy = resolved.get(key, () -> resolve(key.placements, localGeometry, local, check, true), check);
                    emitted += occupancy.spans;
                    boxes = reductions.get(new ReductionKey(occupancy.id, step),
                            () -> reduce(occupancy, step, check), check);
                }
                for (var b : boxes) output.add(new PredictionVoxySource.Box(x + b.minX(), b.minY(),
                        z + b.minZ(), x + b.maxX(), b.maxY(), z + b.maxZ(), b.state()));
            }
            // Preserve the original tile-wide packed position ordering across chunk boundaries.
            output.sort(Comparator.comparingLong(b -> BlockPos.asLong(b.minX(), b.minY(), b.minZ())));
            check.run();
            return PredictionVoxyBoxes.of(output);
        }
    }

    Map<String, Object> statistics() {
        return Map.of("templateGeometry", templates.statistics(), "resolvedChunks", resolved.statistics(),
                "lodReductions", reductions.statistics(), "templateStencils", stencils.statistics(),
                "firstVisitBypasses", bypasses.sum());
    }
}
