// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;

import java.util.List;

/** The errors, or those of another level, {@link AdaptiveForest} logs between construction and {@link #close}. */
final class LoggedErrors implements AutoCloseable {

    private final Logger                      logger   = (Logger) LoggerFactory.getLogger(AdaptiveForest.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    private final Level level;

    LoggedErrors() {
        this(Level.ERROR);
    }

    LoggedErrors(Level level) {
        this.level = level;
        appender.start();
        logger.addAppender(appender);
    }

    List<String> messages() {
        return List.copyOf(appender.list)
                   .stream()
                   .filter(event -> event.getLevel() == level)
                   .map(ILoggingEvent::getFormattedMessage)
                   .toList();
    }

    /** As {@link #messages}, each with the message of the exception logged with it, if any. */
    List<String> messagesWithCauses() {
        return List.copyOf(appender.list)
                   .stream()
                   .filter(event -> event.getLevel() == level)
                   .map(event -> event.getThrowableProxy() == null ? event.getFormattedMessage()
                                                                   : event.getFormattedMessage() + ": "
                   + event.getThrowableProxy().getMessage())
                   .toList();
    }

    @Override
    public void close() {
        logger.detachAppender(appender);
        appender.stop();
    }
}
