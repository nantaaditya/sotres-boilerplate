package com.nantaaditya.sotres.support;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.core.config.Property;

/**
 * Captures log messages until closed. Loggers are asynchronous, so poll with Awaitility.
 *
 * <p>Attaches to the root LoggerConfig on purpose (see InboundApiLoggingE2eTest), and sets its
 * level: without it a test would only see INFO and WARN when an earlier Spring test happened to
 * have configured logging.
 */
public final class LogCapture implements AutoCloseable {

  private final LoggerContext context = (LoggerContext) LogManager.getContext(false);
  private final LoggerConfig root = context.getConfiguration().getRootLogger();
  private final Level previousLevel = root.getLevel();
  private final CapturingAppender appender = new CapturingAppender();

  private LogCapture() {
    appender.start();
    root.addAppender(appender, null, null);
    root.setLevel(Level.INFO);
    context.updateLoggers();
  }

  public static LogCapture start() {
    return new LogCapture();
  }

  public List<String> messages() {
    return appender.events.stream().map(Captured::message).toList();
  }

  public List<String> warnings() {
    return appender.events.stream()
        .filter(event -> Level.WARN.equals(event.level()))
        .map(Captured::message)
        .toList();
  }

  @Override
  public void close() {
    root.removeAppender(appender.getName());
    root.setLevel(previousLevel);
    context.updateLoggers();
    appender.stop();
  }

  private record Captured(Level level, String message) {
  }

  private static final class CapturingAppender extends AbstractAppender {

    private final List<Captured> events = new CopyOnWriteArrayList<>();

    CapturingAppender() {
      super("test-log-capture", null, null, true, Property.EMPTY_ARRAY);
    }

    @Override
    public void append(LogEvent event) {
      events.add(new Captured(event.getLevel(), event.getMessage().getFormattedMessage()));
    }
  }
}
