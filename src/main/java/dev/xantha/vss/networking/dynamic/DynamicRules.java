package dev.xantha.vss.networking.dynamic;

import static dev.xantha.vss.networking.dynamic.DynamicFrame.*;

public final class DynamicRules {
    private DynamicRules() {}

    public static int interval(double distanceSquared) {
        return distanceSquared <= 512 * 512 ? 2 : distanceSquared <= 1024 * 1024 ? 4 : 10;
    }

    public static int projectile(String name, boolean bullets, boolean missiles, int id) {
        if (name.contains("missile") || name.contains("rocket") || name.startsWith("agm_") || name.startsWith("kh_")) return missiles ? MISSILE : 0;
        if (name.contains("shell") || name.contains("bomb") || name.contains("grenade")
                || name.startsWith("mk_8") || name.startsWith("sc_") || name.equals("blu_43") || name.contains("torpedo")) return SHELL;
        return bullets && (name.contains("bullet") || name.equals("projectile")) && (id & 7) == 0 ? SHELL : 0;
    }

    public static int allowance(double mbps, int ticks, int remaining) {
        int rate = Math.max(1, (int)(mbps * 6250));
        return Math.min(MAX_BYTES, Math.min(Math.max(4096, rate * 2),
                remaining + Math.min(32, Math.max(0, ticks)) * rate));
    }
}
