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
 * A failure is logged at ERROR when it is new (another exception, or another detail); the same one again is counted and
 * summed up at WARN at most once a minute; the first success after it is logged at INFO. A failure while the owner is
 * stopping is logged at DEBUG. An {@link Error} is logged and thrown on, which ends the schedule.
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
    // The failure that is repeating, null after a success; when it was last reported, and how often it has happened since
    private String failure;
    private long reportedMs;
    private long sinceReport;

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
        if (failure != null) {
            log.info("{} succeeds again", name);
            failure = null;
        }
    }

    private void failed(Exception e) {
        if (stopping.getAsBoolean()) {
            log.debug("{} failed while stopping", name, e);
            return;
        }
        var held = detail.get();
        var current = e + held;
        var now = nowMillis.getAsLong();
        if (!current.equals(failure)) {
            failure = current;
            reportedMs = now;
            sinceReport = 0;
            log.error("{} failed{}", name, held, e);
            return;
        }
        sinceReport++;
        if (now - reportedMs >= REPORT_INTERVAL_MS) {
            log.warn("{} still failing: {} more failures since the last report: {}", name, sinceReport, e.toString());
            reportedMs = now;
            sinceReport = 0;
        }
    }
}
