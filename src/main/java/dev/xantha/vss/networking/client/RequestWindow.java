package dev.xantha.vss.networking.client;

import dev.xantha.vss.common.VSSConstants;

final class RequestWindow {
    // Only legacy servers impose separate per-tick limits.
    private final int[] legacyLimits;
    private final int disabledBands;
    private int syncRemaining;
    private int generationRemaining;
    private int cacheProbeRemaining;
    private int dirtyRemaining;
    private int syncSent;
    private int generationSent;
    private int dirtySent;

    RequestWindow(
            int nearSyncRemaining,
            int midSyncRemaining,
            int farSyncRemaining,
            int distantSyncRemaining,
            int generationRemaining,
            int dirtyRemaining) {
        this(
                nearSyncRemaining,
                midSyncRemaining,
                farSyncRemaining,
                distantSyncRemaining,
                generationRemaining,
                0,
                dirtyRemaining);
    }

    RequestWindow(
            int nearSyncRemaining,
            int midSyncRemaining,
            int farSyncRemaining,
            int distantSyncRemaining,
            int generationRemaining,
            int cacheProbeRemaining,
            int dirtyRemaining) {
        this(new int[]{nearSyncRemaining, midSyncRemaining, farSyncRemaining, distantSyncRemaining},
                nearSyncRemaining + midSyncRemaining + farSyncRemaining + distantSyncRemaining,
                0, generationRemaining, cacheProbeRemaining, dirtyRemaining);
    }

    static RequestWindow shared(int slots, int disabledBands, int generation, int probes, int dirty) {
        return new RequestWindow(null, slots, disabledBands, generation, probes, dirty);
    }

    private RequestWindow(int[] legacyLimits, int slots, int disabledBands,
                          int generationRemaining, int cacheProbeRemaining, int dirtyRemaining) {
        this.legacyLimits = legacyLimits;
        this.syncRemaining = slots;
        this.disabledBands = disabledBands;
        this.generationRemaining = generationRemaining;
        this.cacheProbeRemaining = cacheProbeRemaining;
        this.dirtyRemaining = dirtyRemaining;
    }

    boolean hasCapacity() {
        return hasAnySyncCapacity() || generationRemaining > 0 || cacheProbeRemaining > 0 || dirtyRemaining > 0;
    }

    boolean hasAnySyncCapacity() {
        return syncRemaining > 0;
    }

    int generationRemaining() {
        return generationRemaining;
    }

    boolean hasGenerationCapacity() {
        return generationRemaining > 0;
    }

    boolean hasCacheProbeCapacity() {
        return cacheProbeRemaining > 0;
    }

    boolean hasAnyNormalCandidateCapacity() {
        return hasAnySyncCapacity() || hasGenerationCapacity() || hasCacheProbeCapacity();
    }

    boolean hasNormalCandidateCapacity(int ring) {
        return hasSyncCapacity(ring) || hasGenerationCapacity() || hasCacheProbeCapacity();
    }

    boolean hasNearSyncCapacity() {
        return hasSyncCapacity(0);
    }

    boolean hasSyncCapacity(int ring) {
        if (syncRemaining <= 0) return false;
        int band = bandIndex(ring);
        return legacyLimits != null ? legacyLimits[band] > 0
                : band == 0 || (disabledBands & (1 << (band - 1))) == 0;
    }

    int remaining() {
        return Math.max(0, syncRemaining)
                + Math.max(0, generationRemaining)
                + Math.max(0, cacheProbeRemaining)
                + Math.max(0, dirtyRemaining);
    }

    boolean canSend(boolean dirtyRefresh, boolean generationCandidate, int ring) {
        return canSend(dirtyRefresh, generationCandidate, false, ring);
    }

    boolean canSend(
            boolean dirtyRefresh,
            boolean generationCandidate,
            boolean cacheProbe,
            int ring) {
        if (dirtyRefresh) {
            return dirtyRemaining > 0;
        }
        if (generationCandidate) {
            return generationRemaining > 0;
        }
        return cacheProbe ? cacheProbeRemaining > 0 : hasSyncCapacity(ring);
    }

    void record(boolean dirtyRefresh, boolean generationCandidate, int ring) {
        record(dirtyRefresh, generationCandidate, false, ring);
    }

    void record(
            boolean dirtyRefresh,
            boolean generationCandidate,
            boolean cacheProbe,
            int ring) {
        if (dirtyRefresh) {
            dirtyRemaining--;
            dirtySent++;
        } else if (generationCandidate) {
            generationRemaining--;
            generationSent++;
        } else if (cacheProbe) {
            cacheProbeRemaining--;
        } else {
            syncRemaining--;
            if (legacyLimits != null) legacyLimits[bandIndex(ring)]--;
            syncSent++;
        }
    }

    int syncSent() {
        return syncSent;
    }

    int generationSent() {
        return generationSent;
    }

    int cacheProbeRemaining() {
        return cacheProbeRemaining;
    }

    int dirtySent() {
        return dirtySent;
    }

    private static int bandIndex(int ring) {
        if (ring <= VSSConstants.SYNC_NEAR_DISTANCE_CHUNKS) return 0;
        if (ring <= VSSConstants.SYNC_MID_DISTANCE_CHUNKS) return 1;
        return ring <= VSSConstants.SYNC_FAR_DISTANCE_CHUNKS ? 2 : 3;
    }
}
