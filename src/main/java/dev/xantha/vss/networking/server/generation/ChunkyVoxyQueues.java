package dev.xantha.vss.networking.server.generation;

import dev.xantha.vss.compat.VoxyIngestTracker;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/** Loaded only for local imports. Cache accessors, never a world or a service instance. */
final class ChunkyVoxyQueues {
    private static final Method INSTANCE = instanceMethod();
    private static final Counter INGEST = counter("ingestService", "getIngestService");
    private static final Counter SAVES = counter("savingService", "getSavingService");

    private static Method instanceMethod() {
        try {
            return Class.forName("me.cortex.voxy.commonImpl.VoxyCommon").getMethod("getInstance");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { return null; }
    }

    private interface Counter { int read(Object instance) throws ReflectiveOperationException; }

    private static Counter counter(String field, String getter) {
        if (INSTANCE == null) return null;
        Class<?> type = INSTANCE.getReturnType();
        try {
            Method service = type.getMethod(getter);
            Method count = service.getReturnType().getMethod("getTaskCount");
            return instance -> (int) count.invoke(service.invoke(instance));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError ignored) {
            try {
                Field service = type.getDeclaredField(field);
                if (!service.trySetAccessible()) return null;
                Method count = service.getType().getMethod("getTaskCount");
                return instance -> (int) count.invoke(service.get(instance));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { return null; }
        }
    }

    private static int read(Counter counter) {
        if (counter != null) {
            try { return counter.read(INSTANCE.invoke(null)); }
            catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { /* world closing */ }
        }
        return -1;
    }

    static int ingest() { return read(INGEST); }
    static int saves() { return read(SAVES); }
    static int tracked() { return VoxyIngestTracker.pendingTasks(); }
}
