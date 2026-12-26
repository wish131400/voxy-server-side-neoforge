package dev.xantha.vss.client.prediction;

import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.LongAdder;
import static dev.xantha.vss.client.prediction.PredictionColumnAdmission.State;

/** Runs on existing sampling workers. It never waits for a reference or creates a chunk. */
final class PredictionStagedColumns {
    interface Source { ClientColumnSample sample(int x, int z); }

    private final int sea;
    private final Source source;
    private final PredictionColumnAdmission admission = new PredictionColumnAdmission();
    final LongAdder checks = new LongAdder(), rejected = new LongAdder(), matches = new LongAdder();
    final LongAdder previews = new LongAdder(), painted = new LongAdder(), errors = new LongAdder();
    final LongAdder hints = new LongAdder(), coastal = new LongAdder();
    private volatile boolean disabled;
    private PredictionColumnHistory history;
    private java.util.List<String> names;

    void bind(java.nio.file.Path world, ClientTerrainSampler sampler) {
        try {
            names = sampler.cacheBiomes();
            history = PredictionColumnHistory.open(world, sampler);
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException | LinkageError unavailable) {
            history = null;
        }
    }

    private boolean historical(int biome, int step) {
        return history != null && biome < names.size()
                && history.hint(names.get(biome), step) == PredictionColumnHistory.Hint.RECHECK;
    }

    private void remember(int biome, int step, boolean matched) {
        if (history == null || biome >= names.size()) return;
        history.record(names.get(biome), step, matched);
        history.schedule();
    }

    PredictionStagedColumns(int sea, Source source) {
        this.sea = sea;
        this.source = source;
    }

    private ClientColumnSample sample(int x, int z) {
        try {
            return source.sample(x, z);
        } catch (PredictionWorkDeferred | PredictionBiomeCache.LookupFailure | CancellationException stop) {
            throw stop;
        } catch (RuntimeException | LinkageError incompatible) {
            // No optional rule or mapping failure may change the completed chunk.
            errors.increment();
            disabled = true;
            return null;
        }
    }

    void compare(int x, int z, int step, ClientColumnSample reference) {
        if (disabled || step < 4 || !PredictionColumnAdmission.usable(reference)) return;
        if (!PredictionColumnAdmission.inland(reference.surfaceY(), sea)) {
            coastal.increment();
            return;
        }
        int biome = reference.biomeIndex();
        if (!admission.check(biome, step)) return;
        var candidate = sample(x, z);
        if (disabled) return;
        boolean recheck = historical(biome, step);
        if (recheck) hints.increment();
        checks.increment();
        State before = admission.state(biome, step);
        State after = admission.observe(x, z, step, reference, candidate, recheck);
        if (before != after && (after == State.MATCHED || after == State.REJECTED)) {
            if (after == State.MATCHED) matches.increment();
            else rejected.increment();
            remember(biome, step, after == State.MATCHED);
        }
    }

    // Only newly decoded rows. Limit speculative work even on a large homogeneous plateau.
    void preview(int x, int z, int step, int width, int[] missing, int count,
                 ClientColumnSample[] rows, int offset, int stride) {
        if (disabled || step < 4 || matches.sum() == 0) return;
        int remaining = 2;
        for (int n = 0; n < count && remaining > 0; n++) {
            int i = missing[n], dx = i % width, dz = i / width;
            int slot = offset + dz * stride + dx;
            var prior = rows[slot];
            if (!PredictionColumnAdmission.eligible(prior, sea)
                    || admission.state(prior.biomeIndex(), step) != State.MATCHED) continue;
            remaining--;
            previews.increment();
            var candidate = sample(x + dx * step, z + dz * step);
            if (disabled) return;
            var next = admission.paint(prior, candidate, step, sea);
            if (prior != next) {
                rows[slot] = next;
                painted.increment();
            }
        }
    }
}
