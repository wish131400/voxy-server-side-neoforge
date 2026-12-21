package dev.xantha.vss.networking.server.diagnostics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class ServerRequestStatsTest {

    @Test void trafficUsesElapsedTimeAndMultipartHandoffsWithoutResettingTotals() {
        var stats = new ServerRequestStats();
        stats.resetLodTraffic(0);
        stats.recordSentPart(100, 300, false);
        assertNull(stats.pollLodTraffic(ServerRequestStats.TRAFFIC_INTERVAL_NANOS - 1, 500, 8, false));
        stats.recordSentPart(300, 900, true);
        String line = stats.pollLodTraffic(40_000_000_000L, 500, 8, false);
        assertTrue(line.contains("windowSec=40.000 sentParts=2 sentColumns=1 rawBodyBytes=1200"), line);
        assertTrue(line.contains("estimatedWireBytes=400 estimatedWireBytesPerSec=10.0"), line);
        assertTrue(line.contains("limitBytesPerSecNow=500 packetLimitPerTickNow=8"), line);
        assertNull(stats.pollLodTraffic(70_000_000_000L, 500, 8, false));
        stats.recordSentPart(80, 90, false);
        String tail = stats.pollLodTraffic(72_000_000_000L, 500, 8, true);
        assertTrue(tail.contains("sentParts=1 sentColumns=0 rawBodyBytes=90"), tail);
        assertTrue(tail.contains("estimatedWireBytes=80 estimatedWireBytesPerSec=40.0"), tail);
        assertNull(stats.pollLodTraffic(73_000_000_000L, 500, 8, true));
        assertTrue(stats.lodDiagnostics().contains("sentColumns=1, sentParts=3, estimatedWireBytes=480"));
    }

    @Test void zeroThroughputPressureIsVisibleAndDoesNotLeakAcrossWindowsOrServers() {
        var stats = new ServerRequestStats();
        long interval = ServerRequestStats.TRAFFIC_INTERVAL_NANOS;
        stats.resetLodTraffic(-interval);
        stats.recordLodPressure(false, false, -200);
        stats.recordLodPressure(false, false, -15);
        stats.recordLodPressure(false, true, 300);
        stats.recordLodPressure(true, false, 100);
        String line = stats.pollLodTraffic(0, 50, 1, false);
        assertTrue(line.contains("estimatedWireBytes=0 estimatedWireBytesPerSec=0.0"), line);
        assertTrue(line.contains("bandwidthBlockedTicks=2 packetCapTicks=1 stalledTicks=1 peakCreditDebtBytes=200"), line);
        assertNull(stats.pollLodTraffic(interval, 50, 1, false));
        stats.recordSentPart(100, 150, true);
        stats.recordLodPressure(false, true, -12);
        stats.resetLodTraffic(2 * interval);
        assertNull(stats.pollLodTraffic(3 * interval, 50, 1, false));
    }

    @Test
    void realColumnDiagnosticsSeparateSubmissionsHitsDowngradesAndMultipartTransfers() {
        ServerRequestStats stats = new ServerRequestStats();
        stats.recordGenerationRequested();
        stats.recordGenerationRequested();
        stats.recordGenerationSubmission(true);
        stats.recordGenerationSubmission(false);
        stats.recordCacheHit();
        stats.recordLoadedAccepted();
        stats.recordStoredHit();
        stats.recordNbtHit();
        stats.recordAnchorLimited(false);
        stats.recordAnchorLimited(true);
        stats.recordAnchorLimited(true);
        stats.recordAnchorReadMiss();
        stats.recordSentPart(80, 150, false);
        assertTrue(stats.lodDiagnostics().contains("sentColumns=0, sentParts=1"));
        stats.recordSentPart(40, 100, true);
        String text = stats.lodDiagnostics();
        assertTrue(text.contains("generationRequested=2, generationAccepted=1, generationRejected=1"), text);
        assertTrue(text.contains("cacheHits=1, loadedAccepted=1, storedHits=1, nbtHits=1"), text);
        assertTrue(text.contains("anchorLimited=1, anchorLimitedAfterRead=2, anchorReadMisses=1"), text);
        assertTrue(text.contains("sentColumns=1, sentParts=2, estimatedWireBytes=120, rawBodyBytes=250"), text);
    }

    @Test
    void recordsEachCounterIndependently() {
        ServerRequestStats stats = new ServerRequestStats();

        stats.recordColumnRequest();
        stats.recordDuplicateRequest();
        stats.recordDistanceRejectedRequest();
        stats.recordUpToDateResponse();
        stats.recordCacheHit();
        stats.recordDiskReadSubmitted();
        stats.recordDiskReadHit();
        stats.recordDiskReadMiss();
        stats.recordDiskReadFailure();

        ServerRequestStats.Snapshot snapshot = stats.snapshot();
        assertEquals(1L, snapshot.columnRequests());
        assertEquals(1L, snapshot.duplicateRequests());
        assertEquals(1L, snapshot.distanceRejectedRequests());
        assertEquals(1L, snapshot.upToDateResponses());
        assertEquals(1L, snapshot.cacheHits());
        assertEquals(1L, snapshot.diskReadsSubmitted());
        assertEquals(1L, snapshot.diskReadHits());
        assertEquals(1L, snapshot.diskReadMisses());
        assertEquals(1L, snapshot.diskReadFailures());
    }

    @Test
    void snapshotDoesNotChangeAfterLaterRecords() {
        ServerRequestStats stats = new ServerRequestStats();
        ServerRequestStats.Snapshot before = stats.snapshot();

        stats.recordColumnRequest();

        assertEquals(0L, before.columnRequests());
        assertEquals(1L, stats.snapshot().columnRequests());
    }
}
