package dev.xantha.vss.client.prediction;

import java.lang.management.ManagementFactory;

/** Tick-owned governor for automatic presets. Process CPU includes rendering and integrated
 * worldgen. Do not react to other programs, a frame cap, or one unusually slow frame. */
final class PredictionHeadroom {
    private static final long PERIOD = 500_000_000L;
    private static final com.sun.management.OperatingSystemMXBean PROCESS =
            ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean bean
                    ? bean : null;
    private PredictionPerformanceProfile profile;
    private int capacity, limit = Integer.MAX_VALUE, hot, cool;
    private long sampledAt, previousCpu = -1;

    int limit() { return limit; }

    void update(int workers, PredictionPerformanceProfile tier) {
        long now = System.nanoTime();
        if (tier == profile && workers == capacity && now - sampledAt < PERIOD) return;
        long cpu = PROCESS == null ? -1 : PROCESS.getProcessCpuTime();
        sample(workers, tier, now, cpu, Runtime.getRuntime().availableProcessors());
    }

    void sample(int workers, PredictionPerformanceProfile tier, long now, long cpu, int processors) {
        long interval = now - sampledAt;
        if (tier != profile || workers != capacity || previousCpu < 0 || cpu < previousCpu
                || interval <= 0 || interval > 4 * PERIOD
                || tier != PredictionPerformanceProfile.LOW && tier != PredictionPerformanceProfile.MEDIUM) {
            profile = tier;
            limit = capacity = workers;
            hot = cool = 0;
        } else {
            double used = (double) (cpu - previousCpu) / interval / Math.max(1, processors);
            boolean low = tier == PredictionPerformanceProfile.LOW;
            double target = low ? .55 : .70;
            hot = used > target ? hot + 1 : 0;
            cool = used < target - .12 ? cool + 1 : 0;
            // Keep one slot for forward progress, two on larger balanced pools. Recovery
            // is intentionally slower than yielding capacity to the rest of the game.
            if (hot >= 2) {
                limit = Math.max(low || workers < 4 ? 1 : 2, limit - 1);
                hot = 0;
            } else if (cool >= 4) {
                limit = Math.min(workers, limit + 1);
                cool = 0;
            }
        }
        sampledAt = now;
        previousCpu = cpu;
    }
}
