package dev.xantha.vss.networking.server.diagnostics;

import java.util.concurrent.atomic.AtomicLong;

public final class ServerRequestStats {
    private final AtomicLong columnRequests = new AtomicLong();
    private final AtomicLong duplicateRequests = new AtomicLong();
    private final AtomicLong distanceRejectedRequests = new AtomicLong();
    private final AtomicLong upToDateResponses = new AtomicLong();
    private final AtomicLong cacheHits = new AtomicLong();
    private final AtomicLong diskReadsSubmitted = new AtomicLong();
    private final AtomicLong diskReadHits = new AtomicLong();
    private final AtomicLong diskReadMisses = new AtomicLong();
    private final AtomicLong diskReadFailures = new AtomicLong();
    private final AtomicLong preloadReusedReads = new AtomicLong();

    private final AtomicLong generationRequested = new AtomicLong();
    private final AtomicLong generationAccepted = new AtomicLong();
    private final AtomicLong generationRejected = new AtomicLong();
    private final AtomicLong loadedAccepted = new AtomicLong();
    private final AtomicLong lateCacheHits = new AtomicLong();
    private final AtomicLong storedHits = new AtomicLong();
    private final AtomicLong nbtHits = new AtomicLong();
    private final AtomicLong anchorLimited = new AtomicLong();
    private final AtomicLong anchorLimitedAfterRead = new AtomicLong();
    private final AtomicLong anchorReadMisses = new AtomicLong();
    private final AtomicLong sentParts = new AtomicLong();
    private final AtomicLong sentColumns = new AtomicLong();
    private final AtomicLong estimatedWireBytes = new AtomicLong();
    private final AtomicLong rawBodyBytes = new AtomicLong();

    public void recordGenerationRequested() { generationRequested.incrementAndGet(); }
    public void recordGenerationSubmission(boolean accepted) {
        (accepted ? generationAccepted : generationRejected).incrementAndGet();
    }
    public void recordLoadedAccepted() { loadedAccepted.incrementAndGet(); }
    public void recordLateCacheHit() { lateCacheHits.incrementAndGet(); }
    public void recordStoredHit() { storedHits.incrementAndGet(); }
    public void recordNbtHit() { nbtHits.incrementAndGet(); }
    public void recordAnchorLimited(boolean afterRead) {
        (afterRead ? anchorLimitedAfterRead : anchorLimited).incrementAndGet();
    }
    public void recordAnchorReadMiss() { anchorReadMisses.incrementAndGet(); }

    // Count handed-off parts, not queued or expired batches. Wire size is the same
    // estimate used for bandwidth credit; it excludes transport framing.
    public void recordSentPart(int wireBytes, int rawBytes, boolean completesColumn) {
        sentParts.incrementAndGet();
        if (completesColumn) sentColumns.incrementAndGet();
        estimatedWireBytes.addAndGet(wireBytes);
        rawBodyBytes.addAndGet(rawBytes);
    }

    // Tick-thread only. Snapshot cumulative handoffs, never reset command counters
    // or allocate per packet. The outer tick also runs after the last player leaves.
    static final long TRAFFIC_INTERVAL_NANOS = 30_000_000_000L;
    private long windowStart, baseParts, baseColumns, baseWire, baseRaw;
    private int bandwidthTicks, packetCapTicks, stalledTicks;
    private long peakDebt;

    public void resetLodTraffic(long now) {
        windowStart = now;
        baseParts = sentParts.get();
        baseColumns = sentColumns.get();
        baseWire = estimatedWireBytes.get();
        baseRaw = rawBodyBytes.get();
        bandwidthTicks = packetCapTicks = stalledTicks = 0;
        peakDebt = 0;
    }

    /** Once per pressured flush with work remaining. A no-progress round is not
     * evidence of global bandwidth exhaustion (personal limits, Netty, etc.). */
    public void recordLodPressure(boolean noProgress, boolean packetCap, long creditBytes) {
        if (noProgress) stalledTicks++;
        else if (packetCap) packetCapTicks++;
        else bandwidthTicks++;
        if (creditBytes < 0) peakDebt = Math.max(peakDebt, creditBytes == Long.MIN_VALUE ? Long.MAX_VALUE : -creditBytes);
    }

