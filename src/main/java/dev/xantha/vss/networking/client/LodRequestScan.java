package dev.xantha.vss.networking.client;

import dev.xantha.vss.common.ChebyshevRingOffsets;
import dev.xantha.vss.common.PositionUtil;
import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.compat.ModCompat;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.client.multiplayer.ClientLevel;

/** Session-local discovery cursors. Runs under the request manager's monitor.
 * The manager owns tracking and the output buffers. Only accepted columns advance the batch count. */
final class LodRequestScan {
    private static final int MAX_DEFERRED_CANDIDATES_PER_TICK = 2048;
    private static final int PRESENCE_AUDIT_CANDIDATES_PER_TICK = 256;
    private static final long PRESENCE_AUDIT_MAX_NANOS = 250_000L;
    private static final long FULL_SCAN_RETRY_INTERVAL_NANOS = 15_000_000_000L;

    private final LodRequestManager owner;
    int orderedOffsetDistance = -1;
    int orderedOffsetCount;
    int scanOffsetIndex;
    int nearScanOffsetIndex;
    int presenceAuditOffsetIndex;
    int softFrontierRadius;
    boolean scanCompletedForCurrentOffsets;
    boolean nearScanCompletedForCurrentOffsets;
    int stalledOuterScans;
    boolean nearScanCompletedOnce;
    long nextNearAuditNanos;
    private long nextFullScanRetryNanos;

    LodRequestScan(LodRequestManager owner) {
        this.owner = owner;
    }

    // Service confirmed work before discovering more misses. Bound this phase so
    // cooling/deferred candidates cannot consume the whole tick or probe budget.
    int collectRequests(int playerCx, int playerCz, int lodDistance, int protectedSyncDistance,
                        int maxCount, RequestWindow requestWindow, long now, ScanBudget scanBudget) {
        // Only promote the outer cursor after repeated contention. Never preempt the first near pass.
        boolean competing = nearScanCompletedOnce && !scanCompletedForCurrentOffsets
                && owner.sessionConfig.sharedSyncWindow() && requestWindow.hasAnySyncCapacity();
        int previousCursor = scanOffsetIndex;
        boolean promoteOuter = competing && stalledOuterScans >= 7;
        int count = 0;
        // Read-only sessions share even the first near read with distant retries.
        // Let the near cursor claim one slot first, instead of parking behind a retry backlog.
        if (!promoteOuter && !nearScanCompletedForCurrentOffsets && owner.deferredColumns.queuedEntries() > 0
                && owner.sessionConfig.sharedSyncWindow() && !owner.usesCacheProbePass() && requestWindow.hasNearSyncCapacity()) {
            count = scanNearSyncColumns(playerCx, playerCz, lodDistance, protectedSyncDistance,
                    0,
                    Math.min(1, maxCount), requestWindow, now, scanBudget.slice(4));
        } else if (promoteOuter) {
            count = scanNewSyncColumns(playerCx, playerCz, lodDistance, protectedSyncDistance,
                    0,
                    Math.min(1, maxCount), requestWindow, now, lodDistance, scanBudget.slice(4));
        }
        // Discovery only queues generation candidates. When these are the only free slots,
        // reserving half of this batch for discovery leaves them idle until another scan.
        boolean generationOnly = owner.nearGenerationOnly() && !owner.customRadius() && requestWindow.hasGenerationCapacity()
                && requestWindow.remaining() == requestWindow.generationRemaining();
        int deferredLimit = generationOnly ? maxCount : Math.min(maxCount, count + Math.max(1, maxCount / 2));
        count = drainDeferredColumns(playerCx, playerCz, lodDistance, protectedSyncDistance,
                count,
                deferredLimit, requestWindow, now, scanBudget.slice(3));
        count = scanNearSyncColumns(playerCx, playerCz, lodDistance, protectedSyncDistance,
                count,
                maxCount, requestWindow, now, nearScanCompletedOnce ? scanBudget.slice(2) : scanBudget);
        if (!nearScanCompletedOnce && nearScanCompletedForCurrentOffsets) {
            // Do not immediately scan the same near columns a second time.
            scanOffsetIndex = Math.max(scanOffsetIndex, Math.min(orderedOffsetCount,
                    ChebyshevRingOffsets.firstIndexForRing(owner.priorityScanRadius(lodDistance) + 1)));
        }
        nearScanCompletedOnce |= nearScanCompletedForCurrentOffsets;
        // After a promoted read, spend any spare slots without crossing a second ring.
        int outerLimit = promoteOuter ? RingScanGate.fromCursor(previousCursor, orderedOffsetCount).ringLimit() : lodDistance;
        if (LodRequestManager.shouldRunOuterScan(nearScanCompletedOnce)) {
            count = scanNewSyncColumns(playerCx, playerCz, lodDistance, protectedSyncDistance,
                    count,
                    maxCount, requestWindow, now, outerLimit, scanBudget);
        }
        if (promoteOuter || scanOffsetIndex != previousCursor) stalledOuterScans = 0;
        else if (competing) stalledOuterScans++;
        return count;
    }

