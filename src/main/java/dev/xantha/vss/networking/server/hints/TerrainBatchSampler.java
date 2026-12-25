package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.common.processing.EncodedColumnData;
import dev.xantha.vss.networking.payloads.TerrainBatchS2CPayload;
import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload.Point;
import dev.xantha.vss.networking.server.VSSServerNetworking;
import dev.xantha.vss.networking.server.hints.TerrainDemandQueue.Grid;
import dev.xantha.vss.networking.server.hints.TerrainHintIndex.Entry;
import java.nio.file.Path;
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
    record Result(long processed, List<Target> included, TerrainBatchS2CPayload payload, long predicted) {
        Result(long processed, List<Target> included, TerrainBatchS2CPayload payload) {
            this(processed, included, payload, 0);
        }
        long retired(boolean published) {
            long retired = published ? processed : processed & ~predicted;
            if (!published) for (var target : included) retired &= ~(1L << target.slot());
            return retired;
        }
    }
    private record PacketKey(Grid grid, List<Point> points) {}
    private final LinkedHashMap<PacketKey, TerrainBatchS2CPayload> packets = new LinkedHashMap<>();
    final LongAdder generated = new LongAdder(), estimates = new LongAdder(), reused = new LongAdder(),
            packetHits = new LongAdder(), failures = new LongAdder();

    private final java.util.concurrent.Semaphore disk = new java.util.concurrent.Semaphore(1);

    final LongAdder summaryHits = new LongAdder();

    private void extract(TerrainHintIndex index, Entry e, EncodedColumnData data,
                         Registry<Biome> biomes, Path root) throws java.io.IOException {
        var store = TerrainSummaryStore.open(root, e, data);
        var points = store == null ? null : store.read();
        if (points != null) {
            if (index.install(e, points)) summaryHits.increment();
            return;
        }
        points = TerrainHintSampler.generated(data, biomes);
        if (!index.install(e, points)) return;
        generated.increment();
        if (store != null) store.write(points);
    }

    void warm(TerrainHintIndex index, Entry e, Registry<Biome> biomes) {
        warm(index, e, biomes, null);
    }

    void warm(TerrainHintIndex index, Entry e, Registry<Biome> biomes, MinecraftServer server) {
        warmAt(index, e, biomes, TerrainSummaryStore.root(server));
    }

    void warmAt(TerrainHintIndex index, Entry e, Registry<Biome> biomes, Path root) {
        synchronized (e) {
            if (index.get(e.key) != e || e.failed || e.sampled == 0xffff || !e.matches(e.source)) return;
            try {
                extract(index, e, e.source, biomes, root);
            } catch (Exception | LinkageError failure) {
                failures.increment();
                e.failed = true;
            }
        }
    }

    // Share predicted data only within the same world epoch. Return a sparse v2 slice; the queue owns the rest.
    Result predict(TerrainDemandQueue queue, Grid grid, long mask, NoiseBasedChunkGenerator noise,
                   RandomState random, LevelHeightAccessor heights) {
        return predict(queue, grid, mask, noise, random, heights, null);
    }

    Result predict(TerrainDemandQueue queue, Grid grid, long mask, NoiseBasedChunkGenerator noise,
                   RandomState random, LevelHeightAccessor heights, TerrainRegionNoise epoch) {
        if (queue.cancelled || mask == 0) return new Result(0, List.of(), null);
        if (epoch != null) {
            var cached = epoch.page(grid, mask);
            if (cached != null) return new Result(mask, List.of(), cached, mask);
        }
        TerrainRegionNoise.Estimate uncached = (x, z) -> TerrainHintSampler.estimatePoint(x, z, noise, random, heights);
        var lookup = epoch == null ? uncached : epoch.share(uncached);
        long start = System.nanoTime(), processed = 0, predicted = 0;
        var points = new ArrayList<Point>();
        for (long bits = mask; bits != 0; bits &= bits - 1) {
            if (queue.cancelled) return new Result(0, List.of(), null);
            if (processed != 0 && System.nanoTime() - start >= 30_000_000L) break;
            int slot = Long.numberOfTrailingZeros(bits);
            processed |= 1L << slot;
            var p = lookup.at(grid.blockX(slot), grid.blockZ(slot));
            estimates.increment();
            if (p == null) continue;
            points.add(new Point(slot, p.floor(), p.liquidY(), p.fluid(), null, p.biome()));
            predicted |= 1L << slot;
        }
        if (queue.cancelled || points.isEmpty()) return new Result(processed, List.of(), null);
        var packet = TerrainBatchS2CPayload.pack(
                Level.OVERWORLD.location(), grid.x(), grid.z(), grid.step(), points);
        if (epoch != null && processed == mask && predicted == mask && !queue.cancelled)
            epoch.remember(grid, mask, packet);
        return new Result(processed, List.of(), packet, predicted);
    }

    Result sample(TerrainHintIndex index, TerrainDemandQueue queue, Grid grid, List<Target> targets,
                  MinecraftServer server, Registry<Biome> biomes, NoiseBasedChunkGenerator noise,
                  RandomState random, LevelHeightAccessor heights) {
        return sample(index, queue, grid, targets, server, biomes, noise, random, heights, null);
    }

    Result sample(TerrainHintIndex index, TerrainDemandQueue queue, Grid grid, List<Target> targets,
                  MinecraftServer server, Registry<Biome> biomes, NoiseBasedChunkGenerator noise,
                  RandomState random, LevelHeightAccessor heights, TerrainRegionNoise epoch) {
        TerrainRegionNoise.Estimate uncached = (x, z) -> TerrainHintSampler.estimatePoint(x, z, noise, random, heights);
        var lookup = epoch == null ? uncached : epoch.share(uncached);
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
                        e.samples[local] = lookup.at(grid.blockX(slot), grid.blockZ(slot));
                        e.sampled |= 1 << local;
                        estimates.increment();
                    } else {
                        if (columns >= 4) continue;
                        var data = e.source;
                        if (data == null) {
                            // Only a positive observation from the real-column index authorizes a source read.
                            if (e.version <= 0 || server == null || server.isSameThread() || index.get(k) != e) continue;
                            if (reads >= 1 || VSSServerNetworking.hintReadPressure()) continue;
                            if (!disk.tryAcquire()) continue;
                            try {
                                reads++;
                                data = VSSServerNetworking.cachedForMap(server, k.dimension(), k.x(), k.z());
                            } finally { disk.release(); }
                        }
                        columns++;
                        if (!e.matches(data)) {
                            e.failed = true;
                            processed |= 1L << slot;
                            continue;
                        }
                        extract(index, e, data, biomes, TerrainSummaryStore.root(server));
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
