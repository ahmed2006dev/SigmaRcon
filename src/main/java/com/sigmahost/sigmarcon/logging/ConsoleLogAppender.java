package com.sigmahost.sigmarcon.logging;

import com.sigmahost.sigmarcon.http.handlers.ConsoleBroadcaster;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.apache.logging.log4j.core.layout.PatternLayout;

import java.io.Serial;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * Hooks the root Log4j logger and forwards every console line into the
 * SSE stream. Paper/Spigot 1.17+ (and vanilla) run on Log4j2, while the
 * JUL root-logger handler previously used only saw plugin messages — the
 * real server console never reached the dashboard. Attaching an appender
 * to the ROOT logger captures everything (core + plugins) exactly once.
 */
public final class ConsoleLogAppender extends AbstractAppender {

    @Serial
    private static final long serialVersionUID = 1L;

    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());

    public ConsoleLogAppender(String name) {
        // append=false: never write to any file, just feed the broadcaster.
        super(name, null, PatternLayout.createDefaultLayout(), false, Property.EMPTY_ARRAY);
        start();
    }

    @Override
    public void append(LogEvent event) {
        String msg = event.getMessage().getFormattedMessage();
        if (msg == null || msg.isBlank()) return;
        String level = event.getLevel() != null ? event.getLevel().name() : "INFO";
        String logger = event.getLoggerName() != null ? event.getLoggerName() : "";
        String ts = TIME.format(Instant.ofEpochMilli(event.getTimeMillis()));
        String line = "[" + ts + "] [" + level + "/" + logger + "]: " + msg;
        ConsoleBroadcaster.broadcast(line);
    }
}