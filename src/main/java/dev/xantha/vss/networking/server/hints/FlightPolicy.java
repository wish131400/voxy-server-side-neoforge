package dev.xantha.vss.networking.server.hints;

/** All speeds are measured from server positions, in blocks per game tick. */
final class FlightPolicy {
    static final int UNKNOWN = Integer.MAX_VALUE;
    static final int REFRESH = 5, MAX_AGE = 9, STABLE = 6;
    record Hull(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        // Union of the present hull, rider position and translated hull one tick ahead.
        // Include the physics edge even when it straddles a negative chunk boundary.
        Footprint swept(Course course) {
            return new Footprint(chunk(Math.min(minX, course.x) + Math.min(0, course.dx) - 2),
                    chunk(Math.min(minZ, course.z) + Math.min(0, course.dz) - 2),
                    chunk(Math.max(maxX, course.x) + Math.max(0, course.dx) + 2),
                    chunk(Math.max(maxZ, course.z) + Math.max(0, course.dz) + 2));
        }

        // Sable only protects an occupied ship on handoff when a player's center
        // intersects the expanded hull. Leave room for the next physics step.
        boolean carries(double x, double y, double z) {
            return x >= minX - 0.75 && x <= maxX + 0.75 && y >= minY - 0.75
                    && y <= maxY + 0.75 && z >= minZ - 0.75 && z <= maxZ + 0.75;
        }

        // During integrated physics the seat may already have advanced while the
        // cached world bounds still describe the previous step. Match either pose,
        // but never infer a displacement outside the supported flight envelope.
        Hull align(double x, double y, double z, double dx, double dz) {
            if (carries(x, y, z) || Math.hypot(dx, dz) > 16 || !carries(x - dx, y, z - dz)) return this;
            return new Hull(minX + dx, minY, minZ + dz, maxX + dx, maxY, maxZ + dz);
        }

        int radius(double x, double y, double z) {
            if (!(minX <= maxX && minY <= maxY && minZ <= maxZ
                    && minX - 4 <= x && x <= maxX + 4 && minY - 4 <= y && y <= maxY + 4
                    && minZ - 4 <= z && z <= maxZ + 4 && maxY - minY <= 96)) return -1;
            double extent = Math.max(Math.max(x - minX, maxX - x), Math.max(z - minZ, maxZ - z));
            return extent <= 47 ? (int)Math.ceil((extent + 1) / 16) : -1;
        }
    }

    private static int chunk(double coordinate) { return (int)Math.floor(coordinate) >> 4; }
    record Footprint(int minX, int minZ, int maxX, int maxZ) {}

    // Equipment which does not set a flight flag needs sustained level motion, well beyond a jump.
    static int playerWarmup(boolean powered) { return powered ? STABLE : 16; }

    // A zero radius represents an unmounted player. A vehicle always has positive radius.
    record Course(int tick, double x, double bottom, double z, double dx, double dy, double dz, int radius) {
        double speed() { return Math.hypot(dx, dz); }

        boolean eligible() {
            return radius >= 0 && radius <= 3 && speed() >= (radius == 0 ? 1.5 : 4.8) && speed() <= 16
                    && Math.abs(dy) <= 1.5 && Double.isFinite(bottom);
        }

        boolean near(double px, double py, double pz) {
            // During doTick vanilla simulates gravity before returning to the accepted
            // position. Its transient fall can approach four blocks even in level flight
            // driven by equipment. Keep this tolerance inside the eight-block scan pad.
            // Actual descent is checked separately on every accepted motion segment.
            return Math.abs(px - x) <= 18 && Math.abs(pz - z) <= 18 && Math.abs(py - bottom) <= 5;
        }

        boolean steadyPlayer(Course old, boolean powered) {
            if (radius != 0 || old == null || old.radius != 0 || tick - old.tick != 1
                    || !eligible() || !follows(old) || dy < -0.5 || dy > 1) return false;
            // Avoid treating knockback, falling or a short ballistic arc as sustained thrust.
            return powered || speed() >= 2.4 && Math.abs(dy) <= 0.25 && Math.abs(dy - old.dy) <= 0.08;
        }

