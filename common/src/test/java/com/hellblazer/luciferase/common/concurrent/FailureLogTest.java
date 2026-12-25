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
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What tells one failure from another, what is held back, and what is summed up. */
class FailureLogTest {

    private final Logger                      logger   = (Logger) LoggerFactory.getLogger(FailureLogTest.class);
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final AtomicLong                  now      = new AtomicLong(1_000);
    private final FailureLog                  failures = FailureLog.oncePerInterval("The thing", logger, now::get);

    @BeforeEach
    void capture() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void release() {
        logger.detachAppender(appender);
    }

    private List<String> lines(Level level) {
        return appender.list.stream().filter(e -> e.getLevel() == level).map(ILoggingEvent::getFormattedMessage).toList();
    }

    private static RuntimeException wrapped(Throwable cause) {
        return new IllegalStateException("the handler threw", cause);      // always from this line
    }

    @Test
    void aDifferentCauseBehindTheSameWrapperIsADifferentFailure() {
        var first = new IllegalArgumentException("partition 1");
        var second = new UnsupportedOperationException("partition 2");

        for (var cause : new Throwable[] { first, first, second, second }) {
            failures.failed(wrapped(cause));
        }

        assertEquals(2, lines(Level.ERROR).size(), appender.list.toString());
    }

    @Test
    void aDifferentSuppressedFailureIsADifferentFailure() {
        var one = new IllegalStateException("the handler threw");
        for (var run = 0; run < 2; run++) {
            failures.failed(one);
        }
        one.addSuppressed(new UnsupportedOperationException("another partition"));
        failures.failed(one);

        assertEquals(2, lines(Level.ERROR).size(), appender.list.toString());
    }

    @Test
    void theContextIsShownAndIsNotPartOfTheFailure() {
        var failure = new IllegalStateException("closed");
        for (var run = 1; run <= 3; run++) {
            failures.failed(failure, " for x", " (run " + run + ")");
        }

        assertEquals(List.of("The thing failed for x (run 1)"), lines(Level.ERROR));
    }

    @Test
    void countedFailuresAreSummedUpWhenTheyStop() {
        var failure = new IllegalStateException("closed");
        for (var run = 0; run < 3; run++) {
            failures.failed(failure);
        }
        failures.succeeded();
        assertEquals(List.of(), lines(Level.WARN), "not a minute yet");

        now.addAndGet(FailureLog.REPORT_INTERVAL_MS);
        failures.succeeded();
        failures.succeeded();

        assertEquals(List.of("The thing failed 2 more times since the last report, the latest: " + failure),
                     lines(Level.WARN));
        assertEquals(List.of("The thing succeeds again"), lines(Level.INFO));
    }

    @Test
    void beyondTheMostDifferentFailuresHeldTheRestShareOne() {
        var failure = new IllegalStateException("closed");
        for (var run = 0; run < 2; run++) {
            for (var i = 0; i < FailureLog.MAX_DISTINCT + 100; i++) {
                failures.failed(failure, " for " + i);
            }
        }

        assertEquals(FailureLog.MAX_DISTINCT + 1, lines(Level.ERROR).size());
    }

    @Test
    void oneThingThatRecoversGetsAnErrorWhenItFailsAgainWhileAnotherStaysStuck() {
        var failure = new IllegalStateException("closed");
        failures.failed(failure, " for a");
        failures.failed(failure, " for b");

        failures.succeeded(" for b");
        now.addAndGet(FailureLog.REPORT_INTERVAL_MS);
        failures.failed(failure, " for a");
        failures.failed(failure, " for b");

        assertEquals(List.of("The thing failed for a", "The thing failed for b", "The thing failed for b"),
                     lines(Level.ERROR));
        assertEquals(List.of(), lines(Level.INFO), "a is still failing");

        now.addAndGet(FailureLog.REPORT_INTERVAL_MS);
        failures.failed(failure, " for b");
        assertEquals(3, lines(Level.ERROR).size(), "b has not recovered since its last ERROR: " + appender.list);
    }

    @Test
    void aLogAtWarnHoldsBackTheSameAndWritesNoError() {
        var warnings = FailureLog.oncePerIntervalAtWarn("The thing", logger, now::get);
        var failure = new IllegalStateException("closed");

        warnings.failed(failure);
        warnings.failed(failure);
        warnings.failedWithout("a", "a is stuck");
        now.addAndGet(FailureLog.REPORT_INTERVAL_MS);
        warnings.failedWithout("a", "a is still stuck");

        assertEquals(List.of("The thing failed", "a is stuck",
                             "The thing still failing: 2 more failures since the last report: a is still stuck"),
                     lines(Level.WARN));
        assertEquals(List.of(), lines(Level.ERROR));
    }

    @Test
    void aNoticeIsSummedUpAsOneAndNeverCalledAFailure() {
        var notices = FailureLog.oncePerIntervalNotice("The thing", logger, now::get);

        notices.failedWithout("a", "a was left out");
        notices.failedWithout("a", "a was left out again");
        now.addAndGet(FailureLog.REPORT_INTERVAL_MS);
        notices.failedWithout("a", "a was left out still");
        notices.failedWithout("a", "a was left out last");
        now.addAndGet(FailureLog.REPORT_INTERVAL_MS);
        notices.succeeded();

        assertEquals(List.of("a was left out",
                             "The thing: 2 more since the last report, the latest: a was left out still",
                             "The thing: 1 more since the last report, the latest: a was left out last"),
                     lines(Level.WARN));
        assertEquals(List.of(), lines(Level.INFO));
        assertEquals(List.of(), lines(Level.ERROR));
    }

    @Test
    void aFailureWithoutAnExceptionIsBoundedByWhatItIs() {
        failures.failedWithout("a", "a is stuck, run 1");
        failures.failedWithout("a", "a is stuck, run 2");
        failures.failedWithout("b", "b is stuck");
        now.addAndGet(FailureLog.REPORT_INTERVAL_MS);
        failures.failedWithout("a", "a is stuck, run 3");
        assertEquals(List.of("a is stuck, run 1", "b is stuck"), lines(Level.ERROR));
        assertEquals(List.of("The thing still failing: 2 more failures since the last report: a is stuck, run 3"),
                     lines(Level.WARN));

        failures.succeeded();
        now.addAndGet(FailureLog.REPORT_INTERVAL_MS);
        failures.failedWithout("a", "a is stuck, run 4");

        assertEquals(List.of("a is stuck, run 1", "b is stuck", "a is stuck, run 4"), lines(Level.ERROR));
    }
}