    public String pollLodTraffic(long now, long limitBytesPerSecond, int packetLimit, boolean stopping) {
        long elapsed = now - windowStart;
        if (elapsed <= 0 || (!stopping && elapsed < TRAFFIC_INTERVAL_NANOS)) return null;
        long parts = sentParts.get() - baseParts;
        long columns = sentColumns.get() - baseColumns;
        long wire = estimatedWireBytes.get() - baseWire;
        long raw = rawBodyBytes.get() - baseRaw;
        String line = null;
        if (parts != 0 || bandwidthTicks != 0 || packetCapTicks != 0 || stalledTicks != 0) {
            double seconds = elapsed / 1_000_000_000.0;
            line = String.format(java.util.Locale.ROOT,
                    "VSS LOD traffic: windowSec=%.3f sentParts=%d sentColumns=%d rawBodyBytes=%d "
                    + "estimatedWireBytes=%d estimatedWireBytesPerSec=%.1f columnsPerSec=%.2f "
                    + "limitBytesPerSecNow=%d packetLimitPerTickNow=%d bandwidthBlockedTicks=%d "
                    + "packetCapTicks=%d stalledTicks=%d peakCreditDebtBytes=%d",
                    seconds, parts, columns, raw, wire, wire / seconds, columns / seconds,
                    limitBytesPerSecond, packetLimit, bandwidthTicks, packetCapTicks, stalledTicks, peakDebt);
        }
        resetLodTraffic(now);
        return line;
    }

    public String lodDiagnostics() {
        return "realLod={generationRequested=" + generationRequested.get()
                + ", generationAccepted=" + generationAccepted.get() + ", generationRejected=" + generationRejected.get()
                + ", cacheHits=" + cacheHits.get() + ", loadedAccepted=" + loadedAccepted.get()
                + ", storedHits=" + storedHits.get() + ", nbtHits=" + nbtHits.get()
                + ", lateCacheHits=" + lateCacheHits.get()
                + ", preloadReuse=" + preloadReusedReads.get() + ", anchorLimited=" + anchorLimited.get()
                + ", anchorLimitedAfterRead=" + anchorLimitedAfterRead.get() + ", anchorReadMisses=" + anchorReadMisses.get()
                + ", sentColumns=" + sentColumns.get() + ", sentParts=" + sentParts.get()
                + ", estimatedWireBytes=" + estimatedWireBytes.get() + ", rawBodyBytes=" + rawBodyBytes.get() + "}";
    }

    public void recordColumnRequest() {
        columnRequests.incrementAndGet();
    }

    public void recordDuplicateRequest() {
        duplicateRequests.incrementAndGet();
    }

    public void recordDistanceRejectedRequest() {
        distanceRejectedRequests.incrementAndGet();
    }

    public void recordUpToDateResponse() {
        upToDateResponses.incrementAndGet();
    }

    public void recordCacheHit() {
        cacheHits.incrementAndGet();
    }

    public void recordDiskReadSubmitted() {
        diskReadsSubmitted.incrementAndGet();
    }

    public void recordDiskReadHit() {
        diskReadHits.incrementAndGet();
    }

    public void recordDiskReadMiss() {
        diskReadMisses.incrementAndGet();
    }

    public void recordDiskReadFailure() {
        diskReadFailures.incrementAndGet();
    }

    public void recordPreloadReuse() {
        preloadReusedReads.incrementAndGet();
    }

    public Snapshot snapshot() {
        return new Snapshot(
                columnRequests.get(),
                duplicateRequests.get(),
                distanceRejectedRequests.get(),
                upToDateResponses.get(),
                cacheHits.get(),
                diskReadsSubmitted.get(),
                diskReadHits.get(),
                diskReadMisses.get(),
                diskReadFailures.get());
    }

    public record Snapshot(
            long columnRequests,
            long duplicateRequests,
            long distanceRejectedRequests,
            long upToDateResponses,
            long cacheHits,
            long diskReadsSubmitted,
            long diskReadHits,
            long diskReadMisses,
            long diskReadFailures) {
    }
}