    private int scanNearSyncColumns(
            int playerCx,
            int playerCz,
            int lodDistance,
            int protectedSyncDistance,
            int count,
            int maxCount,
            RequestWindow requestWindow,
            long now,
            ScanBudget scanBudget) {
        // Revisit cooled-down holes without waiting for the entire outer scan.
        if (nearScanCompletedForCurrentOffsets && now - nextNearAuditNanos >= 0L) {
            nearScanOffsetIndex = 0;
            nearScanCompletedForCurrentOffsets = false;
        }
        if (!nearScanCompletedForCurrentOffsets) nextNearAuditNanos = now + 5_000_000_000L;
        if (nearScanCompletedForCurrentOffsets
                || orderedOffsetCount == 0
                || !hasScanCapacity(requestWindow, 0)
                || lodDistance <= 0
                || !scanBudget.canScanMore()) {
            return count;
        }

        int maxAllowedRing = owner.priorityScanRadius(lodDistance);
        int totalCandidates = orderedOffsetCount;
        while (count < maxCount
                && hasScanCapacity(requestWindow, 0)
                && scanBudget.canScanMore()) {
            if (nearScanOffsetIndex >= totalCandidates) {
                nearScanCompletedForCurrentOffsets = true;
                return count;
            }

            long offset = ChebyshevRingOffsets.offsetAt(nearScanOffsetIndex);
            int offsetRing = ChebyshevRingOffsets.ring(offset);
            if (offsetRing > maxAllowedRing) {
                nearScanCompletedForCurrentOffsets = true;
                return count;
            }

            int cx = playerCx + ChebyshevRingOffsets.decodeX(offset);
            int cz = playerCz + ChebyshevRingOffsets.decodeZ(offset);
            long packed = PositionUtil.packPosition(cx, cz);
            if (isInsideProtectedSyncWindow(packed, playerCx, playerCz, protectedSyncDistance)
                    || owner.dirtyColumns.contains(packed)
                    || owner.requeueGenerationCandidate(packed)
                    || !owner.shouldRequestColumn(packed, now)) {
                nearScanOffsetIndex++;
                scanBudget.recordCandidate();
                updateSoftFrontier(offsetRing, lodDistance);
                continue;
            }
            if (shouldWaitForFirstPassCacheProbe(packed, requestWindow)) {
                break;
            }
            nearScanOffsetIndex++;
            scanBudget.recordCandidate();
            updateSoftFrontier(offsetRing, lodDistance);

            count = appendRequestCluster(
                    packed,
                    playerCx,
                    playerCz,
                    lodDistance,
                    protectedSyncDistance,
                    count,
                    maxCount,
                    requestWindow,
                    now,
                    maxAllowedRing);
        }
        return count;
    }

    void auditKnownPresence(
            ClientLevel level,
            int playerCx,
            int playerCz,
            int lodDistance) {
        if (!ModCompat.isVoxyLoaded() || lodDistance <= 0) {
            return;
        }
        ensureOrderedOffsets(lodDistance);
        int candidateCount = orderedOffsetCount;
        if (candidateCount <= 0) {
            return;
        }

        long deadline = System.nanoTime() + PRESENCE_AUDIT_MAX_NANOS;
        for (int checked = 0; checked < PRESENCE_AUDIT_CANDIDATES_PER_TICK; checked++) {
            if ((checked & 7) == 0 && System.nanoTime() >= deadline) {
                break;
            }
            if (presenceAuditOffsetIndex >= candidateCount) {
                presenceAuditOffsetIndex = 0;
            }
            long offset = ChebyshevRingOffsets.offsetAt(presenceAuditOffsetIndex++);
            long packed = PositionUtil.packPosition(
                    playerCx + ChebyshevRingOffsets.decodeX(offset),
                    playerCz + ChebyshevRingOffsets.decodeZ(offset));
            if (owner.columnTimestamps.get(packed) <= 0L || owner.requestTracker.contains(packed)) {
                continue;
            }
            if (owner.presenceReporter.getLocalColumnState(level, owner.lastDimension, packed)
                    == ModCompat.LocalColumnState.MISSING) {
                owner.reconcileMissingColumn(packed);
            }
        }
    }

