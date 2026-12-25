package dev.xantha.vss.networking.client;

import org.joml.Matrix4f;

/** One depth convention for vanilla geometry, Voxy depth writes and detached models. */
final class DynamicProjection {
    private static final double FAR = 8192;
    private final Matrix4f world = new Matrix4f();
    private boolean active;

    boolean matches(Matrix4f matrix) {
        return active && world.equals(matrix);
    }

    void begin(Matrix4f matrix, boolean enabled) {
        active = enabled && extend(matrix);
        if (active) world.set(matrix);
    }

    // For a conventional OpenGL perspective followed by camera bob, clip.z = a * clip.w + b.
    // Changing just m22/m32 would corrupt this relation on tilted or translated views.
    private static boolean extend(Matrix4f p) {
        if (!(p.m23() < -0.5f && p.m32() < p.m33()) || !p.isFinite()) return false;
        double a = (double)p.m22() / p.m23();
        double b = p.m32() - a * p.m33();
        double near = -b / (a + 1);
        if (!(a > 1 && a < 1.01 && near > 0.001 && near < 1)
                || Math.abs(p.m02() - a * p.m03()) > 1e-6
                || Math.abs(p.m12() - a * p.m13()) > 1e-6) return false;
        if (-b / (a - 1) < FAR) {
            double scale = (FAR + near) / (FAR - near);
            double offset = -2 * FAR * near / (FAR - near);
            p.m02((float)(scale * p.m03())).m12((float)(scale * p.m13()))
                    .m22((float)(scale * p.m23())).m32((float)(scale * p.m33() + offset));
        }
        return true;
    }

    // Keep the luminous shell head readable in small viewports. Do not enlarge it
    // again under scope zoom or when a large screen already resolves the trajectory.
    static float shellRadius(float distance, float verticalScale, int height) {
        float base = Math.min(2.5f, Math.max(.46f, distance * .0022f));
        if (!(verticalScale > 0) || height <= 0) return base;
        return Math.max(base, Math.min(3f, 8f * distance / (height * verticalScale)));
    }
}
