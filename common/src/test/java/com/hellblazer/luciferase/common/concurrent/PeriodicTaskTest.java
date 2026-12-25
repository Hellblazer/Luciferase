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

import java.io.IOException;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PeriodicTaskTest {

    private final Logger logger = (Logger) LoggerFactory.getLogger(PeriodicTaskTest.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final AtomicLong now = new AtomicLong(1_000);
    /** What each run throws while it is set. */
    private final AtomicReference<Throwable> thrown = new AtomicReference<>();
    private final AtomicBoolean stopping = new AtomicBoolean();
    private final AtomicReference<String> detail = new AtomicReference<>("");
    private final PeriodicTask task = new PeriodicTask("The task", logger, now::get, this::body, detail::get,
                                                       stopping::get);

    private void body() throws IOException {
        var t = thrown.get();
        if (t instanceof Error error) {
            throw error;
        }
        if (t instanceof RuntimeException unchecked) {
            throw unchecked;
        }
        if (t instanceof IOException io) {
            throw io;
        }
    }

    @BeforeEach
    void capture() {
        logger.setLevel(Level.DEBUG);
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void release() {
        logger.detachAppender(appender);
    }

    private List<ILoggingEvent> lines(Level level) {
        return appender.list.stream().filter(e -> e.getLevel() == level).toList();
    }

    @Test
    void aFailureIsLoggedOnceThenCountedByTheMinuteAndItsRecoveryOnce() {
        thrown.set(new IllegalStateException("closed"));
        detail.set(": in doubt [a, b]");

        for (var run = 0; run < 20; run++) {
            task.run();
        }
        assertEquals(1, appender.list.size(), appender.list.toString());
        var first = appender.list.get(0);
        assertEquals(Level.ERROR, first.getLevel());
        assertEquals("The task failed: in doubt [a, b]", first.getFormattedMessage());
        assertNotNull(first.getThrowableProxy());

        now.addAndGet(PeriodicTask.REPORT_INTERVAL_MS - 1);
        task.run();
        assertEquals(1, appender.list.size(), "not a minute yet");
        now.addAndGet(1);
        task.run();
        task.run();
        assertEquals(2, appender.list.size(), appender.list.toString());
        var repeated = appender.list.get(1);
        assertEquals(Level.WARN, repeated.getLevel());
        assertTrue(repeated.getFormattedMessage().contains(" 21 more "), repeated.getFormattedMessage());

        thrown.set(null);
        task.run();
        task.run();
        assertEquals(3, appender.list.size(), appender.list.toString());
        assertEquals("The task succeeds again", appender.list.get(2).getFormattedMessage());
        assertEquals(Level.INFO, appender.list.get(2).getLevel());

        thrown.set(new IllegalStateException("closed"));
        task.run();
        assertEquals(2, lines(Level.ERROR).size(), "new after a success");
    }

    @Test
    void aMessageThatChangesEveryRunIsStillOneFailure() {
        var runs = new AtomicLong();
        var counting = new PeriodicTask("The task", logger, now::get, () -> {
            throw new IllegalStateException("run " + runs.incrementAndGet());
        });

        for (var run = 0; run < 100; run++) {
            counting.run();
        }
        assertEquals(1, appender.list.size(), appender.list.toString());
        assertEquals("run 1", appender.list.get(0).getThrowableProxy().getMessage());

        now.addAndGet(PeriodicTask.REPORT_INTERVAL_MS);
        counting.run();
        assertEquals(1, lines(Level.ERROR).size(), appender.list.toString());
        assertEquals(1, lines(Level.WARN).size(), appender.list.toString());
        assertTrue(lines(Level.WARN).get(0).getFormattedMessage().contains("run 101"), appender.list.toString());
    }

    @Test
    void eachDifferentFailureGetsItsErrorWhenItFirstAppears() {
        var closed = new IllegalStateException("one");
        var elsewhere = new IllegalStateException("one");       // the same class, thrown from another line
        var all = new Throwable[] { closed, elsewhere, new IOException("two") };
        for (var run = 0; run < 2; run++) {
            for (var failure : all) {
                thrown.set(failure);
                task.run();
            }
        }
        assertEquals(3, lines(Level.ERROR).size(), appender.list.toString());
        detail.set(": another commit");
        task.run();
        assertEquals(4, lines(Level.ERROR).size(), appender.list.toString());
        assertEquals("The task failed: another commit", lines(Level.ERROR).get(3).getFormattedMessage());

        now.addAndGet(PeriodicTask.REPORT_INTERVAL_MS);
        task.run();
        assertEquals(4, lines(Level.ERROR).size(), "a known failure without a success between is counted");
    }

    @Test
    void failingEveryOtherRunIsBoundedToo() {
        var failure = new IllegalStateException("closed");
        for (var run = 0; run < 100; run++) {
            thrown.set(run % 2 == 0 ? failure : null);
            task.run();
        }
        assertEquals(1, lines(Level.ERROR).size(), appender.list.toString());
        assertEquals(1, lines(Level.INFO).size(), appender.list.toString());
        assertEquals(List.of(), lines(Level.WARN));
    }

    @Test
    void anErrorIsLoggedAndThrownOn() {
        var error = new InternalError("injected");
        thrown.set(error);

        assertSame(error, assertThrows(InternalError.class, task::run));

        assertEquals(1, lines(Level.ERROR).size(), appender.list.toString());
        assertNotNull(lines(Level.ERROR).get(0).getThrowableProxy());
    }

    @Test
    void aFailureWhileTheOwnerIsStoppingIsNotAnError() {
        stopping.set(true);
        thrown.set(new IllegalStateException("closed"));
        task.run();

        assertEquals(List.of(), lines(Level.ERROR));
        assertEquals(List.of(), lines(Level.WARN));
        stopping.set(false);
        task.run();
        assertEquals(1, lines(Level.ERROR).size(), "the quiet one left no state behind");
    }

    @Test
    void aTaskReportingEachChangeLogsEveryChangedIOExceptionAtOnce() {
        var changing = PeriodicTask.reportingEachChange("The task", logger, now::get, this::body, detail::get,
                                                        stopping::get);
        thrown.set(new IOException("no space left"));
        changing.run();
        changing.run();
        assertEquals(1, appender.list.size(), "a repeat is held back: " + appender.list);

        thrown.set(new IOException("read-only file system"));
        changing.run();
        assertEquals(2, lines(Level.ERROR).size(), "another message is another failure");
        detail.set(": another commit");
        changing.run();
        assertEquals(3, lines(Level.ERROR).size(), "so is another detail");
        assertEquals("The task failed: another commit", lines(Level.ERROR).get(2).getFormattedMessage());

        thrown.set(null);
        changing.run();
        thrown.set(new IOException("read-only file system"));
        changing.run();
        assertEquals(4, lines(Level.ERROR).size(), "new after a success");

        changing.run();
        now.addAndGet(PeriodicTask.REPORT_INTERVAL_MS);
        changing.run();
        assertEquals(4, lines(Level.ERROR).size(), "the same failure a minute on is summed up");
        assertEquals(1, lines(Level.WARN).size(), appender.list.toString());
    }

    @Test
    void anUncheckedFailureOfSuchATaskIsBoundedWhateverItsMessage() {
        var runs = new AtomicLong();
        var changing = PeriodicTask.reportingEachChange("The task", logger, now::get, () -> {
            throw new IllegalStateException("run " + runs.incrementAndGet());
        }, detail::get, stopping::get);

        for (var run = 0; run < 100; run++) {
            changing.run();
        }

        assertEquals(1, appender.list.size(), appender.list.toString());
    }

    @Test
    void anIOExceptionWhileTheOwnerIsStoppingIsStillAnError() {
        stopping.set(true);
        thrown.set(new IOException("fsync failed"));
        task.run();

        assertEquals(1, lines(Level.ERROR).size(), appender.list.toString());
    }
}