    int drainDeferredColumns(
            int playerCx,
            int playerCz,
            int lodDistance,
            int protectedSyncDistance,
            int count,
            int maxCount,
            RequestWindow requestWindow,
            long now,
            ScanBudget scanBudget) {
        if (count >= maxCount) {
            owner.generationDiagnostics.record("deferredAllBatchFull");
            return count;
        }
        if (owner.deferredColumns.queuedEntries() <= 0) {
            return count;
        }
        if (!scanBudget.canScanMore()) {
            owner.generationDiagnostics.record("deferredAllBudgetExhausted");
            return count;
        }

        var candidates = new LongArrayList(32);
        int attempts = Math.min(MAX_DEFERRED_CANDIDATES_PER_TICK, owner.deferredColumns.queuedEntries());
        int pollLimit = Math.min(32, Math.min(maxCount - count, requestWindow.remaining()));
        try {
            while (attempts > 0 && count < maxCount && scanBudget.canScanMore()
                    && (requestWindow.hasAnyNormalCandidateCapacity()
                        || !owner.dirtyColumns.isEmpty() && requestWindow.canSend(true, false, 0))) {
                // The queue already orders urgent work and then distance. Pull
                // small batches instead of removing/sorting/reinserting 2,048
                // entries even when only one request slot remains.
                // Avoid detaching 32 ready entries to use one slot. Ramp up only when a
                // blocked prefix makes us search farther, still charging every candidate.
                int first = candidates.size();
                owner.deferredColumns.pollInto(Math.min(pollLimit, Math.min(attempts, scanBudget.remainingCandidates())), candidates);
                pollLimit = Math.min(32, pollLimit * 2);
                int polled = candidates.size() - first;
                if (polled == 0) break;
                attempts -= polled;
                owner.generationDiagnostics.add("deferredAllPolled", polled);
                for (int i = first; i < candidates.size(); i++) {
                    long packed = candidates.getLong(i);
                    boolean dirtyRefresh = owner.dirtyColumns.contains(packed);
                    if (!scanBudget.canScanMore()) {
                        owner.generationDiagnostics.record("deferredCandidateBudgetExhausted");
                        continue;
                    }
                    scanBudget.recordCandidate();
                    if (count >= maxCount || !requestWindow.hasCapacity()) {
                        owner.generationDiagnostics.record("deferredCandidateBatchOrWindowFull");
                        continue;
                    }
                    if (!owner.deferredColumns.contains(packed)) {
                        owner.generationDiagnostics.record("deferredNoLongerQueued");
                        continue;
                    }

                    int cx = PositionUtil.unpackX(packed);
                    int cz = PositionUtil.unpackZ(packed);
                    int ring = PositionUtil.chebyshevDistance(cx, cz, playerCx, playerCz);

                    // Dirty notifications include the existing retention buffer. Fetch their
                    // replacement there too; otherwise prediction waits on an unsendable request.
                    if (ring > lodDistance + (dirtyRefresh ? VSSConstants.LOD_DISTANCE_BUFFER : 0)) {
                        owner.deferredColumns.remove(packed);
                        owner.generationDiagnostics.record("deferredOutsideDistance");
                        if (!dirtyRefresh) {
                            owner.clearMissState(packed);
                        }
                        continue;
                    }

                    // A clipped column has not been read. Preserve its queue entry (including dirty
                    // urgency); never turn a distance rejection into a disk miss or a retry penalty.
                    if (owner.outsideReadWindow(packed)) {
                        continue;
                    }
                    if (owner.isCoolingDown(packed, now)) {
                        owner.generationDiagnostics.record("deferredCooldown");
                        continue;
                    }
                    if (!owner.shouldRequestColumn(packed, now)) {
                        owner.deferredColumns.remove(packed);
                        owner.generationDiagnostics.record("deferredNotRequestable");
                        continue;
                    }

                    if (!dirtyRefresh && skipDisabledBands() && ring > VSSConstants.SYNC_NEAR_DISTANCE_CHUNKS
                            && disabledSyncBandEnd(ring) > 0) {
                        owner.deferredColumns.remove(packed);
                        owner.clearMissState(packed);
                        continue;
                    }
                    if (!dirtyRefresh && owner.outerReadOnly(packed) && owner.outerReadsFull()) {
                        continue;
                    }
                    boolean generationCandidate = !dirtyRefresh && owner.isGenerationCandidate(packed);
                    boolean cacheProbe = !dirtyRefresh
                            && !generationCandidate
                            && requiresFirstPassCacheProbe(packed);
                    if (!dirtyRefresh
                            && !generationCandidate
                            && !cacheProbe
                            && isInsideProtectedSyncWindow(packed, playerCx, playerCz, protectedSyncDistance)) {
                        owner.deferredColumns.remove(packed);
                        owner.generationDiagnostics.record("deferredProtectedWindow");
                        continue;
                    }
                    if (!requestWindow.canSend(dirtyRefresh, generationCandidate, cacheProbe, ring)) {
                        owner.generationDiagnostics.record(generationCandidate ? "deferredNoGenerationSlot"
                                : dirtyRefresh ? "deferredNoDirtySlot" : cacheProbe ? "deferredNoProbeSlot"
                                : "deferredNoSyncSlot");
                        continue;
                    }

                    owner.deferredColumns.remove(packed);
                    count = owner.appendRequest(
                            packed,
                            count,
                            generationCandidate,
                            cacheProbe,
                            now);
                    requestWindow.record(dirtyRefresh, generationCandidate, cacheProbe, ring);
                }
            }
        } finally {
            owner.deferredColumns.restoreDeferred(candidates, owner.dirtyColumns::contains);
        }
        return count;
    }

