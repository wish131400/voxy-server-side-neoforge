package dev.xantha.vss.client.prediction;

import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/** Per-dimension worker counters. No scheduling decisions depend on these measurements. */
final class PredictionBuildMetrics {
    final LongAdder samplingNanos = new LongAdder();
    // `samplingNanos` spans everything from thread start to the first vegetation
    // call, so it cannot answer "is this slow or is it waiting". These split the
    // same window into the phases that differ in nature: disk read/decode,
    // native terrain sampling, colour resolution and the synchronous commit.
    final LongAdder diskReadNanos = new LongAdder();
    final LongAdder queueWaitNanos = new LongAdder();
    final AtomicLong maxQueueWaitNanos = new AtomicLong();
    // P2-13: why a queued build did not run. The single `contentionDeferrals`
    // counter could not separate "the scheduler released this entry" from "a
    // resource permit was missing", which are different problems with different
    // fixes; this is what "near detail is not advancing" has to be read from.
    // Indexed by the ADMIT_* constants.
    static final int ADMIT_NOT_DESIRED = 0, ADMIT_RELEASED = 1, ADMIT_MEDIUM = 2,
            ADMIT_TERRAIN_NEEDED = 3, ADMIT_SURFACE_READY = 4,
            ADMIT_NO_PREVIOUS = 5, ADMIT_NO_RESERVATION = 6, ADMIT_NO_DETAIL_SLOT = 7,
            ADMIT_NO_SURFACE_SLOT = 8, ADMIT_CPU_BUDGET = 9, ADMIT_REASONS = 10;
    final LongAdder[] admissionReasons =
            java.util.stream.IntStream.range(0, ADMIT_REASONS)
                    .mapToObj(i -> new LongAdder())
                    .toArray(LongAdder[]::new);
    final LongAdder gridSampleNanos = new LongAdder();
    final LongAdder colorNanos = new LongAdder();
    final LongAdder exteriorNanos = new LongAdder();
    final LongAdder colorFallbackPoints = new LongAdder();
    final LongAdder captureEarlyExits = new LongAdder();
    final LongAdder captureDiscardNanos = new LongAdder();
    final LongAdder commitNanos = new LongAdder();
    final LongAdder diskHitBuilds = new LongAdder();
    final LongAdder diskMissBuilds = new LongAdder();
    final LongAdder reusedPointBuilds = new LongAdder();
    final LongAdder adaptiveDisplayAccepted = new LongAdder();
    final LongAdder adaptiveDisplayRejected = new LongAdder();
    final LongAdder adaptiveDisplayFilled = new LongAdder();
    final LongAdder decorationNanos = new LongAdder();
    final LongAdder meshingNanos = new LongAdder();
    final LongAdder cacheFastMisses = new LongAdder();
    final LongAdder templateUpgrades = new LongAdder();
    final LongAdder templatePartial = new LongAdder();
    final LongAdder templateHinted = new LongAdder();
    final LongAdder templateDirty = new LongAdder();
    final LongAdder templateRestores = new LongAdder();
    final LongAdder voxelRestores = new LongAdder();
    final LongAdder flightExactPromotions = new LongAdder();
    final LongAdder viewRefreshes = new LongAdder();
    final LongAdder viewDeferredAdmissions = new LongAdder();
    final LongAdder visibleCpuNanos = new LongAdder();
    final LongAdder backgroundCpuNanos = new LongAdder();
    final java.util.concurrent.ConcurrentHashMap<String, LongAdder> withdrawnBuilds =
            new java.util.concurrent.ConcurrentHashMap<>();
    final java.util.concurrent.ConcurrentHashMap<String, LongAdder> withdrawalCosts =
            new java.util.concurrent.ConcurrentHashMap<>();
    final LongAdder withdrawnCpuNanos = new LongAdder();
    final LongAdder supersededBuilds = new LongAdder();
    final PredictionQueueTimings visibleQueueTimings = new PredictionQueueTimings();
    final PredictionQueueTimings backgroundQueueTimings = new PredictionQueueTimings();
    final AtomicLong builtTiles = new AtomicLong();
    final AtomicLong failedTiles = new AtomicLong();
    final AtomicLong contentionDeferrals = new AtomicLong();
    final LongAdder captureRefreshDeferrals = new LongAdder();
    final AtomicBoolean firstTileLogged = new AtomicBoolean();

