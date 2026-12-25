// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.common.concurrent;

import org.slf4j.Logger;

import java.io.IOException;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * A task for {@code scheduleAtFixedRate} or {@code scheduleWithFixedDelay}. An executor cancels a periodic task that
 * throws, and logs nothing; this one reports an exception and returns, so the next run happens.
 * <p>
 * What is logged, and how often, is {@link FailureLog}'s: the constructors give an ERROR for each different failure, at
 * most once a minute each ({@link FailureLog#oncePerInterval}), and {@link #reportingEachChange} gives in addition an
 * ERROR for every change in an {@code IOException} ({@link FailureLog#eachChange}). While the owner is stopping, an
 * unchecked exception is expected and logged at DEBUG; an {@code IOException} is reported as ever. An {@link Error} is
 * logged and thrown on, which ends the schedule.
 * <p>
 * The minute is measured on the owner's clock, and the state is the instance's: an owner that restarts its schedule
 * keeps the instance to keep the bound.
 * <p>
 * Runs must not overlap. A scheduled executor's runs of one task never do.
 */
public final class PeriodicTask implements Runnable {

    public static final long REPORT_INTERVAL_MS = FailureLog.REPORT_INTERVAL_MS;

    /** What one run does. */
    @FunctionalInterface
    public interface Body {
        void run() throws IOException;
    }

    private final String           name;
    private final Logger           log;
    private final Body             body;
    private final Supplier<String> detail;
    private final BooleanSupplier  stopping;
    private final FailureLog       failures;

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
     * @param stopping true once an unchecked exception from a run is only the owner shutting down
     */
    public PeriodicTask(String name, Logger log, LongSupplier nowMillis, Body body, Supplier<String> detail,
                        BooleanSupplier stopping) {
        this(name, log, body, detail, stopping, FailureLog.oncePerInterval(name, log, nowMillis));
    }

    private PeriodicTask(String name, Logger log, Body body, Supplier<String> detail, BooleanSupplier stopping,
                         FailureLog failures) {
        this.name = name;
        this.log = log;
        this.body = body;
        this.detail = detail;
        this.stopping = stopping;
        this.failures = failures;
    }

    /**
     * A task for which every change in an {@code IOException}, or in the detail with it, is an ERROR at once. The
     * parameters are those of the constructor.
     */
    public static PeriodicTask reportingEachChange(String name, Logger log, LongSupplier nowMillis, Body body,
                                                   Supplier<String> detail, BooleanSupplier stopping) {
        return new PeriodicTask(name, log, body, detail, stopping, FailureLog.eachChange(name, log, nowMillis));
    }

    @Override
    public void run() {
        try {
            body.run();
        } catch (Exception e) {
            if (stopping.getAsBoolean() && !(e instanceof IOException)) {
                log.debug("{} failed while stopping", name, e);
            } else {
                failures.failed(e, detail.get());
            }
            return;
        } catch (Error e) {
            log.error("{} threw an Error, which ends its schedule{}", name, detail.get(), e);
            throw e;
        }
        failures.succeeded();
    }
}
