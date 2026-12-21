package dev.xantha.vss.networking.client;

/** Per-session ordinary reads only. The server still meters actual wire bytes. */
final class AdaptiveSyncWindow {
    private static final int INITIAL = 64;
    private static final int MIN = 8;
    static final int MAX = 256;
    private static final long COOLDOWN_NANOS = 500_000_000L;
    private int limit = INITIAL;
    private int completed;
    private boolean saturated;
    private boolean cooling;
    private long resumeAt;

    int limit() {
        return limit;
    }

    int available(int pending) {
        return Math.max(0, limit - pending);
    }

    void feedback(int pendingBeforeRemoval, boolean success, long now) {
        // A batch can return dozens of rejections together. Reduce only once per cooldown.
        if (cooling && now - resumeAt < 0) return;
        cooling = false;
        if (!success) {
            limit = Math.max(MIN, limit / 2);
            cooling = true;
            resumeAt = now + COOLDOWN_NANOS;
            completed = 0;
            saturated = false;
        } else if (limit < MAX) {
            saturated |= pendingBeforeRemoval >= limit;
            if (saturated && ++completed >= limit) {
                limit = Math.min(MAX, limit + 16);
                completed = 0;
                saturated = false;
            }
        }
    }

    void reset() {
        limit = INITIAL;
        completed = 0;
        saturated = cooling = false;
    }
}
