package dev.xantha.vss.compat;

import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSClientConfig;
import java.util.Map;

/** Per renderer. Retain counts for profiling even when normal play is silent. */
final class VoxyNodeWarnings {
    private static final long INTERVAL = 60_000_000_000L;
    private long inner, request, lastInner, lastRequest, lastReport;
    private boolean started;

    synchronized boolean allow(Object[] args, long now) {
        if (args == null || args.length != 1 || !(args[0] instanceof String text)) return true;
        if (text.equals("Inner node child existence is changing to 0, this is mild bad")) inner++;
        else if (text.startsWith("Request result with child existence of 0, for child pos ")) request++;
        else return true;
        if (!started) {
            started = true;
            lastReport = now;
        } else if (now - lastReport >= INTERVAL) {
            if (VSSClientConfig.CONFIG.debugLogging) {
                VSSLogger.debug("Voxy empty child masks: inner=" + (inner - lastInner)
                        + " request=" + (request - lastRequest) + " latest=" + text);
            }
            lastReport = now;
            lastInner = inner;
            lastRequest = request;
        }
        return false;
    }

    synchronized Map<String, Long> snapshot() {
        return Map.of("inner", inner, "request", request);
    }
}