    private int scanNewSyncColumns(
            int playerCx,
            int playerCz,
            int lodDistance,
            int protectedSyncDistance,
            int count,
            int maxCount,
            RequestWindow requestWindow,
            long now,
            int maxAllowedRing,
            ScanBudget scanBudget) {
        if (!requestWindow.hasAnyNormalCandidateCapacity() || orderedOffsetCount == 0 || !scanBudget.canScanMore()) {
            return count;
        }
        if (scanCompletedForCurrentOffsets) {
            if (now - nextFullScanRetryNanos < 0L) {
                return count;
            }
            scanCompletedForCurrentOffsets = false;
            scanOffsetIndex = 0;
        }

        int totalCandidates = orderedOffsetCount;

        RingScanGate ringGate = RingScanGate.fromCursor(scanOffsetIndex, totalCandidates);

        while (count < maxCount
                && requestWindow.hasAnyNormalCandidateCapacity()
                && scanBudget.canScanMore()) {
            if (scanOffsetIndex >= totalCandidates) {
                scanCompletedForCurrentOffsets = true;
                softFrontierRadius = lodDistance;
                nextFullScanRetryNanos = now + FULL_SCAN_RETRY_INTERVAL_NANOS;
                return count;
            }

            long offset = ChebyshevRingOffsets.offsetAt(scanOffsetIndex);
            int offsetRing = ChebyshevRingOffsets.ring(offset);

            if (offsetRing > maxAllowedRing) {
                break;
            }
            // A disabled sync band must not pin the cursor in front of a later enabled band.
            if (offsetRing > VSSConstants.SYNC_NEAR_DISTANCE_CHUNKS
                    && (skipDisabledBands() || !owner.usesCacheProbePass())) {
                int skipTo = disabledSyncBandEnd(offsetRing);
                if (skipTo > 0) {
                    scanOffsetIndex = Math.min(totalCandidates, ChebyshevRingOffsets.firstIndexForRing(skipTo + 1));
                    break;
                }
            }
            if (!hasScanCapacity(requestWindow, offsetRing)) {
                break;
            }

            // Scan at most the ring where this tick started. Cooldowns and known
            // columns must not let the cursor leap over intermediate rings.
            if (!ringGate.allows(offsetRing)) {
                break;
            }

            int cx = playerCx + ChebyshevRingOffsets.decodeX(offset);
            int cz = playerCz + ChebyshevRingOffsets.decodeZ(offset);
            long packed = PositionUtil.packPosition(cx, cz);
            if (isInsideProtectedSyncWindow(packed, playerCx, playerCz, protectedSyncDistance)
                    || owner.dirtyColumns.contains(packed)
                    || owner.requeueGenerationCandidate(packed)
                    || !owner.shouldRequestColumn(packed, now)) {
                scanOffsetIndex++;
                scanBudget.recordCandidate();
                updateSoftFrontier(offsetRing, lodDistance);
                continue;
            }
            if (shouldWaitForFirstPassCacheProbe(packed, requestWindow)) {
                break;
            }
            scanOffsetIndex++;
            scanBudget.recordCandidate();
            updateSoftFrontier(offsetRing, lodDistance);

            count = appendRequestCluster(
                    packed,
                    playerCx,
                    playerCz,
                    lodDistance,
                    protectedSyncDistance,
                    count,
                    maxCount,
                    requestWindow,
                    now,
                    maxAllowedRing);

        }
        return count;
    }

