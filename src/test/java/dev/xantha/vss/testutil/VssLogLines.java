package dev.xantha.vss.testutil;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;

/** What VSS logs at INFO or above while this is open, as "LEVEL message". */
public final class VssLogLines implements AutoCloseable {
    private final Logger logger = (Logger) LogManager.getLogger("VSS");
    private final Level level = logger.getLevel();
    private final List<String> lines = new CopyOnWriteArrayList<>();
    private final AbstractAppender sink = new AbstractAppender("vss-log-lines", null, null, false, Property.EMPTY_ARRAY) {
        @Override public void append(LogEvent event) { lines.add(event.getLevel() + " " + event.getMessage().getFormattedMessage()); }
    };

    public VssLogLines() {
        sink.start();
        logger.addAppender(sink);
        logger.setLevel(Level.INFO);
    }

    public List<String> containing(String text) { return lines.stream().filter(line -> line.contains(text)).toList(); }

    @Override public void close() {
        logger.removeAppender(sink);
        logger.setLevel(level);
        sink.stop();
    }
}
