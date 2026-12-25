package dev.xantha.vss.networking.client;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.phys.Vec3;

/** Render-thread only. Keys are server entity IDs, never the passenger proxy's synthetic ID. */
final class VehicleRenderFrame {
    record Draw(ResourceLocation type, Vec3 position, float yaw) {
        // The player and mount in one server snapshot share a clock. Reuse their seat offset
        // instead of combining the mount's delayed path with an independently interpolated rider.
        Vec3 seat(double x, double y, double z, float snapshotYaw) {
            double angle = Math.toRadians(yaw - snapshotYaw);
            double sin = Math.sin(angle), cos = Math.cos(angle);
            return position.add(x * cos - z * sin, y, x * sin + z * cos);
        }
    }

    private final Map<Integer, Draw> draws = new HashMap<>();
    private boolean nativeHookObserved;

    void clear() {
        draws.clear();
    }

    void nativeDraw(int id, ResourceLocation type, Vec3 position, float yaw) {
        nativeHookObserved = true;
        recordDraw(id, type, position, yaw);
    }

    // Use the cache's visibility estimate only if the optional dispatch hook isn't available.
    // Once observed, the actual draw always wins, including when a cached vehicle is culled.
    boolean needsCacheFallback() {
        return !nativeHookObserved;
    }

    void recordDraw(int id, ResourceLocation type, Vec3 position, float yaw) {
        draws.putIfAbsent(id, new Draw(type, position, yaw));
    }

    Draw find(int id, ResourceLocation type) {
        Draw draw = draws.get(id);
        return draw != null && draw.type.equals(type) ? draw : null;
    }
}