    String diagnostics(ThreadPoolExecutor cacheExecutor) {
        return ",stageTotalMs={sample=" + samplingNanos.sum() / 1_000_000
                + ",surface=" + decorationNanos.sum() / 1_000_000
                + ",mesh=" + meshingNanos.sum() / 1_000_000
                + "}"
                // Grid includes lookup and Java refinement. JNI timings are reported by the sampler.
                + ",stageDetailMs={disk=" + diskReadNanos.sum() / 1_000_000
                + ",grid=" + gridSampleNanos.sum() / 1_000_000
                + ",color=" + colorNanos.sum() / 1_000_000
                + ",exterior=" + exteriorNanos.sum() / 1_000_000
                + ",commit=" + commitNanos.sum() / 1_000_000 + "}"
                + ",sampleFallbackPoints=" + colorFallbackPoints.sum()
                + ",adaptiveDisplay={accepted=" + adaptiveDisplayAccepted.sum()
                + ",rejected=" + adaptiveDisplayRejected.sum()
                + ",filled=" + adaptiveDisplayFilled.sum() + "}"
                + ",earlyCaptureExits=" + captureEarlyExits.sum() + ",captureDiscardMs=" + captureDiscardNanos.sum()/1_000_000 + "}"
                + ",buildSources={diskHit=" + diskHitBuilds.sum()
                + ",diskMiss=" + diskMissBuilds.sum()
                + ",reusedPoints=" + reusedPointBuilds.sum()
                + ",cacheFastMisses=" + cacheFastMisses.sum()
                + ",cacheWorkers=" + cacheExecutor.getActiveCount() + "}"
                // Queue wait is outside the `sample` window on purpose: a tile
                // that waited 200 ms and computed for 5 ms is a scheduling
                // problem, and averaging the two together hides that.
                + ",scheduling={queuedMs=" + queueWaitNanos.sum() / 1_000_000
                + ",maxQueuedMs=" + maxQueueWaitNanos.get() / 1_000_000
                + ",tilesBuilt=" + builtTiles.get()
                + ",avgQueuedMs=" + (builtTiles.get() == 0 ? 0
                        : queueWaitNanos.sum() / builtTiles.get() / 1_000_000) + "}"
                // Why a queued build did not run, by reason. Read together with
                // `scheduling`: a large `noDetailSlot`/`noSurfaceSlot` means the
                // bounded lanes are saturated, while a large `released`/`medium`
                // means admission policy itself is holding work back.
                + ",admission={notDesired=" + admissionReasons[ADMIT_NOT_DESIRED].sum()
                + ",released=" + admissionReasons[ADMIT_RELEASED].sum()
                + ",medium=" + admissionReasons[ADMIT_MEDIUM].sum()
                + ",terrainNeeded=" + admissionReasons[ADMIT_TERRAIN_NEEDED].sum()
                + ",surfaceReady=" + admissionReasons[ADMIT_SURFACE_READY].sum()
                + ",noPrevious=" + admissionReasons[ADMIT_NO_PREVIOUS].sum()
                + ",noReservation=" + admissionReasons[ADMIT_NO_RESERVATION].sum()
                + ",noDetailSlot=" + admissionReasons[ADMIT_NO_DETAIL_SLOT].sum()
                + ",noSurfaceSlot=" + admissionReasons[ADMIT_NO_SURFACE_SLOT].sum()
                + ",cpuBudget=" + admissionReasons[ADMIT_CPU_BUDGET].sum() + "}"
                + ",voxelRestores=" + voxelRestores.sum();
    }
}
