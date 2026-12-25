// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.common.concurrent;

import org.slf4j.Logger;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * The log lines of something that is done again and again, and can fail every time. A failure is logged at ERROR, with
 * the exception, the first time it appears; a repeat of it is held back and counted. What has been counted is summed
 * up at WARN at most once a minute, at the first failure or success after that minute, with the latest of the counted
 * failures. The first success after a reported failure is logged at INFO.
 * <p>
 * Two failures are different when the detail differs, or when the classes of the exception, its causes and its
 * suppressed exceptions, or the places they were thrown from, differ: the place is the stack down to its first frame in
 * this project. Messages are not compared, since they may change on every run. A repeat of a failure is logged at ERROR
 * again only once a minute has passed since its last ERROR and the thing has succeeded in between, so one failure brings
 * at most one ERROR a minute, however it alternates with success. At most {@value #MAX_DISTINCT} different failures are told apart at a time; any beyond that are treated as
 * repeats of one another.
 * <p>
 * Where one instance covers several things told apart by their detail, {@link #succeeded(String)} records that one of
 * them worked while others may still be failing.
 * <p>
 * Two limits. What has been counted is only written out by a later call, so an owner that is closed first never reports
 * it. Two call paths that throw through the same method of this project have the same place, so their failures share an
 * entry.
 * <p>
 * {@link #eachChange} is for something where a change in an {@link IOException} has to be seen at once: an
 * {@code IOException} whose class, message or detail differs from the last one logged, or that follows a success, is
 * logged at ERROR at once. Every other exception is treated as above.
 * <p>
 * {@link #oncePerIntervalAtWarn} is for something whose failure is not an error of its owner: what
 * {@link #oncePerInterval} logs at ERROR is logged at WARN. {@link #oncePerIntervalNotice} is that for lines that report
 * something expected, given to {@link #failedWithout}: its summaries only say how many more there have been, and a
 * success adds no line of its own.
 * <p>
 * The minute is measured on the clock given, and the state is the instance's. Thread-safe.
 */
public final class FailureLog {

    public static final long REPORT_INTERVAL_MS = 60_000;

    static final int MAX_DISTINCT = 1_000;

    private static final String PROJECT = "com.hellblazer.";

    private record Thrown(Class<?> type, List<StackTraceElement> from) {
    }

    /** What tells one failure from another. */
    private record Origin(Set<Thrown> thrown, String detail) {
    }

    /** When a failure was last logged at ERROR, and how many successes there had been by then. */
    private static final class Reported {
        private long    errorMs;
        private long    successesThen;
        private boolean succeededAlone;   // the thing named by its detail has worked since that ERROR
    }

    private static final Origin OVERFLOW = new Origin(Set.of(), "");

    private final String       name;
    private final Logger       log;
    private final LongSupplier nowMillis;
    private final boolean      eachChange;
    private final boolean      atWarn;    // what would be an ERROR line is a WARN
    private final boolean      notice;    // nothing this writes of its own calls what it counts a failure

    private final Map<Origin, Reported> reported = new HashMap<>();
    private String  lastIo;           // under eachChange, the IOException last logged, null after a success
    private long    successes;
    private long    sumMs;            // when the window of the counted failures began
    private long    counted;
    private String  latest;           // the latest of the counted failures
    private boolean recoveryOwed;     // a failure has been reported and no success since

    private FailureLog(String name, Logger log, LongSupplier nowMillis, boolean eachChange, boolean atWarn,
                       boolean notice) {
        this.name = name;
        this.log = log;
        this.nowMillis = nowMillis;
        this.eachChange = eachChange;
        this.atWarn = atWarn;
        this.notice = notice;
    }

    /**
     * One ERROR a minute for each different failure, whatever its message.
     *
     * @param name      what is being done, as the subject of each log line
     * @param log       the owner's logger
     * @param nowMillis the owner's clock
     */
    public static FailureLog oncePerInterval(String name, Logger log, LongSupplier nowMillis) {
        return new FailureLog(name, log, nowMillis, false, false, false);
    }

    /**
     * As {@link #oncePerInterval}, with WARN where that one has ERROR.
     *
     * @param name      what is being done, as the subject of each log line
     * @param log       the owner's logger
     * @param nowMillis the owner's clock
     */
    public static FailureLog oncePerIntervalAtWarn(String name, Logger log, LongSupplier nowMillis) {
        return new FailureLog(name, log, nowMillis, false, true, false);
    }

    /**
     * As {@link #oncePerIntervalAtWarn}, for something expected: the summaries do not call it a failure.
     *
     * @param name      what is being done, as the subject of each summary
     * @param log       the owner's logger
     * @param nowMillis the owner's clock
     */
    public static FailureLog oncePerIntervalNotice(String name, Logger log, LongSupplier nowMillis) {
        return new FailureLog(name, log, nowMillis, false, true, true);
    }

    /**
     * As {@link #oncePerInterval}, and every change in an {@link IOException} is an ERROR at once.
     *
     * @param name      what is being done, as the subject of each log line
     * @param log       the owner's logger
     * @param nowMillis the owner's clock
     */
    public static FailureLog eachChange(String name, Logger log, LongSupplier nowMillis) {
        return new FailureLog(name, log, nowMillis, true, false, false);
    }

    /** Report or count a failure. */
    public void failed(Throwable e) {
        failed(e, "", "");
    }

    /**
     * Report or count a failure.
     *
     * @param detail appended to the ERROR line, and part of what tells one failure from another
     */
    public void failed(Throwable e, String detail) {
        failed(e, detail, "");
    }

    /**
     * Report or count a failure.
     *
     * @param detail  appended to the ERROR line, and part of what tells one failure from another
     * @param context appended to the ERROR line after the detail; not compared, so it may change on every run
     */
    public synchronized void failed(Throwable e, String detail, String context) {
        var now = nowMillis.getAsLong();
        if (isNews(e, detail, now)) {
            beginWindow(now);
            if (atWarn) {
                log.warn("{} failed{}{}", name, detail, context, e);
            } else {
                log.error("{} failed{}{}", name, detail, context, e);
            }
        } else {
            count(e + detail, now);
        }
    }

    /**
     * Report or count a failure that no exception carries.
     *
     * @param which what tells this failure from another; not empty
     * @param line  the ERROR line; not compared, so it may carry what changes on every run
     */
    public synchronized void failedWithout(String which, String line) {
        var now = nowMillis.getAsLong();
        if (isNews(new Origin(Set.of(), which), now)) {
            beginWindow(now);
            if (atWarn) {
                log.warn("{}", line);
            } else {
                log.error("{}", line);
            }
        } else {
            count(line, now);
        }
    }

    private void beginWindow(long now) {
        if (counted == 0) {
            sumMs = now;
        }
        recoveryOwed = true;
    }

    private void count(String failure, long now) {
        counted++;
        latest = failure;
        if (now - sumMs >= REPORT_INTERVAL_MS) {
            if (notice) {
                sumUpNotices();
            } else {
                log.warn("{} still failing: {} more failures since the last report: {}", name, counted, latest);
            }
            sumMs = now;
            counted = 0;
            recoveryOwed = true;
        }
    }

    /**
     * The thing named by {@code detail} worked, whatever else is still failing: each failure logged with that detail is
     * an ERROR again if it comes back, a minute or more after its last one. Nothing is written.
     */
    public synchronized void succeeded(String detail) {
        reported.forEach((origin, last) -> {
            if (origin.detail().equals(detail)) {
                last.succeededAlone = true;
            }
        });
    }

    /** It worked. */
    public synchronized void succeeded() {
        successes++;
        lastIo = null;
        if (counted > 0) {
            var now = nowMillis.getAsLong();
            if (now - sumMs >= REPORT_INTERVAL_MS) {
                if (notice) {
                    sumUpNotices();
                } else {
                    log.warn("{} failed {} more times since the last report, the latest: {}", name, counted, latest);
                }
                sumMs = now;
                counted = 0;
            }
        }
        if (recoveryOwed && !notice) {
            log.info("{} succeeds again", name);
            recoveryOwed = false;
        }
    }

    private void sumUpNotices() {
        log.warn("{}: {} more since the last report, the latest: {}", name, counted, latest);
    }

    /** True if this failure gets an ERROR, which it is then recorded as having had. */
    private boolean isNews(Throwable e, String detail, long now) {
        if (eachChange && e instanceof IOException) {
            var current = e + detail;
            if (current.equals(lastIo)) {
                return false;
            }
            lastIo = current;
            return true;
        }
        return isNews(origin(e, detail), now);
    }

    private boolean isNews(Origin origin, long now) {
        var last = reported.get(origin);
        if (last == null && reported.size() >= MAX_DISTINCT) {
            // Those that would be reported again anyway need not be remembered
            reported.values().removeIf(r -> succeededSince(r) && now - r.errorMs >= REPORT_INTERVAL_MS);
            if (reported.size() >= MAX_DISTINCT) {
                origin = OVERFLOW;
                last = reported.get(origin);
            }
        }
        if (last == null) {
            last = new Reported();
            reported.put(origin, last);
        } else if (!succeededSince(last) || now - last.errorMs < REPORT_INTERVAL_MS) {
            return false;
        }
        last.errorMs = now;
        last.successesThen = successes;
        last.succeededAlone = false;
        return true;
    }

    private boolean succeededSince(Reported last) {
        return last.succeededAlone || last.successesThen != successes;
    }

    private static Origin origin(Throwable e, String detail) {
        var thrown = new HashSet<Thrown>();
        var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        var pending = new ArrayDeque<Throwable>();
        pending.add(e);
        while (!pending.isEmpty()) {
            var next = pending.poll();
            if (!seen.add(next)) {
                continue;
            }
            thrown.add(new Thrown(next.getClass(), thrownFrom(next)));
            if (next.getCause() != null) {
                pending.add(next.getCause());
            }
            Collections.addAll(pending, next.getSuppressed());
        }
        return new Origin(thrown, detail);
    }

    /**
     * The stack from the throw down to the first frame of this project: where it was thrown, through any library. Who
     * called that says nothing about the failure.
     */
    private static List<StackTraceElement> thrownFrom(Throwable e) {
        var frames = e.getStackTrace();
        for (var i = 0; i < frames.length; i++) {
            if (frames[i].getClassName().startsWith(PROJECT)) {
                return List.of(frames).subList(0, i + 1);
            }
        }
        return List.of(frames);
    }
}
