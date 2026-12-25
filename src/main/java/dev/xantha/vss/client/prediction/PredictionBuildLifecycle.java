package dev.xantha.vss.client.prediction;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Reservations follow a task across priority changes and may be released exactly once. */
final class PredictionBuildLifecycle<K> {
    private final PredictionTileStates<K> states;
    private final AtomicInteger wideGrids = new AtomicInteger();
    private final AtomicInteger details, surfaces, completions, previews;

    PredictionBuildLifecycle(PredictionTileStates<K> states, AtomicInteger details, AtomicInteger surfaces,
                             AtomicInteger completions, AtomicInteger previews) {
        this.states = states;
        this.details = details;
        this.surfaces = surfaces;
        this.completions = completions;
        this.previews = previews;
    }

    Slots reserve(boolean surface, boolean farCompletion, boolean farPreview) {
        return reserve(surface, farCompletion, farPreview, false);
    }

    int wideGrids() { return wideGrids.get(); }

    Slots reserve(boolean surface, boolean farCompletion, boolean farPreview, boolean wideGrid) {
        if (wideGrid) wideGrids.incrementAndGet();
        details.incrementAndGet();
        if (surface) surfaces.incrementAndGet();
        if (farCompletion) completions.incrementAndGet();
        if (farPreview) previews.incrementAndGet();
        return new Slots(this, surface, farCompletion, farPreview, wideGrid);
    }

    void finish(K key) {
        // Flags 1..7 are build membership only. Leave ready, dirty and timestamps intact.
        states.clearFlags(key, 0xfeL, 4);
    }

    static final class Slots implements AutoCloseable {
        private final PredictionBuildLifecycle<?> owner;
        final boolean surface, farCompletion, farPreview, wideGrid;
        private final AtomicBoolean held = new AtomicBoolean(true);
        Slots(PredictionBuildLifecycle<?> owner, boolean surface, boolean farCompletion, boolean farPreview, boolean wideGrid) {
            this.wideGrid = wideGrid;
            this.owner = owner;
            this.surface = surface;
            this.farCompletion = farCompletion;
            this.farPreview = farPreview;
        }
        @Override public void close() {
            if (!held.compareAndSet(true, false)) return;
            if (surface) owner.surfaces.decrementAndGet();
            if (farCompletion) owner.completions.decrementAndGet();
            if (farPreview) owner.previews.decrementAndGet();
            if (wideGrid) owner.wideGrids.decrementAndGet();
            owner.details.decrementAndGet();
        }
    }
}
