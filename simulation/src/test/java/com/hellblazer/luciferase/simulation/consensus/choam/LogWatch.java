/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Predicate;

/**
 * The messages a Delos class logs, with the message of any exception logged with them, while a test runs. Several of the
 * things phase 1 of RDR-025 asks about show only there: CHOAM has no accessor for them.
 *
 * @author hal.hildebrand
 */
final class LogWatch implements AutoCloseable {

    private final Logger                      logger;
    private final CopyOnWriteArrayList<String> messages = new CopyOnWriteArrayList<>();
    private final AppenderBase<ILoggingEvent> appender  = new AppenderBase<>() {
        @Override
        protected void append(ILoggingEvent event) {
            if (!keep.test(event.getMessage())) {
                return;
            }
            var thrown = event.getThrowableProxy();
            messages.add(thrown == null ? event.getFormattedMessage()
                                        : "%s | %s: %s".formatted(event.getFormattedMessage(), thrown.getClassName(),
                                                                  thrown.getMessage()));
        }
    };

    private final Level             previous;
    private final boolean           additive;
    private       Predicate<String> keep = pattern -> true;

    LogWatch(String loggerName) {
        this(loggerName, null);
    }

    /** Watch the logger at this level until closed; {@code null} leaves its level as configured. */
    LogWatch(String loggerName, Level level) {
        this.logger = (Logger) LoggerFactory.getLogger(loggerName);
        this.previous = logger.getLevel();
        this.additive = logger.isAdditive();
        if (level != null) {
            logger.setLevel(level);
        }
        appender.start();
        logger.addAppender(appender);
    }

    /**
     * Keep only the messages whose pattern starts with one of the prefixes, logged at TRACE or above, and pass nothing on
     * to the configured appenders until closed. For a TRACE line in a class that logs too much at TRACE to print.
     */
    static LogWatch only(String loggerName, String... prefixes) {
        var watch = new LogWatch(loggerName, Level.TRACE);
        watch.keep = pattern -> Arrays.stream(prefixes).anyMatch(pattern::startsWith);
        watch.logger.setAdditive(false);
        return watch;
    }

    /** The messages so far that contain the text. */
    List<String> containing(String text) {
        return messages.stream().filter(m -> m.contains(text)).toList();
    }

    @Override
    public void close() {
        logger.detachAppender(appender);
        appender.stop();
        logger.setLevel(previous);
        logger.setAdditive(additive);
    }
}
