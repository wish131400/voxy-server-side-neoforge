package dev.xantha.vss.client.prediction;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;

/** Coalesce repeated capture refreshes while keeping resident coverage visible. Manager lock owns this state. */
final class PredictionCaptureRefresh {
    static final long QUIET_NANOS = 100_000_000L, MAX_NANOS = 500_000_000L;
    private record Burst(long first, long latest, boolean repeated, boolean background) {
        long deadline() { return background ? 1_000_000_000L : MAX_NANOS; }
    }
    private final Map<PredictionTileKey, Burst> bursts = new HashMap<>();
    void changed(PredictionTileKey key, long now) {
        changed(key, now, false);
    }
    void changed(PredictionTileKey key, long now, boolean interruptedGrid) {
        changed(key, now, interruptedGrid, false);
    }
    void changed(PredictionTileKey key, long now, boolean interruptedGrid, boolean background) {
        Burst old = bursts.get(key);
        bursts.put(key, old == null ? new Burst(now, now, interruptedGrid || background, background)
                : new Burst(old.first(), now, true, old.background() && background));
    }
    boolean defer(PredictionTileKey key, long now) {
        Burst burst = bursts.get(key);
        return burst != null && burst.repeated() && now - burst.latest() < (burst.background() ? 250_000_000L : QUIET_NANOS)
                && now - burst.first() < burst.deadline();
    }
    void started(PredictionTileKey key) { bursts.remove(key); }
    void retain(Set<PredictionTileKey> keys) { bursts.keySet().retainAll(keys); }
    void clear() { bursts.clear(); }
}