        boolean follows(Course old) {
            if (old == null || !old.eligible()) return false;
            double speed = speed(), prior = old.speed();
            return dx * old.dx + dz * old.dz >= 0.985 * speed * prior
                    && Math.abs(prior - speed) <= prior * 0.25;
        }

        // FULL is two ticket levels outside ENTITY_TICKING. Keep a real margin around the hull.
        int ticketDistance() { return radius + 4; }

        // Keep the forward FULL square inside server view distance, with overlap
        // between the two ENTITY_TICKING regions even at maximum speed.
        int leadTicks(int view) {
            int chunks = Math.min(view - ticketDistance(), 2 * (ticketDistance() - 2));
            return Math.max(0, Math.min(20, (int)Math.floor(16.0 * chunks / Math.max(Math.abs(dx), Math.abs(dz)))));
        }

        boolean canSkip(Scan scan) {
            return clear(scan) && dy >= -0.5 && bottom + Math.min(dy, 0) * 40 >= scan.top + 112.0;
        }

        boolean clear(Scan scan) {
            if (scan == null || scan.top == UNKNOWN || !eligible()) return false;
            Course start = scan.origin;
            int age = tick - start.tick;
            if (age < 0 || age > MAX_AGE || !follows(start) || radius > start.radius) return false;
            if (Math.hypot(x - start.x - age * start.dx, z - start.z - age * start.dz) > 16) return false;
            return bottom + Math.min(0, dy) * 20 >= scan.top + 96.0;
        }
    }

    // Positions are sampled after vanilla has accepted a movement packet. A 30 FPS client
    // can deliver two positions together, followed by a server tick without a packet.
    static final class Motion {
        private Course segment;
        // Client input can arrive in four-position bursts. A gap can preserve a
        // confirmed course briefly, but never contributes evidence for entering it.
        private static final int BURST = 4;
        private int count, idle, previousTick, samples;
        private boolean rejected;

        Motion(double x, double y, double z) {
            segment = new Course(0, x, y, z, 0, 0, 0, 0);
        }

        void record(double x, double y, double z, boolean powered) {
            Course old = segment;
            if (x == old.x && y == old.bottom && z == old.z) return;
            segment = new Course(old.tick + 1, x, y, z, x - old.x, y - old.bottom, z - old.z, 0);
            if (++count > BURST || !segment.steadyPlayer(old, powered)) rejected = true;
        }

        int samples() { return samples; }

        Course finish(int now) {
            boolean continuous = now - previousTick == 1;
            previousTick = now;
            idle = count == 0 ? Math.min(BURST, idle + 1) : 0;
            boolean ready = continuous && !rejected && idle < BURST && segment.eligible();
            samples = ready ? count : 0;
            rejected = false;
            count = 0;
            if (!ready) return null;
            return new Course(now, segment.x, segment.bottom, segment.z, segment.dx, segment.dy, segment.dz, 0);
        }
    }

    record Scan(Course origin, int top) {}
    @FunctionalInterface interface Height { int at(int x, int z); }

    // A sparse forward estimate can veto cruise. It never supplies collision data.
    static Scan scan(Course c, Height height) {
        int top = Integer.MIN_VALUE;
        double side = (c.radius == 0 ? 4.0 : 16.0 * c.radius) / c.speed();
        for (int ahead = 0; ahead <= 20; ahead += 5) {
            for (int lane = -1; lane <= 1; lane++) {
                int x = (int)Math.floor(c.x + c.dx * ahead - lane * c.dz * side);
                int z = (int)Math.floor(c.z + c.dz * ahead + lane * c.dx * side);
                top = Math.max(top, height.at(x, z));
                if (top == UNKNOWN) return new Scan(c, UNKNOWN);
            }
        }
        return new Scan(c, top);
    }
}
