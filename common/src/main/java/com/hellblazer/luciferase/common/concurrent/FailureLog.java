// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.common.concurrent;

import org.slf4j.Logger;

import java.util.Arrays;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * The log lines of something that is done again and again, and can fail every time. A failure is logged at ERROR, with
 * the exception, or else counted; what has been counted is summed up at WARN at most once a minute. The first success
 * after a reported failure is logged at INFO. Which failures get the ERROR depends on the factory:
 * <ul>
 * <li>{@link #oncePerInterval}: at most one ERROR a minute, however often the thing fails and however it alternates
 * with success. After that minute, another failure, or a failure after a success, is logged at ERROR again. A failure
 * is another one when the exception's class, the place it was thrown from or the detail differs; its message is not
 * compared, since it may change on every run.</li>
 * <li>{@link #eachChange}: a failure that differs from the last one logged at ERROR, in the exception's class or
 * message or in the detail, is logged at ERROR at once, and so is a failure after a success. Only a repeat of the same
 * failure with the same detail is held back.</li>
 * </ul>
 * The minute is measured on the clock given, and the state is the instance's. Thread-safe.
 */
public final class FailureLog {

    public static final long REPORT_INTERVAL_MS = 60_000;

    /** What tells one failure from another under {@link #oncePerInterval}. */
    private record Origin(Class<?> type, List<StackTraceElement> thrownFrom, String detail) {
    }

    private final String       name;
    private final Logger       log;
    private final LongSupplier nowMillis;
    private final boolean      eachChange;

    // The failure last logged at ERROR, null before the first (and, under eachChange, after a success); when it was;
    // when anything was last reported; how often the thing has failed since
    private Object  errorLogged;
    private long    errorMs;
    private long    reportedMs;
    private long    sinceReport;
    private boolean succeededSinceError;
    private boolean recoveryOwed;      // a failure has been reported and no success since

    private FailureLog(String name, Logger log, LongSupplier nowMillis, boolean eachChange) {
        this.name = name;
        this.log = log;
        this.nowMillis = nowMillis;
        this.eachChange = eachChange;
    }

    /**
     * For something done often, where a failure that changes must not bring a line each time.
     *
     * @param name      what is being done, as the subject of each log line
     * @param log       the owner's logger
     * @param nowMillis the owner's clock
     */
    public static FailureLog oncePerInterval(String name, Logger log, LongSupplier nowMillis) {
        return new FailureLog(name, log, nowMillis, false);
    }

    /**
     * For something where each new way of failing, or each new detail, has to be seen at once.
     *
     * @param name      what is being done, as the subject of each log line
     * @param log       the owner's logger
     * @param nowMillis the owner's clock
     */
    public static FailureLog eachChange(String name, Logger log, LongSupplier nowMillis) {
        return new FailureLog(name, log, nowMillis, true);
    }

    /** Report or count a failure. */
    public void failed(Throwable e) {
        failed(e, "");
    }

    /**
     * Report or count a failure.
     *
     * @param detail appended to the ERROR line, and part of what tells one failure from another
     */
    public synchronized void failed(Throwable e, String detail) {
        Object current = eachChange ? e + detail : new Origin(e.getClass(), thrownFrom(e), detail);
        var now = nowMillis.getAsLong();
        if (errorLogged == null || (eachChange ? !current.equals(errorLogged)
                                               : now - errorMs >= REPORT_INTERVAL_MS
                                                 && (succeededSinceError || !current.equals(errorLogged)))) {
            errorLogged = current;
            errorMs = now;
            reportedMs = now;
            sinceReport = 0;
            succeededSinceError = false;
            recoveryOwed = true;
            log.error("{} failed{}", name, detail, e);
            return;
        }
        sinceReport++;
        if (now - reportedMs >= REPORT_INTERVAL_MS) {
            log.warn("{} still failing: {} more failures since the last report: {}", name, sinceReport, e.toString());
            reportedMs = now;
            sinceReport = 0;
            recoveryOwed = true;
        }
    }

    /** It worked. */
    public synchronized void succeeded() {
        succeededSinceError = true;
        if (recoveryOwed) {
            log.info("{} succeeds again", name);
            recoveryOwed = false;
        }
        if (eachChange) {
            errorLogged = null;
        }
    }

    /** The frames between the throw and a {@link PeriodicTask}: what called the task says nothing about the failure. */
    private static List<StackTraceElement> thrownFrom(Throwable e) {
        return Arrays.stream(e.getStackTrace())
                     .takeWhile(frame -> !frame.getClassName().equals(PeriodicTask.class.getName()))
                     .toList();
    }
}