    private int appendRequestCluster(
            long centerPacked,
            int playerCx,
            int playerCz,
            int lodDistance,
            int protectedSyncDistance,
            int count,
            int maxCount,
            RequestWindow requestWindow,
            long now,
            int maxAllowedRing) {
        int centerX = PositionUtil.unpackX(centerPacked);
        int centerZ = PositionUtil.unpackZ(centerPacked);
        int centerRing = LodRequestManager.chebyshevDistance(centerPacked, playerCx, playerCz);

        if (centerRing > maxAllowedRing) {
            return count;
        }

        count = appendClusterCandidate(centerPacked, playerCx, playerCz, lodDistance, protectedSyncDistance, count, maxCount, requestWindow, now, centerRing);

        for (int dz = -1; dz <= 1 && count < maxCount && requestWindow.hasNormalCandidateCapacity(centerRing); dz++) {
            for (int dx = -1; dx <= 1 && count < maxCount && requestWindow.hasNormalCandidateCapacity(centerRing); dx++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                long packed = PositionUtil.packPosition(centerX + dx, centerZ + dz);
                int neighborRing = LodRequestManager.chebyshevDistance(packed, playerCx, playerCz);

                if (neighborRing <= centerRing && neighborRing <= maxAllowedRing) {
                    count = appendClusterCandidate(packed, playerCx, playerCz, lodDistance, protectedSyncDistance, count, maxCount, requestWindow, now, centerRing);
                }
            }
        }
        return count;
    }

    private int appendClusterCandidate(
            long packed,
            int playerCx,
            int playerCz,
            int lodDistance,
            int protectedSyncDistance,
            int count,
            int maxCount,
            RequestWindow requestWindow,
            long now,
            int maxClusterRing) {
        int cx = PositionUtil.unpackX(packed);
        int cz = PositionUtil.unpackZ(packed);
        int ring = PositionUtil.chebyshevDistance(cx, cz, playerCx, playerCz);
        if (count >= maxCount) {
            return count;
        }
        if (ring > lodDistance
                || (protectedSyncDistance > 0 && ring <= protectedSyncDistance)
                || ring > maxClusterRing
                || !owner.shouldRequestColumn(packed, now)) {
            return count;
        }

        // Clusters at an enabled band's inner edge can overlap a disabled band.
        if (ring > VSSConstants.SYNC_NEAR_DISTANCE_CHUNKS && skipDisabledBands()
                && disabledSyncBandEnd(ring) > 0) return count;
        if (owner.outerReadOnly(packed) && owner.outerReadsFull()) return count;
        if (owner.dirtyColumns.contains(packed) || owner.requeueGenerationCandidate(packed)) {
            return count;
        }

        if (shouldWaitForFirstPassCacheProbe(packed, requestWindow)) {
            return count;
        }
        boolean generationCandidate = owner.isGenerationCandidate(packed);
        boolean cacheProbe = !generationCandidate
                && shouldUseFirstPassCacheProbe(packed, ring, requestWindow);
        if (!requestWindow.canSend(false, generationCandidate, cacheProbe, ring)) {
            return count;
        }

        count = owner.appendRequest(
                packed,
                count,
                generationCandidate,
                cacheProbe,
                now);
        requestWindow.record(false, generationCandidate, cacheProbe, ring);
        return count;
    }

    private boolean shouldUseFirstPassCacheProbe(long packed, int ring, RequestWindow requestWindow) {
        if (!requestWindow.hasCacheProbeCapacity() || !requiresFirstPassCacheProbe(packed)) {
            return false;
        }
        return requestWindow.canSend(false, false, true, ring);
    }

    private boolean shouldWaitForFirstPassCacheProbe(long packed, RequestWindow requestWindow) {
        return requiresFirstPassCacheProbe(packed) && !requestWindow.hasCacheProbeCapacity();
    }

    private boolean requiresFirstPassCacheProbe(long packed) {
        return owner.sessionConfig != null
                && owner.sessionConfig.enabled()
                && owner.usesCacheProbePass() && !owner.outerReadOnly(packed)
                && owner.columnTimestamps.get(packed) <= 0L
                && !owner.diskMissedColumns.contains(packed)
                && !owner.hasKnownColumn(packed);
    }

