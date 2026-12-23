package dev.xantha.vss.client.prediction;

import dev.xantha.vss.config.VSSClientConfig;

/**
 * Coarse resource presets for the prediction workers. The tiers only change
 * how many worker threads the prediction pool may occupy.
 * All tiers share a bounded concurrency budget with local
 * generation; terrain distance, mesh detail and quality toggles
 * stay shared so a tier never produces a coarser world than a higher one.
 */
public enum PredictionPerformanceProfile {
    /** Quarter of the logical processors, at least two when the machine has them. */
    LOW {
        @Override
        public int poolSize(int logicalProcessors) {
            return Math.min(Math.max(1, logicalProcessors), Math.max(2, logicalProcessors / 4));
        }

        @Override
        public int refinementWorkers(int logicalProcessors) {
            return poolSize(logicalProcessors);
        }
    },
    /** Half of the machine: fast coverage while the game stays playable. */
    MEDIUM {
        @Override
        public int poolSize(int logicalProcessors) {
            return Math.max(1, logicalProcessors / 2);
        }

        @Override
        public int refinementWorkers(int logicalProcessors) {
            return poolSize(logicalProcessors);
        }
    },
    /** Every logical core but two; shared concurrency admission still applies. */
    HIGH {
        @Override
        public int poolSize(int logicalProcessors) {
            return Math.max(1, logicalProcessors - 2);
        }

        @Override
        public int refinementWorkers(int logicalProcessors) {
            return Math.max(1, logicalProcessors / 2);
        }
    },
    CUSTOM {
        @Override public int poolSize(int logicalProcessors) {
            return customWorkers(logicalProcessors, VSSClientConfig.CONFIG.predictionWorkerThreads);
        }
        @Override public int refinementWorkers(int logicalProcessors) {
            return poolSize(logicalProcessors);
        }
    };

    /** Name persisted in vss-client-config.json. */
    public static final String DEFAULT_NAME = VSSClientConfig.DEFAULT_PERFORMANCE_TIER;

    /** Lowercase JSON/GUI persistence name matching the enum constant. */
    public String configName() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }

    public static PredictionPerformanceProfile current() {
        return fromName(VSSClientConfig.CONFIG.performanceTier);
    }

    public static PredictionPerformanceProfile fromName(String name) {
        if (name != null) {
            switch (name.toLowerCase(java.util.Locale.ROOT)) {
                case "low" -> { return LOW; }
                case "high" -> { return HIGH; }
                case "medium" -> { return MEDIUM; }
                case "custom" -> { return CUSTOM; }
            }
        }
        return LOW;
    }

    /** Maximum worker threads per dimension and base admission across dimensions. */
    public abstract int poolSize(int logicalProcessors);

    /** Concurrent ordinary-refinement slots when the config leaves them on auto. */
    public abstract int refinementWorkers(int logicalProcessors);

    public static int maximumWorkers() { return Math.max(1, Runtime.getRuntime().availableProcessors()); }

    public static int customWorkers(int logicalProcessors, int configured) {
        int maximum = Math.max(1, logicalProcessors);
        return Math.max(1, Math.min(maximum, configured > 0 ? configured : MEDIUM.poolSize(maximum)));
    }

    public static int workers(VSSClientConfig config, int logicalProcessors) {
        var profile = fromName(config.performanceTier);
        return profile == CUSTOM ? customWorkers(logicalProcessors, config.predictionWorkerThreads)
                : profile.poolSize(logicalProcessors);
    }
}
