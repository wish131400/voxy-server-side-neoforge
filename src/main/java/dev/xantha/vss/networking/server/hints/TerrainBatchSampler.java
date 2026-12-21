package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.networking.payloads.TerrainBatchS2CPayload;
import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload.Point;
import dev.xantha.vss.networking.server.VSSServerNetworking;
import dev.xantha.vss.networking.server.hints.TerrainDemandQueue.Grid;
import dev.xantha.vss.networking.server.hints.TerrainHintIndex.Entry;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.Registry;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;

/** Shared immutable packet cache, per-column single writer. Only the persistent cache lookup needs a server identity. */
final class TerrainBatchSampler {
    record Target(int slot, Entry entry) {}
    record Result(long processed, List<Target> included, TerrainBatchS2CPayload payload) {
        long retired(boolean published) {
            long retired = processed;
            if (!published) for (var target : included) retired &= ~(1L << target.slot());
            return retired;
        }
    }
    private record PacketKey(Grid grid, List<Point> points) {}
    private final LinkedHashMap<PacketKey, TerrainBatchS2CPayload> packets = new LinkedHashMap<>();
    final LongAdder generated = new LongAdder(), estimates = new LongAdder(), reused = new LongAdder(),
            packetHits = new LongAdder(), failures = new LongAdder();

    private final java.util.concurrent.Semaphore disk = new java.util.concurrent.Semaphore(1);

    private void extract(TerrainHintIndex index, Entry e, dev.xantha.vss.common.processing.EncodedColumnData data,
                         Registry<Biome> biomes) throws java.io.IOException {
        for (var p : TerrainHintSampler.generated(data, biomes)) e.samples[p.slot()] = p;
        e.sampled = 0xffff;
        index.compact(e);
        generated.increment();
    }

    void warm(TerrainHintIndex index, Entry e, Registry<Biome> biomes) {
        synchronized (e) {
            if (index.get(e.key) != e || e.source == null || e.failed || e.sampled == 0xffff) return;
            try {
                if (e.source.chunkX() != e.key.x() || e.source.chunkZ() != e.key.z()
                        || e.source.columnStamp() != e.version) return;
                extract(index, e, e.source, biomes);
            } catch (Exception | LinkageError failure) {
                failures.increment();
                e.failed = true;
            }
        }
    }

    Result sample(TerrainHintIndex index, TerrainDemandQueue queue, Grid grid, List<Target> targets,
                  MinecraftServer server, Registry<Biome> biomes, NoiseBasedChunkGenerator noise,
                  RandomState random, LevelHeightAccessor heights) {
        long start = System.nanoTime(), processed = 0;
        int columns = 0, reads = 0;
        // A wire page is at most 64 samples. Keep its cached prefix between slices rather
        // than spending a send opportunity on each handful of noise estimates.
        boolean noisePage = !targets.isEmpty() && targets.stream().allMatch(t -> t.entry.needsNoise());
        var points = new ArrayList<Point>();
        var included = new ArrayList<Target>();
        for (var target : targets) {
            if (queue.cancelled) return new Result(0, List.of(), null);
            if (processed != 0 && System.nanoTime() - start >= (noisePage ? 40_000_000L : 6_000_000L)) {
                if (noisePage && !included.isEmpty()) return new Result(0, List.of(), null);
                break;
            }
            int slot = target.slot, local = grid.local(slot);
            var e = target.entry;
            var k = e.key;
            synchronized (e) {
                if (index.preview(k) != e || e.failed) { processed |= 1L << slot; continue; }
                try {
                    if ((e.sampled & (1 << local)) != 0) {
                        reused.increment();
                    } else if (e.needsNoise()) {
                        var result = TerrainHintSampler.estimate(grid.blockX(slot), grid.blockZ(slot), noise, random, heights);
                        if (!result.isEmpty()) e.samples[local] = result.getFirst();
                        e.sampled |= 1 << local;
                        estimates.increment();
                    } else {
                        if (columns >= 4) continue;
                        var data = e.source;
                        if (data == null) {
                            if (reads >= 1 || VSSServerNetworking.hintReadPressure()) continue;
                            if (!disk.tryAcquire()) continue;
                            try {
                                reads++;
                                data = VSSServerNetworking.cachedForMap(server, k.dimension(), k.x(), k.z());
                            } finally { disk.release(); }
                        }
                        columns++;
                        if (data == null || data.chunkX() != k.x() || data.chunkZ() != k.z() || data.columnStamp() != e.version) {
                            e.failed = true;
                            processed |= 1L << slot;
                            continue;
                        }
                        extract(index, e, data, biomes);
                    }
                    var p = e.samples[local];
                    if (p != null) {
                        points.add(new Point(slot, p.floor(), p.liquidY(), p.fluid(), p.block(), p.biome()));
                        included.add(target);
                    }
                } catch (Exception | LinkageError failure) {
                    failures.increment();
                    e.failed = true;
                }
                processed |= 1L << slot;
            }
        }
        return new Result(processed, included, queue.cancelled ? null : pack(grid, points));
    }

    // Equality includes every point, not merely the slot mask or the manifest timestamp.
    synchronized TerrainBatchS2CPayload pack(Grid grid, List<Point> points) {
        if (points.isEmpty()) return null;
        var key = new PacketKey(grid, List.copyOf(points));
        var cached = packets.get(key);
        if (cached != null) { packetHits.increment(); return cached; }
        var packet = TerrainBatchS2CPayload.pack(Level.OVERWORLD.location(), grid.x(), grid.z(), grid.step(), points);
        packets.put(key, packet);
        if (packets.size() > 512) packets.pollFirstEntry();
        return packet;
    }
}
