package dev.xantha.vss.networking.client;

import java.util.ArrayDeque;
import net.minecraft.world.phys.Vec3;

/** Play detached vehicle samples on a short delayed timeline. Never extrapolate beyond a stop. */
final class VehiclePath {
    private static final long DELAY = 250_000_000L;
    private static final long EXPIRY = 500_000_000L;
    private record Point(long time, Vec3 position) {}
    private final ArrayDeque<Point> pending = new ArrayDeque<>();
    private Point anchor;
    private long lastArrival, period;

    void add(long now, Vec3 position) {
        Point last = pending.isEmpty() ? anchor : pending.getLast();
        long interval = now - lastArrival;
        lastArrival = now;
        if (last == null || interval <= 0 || interval >= EXPIRY
                || last.position.distanceToSqr(position) > 16 * 16) {
            pending.clear();
            anchor = new Point(now, position);
            period = 0;
            return;
        }
        // A late packet often arrives just before its successor. Filter the cadence and
        // correct drift gradually so the two segments do not play back slow then fast.
        period = period == 0 ? interval : period + (interval - period) / 8;
        long predicted = last.time + period;
        long time = predicted + (now - predicted) / 8;
        time = Math.max(now - 100_000_000L, Math.min(now + 50_000_000L, time));
        Point sample = new Point(Math.max(last.time + 1, time), position);
        if (pending.size() == 16) anchor = pending.removeFirst();
        pending.addLast(sample);
    }

    Vec3 position(long now) {
        long time = now - DELAY;
        while (!pending.isEmpty() && pending.getFirst().time <= time) anchor = pending.removeFirst();
        if (pending.isEmpty() || time <= anchor.time) return anchor.position;
        Point next = pending.getFirst();
        return anchor.position.lerp(next.position, (double)(time - anchor.time) / (next.time - anchor.time));
    }
}
