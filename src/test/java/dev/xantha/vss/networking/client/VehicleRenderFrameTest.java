package dev.xantha.vss.networking.client;

import static org.junit.jupiter.api.Assertions.*;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

final class VehicleRenderFrameTest {
    private static final ResourceLocation CAR = ResourceLocation.fromNamespaceAndPath("superbwarfare", "lav_150");
    private static final ResourceLocation HELI = ResourceLocation.fromNamespaceAndPath("superbwarfare", "ah_6");

    @Test void nativeDrawWinsOverBothFallbacksButOnlyForOneFrame() {
        VehicleRenderFrame frame = new VehicleRenderFrame();
        assertTrue(frame.needsCacheFallback());
        Vec3 visible = new Vec3(31.5, 295, 232.5);
        frame.nativeDraw(12, CAR, visible, 90);
        assertSame(visible, frame.find(12, CAR).position());
        frame.recordDraw(12, CAR, Vec3.ZERO, 0);
        assertSame(visible, frame.find(12, CAR).position());
        assertNull(frame.find(12, HELI));
        assertNull(frame.find(13, CAR));
        frame.clear();
        assertNull(frame.find(12, CAR));
        assertFalse(frame.needsCacheFallback());
        // Culling, expiry or an empty native pass lets VSS take over immediately.
        frame.recordDraw(12, CAR, Vec3.ZERO, 0);
        assertSame(Vec3.ZERO, frame.find(12, CAR).position());
    }

    @Test void twoRidersFollowTheSameDisplayedVehicleAcrossTurnsAndReverse() {
        VehicleRenderFrame frame = new VehicleRenderFrame();
        frame.nativeDraw(33, HELI, new Vec3(10, 315, 20), -90);
        VehicleRenderFrame.Draw draw = frame.find(33, HELI);
        assertSeat(11, 316, 20, draw.seat(0, 1, 1, 0));
        assertSeat(9, 316, 20, draw.seat(0, 1, -1, 0));
        frame.clear();
        frame.recordDraw(33, HELI, new Vec3(8, 314, 20), 90);
        assertSeat(8, 315, 21, frame.find(33, HELI).seat(0, 1, 1, 90));
    }

    @Test void multipleVehiclesCanHaveDifferentOwnersAndNoStalePassengerAnchor() {
        VehicleRenderFrame frame = new VehicleRenderFrame();
        frame.nativeDraw(101, CAR, new Vec3(5, 295, 9), 0);
        frame.recordDraw(102, CAR, new Vec3(7, 295, 9), 0);
        assertSeat(5, 296, 9, frame.find(101, CAR).seat(0, 1, 0, 0));
        assertSeat(7, 296, 9, frame.find(102, CAR).seat(0, 1, 0, 0));
        frame.clear();
        frame.nativeDraw(101, HELI, Vec3.ZERO, 0);
        assertNull(frame.find(101, CAR));
        assertNull(frame.find(102, CAR));
        assertNotNull(frame.find(101, HELI));
    }

    private static void assertSeat(double x, double y, double z, Vec3 seat) {
        assertEquals(x, seat.x, 1e-8);
        assertEquals(y, seat.y, 1e-8);
        assertEquals(z, seat.z, 1e-8);
    }
}
