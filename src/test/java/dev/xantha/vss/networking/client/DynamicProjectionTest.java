package dev.xantha.vss.networking.client;

import static org.junit.jupiter.api.Assertions.*;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

class DynamicProjectionTest {
    static Matrix4f lens(float far) {
        return new Matrix4f().perspective((float)Math.toRadians(70), 16f/9, .05f, far);
    }

    @Test void wallVehicleAndFloorShareTheSameDepthRange() {
        var depth = new DynamicProjection();
        var world = lens(320);
        // A longer vehicle projection can put the vehicle in front of a nearer wall.
        // A longer terrain projection gives the opposite error at a platform edge.
        assertTrue(z(lens(8192), 224) < z(world, 220));
        assertTrue(z(lens(2560), 224) > z(lens(8192), 230));
        depth.begin(world, true);
        assertTrue(depth.matches(new Matrix4f(world)));
        assertFalse(depth.matches(lens(320)));
        assertTrue(z(world, 220) < z(world, 224));
        assertTrue(z(world, 224) < z(world, 230));
        assertTrue(z(world, 2048) < 1);
        assertEquals(.05, world.perspectiveNear(), 1e-6);
        depth.begin(lens(320), false);
        assertFalse(depth.matches(world));
    }

    private static float z(Matrix4f lens, float distance) {
        return lens.transformProject(new Vector3f(0, 0, -distance)).z;
    }

    @Test void preservesBobbingAndZoomAcrossTheWorldPass() {
        var p = lens(320).translate(.04f, .06f, .02f).rotateX(.03f).rotateY(.02f);
        var expected = lens(8192).translate(.04f, .06f, .02f).rotateX(.03f).rotateY(.02f);
        var depth = new DynamicProjection();
        depth.begin(p, true);
        assertTrue(depth.matches(p));
        assertTrue(expected.equals(p, 2e-7f));
    }

    @Test void leavesUnknownAndDisabledProjectionsAlone() {
        var d = new DynamicProjection();
        for (var m : new Matrix4f[]{new Matrix4f(), lens(320).m22(1), lens(320).m02(.1f)}) {
            Matrix4f before = new Matrix4f(m);
            d.begin(m, true);
            assertFalse(d.matches(m));
            assertEquals(before, m);
        }
        Matrix4f m = lens(320);
        d.begin(m, false);
        assertEquals(lens(320), m);
        Matrix4f large = lens(16384);
        d.begin(large, true);
        assertEquals(lens(16384), large);
    }

    @Test void smallScreensResolveShellButScopeAndCloseViewsKeepOriginalSize() {
        float scale = lens(320).m11();
        float radius = DynamicProjection.shellRadius(256, scale, 714);
        assertEquals(8f, radius * scale * 714 / 256, .01);
        assertEquals(256 * .0022f, DynamicProjection.shellRadius(256, scale * 10, 714));
        assertEquals(.46f, DynamicProjection.shellRadius(30, scale, 714));
        assertEquals(3f, DynamicProjection.shellRadius(2048, scale, 714));
    }
}
