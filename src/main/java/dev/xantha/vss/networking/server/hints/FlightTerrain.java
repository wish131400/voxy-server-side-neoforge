package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.networking.server.hints.FlightPolicy.Course;
import dev.xantha.vss.networking.server.hints.FlightPolicy.Scan;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LevelHeightAccessor;

/** One bounded low priority sampler shared by vehicles and individual players. */
final class FlightTerrain {
    private static final ThreadPoolExecutor WORKER = new ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(4), task -> {
                var thread = new Thread(task, "vss-flight-height");
                thread.setDaemon(true);
                thread.setPriority(Thread.NORM_PRIORITY - 1);
                return thread;
            });

    static boolean clearLoaded(ServerLevel level, FlightPolicy.Hull hull, Course last) {
        var footprint = hull.swept(last);
        int low = Math.max(0, level.getSectionIndex((int)Math.floor(hull.minY()) - 8));
        int high = Math.min(level.getSectionsCount() - 1, level.getSectionIndex((int)Math.ceil(hull.maxY()) + 8));
        for (int x = footprint.minX(); x <= footprint.maxX(); x++) {
            for (int z = footprint.minZ(); z <= footprint.maxZ(); z++) {
                var chunk = level.getChunkSource().getChunkNow(x, z);
                if (chunk == null) continue;
                for (int y = low; y <= high; y++)
                    if (!chunk.getSection(y).hasOnlyAir()) return false;
            }
        }
        return true;
    }

    static CompletableFuture<Scan> predict(ServerLevel level, Course course) {
        var generator = TerrainHintService.noiseGenerator(level.getChunkSource().getGenerator());
        if (generator == null) return null;
        var random = level.getChunkSource().randomState();
        var heights = LevelHeightAccessor.create(FlightPlatform.minY(level), level.getHeight());
        long deadline = System.nanoTime() + 200_000_000L;
        try {
            return CompletableFuture.supplyAsync(() -> FlightPolicy.scan(course, (x, z) -> {
                if (System.nanoTime() - deadline >= 0) return FlightPolicy.UNKNOWN;
                var point = TerrainHintSampler.estimatePoint(x, z, generator, random, heights);
                return point == null ? FlightPolicy.UNKNOWN : Math.max(point.floor(), point.liquidY());
            }), WORKER);
        } catch (RejectedExecutionException busy) {
            return null;
        }
    }
}
