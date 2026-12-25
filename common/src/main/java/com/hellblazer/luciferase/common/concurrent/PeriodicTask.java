// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.common.concurrent;

import org.slf4j.Logger;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * A task for {@code scheduleAtFixedRate} or {@code scheduleWithFixedDelay}. An executor cancels a periodic task that
 * throws, and logs nothing; this one reports an exception and returns, so the next run happens.
 * <p>
 * The first failure is logged at ERROR, with the exception. There is at most one ERROR a minute, however often the task
 * fails and however it alternates with success: the failures in between are counted and summed up at WARN at most once a
 * minute. After that minute, another failure, or a failure after a success, is logged at ERROR again. The first success
 * after a reported failure is logged at INFO. A failure is another one when the exception's class, the place it was
 * thrown from or the detail differs; its message is not compared, since it may change on every run. A failure while the
 * owner is stopping is logged at DEBUG. An {@link Error} is logged and thrown on, which ends the schedule.
 * <p>
 * The minute is measured on the owner's clock, and the state is the instance's: an owner that restarts its schedule
 * keeps the instance to keep the bound.
 * <p>
 * Runs must not overlap. A scheduled executor's runs of one task never do.
 */
public final class PeriodicTask implements Runnable {

    public static final long REPORT_INTERVAL_MS = 60_000;

    /** What one run does. */
    @FunctionalInterface
    public interface Body {
        void run() throws IOException;
    }

    private final String name;
    private final Logger log;
    private final LongSupplier nowMillis;
    private final Body body;
    private final Supplier<String> detail;
    private final BooleanSupplier stopping;
    /** What tells one failure from another. */
    private record Failure(Class<?> type, List<StackTraceElement> thrownFrom, String detail) {
    }

    // The failure last logged at ERROR, null before the first; when it was; when anything was last reported; how often
    // the task has failed since
    private Failure errorLogged;
    private long errorMs;
    private long reportedMs;
    private long sinceReport;
    private boolean succeededSinceError;
    private boolean recoveryOwed;      // a failure has been reported and no success since

    /**
     * @param name      what the task is, as the subject of each log line
     * @param log       the owner's logger
     * @param nowMillis the owner's clock
     * @param body      what one run does
     */
    public PeriodicTask(String name, Logger log, LongSupplier nowMillis, Body body) {
        this(name, log, nowMillis, body, () -> "", () -> false);
    }

    /**
     * @param detail   appended to the ERROR line, read when a run fails
     * @param stopping true once the owner is shutting down, when a failing run is expected
     */
    public PeriodicTask(String name, Logger log, LongSupplier nowMillis, Body body, Supplier<String> detail,
                        BooleanSupplier stopping) {
        this.name = name;
        this.log = log;
        this.nowMillis = nowMillis;
        this.body = body;
        this.detail = detail;
        this.stopping = stopping;
    }

    @Override
    public void run() {
        try {
            body.run();
        } catch (Exception e) {
            failed(e);
            return;
        } catch (Error e) {
            log.error("{} threw an Error, which ends its schedule{}", name, detail.get(), e);
            throw e;
        }
        succeededSinceError = true;
        if (recoveryOwed) {
            log.info("{} succeeds again", name);
            recoveryOwed = false;
        }
    }

    /** The frames between the throw and this task: what called the task says nothing about the failure. */
    private static List<StackTraceElement> thrownFrom(Exception e) {
        return Arrays.stream(e.getStackTrace())
                     .takeWhile(frame -> !frame.getClassName().equals(PeriodicTask.class.getName()))
                     .toList();
    }

    private void failed(Exception e) {
        if (stopping.getAsBoolean()) {
            log.debug("{} failed while stopping", name, e);
            return;
        }
        var held = detail.get();
        var current = new Failure(e.getClass(), thrownFrom(e), held);
        var now = nowMillis.getAsLong();
        if (errorLogged == null
        || (now - errorMs >= REPORT_INTERVAL_MS && (succeededSinceError || !current.equals(errorLogged)))) {
            errorLogged = current;
            errorMs = now;
            reportedMs = now;
            sinceReport = 0;
            succeededSinceError = false;
            recoveryOwed = true;
            log.error("{} failed{}", name, held, e);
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
}
