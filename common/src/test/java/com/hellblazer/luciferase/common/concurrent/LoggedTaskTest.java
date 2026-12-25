// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.common.concurrent;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LoggedTaskTest {

    private final Logger logger = (Logger) LoggerFactory.getLogger(LoggedTaskTest.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

    @BeforeEach
    void capture() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void release() {
        logger.detachAppender(appender);
    }

    @Test
    void aRunThatSucceedsLogsNothing() {
        var runs = new AtomicInteger();

        new LoggedTask("The task", logger, runs::incrementAndGet).run();

        assertEquals(1, runs.get());
        assertEquals(List.of(), appender.list);
    }

    @Test
    void aFailureIsLoggedAndThrownOn() {
        for (var failure : new Throwable[] { new IllegalStateException("injected"), new InternalError("injected") }) {
            appender.list.clear();
            var task = new LoggedTask("The task", logger, () -> {
                if (failure instanceof Error error) {
                    throw error;
                }
                throw (RuntimeException) failure;
            });

            assertSame(failure, assertThrows(Throwable.class, task::run));

            assertEquals(1, appender.list.size(), appender.list.toString());
            var line = appender.list.get(0);
            assertEquals(Level.ERROR, line.getLevel());
            assertEquals("The task failed", line.getFormattedMessage());
            assertEquals(failure.getClass().getName(), line.getThrowableProxy().getClassName());
        }
    }
}
