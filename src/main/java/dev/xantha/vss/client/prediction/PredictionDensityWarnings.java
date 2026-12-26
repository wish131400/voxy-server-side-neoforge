package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSClientConfig;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.filter.AbstractFilter;
import org.apache.logging.log4j.message.Message;

/** Rebuilding a NoiseChunk can log the same full density graph for every chunk. */
final class PredictionDensityWarnings extends AbstractFilter {
    private static final PredictionDensityWarnings INSTANCE = new PredictionDensityWarnings(
            () -> VSSClientConfig.CONFIG != null && VSSClientConfig.CONFIG.debugLogging, VSSLogger::debug);
    private final BooleanSupplier clientDebug;
    private final Consumer<String> debugLog;
    private final AtomicBoolean reported = new AtomicBoolean();

    PredictionDensityWarnings(BooleanSupplier clientDebug, Consumer<String> debugLog) {
        this.clientDebug = clientDebug;
        this.debugLog = debugLog;
    }

    static void install(Class<?> functions) {
        // Locate the nested function's own logger even under remapped class names.
        for (Class<?> type : functions.getDeclaredClasses()) {
            if (!type.isInterface()) continue;
            for (var field : type.getDeclaredFields()) {
                if (field.getType() != org.slf4j.Logger.class) continue;
                // SLF4J uses the binary name ($), not Log4j's canonical class name (.).
                if (LogManager.getLogger(type.getName()) instanceof org.apache.logging.log4j.core.Logger logger) {
                    INSTANCE.start();
                    logger.addFilter(INSTANCE);
                }
                break;
            }
        }
    }

    @Override public Result filter(LogEvent event) {
        if (event.getLevel() != Level.WARN || event.getThrown() != null) return Result.NEUTRAL;
        String thread = event.getThreadName();
        // In singleplayer the integrated server and profile decoder build the graph first.
        if (!thread.startsWith("vss-prediction-") && !thread.equals("vss-worldgen-profile")
                && !thread.equals("Server thread")) return Result.NEUTRAL;
        if (!isDensityRangeWarning(event.getMessage())) return Result.NEUTRAL;

        // Minecraft's WARN bypasses client debug settings and can contain a full graph.
        if (!reported.get() && clientDebug.getAsBoolean() && reported.compareAndSet(false, true)) {
            debugLog.accept("Worldgen density MIN/MAX inputs have disjoint ranges. Further occurrences are suppressed.");
        }
        return Result.DENY;
    }

    private static boolean isDensityRangeWarning(Message message) {
        if (message == null) return false;
        String format = message.getFormat();
        if (format == null) return false;
        if (format.startsWith("Creating a MAX function between two non-overlapping inputs:")
                || format.startsWith("Creating a MIN function between two non-overlapping inputs:")) return true;
        // Newer versions pass the operation and both graphs separately. Never render the graphs.
        if (!format.equals("Creating a {} function between two non-overlapping inputs: {} and {}")) return false;
        Object[] args = message.getParameters();
        if (args == null || args.length < 3) return false;
        Object op = args[0] instanceof Enum<?> kind ? kind.name() : args[0];
        return "MAX".equals(op) || "MIN".equals(op);
    }
}
