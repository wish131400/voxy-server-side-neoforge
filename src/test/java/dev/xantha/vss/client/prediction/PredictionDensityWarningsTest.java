package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.Filter.Result;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.impl.Log4jLogEvent;
import org.apache.logging.log4j.message.Message;
import org.apache.logging.log4j.message.ParameterizedMessage;
import org.apache.logging.log4j.message.SimpleMessage;
import org.junit.jupiter.api.Test;

class PredictionDensityWarningsTest {
    interface ExampleFunction { org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger(ExampleFunction.class); }

    @Test void registersOnTheNestedFunctionsBinaryName() {
        var log = (org.apache.logging.log4j.core.Logger) org.apache.logging.log4j.LogManager.getLogger(ExampleFunction.class.getName());
        // The parent logger may have its own unrelated filters.
        PredictionDensityWarnings.install(PredictionDensityWarningsTest.class);
        var filters = log.getFilters();
        while (filters.hasNext()) if (filters.next() instanceof PredictionDensityWarnings) return;
        fail("No density warning limiter registered for " + log.getName());
    }

    private static final String FORMAT = "Creating a {} function between two non-overlapping inputs: {} and {}";
    private static final String WORKER = "vss-prediction-3";
    private static final Message MAX = new SimpleMessage("Creating a MAX function between two non-overlapping inputs: graph A and B");
    private enum Operation { MIN, MAX, ADD }

    private static LogEvent event(String thread, Level level, Message message, Throwable error) {
        return Log4jLogEvent.newBuilder().setThreadName(thread).setLevel(level)
                .setMessage(message).setThrown(error).build();
    }

    @Test void silentUntilClientDebugIsEnabledAndOnlyOneShortSummaryPerRun() {
        var debug = new AtomicBoolean();
        var output = new ConcurrentLinkedQueue<String>();
        var filter = new PredictionDensityWarnings(debug::get, output::add);
        var max = event(WORKER, Level.WARN, MAX, null);
        var min = event("vss-prediction-4", Level.WARN,
                new SimpleMessage(MAX.getFormat().replace("MAX", "MIN")), null);
        assertEquals(Result.DENY, filter.filter(max));
        assertEquals(Result.DENY, filter.filter(min));
        assertTrue(output.isEmpty());
        debug.set(true);
        IntStream.range(0, 100_000).parallel().forEach(i ->
                assertEquals(Result.DENY, filter.filter((i & 1) == 0 ? max : min)));
        debug.set(false);
        assertEquals(Result.DENY, filter.filter(max));
        debug.set(true);
        assertEquals(Result.DENY, filter.filter(min));
        assertEquals(1, output.size());
        assertTrue(output.element().length() < 140);
        assertFalse(output.element().contains("graph"));
    }

    @Test void integratedServerAndProfileDecoderShareThePredictionLimit() {
        var output = new ConcurrentLinkedQueue<String>();
        var filter = new PredictionDensityWarnings(() -> true, output::add);
        for (String thread : new String[]{"Server thread", "vss-worldgen-profile", WORKER}) {
            assertEquals(Result.DENY, filter.filter(event(thread, Level.WARN, MAX, null)));
            assertEquals(Result.NEUTRAL, filter.filter(event(thread, Level.WARN, MAX, new Exception())));
        }
        assertEquals(1, output.size());
    }

    @Test void parameterizedWarningsDoNotRenderGraphs() {
        var rendered = new AtomicBoolean();
        Object graph = new Object() {
            @Override public String toString() { rendered.set(true); return "graph"; }
        };
        var filter = new PredictionDensityWarnings(() -> false, s -> fail(s));
        for (Object op : new Object[]{Operation.MAX, Operation.MIN, "MAX", "MIN"}) {
            Message message = new ParameterizedMessage(FORMAT, op, graph, graph);
            assertEquals(Result.DENY, filter.filter(event(WORKER, Level.WARN, message, null)));
        }
        assertFalse(rendered.get());
    }

    @Test void unrelatedWarningsAndExceptionsRemainVisible() {
        var filter = new PredictionDensityWarnings(() -> true, s -> fail(s));
        assertEquals(Result.NEUTRAL, filter.filter(event("Render thread", Level.WARN, MAX, null)));
        assertEquals(Result.NEUTRAL, filter.filter(event(WORKER, Level.ERROR, MAX, null)));
        assertEquals(Result.NEUTRAL, filter.filter(event(WORKER, Level.WARN, MAX, new Exception())));
        assertEquals(Result.NEUTRAL, filter.filter(event(WORKER, Level.WARN, new SimpleMessage("Other"), null)));
        assertEquals(Result.NEUTRAL, filter.filter(event(WORKER, Level.WARN,
                new ParameterizedMessage(FORMAT, Operation.ADD, "A", "B"), null)));
    }
}
