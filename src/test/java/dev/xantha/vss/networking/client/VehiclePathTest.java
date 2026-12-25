package dev.xantha.vss.networking.client;

import static org.junit.jupiter.api.Assertions.*;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

final class VehiclePathTest {
    private static final long MS = 1_000_000;

    @Test void samplesAtRenderTimeInsteadOfSteppingEveryPacket() {
        VehiclePath path = new VehiclePath();
        for (int t = 0; t <= 1200; t += 5) {
            if (t % 150 == 0) path.add(t * MS, new Vec3(t * .008, 0, 0));
            assertEquals(Math.max(0, t - 250) * .008, path.position(t * MS).x, 1e-8);
        }
    }

    @Test void packetBurstDoesNotTurnIntoAPauseAndSprint() {
        VehiclePath path = new VehiclePath();
        int[] arrival = {0, 150, 300, 450, 695, 745, 900, 1050};
        double previous = 0;
        int n = 0;
        for (int t = 0; t <= 1250; t += 5) {
            if (n < arrival.length && arrival[n] == t) {
                path.add(t * MS, new Vec3(n * 1.2, 0, 0));
                n++;
            }
            double x = path.position(t * MS).x;
            if (t > 250) assertEquals(.04, x - previous, .007);
            previous = x;
        }
    }

    @Test void latePacketThenEarlyPacketKeepTheSameDirection() {
        VehiclePath path = new VehiclePath();
        double last = 0;
        for (int t = 0; t <= 800; t += 5) {
            if (t == 0 || t == 140 || t == 320 || t == 440 || t == 600)
                path.add(t * MS, new Vec3(Math.round(t / 150.0), 0, 0));
            double x = path.position(t * MS).x;
            if (t > 250) assertTrue(x > last && x - last < .05);
            last = x;
        }
        assertEquals(4, path.position(900 * MS).x);
    }

    @Test void holdsAtStopThenRollsBackWithoutOvershooting() {
        VehiclePath path = new VehiclePath();
        path.add(0, Vec3.ZERO);
        path.add(150 * MS, new Vec3(1, 0, 0));
        path.add(300 * MS, new Vec3(1, 0, 0));
        assertEquals(1, path.position(400 * MS).x);
        path.add(450 * MS, Vec3.ZERO);
        assertEquals(1, path.position(490 * MS).x);
        assertEquals(.5, path.position(625 * MS).x);
        assertEquals(0, path.position(1000 * MS).x);
    }

    @Test void teleportsAndExpiredSamplesBreakThePath() {
        VehiclePath path = new VehiclePath();
        path.add(0, Vec3.ZERO);
        path.add(150 * MS, new Vec3(1, 0, 0));
        path.add(300 * MS, new Vec3(65, 0, 0));
        assertEquals(65, path.position(300 * MS).x);
        path.add(800 * MS, new Vec3(68, 0, 0));
        assertEquals(68, path.position(800 * MS).x);
    }
}
