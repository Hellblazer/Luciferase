/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.simulation.von.transport;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * Captures the log events of one logger from any thread, and lets a test wait for a particular event with a
 * long deadline instead of sleeping. A plain {@code ListAppender} is an {@code ArrayList} that the server
 * thread appends to while the test thread reads it, which is a data race.
 */
final class LogCapture extends AppenderBase<ILoggingEvent> implements AutoCloseable {

    private final CopyOnWriteArrayList<ILoggingEvent> events = new CopyOnWriteArrayList<>();
    private final Logger logger;

    LogCapture(Class<?> source) {
        logger = (Logger) LoggerFactory.getLogger(source);
        setContext(logger.getLoggerContext());
        start();
        logger.addAppender(this);
    }

    @Override
    protected void append(ILoggingEvent event) {
        events.add(event);
        synchronized (this) {
            notifyAll();
        }
    }

    List<ILoggingEvent> matching(Predicate<ILoggingEvent> filter) {
        return events.stream().filter(filter).toList();
    }

    List<ILoggingEvent> containing(String text) {
        return matching(e -> e.getFormattedMessage().contains(text));
    }

    /**
     * Wait up to {@code timeoutMs} for at least {@code count} events whose message contains {@code text}.
     *
     * @return the matching events at the moment the wait ended; fewer than {@code count} means it timed out
     */
    List<ILoggingEvent> await(String text, int count, long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        synchronized (this) {
            while (true) {
                var found = containing(text);
                long left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (found.size() >= count || left <= 0) {
                    return found;
                }
                wait(left);
            }
        }
    }

    @Override
    public void close() {
        logger.detachAppender(this);
        stop();
    }
}