    private boolean skipDisabledBands() {
        return owner.sessionConfig != null && (owner.sessionConfig.sharedSyncWindow() || owner.nearGenerationOnly());
    }

    private int disabledSyncBandEnd(int ring) {
        if (ring <= VSSConstants.SYNC_MID_DISTANCE_CHUNKS) {
            return owner.sessionConfig.midSyncRateLimitPerTick() == 0 ? VSSConstants.SYNC_MID_DISTANCE_CHUNKS : 0;
        }
        if (ring <= VSSConstants.SYNC_FAR_DISTANCE_CHUNKS) {
            return owner.sessionConfig.farSyncRateLimitPerTick() == 0 ? VSSConstants.SYNC_FAR_DISTANCE_CHUNKS : 0;
        }
        return owner.sessionConfig.distantSyncRateLimitPerTick() == 0 ? owner.getEffectiveLodDistance() : 0;
    }

    private boolean hasScanCapacity(RequestWindow window, int ring) {
        if (owner.nearGenerationOnly() && ring > owner.generationRadius()) {
            return window.hasSyncCapacity(ring) && !owner.outerReadsFull();
        }
        return owner.usesCacheProbePass() ? window.hasNormalCandidateCapacity(ring) : window.hasSyncCapacity(ring);
    }

    void resetScanCursor() {
        scanOffsetIndex = 0;
        resetNearScanCursor();
        nearScanCompletedOnce = false;
        scanCompletedForCurrentOffsets = false;
        nextFullScanRetryNanos = 0L;
        owner.scanTickCounter = LodRequestManager.SCAN_INTERVAL_TICKS - 1;
    }

    void resetNearScanCursor() {
        nearScanOffsetIndex = 0;
        presenceAuditOffsetIndex = 0;
        nearScanCompletedForCurrentOffsets = false;
    }

    void resetScanCursorPastProtectedSyncWindow(int lodDistance) {
        int protectedSyncDistance = LodRequestManager.getVanillaProtectedSyncDistance();
        if (protectedSyncDistance <= 0) {
            resetScanCursor();
            return;
        }
        ensureOrderedOffsets(lodDistance);
        setScanCursorAtRing(Math.min(lodDistance + 1, protectedSyncDistance + 1));
    }

    void rebaseScanCursorAfterMove(int lodDistance) {
        ensureOrderedOffsets(lodDistance);
        // Preserve both incomplete passes while walking. Restarting each time the
        // player crosses a chunk kept distant discovery pinned to the inner rings.
        if (nearScanCompletedForCurrentOffsets) {
            nearScanOffsetIndex = 0;
            nearScanCompletedForCurrentOffsets = false;
        }
        // The new edge of the translated window must be visited on the next pass.
        // Do not reset an active pass, the audit cursor, or accepted generation.
        nextFullScanRetryNanos = 0L;
    }

    void setScanCursorAtRing(int ring) {
        if (orderedOffsetCount == 0 || ring <= 0) {
            resetScanCursor();
            return;
        }
        int clampedRing = Math.min(ring, orderedOffsetDistance + 1);
        int index = Math.min(orderedOffsetCount, ChebyshevRingOffsets.firstIndexForRing(clampedRing));
        resetNearScanCursor();
        nearScanCompletedOnce = false;
        scanOffsetIndex = index;
        softFrontierRadius = Math.max(0, Math.min(ring - 1, orderedOffsetDistance));
        scanCompletedForCurrentOffsets = index >= orderedOffsetCount;
        nextFullScanRetryNanos = 0L;
        owner.scanTickCounter = LodRequestManager.SCAN_INTERVAL_TICKS - 1;
    }

    void ensureOrderedOffsets(int lodDistance) {
        if (orderedOffsetDistance == lodDistance) {
            return;
        }

        orderedOffsetCount = ChebyshevRingOffsets.count(lodDistance);
        orderedOffsetDistance = lodDistance;
        resetScanCursor();
    }

    private static boolean isInsideProtectedSyncWindow(
            long packed,
            int playerCx,
            int playerCz,
            int protectedSyncDistance) {
        return protectedSyncDistance > 0 && LodRequestManager.chebyshevDistance(packed, playerCx, playerCz) <= protectedSyncDistance;
    }

    private void updateSoftFrontier(int ring, int lodDistance) {
        softFrontierRadius = Math.min(lodDistance, Math.max(softFrontierRadius, ring));
    }
}
