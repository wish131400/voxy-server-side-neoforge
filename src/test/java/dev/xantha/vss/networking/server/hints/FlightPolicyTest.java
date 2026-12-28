package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.networking.server.hints.FlightPolicy.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FlightPolicyTest {
    final Course start = new Course(10, -0.5, 220, -0.5, 8, 0, 0, 1);
    final Scan safe = new Scan(start, 120);

    @Test void skipRequiresExtraClearanceAndStopsOnApproach() {
        assertFalse(start.canSkip(safe));
        assertTrue(start.canSkip(new Scan(start, 108)));
        assertFalse(start.canSkip(new Scan(start, FlightPolicy.UNKNOWN)));
        assertFalse(start.canSkip(null));
        var descending = new Course(11, 7.5, 219, -0.5, 8, -1, 0, 1);
        assertFalse(descending.canSkip(new Scan(start, 32)));
        assertFalse(new Course(20, 79.5, 220, -0.5, 8, 0, 0, 1).canSkip(new Scan(start, 60)));
        assertFalse(new Course(11, 0, 220, 8, 0, 0, 8, 1).canSkip(new Scan(start, 60)));
    }

    @Test void movingSeatMayLeadCachedHullByOnePhysicsStep() {
        var hull = new Hull(-3, 250, -3, 3, 253, 3);
        assertTrue(hull.align(6, 252, 0, 6, 0).carries(6, 252, 0));
        assertTrue(hull.align(-16, 252, 0, -16, 0).carries(-16, 252, 0));
        assertSame(hull, hull.align(0, 252, 0, 6, 0));
        assertSame(hull, hull.align(30, 252, 0, 30, 0));
        assertSame(hull, hull.align(14, 252, 0, 6, 0));
    }

    @Test void handoffRequiresPassengerInsideSableProtectionBounds() {
        var hull = new Hull(-3, 250, -3, 3, 252, 3);
        assertTrue(hull.carries(0, 252.6, 0));
        assertFalse(hull.carries(0, 253, 0));
        assertFalse(hull.carries(4, 251, 0));
        assertFalse(hull.carries(Double.NaN, 251, 0));
    }

    @Test void straightCruiseRequiresFreshLocalEvidence() {
        assertTrue(new Course(19, 71.5, 220, -0.5, 8, 0, 0, 1).clear(safe));
        assertFalse(new Course(20, 79.5, 220, -0.5, 8, 0, 0, 1).clear(safe));
        assertFalse(new Course(11, 100, 220, -0.5, 8, 0, 0, 1).clear(safe));
        assertFalse(start.clear(null));
        assertFalse(start.clear(new Scan(start, FlightPolicy.UNKNOWN)));
    }

    @Test void brakingTurningDescendingAndLargerHullRestore() {
        assertFalse(new Course(11, 3, 220, 0, 3, 0, 0, 1).clear(safe));
        assertFalse(new Course(11, 0, 220, 8, 0, 0, 8, 1).clear(safe));
        assertFalse(new Course(11, 8, 219, 0, 8, -1, 0, 1).clear(safe));
        assertFalse(new Course(11, 8, 218, 0, 8, -2, 0, 1).clear(new Scan(start, 40)));
        assertFalse(new Course(11, 8, 220, 0, 8, 0, 0, 2).clear(safe));
        assertFalse(new Course(11, 30, 220, 0, 30, 0, 0, 1).eligible());
    }

    @Test void scanIncludesLateralEdgesAndNegativeCoordinates() {
        assertTrue(start.clear(FlightPolicy.scan(start, (x,z) -> 120)));
        assertFalse(start.clear(FlightPolicy.scan(start, (x,z) -> x == 159 && z == -17 ? 125 : 100)));
        assertFalse(start.clear(FlightPolicy.scan(start, (x,z) -> x == -1 && z == 15 ? FlightPolicy.UNKNOWN : 64)));
    }

    @Test void sweptFootprintIncludesWingTipsSeatAndNextTick() {
        var west = new Course(3, 0, 220, 2, -16, 0, 0, 2);
        assertEquals(new Footprint(-3, -1, 1, 0), new Hull(-15, 220, -1, 16, 230, 4).swept(west));
        var east = new Course(3, 15.5, 224, 2, 6, 0, 0, 1);
        assertEquals(new Footprint(0, 0, 1, 0), new Hull(8, 220, 2, 13, 226, 12).swept(east));
    }

    @Test void leadIsBoundedByViewAndOverlappingTickingRegions() {
        assertEquals(10, start.leadTicks(10));
        assertEquals(12, start.leadTicks(32));
        assertEquals(0, start.leadTicks(5));
        var diagonal = new Course(10, -0.5, 220, -0.5, -6, -0.5, 6, 1);
        assertEquals(13, diagonal.leadTicks(10));
        for (int view = 6; view <= 32; view++) {
            int ahead = diagonal.leadTicks(view);
            assertTrue((int)Math.ceil(ahead * 6.0 / 16) + diagonal.ticketDistance() <= view);
        }
    }

    @Test void hullIncludesSeatOffsetAndHasBoundedCost() {
        assertEquals(1, new Hull(-5, 100, -5, 5, 104, 5).radius(0, 102, 0));
        assertEquals(3, new Hull(-20, 100, -5, 20, 104, 5).radius(18, 102, 0));
        assertEquals(-1, new Hull(-90, 100, -5, 5, 104, 5).radius(0, 102, 0));
        assertEquals(-1, new Hull(-5, 100, -5, 5, 104, 5).radius(300, 102, 0));
        assertEquals(-1, new Hull(Double.NaN, 100, -5, 5, 104, 5).radius(0, 102, 0));
        assertEquals(5, start.ticketDistance());
    }
    @Test void batchedMovementKeepsSpeedButIdleTicksDoNotCountTowardEntry() {
        var motion = new FlightPolicy.Motion(0, 240, 0);
        assertNull(motion.finish(12));
        motion.record(6, 240, 0, true);
        assertNull(motion.finish(13));
        motion.record(12, 240, 0, true);
        motion.record(18, 240, 0, true);
        assertEquals(6, motion.finish(14).speed());
        assertEquals(2, motion.samples());
        for (int tick = 15; tick <= 17; tick++) {
            assertEquals(6, motion.finish(tick).speed());
            assertEquals(0, motion.samples());
        }
        assertNull(motion.finish(18));
    }

    @Test void fourPositionBurstIsBounded() {
        var motion = new FlightPolicy.Motion(0, 240, 0);
        motion.record(3, 240, 0, false);
        motion.finish(5);
        for (int i = 2; i <= 5; i++) motion.record(i * 3, 240, 0, false);
        assertEquals(3, motion.finish(6).speed());
        assertEquals(4, motion.samples());
        for (int i = 6; i <= 10; i++) motion.record(i * 3, 240, 0, false);
        assertNull(motion.finish(7));
        assertEquals(0, motion.samples());
    }

    @Test void cannotHideTurnOrTeleportInsidePacketBatch() {
        var motion = new FlightPolicy.Motion(0, 240, 0);
        motion.record(6, 240, 0, true);
        motion.finish(10);
        motion.record(6, 240, 6, true);
        motion.record(12, 240, 6, true);
        assertNull(motion.finish(11));
        motion.record(80, 240, 6, true);
        motion.record(86, 240, 6, true);
        assertNull(motion.finish(12));
        motion.record(92, 240, 6, true);
        assertNull(motion.finish(14));
    }

    private static Course player(int tick, double dx, double dy, double dz) {
        return new Course(tick, tick * dx, 250, tick * dz, dx, dy, dz, 0);
    }

    @Test void glidingAndEquipmentHaveDifferentEvidenceRequirements() {
        assertTrue(player(2, 1.6, -0.3, 0).steadyPlayer(player(1, 1.6, -0.3, 0), true));
        assertFalse(player(2, 1.6, -0.3, 0).steadyPlayer(player(1, 1.6, -0.3, 0), false));
        assertTrue(player(2, 3, 0, 0).steadyPlayer(player(1, 3, 0, 0), false));
        assertFalse(player(2, 3, -0.2, 0).steadyPlayer(player(1, 3, 0, 0), false));
        assertTrue(FlightPolicy.playerWarmup(false) > FlightPolicy.playerWarmup(true));
        assertFalse(new Course(2, 6, 250, 0, 3, 0, 0, 1).eligible());
    }

    @Test void playerRejectsGapsTurnsTeleportsBrakingAndRapidDescent() {
        var p = player(1, 6, 0, 0);
        assertFalse(player(3, 6, 0, 0).steadyPlayer(p, true));
        assertFalse(player(2, 0, 0, 6).steadyPlayer(p, true));
        assertFalse(player(2, 50, 0, 0).steadyPlayer(p, true));
        assertFalse(player(2, 3, 0, 0).steadyPlayer(p, true));
        assertFalse(player(2, 6, -0.6, 0).steadyPlayer(p, true));
        assertFalse(p.near(100, 250, 0));
        assertTrue(p.near(6, 246.08, 0));
        assertFalse(p.near(6, 244, 0));
        assertFalse(p.near(6, 240, 0));
        assertTrue(p.near(12, 250, 0));
    }

    @Test void playerScanChecksBothSidesOfPathAndFutureHeight() {
        var p = player(1, 2, -0.5, 0);
        assertTrue(p.canSkip(FlightPolicy.scan(p, (x,z) -> 118)));
        assertFalse(p.canSkip(FlightPolicy.scan(p, (x,z) -> z == -4 ? 119 : 60)));
        assertFalse(p.canSkip(FlightPolicy.scan(p, (x,z) -> z == 4 ? FlightPolicy.UNKNOWN : 60)));
        assertFalse(player(11, 2, 0, 0).canSkip(new Scan(p, 30)));
    }
}
