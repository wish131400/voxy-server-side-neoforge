package dev.xantha.vss.compat;

/** Called only by the client-side C2ME spline bridge. */
public final class ClientSplineLookup {
    private static final Class<?> WORKER = workerClass();

    private ClientSplineLookup() {}

    private static Class<?> workerClass() {
        try {
            // Private, final VSS worker type. Never infer ownership from a thread name.
            return Class.forName("dev.xantha.vss.client.prediction.PredictionCoreAffinity$Worker",
                    false, ClientSplineLookup.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError | SecurityException unavailable) {
            return null;
        }
    }

    public static boolean onPredictionWorker() {
        return Thread.currentThread().getClass() == WORKER;
    }

    public static int findRange(float[] knots, float value) {
        // Constant indices for short splines; keep C2ME's middle-first probe even for unordered knots.
        int size = knots.length;
        if (size == 2 || size == 3) {
            if (value < knots[1]) return value < knots[0] ? -1 : 0;
            return size == 2 || value < knots[2] ? 1 : 2;
        }
        int lo = 0, hi = size;
        while (hi - lo > 3) {
            int mid = (lo + hi) >>> 1;
            if (value < knots[mid]) hi = mid;
            else lo = mid + 1;
        }
        // Unroll the last two levels in C2ME probe order. NaN and equality go right.
        int remaining = hi - lo;
        if (remaining == 0) return lo - 1;
        if (remaining == 1) return value < knots[lo] ? lo - 1 : lo;
        if (value < knots[lo + 1]) return value < knots[lo] ? lo - 1 : lo;
        return remaining == 2 || value < knots[lo + 2] ? lo + 1 : lo + 2;
    }
}
