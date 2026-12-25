package dev.xantha.vss.networking.client;

/** A slice charges the shared parent for every candidate and obeys both deadlines. */
final class ScanBudget {
    private static final int MAX_SCAN_CANDIDATES_PER_TICK = 4096;
    private static final int BOOSTED_SCAN_CANDIDATES_PER_TICK = 32768;
    private static final long MAX_SCAN_NANOS_PER_TICK = 1_500_000L;
    private static final long INTEGRATED_MAX_SCAN_NANOS_PER_TICK = 750_000L;
    private static final int SCAN_DEADLINE_CHECK_INTERVAL = 64;

    private int remainingCandidates;
    private int checksUntilDeadline = 1;
    private final long deadlineNanos;
    private final java.util.function.LongSupplier clock;
    private final ScanBudget parent;
    private boolean expired;

    private ScanBudget(int remainingCandidates, long deadlineNanos) {
        this(remainingCandidates, deadlineNanos, System::nanoTime, null);
    }

    ScanBudget(int remainingCandidates, long deadlineNanos, java.util.function.LongSupplier clock) {
        this(remainingCandidates, deadlineNanos, clock, null);
    }

    private ScanBudget(int remainingCandidates, long deadlineNanos,
                       java.util.function.LongSupplier clock, ScanBudget parent) {
        this.remainingCandidates = Math.max(0, remainingCandidates);
        this.deadlineNanos = deadlineNanos;
        this.clock = clock;
        this.parent = parent;
    }

    static ScanBudget create(boolean boosted, boolean integrated) {
        int candidateLimit = boosted ? BOOSTED_SCAN_CANDIDATES_PER_TICK : MAX_SCAN_CANDIDATES_PER_TICK;
        long scanNanos = integrated ? INTEGRATED_MAX_SCAN_NANOS_PER_TICK : MAX_SCAN_NANOS_PER_TICK;
        return new ScanBudget(candidateLimit, System.nanoTime() + scanNanos);
    }

    ScanBudget slice(int divisor) {
        long now = clock.getAsLong();
        return new ScanBudget(Math.max(1, remainingCandidates / divisor),
                now + Math.max(0L, deadlineNanos - now) / divisor, clock, this);
    }

    boolean canScanMore() {
        if (expired || remainingCandidates <= 0 || parent != null && !parent.canScanMore()) return false;
        if (--checksUntilDeadline > 0) return true;
        checksUntilDeadline = SCAN_DEADLINE_CHECK_INTERVAL;
        expired = clock.getAsLong() - deadlineNanos >= 0L;
        return !expired;
    }

    void recordCandidate() {
        remainingCandidates = Math.max(0, remainingCandidates - 1);
        if (parent != null) parent.recordCandidate();
    }

    int remainingCandidates() {
        return parent == null ? remainingCandidates : Math.min(remainingCandidates, parent.remainingCandidates());
    }
}
