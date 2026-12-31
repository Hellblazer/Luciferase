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

package com.hellblazer.luciferase.simulation.distributed.migration;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.MutationLocks;
import com.hellblazer.primeMover.annotations.Entity;
import com.hellblazer.primeMover.api.Event;
import com.hellblazer.primeMover.api.EventListener;
import com.hellblazer.primeMover.controllers.RealTimeController;
import com.hellblazer.primeMover.runtime.Kairos;
import javax.vecmath.Point3d;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

/**
 * Cross-process entity migration orchestrator using 2PC protocol.
 * <p>
 * Implements Phase 6B4.4: Two-Phase Commit entity migration with:
 * - Remove-then-commit ordering (no add-first duplicates)
 * - Idempotency tokens (exactly-once semantics)
 * - Entity migration locks (prevents concurrent migrations of same entity - C1)
 * - Rollback-failure logging and metrics (C3)
 * - Timeout handling: 100ms per phase, checked after the phase; the 300ms total is an alert, not a limit
 * - Thread-safe concurrent operation
 * <p>
 * Each store operation (the remove, the add, the restore and the checks that follow a throw) runs under the mutation
 * lock of the source and destination bubbles, in ascending bubble-id order, the lock a grid migration, a split or a
 * merge of the same entity takes ({@link MutationLocks}); so one of them and a commit of this class cannot both take
 * the entity on. Only bubbles in this process have such a lock. A migration waits a bounded time for its per-entity
 * lock ({@code maxLockRetries} x {@code lockRetryIntervalNs}), holding no bubble lock while it waits; {@code tryHold}
 * only tries it.
 * <p>
 * Protocol flow:
 * <pre>
 * 1. Acquire migration lock for entity (C1)
 * 2. PREPARE: Remove entity from source bubble
 *    - Timeout: 100ms
 *    - On failure: Release lock, fail fast
 *    - On timeout after the removal: restore the entity to the source (Luciferase-icedt)
 * 3. COMMIT: Add entity to destination bubble
 *    - Timeout: 100ms
 *    - On failure: ABORT (rollback to source)
 *    - A destination add that returned true is the commit point: if it exceeded the phase timeout
 *      the migration still completes, since aborting would leave the entity in both bubbles
 * 4. ABORT (if needed): Restore entity to source
 *    - Timeout: 100ms
 *    - On failure: Log critical error and metrics (C3)
 * 5. Release migration lock
 * </pre>
 * <p>
 * The total timeout ({@link MigrationConfig#totalTimeoutMs()}) is an alert: an ABORT that starts past it logs the
 * overrun and still restores the entity, because skipping the restore would lose it (Luciferase-icedt,
 * Luciferase-x42ck). A migration that has reached the destination is not failed for exceeding it; untimed
 * work (snapshot, WAL write) can push such a migration past the total (Luciferase-2yer2).
 * <p>
 * The idempotency key (entity, source, dest) is held only while a migration is in flight and released on
 * success or failure, so the same entity can later migrate between the same pair again.
 * <p>
 * Architecture Decision D6B.8: Remove-then-commit ordering eliminates duplicates.
 * <p>
 * Critical Conditions Addressed:
 * - C1: Entity migration lock prevents concurrent migrations of same entity
 * - C3: Rollback-failure logging and metrics for critical errors
 * - C4: testConcurrentMigrationsSameEntity verifies lock behavior
 *
 * @author hal.hildebrand
 */
public class CrossProcessMigration implements AutoCloseable, MigrationRecovery.Coordinator {

    private static final Logger                log                   = LoggerFactory.getLogger(
    CrossProcessMigration.class);
    // Luciferase-65qu: Configurable timeouts (was hardcoded constants)
    private final        MigrationConfig       config;
    private volatile     Clock                 clock                 = Clock.system();
    private final        IdempotencyStore      dedup;
    private final        MigrationMetrics      metrics;
    // C1: Per-entity migration locks to prevent concurrent migrations
    // BUG-004 FIX: Use WeakReference to allow GC cleanup of unused locks (prevents memory leak)
    private final        Map<String, WeakReference<ReentrantLock>> entityMigrationLocks = new ConcurrentHashMap<>();
    // Active transactions (for cleanup and monitoring)
    private final        Map<UUID, com.hellblazer.luciferase.simulation.distributed.migration.MigrationTransaction> activeTransactions = new ConcurrentHashMap<>();
    // Phase 2C: Orphaned entity tracking for rollback failure observability
    private final        Set<String>           orphanedEntityIds                                                    = ConcurrentHashMap.newKeySet();
    // Starts a migration entity; replaced by tests to make the start throw (Luciferase-x42ck)
    private volatile java.util.function.Consumer<CrossProcessMigrationEntity> entityStarter = e -> e.startMigration();
    private volatile    MigrationRecovery     recovery;
    private volatile    int                   recoveryBatch                                                         = 0;
    // Luciferase-jv5rh: resolution records the WAL refused, by transaction; their PREPARE stays open until a retry
    // writes them (before the entity migrates again, every maintenance pass, and before MigrationRecovery reads)
    private final        Map<UUID, PendingWal> pendingWal                                                           = new ConcurrentHashMap<>();
    // Phase 4.2.2: Prime-Mover controller for event-driven execution
    private final        MigrationController   controller;
    // Migrations accepted and not ended, by request id (Luciferase-77tn, Luciferase-x42ck). Two migrations of one
    // entity are two entries. An entry is removed before its callers see the end
    private final        Map<UUID, Attempt>    attempts              = new ConcurrentHashMap<>();
    // Ended attempts whose callers are still being told
    private final        java.util.Set<Attempt> concluding           = ConcurrentHashMap.newKeySet();
    // Threads in a stop() that a teller made (Attempt.tellers): what they are to tell is not told until it returns
    private final        java.util.Set<Thread>  stoppingTellers      = ConcurrentHashMap.newKeySet();
    // Attempts that a stop() made by a teller did not wait for: repeats of them are left to them
    private final        java.util.Set<Attempt> passedOver           = ConcurrentHashMap.newKeySet();
    // When the thread that is to stop the controller gives up on a passed-over attempt: stop()'s bound after the last
    // call that passed it over had done its waiting
    private final        Map<Attempt, Long>    giveUpAt              = new ConcurrentHashMap<>();
    // Set by stop(): no migration is accepted after it
    private volatile     boolean               stopped;
    private volatile     Thread                cleanupThread;
    // The pending futures handed to repeats of a running request: stop() ends those still pending, including repeats of
    // a request another coordinator is running
    private final        Map<CompletableFuture<MigrationResult>, Repeat> repeats = new ConcurrentHashMap<>();
    // How long stop() waits for running migrations; the field so a test need not sit it out
    private volatile     long                  stopWaitMs;

    // Why the coordinator gives up on a migration (Luciferase-x42ck), and what its callers are told: a failure if it
    // never ran, an unknown outcome if it is running
    private enum GiveUp {
        STOPPED("COORDINATOR_STOPPED", MigrationResult.OUTCOME_UNKNOWN_STOPPED),
        ORPHANED("ORPHANED_CLEANUP", MigrationResult.OUTCOME_UNKNOWN_ORPHANED);

        private final String neverRan;
        private final String running;

        GiveUp(String neverRan, String running) {
            this.neverRan = neverRan;
            this.running = running;
        }
    }

    // How long stop() waits, at least, for running migrations to report their own result
    private static final long MIN_STOP_WAIT_MS = 5_000;
    private static final long CONTROLLER_STOP_WAIT_NS = TimeUnit.SECONDS.toNanos(2);
    private volatile     long controllerStopWaitNs    = CONTROLLER_STOP_WAIT_NS; // a field so a test can lengthen it
    private final        java.util.concurrent.atomic.AtomicBoolean stoppingLater = new java.util.concurrent.atomic.AtomicBoolean();
    private final        Clock wallClock = Clock.system(); // for a wait on another thread, which setClock() must not stop

    // An attempt's gate: whether its migration may still run
    private static final int GATE_WAITING   = 0;  // accepted, its 2PC has not started
    private static final int GATE_RUNNING   = 1;  // holds the entity lock and runs
    private static final int GATE_ABANDONED = 2;  // ended before it ran: it never runs
    private static final int GATE_GIVEN_UP  = 3;  // running, and its callers were told the outcome is unknown

    // Periodic cleanup task for orphaned entities (>5min timeout)
    private final        ScheduledExecutorService cleanupScheduler;
    // Luciferase-0frcy.30: optional Write-Ahead Log for crash recovery of in-flight 2PC
    // transactions. When wired, recordPrepare is called before the entity is removed from the
    // source, recordCommit after it is added to the destination, and recordAbort after rollback.
    // When null, the orchestrator provides at-most-once semantics with no crash recovery.
    private final        MigrationLogPersistence walPersistence;

    /**
     * Set the clock source for deterministic testing.
     */
    public void setClock(Clock clock) {
        this.clock = clock;
        // One clock for the coordinator and its idempotency memory (Luciferase-x42ck)
        dedup.setClock(clock);
    }

    /**
     * A WAL resolution record that could not be written: the transaction, its entity, the record that is due
     * (COMMIT, ABORT or ORPHANED) and, for ORPHANED, the reason.
     */
    public record PendingWal(UUID transactionId, String entityId, TransactionState.MigrationPhase phase,
                             String reason) {
    }

    /**
     * Create CrossProcessMigration with default configuration.
     * <p>
     * Uses MigrationConfig.defaults() for typical LAN deployments.
     *
     * @param dedup   Idempotency store for exactly-once semantics
     * @param metrics Migration metrics collector
     */
    public CrossProcessMigration(IdempotencyStore dedup, MigrationMetrics metrics) {
        this(dedup, metrics, MigrationConfig.defaults());
    }

    /**
     * Create CrossProcessMigration with explicit configuration (Luciferase-65qu).
     *
     * @param dedup   Idempotency store for exactly-once semantics
     * @param metrics Migration metrics collector
     * @param config  Timeout and retry configuration
     */
    public CrossProcessMigration(IdempotencyStore dedup, MigrationMetrics metrics, MigrationConfig config) {
        this(dedup, metrics, config, null);
    }

    /**
     * Create CrossProcessMigration with explicit configuration and a Write-Ahead Log for crash
     * recovery (Luciferase-0frcy.30).
     *
     * @param dedup          Idempotency store for exactly-once semantics
     * @param metrics        Migration metrics collector
     * @param config         Timeout and retry configuration
     * @param walPersistence Write-Ahead Log for crash recovery; may be {@code null} for
     *                       at-most-once semantics with no recovery
     */
    public CrossProcessMigration(IdempotencyStore dedup, MigrationMetrics metrics, MigrationConfig config,
                                 MigrationLogPersistence walPersistence) {
        this.dedup = dedup;
        this.metrics = metrics;
        this.config = config;
        this.stopWaitMs = Math.max(MIN_STOP_WAIT_MS, config.totalTimeoutMs());
        this.walPersistence = walPersistence;
        // Phase 4.2.2: Initialize Prime-Mover controller
        this.controller = new MigrationController();
        this.controller.start();

        // Luciferase-77tn: Initialize periodic cleanup scheduler
        // Runs every 60 seconds to clean up orphaned entities (>5min timeout)
        this.cleanupScheduler = Executors.newScheduledThreadPool(1, r -> {
            var thread = new Thread(r, "CrossProcessMigration-Cleanup");
            thread.setDaemon(true);
            cleanupThread = thread;
            return thread;
        });
        this.cleanupScheduler.scheduleAtFixedRate(new com.hellblazer.luciferase.common.concurrent.PeriodicTask("Migration maintenance", log, () -> clock.currentTimeMillis(), this::periodicMaintenance), 60, 60, TimeUnit.SECONDS);
    }

    /**
     * Stop accepting migrations, end the ones that have not finished, and stop the controller and cleanup scheduler.
     * <p>
     * A migration that has not started never runs: its future fails {@code COORDINATOR_STOPPED} and its request id is
     * free. One that is running cannot be interrupted: this method waits for it, five seconds or {@link
     * MigrationConfig#totalTimeoutMs()} if that is longer (the bound, below), and it reports its own result. If it is
     * still running then, its callers get an unknown outcome, {@link MigrationResult#OUTCOME_UNKNOWN_STOPPED}: it may
     * still move the entity. The id stays claimed, and the real outcome is recorded when it ends. Pending futures this
     * coordinator gave to repeats of another coordinator's running request get the same unknown outcome. Within the
     * same bound it also waits for the futures of an ended migration to have been completed. It then waits up to five
     * seconds for a maintenance pass in progress, unless that pass made the call.
     * <p>
     * Last, the controller is stopped once it has no event to evaluate. This waits up to two seconds for that, and does
     * not wait for the thread it is on: not when called from an event of the controller or a listener callback made on
     * its thread, from a listener callback that hears an event being posted, which is made under the lock of the
     * controller's queue, or in either of the first two cases below. So the controller may still be running on return,
     * and a thread of its own then stops it when it has nothing left to evaluate. Where a call made from a migration's
     * event, or from a callback run as one of its futures is completed, leaves that migration unfinished, that thread
     * gives it the bound, counted from when the call has done its other waiting; if it is still unfinished then, its
     * callers are answered if they have not been, and the controller is stopped under its event, which is not
     * interrupted.
     * <p>
     * A future this coordinator handed out may still be incomplete on return in these cases:
     * <ul>
     * <li>Called from the running migration's own event: it does not wait for that migration or for the controller.
     * That migration's callers, repeats of its id made before this call included, get its real result as the event
     * goes on, after this has returned, unless another call or the orphan pass gives the migration up first; a repeat
     * made after this call gets the unknown outcome while the migration runs. If the event has not answered them one
     * bound after this call has done its other waiting, for other migrations and for a maintenance pass in progress,
     * they are answered then, with the unknown outcome unless the migration has ended, and the controller is stopped
     * under the event.</li>
     * <li>Called from a callback of one of a migration's futures: that migration's other futures complete when the
     * callback returns.</li>
     * <li>Two such calls, for two migrations, do not wait for each other's.</li>
     * <li>Past the bound: a migration that has ended, or has been given up, and whose callbacks are still running is
     * not waited for.</li>
     * <li>An interrupted caller does not wait for callers to be told: a running migration that it would have waited for
     * gets the unknown outcome at once, and one that has ended is not waited for. It still waits up to two seconds for
     * the controller, though not for a maintenance pass. The interrupt status is kept.</li>
     * </ul>
     * Two callers are not recognised, and wait out the bound for the migration that is waiting for them: a thread that
     * the event or a callback hands this call to and then waits for (and, after the bound, up to two seconds more for
     * the controller), and a {@link MigrationMetrics} or {@link IdempotencyStore} method that calls this on a thread
     * not running the migration's event, while a migration's callers wait for that method to return.
     */
    public void stop() {
        var thread = Thread.currentThread();
        var fromTeller = Stream.concat(attempts.values().stream(), concluding.stream())
                               .anyMatch(attempt -> attempt.tellers.contains(thread));
        // Said before anything is waited for, so of two such calls at least one sees the other; and before the
        // coordinator says it is stopped, which isLeftToItsAttempt() relies on
        var entered = fromTeller && stoppingTellers.add(thread);
        try {
            end(fromTeller);
        } finally {
            if (entered) {
                stoppingTellers.remove(thread);
            }
        }
    }

    private void end(boolean fromTeller) {
        stopped = true;
        var passed = endAttempts(fromTeller);
        // Before the controller: the wait for a maintenance pass must not come out of the time that an event is given
        shutDownCleanup();
        // This call's waiting is done: the event or callback that made it has stop()'s bound from here to go on in
        var due = wallClock.nanoTime() + TimeUnit.MILLISECONDS.toNanos(stopWaitMs);
        passed.forEach(attempt -> giveUpAt.put(attempt, due));
        // Last. No wait where it could not end. A callback on another thread may still be what an event is waiting for
        stopController(fromTeller || controller.isHeldUpByThisThread() ? 0 : controllerStopWaitNs);
    }

    // Luciferase-77tn: Shutdown cleanup scheduler
    private void shutDownCleanup() {
        cleanupScheduler.shutdown();
        if (Thread.currentThread() == cleanupThread) {
            return;  // the scheduler ends when this task does
        }
        try {
            if (!cleanupScheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                cleanupScheduler.shutdownNow();
            }
        } catch (InterruptedException e) {
            cleanupScheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Stop the controller once it has nothing to evaluate. Prime-Mover's {@code stop()} does not wait for the event
     * being evaluated, which runs to its end, and drops the queued ones; a controller stopped here has neither. It is
     * stopped here if that comes within {@code waitNs}, else by another thread once it does, or once a migration that a
     * stop() passed over is overdue ({@code giveUpAt}).
     */
    private void stopController(long waitNs) {
        var deadline = wallClock.nanoTime() + waitNs;
        var interrupted = false;
        try {
            while (!controller.isIdle()) {
                if (wallClock.nanoTime() - deadline >= 0) {
                    stopControllerOnceIdle();
                    return;
                }
                LockSupport.parkNanos(100_000);
                interrupted |= Thread.interrupted(); // or the next park would not park
            }
            controller.stop();
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void stopControllerOnceIdle() {
        if (!stoppingLater.compareAndSet(false, true)) {
            return;  // a thread is already waiting to
        }
        log.debug("A migration event is still being evaluated: its controller is stopped when it returns");
        Thread.ofVirtual().name("CrossProcessMigration-Stop").start(() -> {
            while (!controller.isIdle()) {
                var now = wallClock.nanoTime();
                var overdue = giveUpAt.entrySet()
                                      .stream()
                                      .filter(e -> now - e.getValue() >= 0)
                                      .map(Map.Entry::getKey)
                                      .filter(a -> !a.answer.isDone() || !a.outcome.isDone())
                                      .toList();
                if (!overdue.isEmpty()) {
                    // What stop() was called from has not gone on to end these, and may never
                    try {
                        overdue.forEach(this::answerNow);
                    } finally {
                        controller.stop(); // which does not wait for the event
                    }
                    return;
                }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
            }
            controller.stop();
        });
    }

    /** Package-private seam: how long {@link #stop()} waits for the controller to have nothing to evaluate. */
    void setControllerStopWaitForTesting(long millis) {
        this.controllerStopWaitNs = TimeUnit.MILLISECONDS.toNanos(millis);
    }

    /** Package-private seam: whether the controller is still running, so that a test can see that stop() stopped it. */
    boolean isControllerRunningForTesting() {
        return controller.isRunning();
    }

    /** A controller that knows whether it has anything left to evaluate. */
    private static final class MigrationController extends RealTimeController {
        private final AtomicInteger unfinished = new AtomicInteger(); // posted, and not yet ended, failed or cancelled

        private MigrationController() {
            super("CrossProcessMigration");
            // Only the count: a listener takes no lock and calls no event method
            addEventListener(new EventListener() {
                @Override
                public void posted(Event event, long time) {
                    unfinished.incrementAndGet();
                }

                @Override
                public void ended(Event event, long time) {
                    unfinished.decrementAndGet();
                }

                @Override
                public void failed(Event event, Throwable failure, long time) {
                    unfinished.decrementAndGet();
                }

                @Override
                public void cancelled(Event event, long time) {
                    unfinished.decrementAndGet();
                }
            });
        }

        /**
         * Whether the controller cannot get on while the calling thread waits for it: the thread is running one of its
         * events, or a listener callback made where one runs, or is posting one, which listeners hear of under the
         * queue's lock. {@code tick.ControllerThreads} is not needed, the controller knowing its own events, and it
         * would take a thread of another controller's events that has this one bound for one of this one's.
         */
        private boolean isHeldUpByThisThread() {
            return isCalledFromEvent() || queueLock instanceof ReentrantLock lock && lock.isHeldByCurrentThread();
        }

        /**
         * Whether nothing is queued or being evaluated. Each event is counted when it is posted and once more when it
         * is over, and a blocking call is an event of its own, so a blocked event is still counted. When an event has
         * ended or failed its own code is over, finally blocks included, and what it posts has been counted. The events
         * that stop() drops are not reported, so a stopped controller reads idle whatever the count; this one is not
         * started again.
         */
        private boolean isIdle() {
            return !isRunning() || unfinished.get() == 0;
        }
    }

    /**
     * Delegates to {@link #stop()} so callers can manage the controller thread and cleanup scheduler with
     * try-with-resources; cleanup then runs on exception paths too (Luciferase-rr07g).
     */
    @Override
    public void close() {
        stop();
    }

    /**
     * Complete the callers' futures, which completing the answer does, and say when they are. They are not all sure to
     * be done when {@code complete} returns: a thread that registers on the answer while it completes, or completes it
     * too, can take a caller's future to complete on its own thread. So {@code told} waits for the futures themselves.
     */
    private static void tell(Attempt attempt, MigrationResult result, Throwable exception) {
        var thread = Thread.currentThread();
        var entered = false;
        try {
            entered = attempt.tellers.add(thread);
        } finally {
            // Nested: the add allocates, and the callers are answered whether or not it could
            try {
                var first = exception == null ? attempt.answer.complete(result)
                                              : attempt.answer.completeExceptionally(exception);
                if (first) {
                    CompletableFuture.allOf(attempt.views.toArray(CompletableFuture[]::new))
                                     .whenComplete((done, failure) -> attempt.told.complete(null));
                }
            } finally {
                if (entered) {
                    attempt.tellers.remove(thread);
                }
            }
        }
    }

    /** A repeat of a running request: what it asked for, and the store's future for the request. */
    private record Repeat(UUID requestId, String entityId, CompletableFuture<MigrationResult> record) {
    }

    /** A migration that was accepted and has not ended. */
    private static final class Attempt {
        final UUID                               requestId;
        final String                             entityId;
        final long                               acceptedAt;  // -1 for an entry a test injected
        final AtomicInteger                      gate;
        final CompletableFuture<MigrationResult> outcome;     // how the migration really ended: the entity completes it
        final CompletableFuture<MigrationResult> record;      // the store's future for the request; no caller holds it
        // What the callers' futures are taken from: the recorded outcome, or an earlier "unknown" from a give-up
        final CompletableFuture<MigrationResult> answer;
        // Completed once the callers' futures have been completed from the answer. The answer itself wakes a waiter
        // first and completes the callers' futures after, so stop() waits for this instead
        final CompletableFuture<Void>            told = new CompletableFuture<>();
        // The futures handed to this coordinator's callers, repeats included
        final Queue<CompletableFuture<MigrationResult>> views = new ConcurrentLinkedQueue<>();
        // The threads that are running this migration's event or completing its callers' futures: a stop() that one of
        // them makes, from the event or from a callback, returns before those callers have all been told
        final java.util.Set<Thread>              tellers = ConcurrentHashMap.newKeySet();
        volatile CrossProcessMigrationEntity     entity;
        // Answers an attempt that is abandoned if its own result cannot be built: made with the attempt, because one
        // may be abandoned before its entity exists
        final MigrationResult                    unbuiltFailure;

        Attempt(UUID requestId, String entityId, long acceptedAt, AtomicInteger gate,
                CompletableFuture<MigrationResult> outcome, CompletableFuture<MigrationResult> record,
                CompletableFuture<MigrationResult> answer) {
            this.answer = answer;
            this.requestId = requestId;
            this.entityId = entityId;
            this.acceptedAt = acceptedAt;
            this.gate = gate;
            this.outcome = outcome;
            this.record = record;
            this.unbuiltFailure = MigrationResult.failure(entityId, "INTERNAL_ERROR");
        }
    }

    /** @return the attempts this call passed over */
    private Collection<Attempt> endAttempts(boolean fromTeller) {
        for (var attempt : attempts.values()) {
            if (!attempt.outcome.isDone()) {
                abandon(attempt, GiveUp.STOPPED);  // if it has not started
            }
        }
        // What is left is running, or has ended and is being recorded or told
        var unfinished = new HashSet<>(attempts.values());
        unfinished.addAll(concluding);
        var passed = fromTeller ? passOver(unfinished) : List.<Attempt>of();
        awaitTold(unfinished);
        unfinished.forEach(this::answerNow);
        repeats.forEach(this::endRepeat);
        return passed;
    }

    /**
     * Take out of {@code unfinished} what cannot be told while this call waits. If the event of an attempt, or a
     * callback of one of its futures, made the call, its callers are told when that goes on, not before. The same goes
     * for one whose own teller is in stop(), and two such calls must not wait for each other.
     *
     * @return what was taken out
     */
    private Collection<Attempt> passOver(Collection<Attempt> unfinished) {
        var passed = new ArrayList<Attempt>();
        for (var each = unfinished.iterator(); each.hasNext(); ) {
            var attempt = each.next();
            if (!Collections.disjoint(attempt.tellers, stoppingTellers)) {
                passedOver.add(attempt);
                passed.add(attempt);
                each.remove();
            }
        }
        return passed;
    }

    /** Wait, within stop()'s bound, until the callers of each of these attempts have been told. */
    private void awaitTold(Collection<Attempt> unfinished) {
        var allTold = new CountDownLatch(1);
        CompletableFuture.allOf(unfinished.stream().map(a -> a.told).toArray(CompletableFuture[]::new))
                         .whenComplete((done, failure) -> allTold.countDown());
        try {
            if (!allTold.await(stopWaitMs, TimeUnit.MILLISECONDS)) {
                log.error("Migrations still running {}ms after stop()", stopWaitMs);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Answer an attempt's callers if nothing has: with its outcome if it has ended, else as unknown. */
    private void answerNow(Attempt attempt) {
        if (attempt.answer.isDone()) {
            return;
        }
        if (attempt.outcome.isDone()) {
            // it ended and is still being recorded: the outcome is known
            attempt.outcome.whenComplete((result, exception) -> tell(attempt, result, exception));
        } else {
            giveUp(attempt, GiveUp.STOPPED);
        }
    }

    /**
     * Tell a pending repeat the outcome is unknown, the store keeping it for the repeat that will ask. A repeat of an
     * attempt that was passed over is left to that attempt, and gets what its other callers get. One whose outcome is
     * recorded, or whose request the store has just forgotten, gets that outcome.
     */
    private void endRepeat(CompletableFuture<MigrationResult> future, Repeat repeat) {
        var record = repeat.record();
        if (isLeftToItsAttempt(record)) {
            return;
        }
        if (!record.isDone() && dedup.holdForRepeat(repeat.requestId(), record)) {
            future.complete(unknown(repeat.entityId(), GiveUp.STOPPED));
        } else {
            relay(record, future);
        }
    }

    /**
     * Whether a stop() has passed over the attempt of this request, or is about to. A call made from a teller is in
     * stoppingTellers before it says the coordinator is stopped, so a repeat that finds it stopped finds that call here
     * before passOver() has listed the attempt. In that order: the call leaves stoppingTellers after it has listed it.
     */
    private boolean isLeftToItsAttempt(CompletableFuture<MigrationResult> record) {
        return Stream.concat(attempts.values().stream(), concluding.stream())
                     .anyMatch(a -> a.record == record && !Collections.disjoint(a.tellers, stoppingTellers))
               || passedOver.stream().anyMatch(a -> a.record == record);
    }

    /**
     * End an attempt that has not started: it never runs, its failure is recorded and its id is free.
     *
     * @return false if it had started or was already ended
     */
    private boolean abandon(Attempt attempt, GiveUp why) {
        if (!attempt.gate.compareAndSet(GATE_WAITING, GATE_ABANDONED)) {
            return false;
        }
        // The gate is claimed: nothing else can end this attempt, so it ends in a finally
        var result = attempt.unbuiltFailure;
        try {
            result = MigrationResult.failure(attempt.entityId, why.neverRan);
            // Counted before any future completes, so a waiter reads a count that includes its own failure
            countFailure(why.neverRan, attempt.entityId);
        } finally {
            attempt.outcome.complete(result);
            attempts.remove(attempt.requestId, attempt);  // an injected entry has no completion callback of ours
        }
        return true;
    }

    /**
     * Give up on an attempt. One that has not started is ended for good ({@link #abandon}). One that is running cannot
     * be stopped and may still move the entity: its callers are told the outcome is unknown, which is not a failure,
     * and the id stays claimed until it ends and its real outcome is recorded and counted, so a duplicate cannot start
     * a second move.
     */
    private void giveUp(Attempt attempt, GiveUp why) {
        if (!abandon(attempt, why) && attempt.gate.compareAndSet(GATE_RUNNING, GATE_GIVEN_UP)) {
            // Before anyone is told: a failure recorded from here on is kept for the repeat that asks. If the store
            // has already forgotten the request, it has ended and its callers get that outcome
            if (!dedup.holdForRepeat(attempt.requestId, attempt.record) && attempt.outcome.isDone()) {
                attempt.outcome.whenComplete((result, exception) -> tell(attempt, result, exception));
                return;
            }
            try {
                metrics.recordOutcomeUnknown();
            } catch (RuntimeException e) {
                log.error("Could not count the unknown outcome of entity {}", attempt.entityId, e);
            }
            tell(attempt, unknown(attempt.entityId, why), null);
        }
    }

    private static MigrationResult unknown(String entityId, GiveUp why) {
        return MigrationResult.failure(entityId, why.running);
    }

    private void countFailure(String reason, String entityId) {
        try {
            metrics.recordFailure(reason);
        } catch (RuntimeException e) {
            log.error("Could not count the {} failure of entity {}", reason, entityId, e);
        }
    }

    /**
     * Complete {@code to} as {@code from} completes, with the same exception object: a dependent of {@code to} sees
     * what the migration threw, not a {@code CompletionException} around it.
     */
    private static void relay(CompletableFuture<MigrationResult> from, CompletableFuture<MigrationResult> to) {
        from.whenComplete((result, exception) -> {
            if (exception != null) {
                to.completeExceptionally(exception);
            } else {
                to.complete(result);
            }
        });
    }

    /** A future of the caller's own that completes as {@code source} does. */
    private static CompletableFuture<MigrationResult> view(CompletableFuture<MigrationResult> source) {
        var view = new CompletableFuture<MigrationResult>();
        relay(source, view);
        return view;
    }

    /**
     * An attempt ended: record its real outcome, stop tracking it, and only then let its callers see it. So whoever
     * sees a future complete finds the request recorded and the attempt gone.
     */
    private void conclude(Attempt attempt, MigrationResult result, Throwable exception) {
        try {
            dedup.completeRequest(attempt.requestId, attempt.record, result);
        } catch (Throwable e) {
            // Caught here or lost: nothing observes a throw from a completion callback. The callers still get the
            // result; the store stamps an unrecorded success when it next sees it, so it expires
            log.error("Could not record the outcome of migration request {} for entity {} (result={}, error={})",
                      attempt.requestId, attempt.entityId, result, exception, e);
        } finally {
            // In a finally: the log call above can itself throw when memory or stack has run out
            var thread = Thread.currentThread();
            var entered = false;
            try {
                concluding.add(attempt);  // before it leaves the map, so that stop() finds it in one or the other
                entered = attempt.tellers.add(thread);  // the record's dependents are callers' futures too
            } finally {
                // Nested: the two adds above allocate, and the callers are answered whether or not they could
                var returned = false;
                try {
                    // The record is complete before the attempt leaves the map: a repeat reads the outcome there
                    if (exception != null) {
                        attempt.record.completeExceptionally(exception);
                    } else {
                        attempt.record.complete(result);
                    }
                    attempts.remove(attempt.requestId, attempt);
                    tell(attempt, result, exception);
                    returned = true;
                } finally {
                    if (entered) {
                        attempt.tellers.remove(thread);
                    }
                    // Kept until the callers are told, which tell() can return before, another thread having one of
                    // their futures in hand. Not kept if it threw: they may then never count as told
                    if (returned) {
                        attempt.told.whenComplete((done, failure) -> concluding.remove(attempt));
                    } else {
                        concluding.remove(attempt);
                    }
                }
            }
        }
    }

    /**
     * BUG-004 FIX: Get or create migration lock for an entity, handling WeakReference cleanup.
     * <p>
     * Uses WeakReference to allow GC to clean up locks when no thread holds a reference.
     * This prevents unbounded map growth (memory leak).
     * <p>
     * CRITICAL: Holds strong reference during compute() to prevent GC race where:
     * 1. compute() returns WeakReference
     * 2. GC runs before .get() is called
     * 3. .get() returns null → NullPointerException
     *
     * @param entityId Entity identifier
     * @return ReentrantLock for this entity (never null)
     */
    private ReentrantLock getLockForEntity(String entityId) {
        // Hold strong reference to prevent GC between compute() and return
        final ReentrantLock[] strongRef = new ReentrantLock[1];

        entityMigrationLocks.compute(entityId, (key, existingRef) -> {
            // Try to get existing lock from WeakReference
            var lock = existingRef != null ? existingRef.get() : null;
            if (lock == null) {
                // Lock was GC'd or doesn't exist - create new one
                lock = new ReentrantLock();
            }
            // Store in strong reference to prevent GC during this operation
            strongRef[0] = lock;
            return new WeakReference<>(lock);
        });

        return strongRef[0];
    }

    /**
     * Migrate an entity from source to destination bubble, as a new request.
     * <p>
     * Each call is a request of its own, with a fresh id: a caller that retries after a lost reply cannot be
     * told from a new request. A caller that retries passes the same id each time to
     * {@link #migrate(UUID, String, BubbleReference, BubbleReference)}.
     *
     * @param entityId Entity identifier
     * @param source   Source bubble reference
     * @param dest     Destination bubble reference
     * @return CompletableFuture with MigrationResult (completed asynchronously)
     * @throws IllegalArgumentException if validation fails (Byzantine protection)
     */
    public CompletableFuture<MigrationResult> migrate(String entityId, BubbleReference source, BubbleReference dest) {
        return migrate(UUID.randomUUID(), entityId, source, dest);
    }

    /**
     * Migrate an entity from source to destination bubble (event-driven), as the request named by
     * {@code migrationId} (Luciferase-x42ck).
     * <p>
     * The id is the caller's, stable across its retries. A repeat of an id gets the first request's
     * outcome: the same result when it is still running, and for the {@linkplain IdempotencyStore time to
     * live} (five minutes by default) after it succeeded the stored success, without running again. So a
     * retry after a lost reply moves nothing twice, and a delayed duplicate of A to B that arrives after
     * B to A has brought the entity back does not move it again. A request that failed is forgotten, and
     * its id may be used again. A to B, B to A, A to B are three requests with three ids.
     * <p>
     * Every call returns a future of its own. Cancelling or completing it ({@code cancel}, {@code complete},
     * {@code completeExceptionally}, {@code orTimeout}) ends that caller's wait and nothing else: the migration
     * runs on, the id stays claimed until it ends, and its real outcome is recorded, so a duplicate cannot start
     * a second move.
     * <p>
     * The coordinator gives up on a migration that is not finished five minutes after it was accepted, and on one still
     * unfinished at {@link #stop()}; a migration whose own event called {@code stop()} is left to that event, and given
     * up for that call only if it has not answered its callers one bound after the call had done its other waiting.
     * Giving up is reported as a failure only if the migration had not started: it never runs, its reason is
     * {@code ORPHANED_CLEANUP} or {@code COORDINATOR_STOPPED}, and its id is free. If it was running it may still move
     * the entity, and the result says the outcome is unknown ({@link MigrationResult#outcomeUnknown()}, reason
     * {@link MigrationResult#OUTCOME_UNKNOWN_ORPHANED} or {@link MigrationResult#OUTCOME_UNKNOWN_STOPPED}). Repeat the
     * request id to learn the outcome: until the migration ends a repeat gets the unknown outcome again, and afterwards
     * the recorded one. A success is kept for the time to live; a failure is kept (no longer than that) until one
     * repeat has read it, and the repeat after that starts a new attempt.
     * <p>
     * A stopped coordinator runs nothing. A repeat of an id that the store remembers gets the recorded outcome, or the
     * unknown outcome while the request is still running; any other request fails {@code COORDINATOR_STOPPED} and
     * nothing is recorded.
     * <p>
     * This method returns without waiting for the migration, which runs as one event on the coordinator's own
     * controller, so migrations run one at a time. Their order is not guaranteed. Per-entity locking prevents
     * concurrent migrations of the same entity (C1). An event that finds the entity's lock held, as it is while
     * {@link #tryHold} has it, blocks that controller's event thread for up to
     * {@link MigrationConfig#maxLockRetries()} x {@link MigrationConfig#lockRetryIntervalNs()} (50 ms by default), and
     * every migration queued behind it waits too; if the lock is still held, the migration fails
     * {@code ALREADY_MIGRATING}. The calling thread's controller binding is left as it was.
     *
     * @param migrationId Request id, stable across the caller's retries of this migration
     * @param entityId    Entity identifier
     * @param source      Source bubble reference
     * @param dest        Destination bubble reference
     * @return CompletableFuture with MigrationResult (completed asynchronously)
     * @throws IllegalArgumentException if validation fails (Byzantine protection)
     */
    public CompletableFuture<MigrationResult> migrate(UUID migrationId, String entityId, BubbleReference source,
                                                      BubbleReference dest) {
        Objects.requireNonNull(migrationId, "migrationId must not be null");
        // Byzantine input validation (Luciferase-brtp)
        Objects.requireNonNull(entityId, "entityId must not be null");
        Objects.requireNonNull(source, "source must not be null");
        Objects.requireNonNull(dest, "dest must not be null");

        if (entityId.isEmpty()) {
            throw new IllegalArgumentException("entityId must not be empty");
        }

        if (entityId.length() > 36) {
            throw new IllegalArgumentException("entityId length must not exceed 36 characters (UUID standard)");
        }

        if (source.equals(dest)) {
            throw new IllegalArgumentException(
                String.format("source and dest must be different (self-migration not allowed): %s", source));
        }

        if (stopped) {
            return afterStop(migrationId, entityId, source.getBubbleId(), dest.getBubbleId());
        }

        // Luciferase-x42ck: a repeat of a request id gets the first request's outcome
        var acceptedAt = dedup.now();  // one read of the clock for the claim and the acceptance
        var claim = dedup.claim(migrationId, entityId, source.getBubbleId(), dest.getBubbleId(), acceptedAt);
        if (!claim.owner()) {
            log.debug("Migration request {} for entity {} repeated; returning the first request's result", migrationId,
                      entityId);
            return repeat(migrationId, entityId, claim);
        }
        var attempt = new Attempt(migrationId, entityId, acceptedAt, new AtomicInteger(GATE_WAITING),
                                  new CompletableFuture<>(), claim.future(), claim.answer());
        attempts.put(migrationId, attempt);
        attempt.outcome.whenComplete((result, exception) -> conclude(attempt, result, exception));

        // Made before the start, so that told waits for it however soon the migration ends
        var future = new CompletableFuture<MigrationResult>();

        // From here to the start nothing may throw and leave the request id claimed
        try {
            attempt.views.add(future);
            relay(attempt.answer, future);

            // C1: Get or create migration lock for this entity (BUG-004 FIX: uses WeakReference)
            var lock = getLockForEntity(entityId);

            // Create entity instance for this migration
            var entity = new CrossProcessMigrationEntity(
                entityId,
                source,
                dest,
                attempt.outcome,
                lock,
                clock::currentTimeMillis,
                metrics::incrementConcurrent,
                metrics::decrementConcurrent,
                this::checkAndStoreMigrationWrapper,
                () -> metrics.recordDuplicateRejection(),
                metrics::recordFailure,
                metrics::recordSuccess,
                metrics::recordAlreadyMigrating,
                metrics::recordRollbackFailure,
                metrics::recordAbort,
                dedup,
                orphanedEntityIds::add,  // Phase 2C: Pass orphaned entity tracking callback
                config,  // Luciferase-65qu: Pass timeout configuration
                this::walRecordPrepare,  // Luciferase-0frcy.30: WAL crash-recovery hooks
                this::walRecordCommit,
                this::walRecordAbort,
                this::walRecordOrphaned,
                pending -> pendingWal.put(pending.transactionId(), pending),
                this::walClearFor
            );
            entity.gate = attempt.gate;
            entity.tellers = attempt.tellers;
            attempt.entity = entity;

            if (stopped) {
                abandon(attempt, GiveUp.STOPPED);  // stop() ran while this request was being accepted
            } else {
                // The start posts to the controller bound to this thread: the coordinator's, for the post only
                var previous = Kairos.queryController();
                Kairos.setController(controller);
                try {
                    entityStarter.accept(entity);
                } finally {
                    Kairos.setController(previous);
                }
            }

        } catch (RuntimeException | Error e) {
            // If nothing has started, free the claim and the tracking entry and report through the future: a start
            // that was half made must not run, and nothing else completes the future. If the migration is already
            // running it may still move the entity, and it ends the attempt itself
            log.error("Starting the migration of entity {} threw: {}", entityId, e.getMessage(), e);
            if (attempt.gate.compareAndSet(GATE_WAITING, GATE_ABANDONED)) {
                // The gate is claimed: nothing else can end this attempt, so it ends in a finally
                try {
                    countFailure("START_FAILED", entityId);
                } finally {
                    attempt.outcome.completeExceptionally(e);
                }
            }
            if (e instanceof Error error) {
                throw error;
            }
        }

        // Completed once the migration has ended and its outcome is recorded, or earlier as unknown by a give-up
        return future;
    }

    /** The future for a repeat of a request this coordinator did not just claim. */
    private CompletableFuture<MigrationResult> repeat(UUID migrationId, String entityId, IdempotencyStore.Claim claim) {
        if (claim.future().isDone()) {
            return view(claim.future());
        }
        var future = new CompletableFuture<MigrationResult>();
        var running = attempts.get(migrationId);
        if (running != null && running.answer == claim.answer()) {
            running.views.add(future);  // before it registers on the answer, so that told waits for it
        }
        relay(claim.answer(), future);
        if (future.isDone()) {
            return future;
        }
        var repeat = new Repeat(migrationId, entityId, claim.future());
        repeats.put(future, repeat);
        future.whenComplete((result, exception) -> repeats.remove(future));
        if (stopped) {
            endRepeat(future, repeat);  // stop() may already have passed the repeats
        }
        return future;
    }

    /** A request made after stop(): nothing runs or is recorded, and what the store remembers is reported. */
    private CompletableFuture<MigrationResult> afterStop(UUID migrationId, String entityId, UUID sourceId,
                                                         UUID destId) {
        var known = dedup.remembered(migrationId, entityId, sourceId, destId);
        if (known == null) {
            return CompletableFuture.completedFuture(MigrationResult.failure(entityId, GiveUp.STOPPED.neverRan));
        }
        if (known.future().isDone() || !dedup.holdForRepeat(migrationId, known.future())) {
            return view(known.future());
        }
        return CompletableFuture.completedFuture(unknown(entityId, GiveUp.STOPPED));
    }

    /** Package-private seam: how long {@link #stop()} waits for running migrations. */
    void setStopWaitForTesting(long millis) {
        this.stopWaitMs = millis;
    }

    /**
     * Wrapper for checkAndStoreMigration that throws exception for duplicate detection.
     */
    private void checkAndStoreMigrationWrapper(IdempotencyToken token) {
        if (!dedup.checkAndStoreMigration(token)) {
            throw new IllegalStateException("Duplicate migration");
        }
    }

    /**
     * Luciferase-0frcy.30: durably record the PREPARE phase to the WAL before the entity is
     * removed from the source. If the process crashes after this point but before COMMIT, the
     * WAL record drives crash recovery. No-op when no WAL is wired. IOExceptions are propagated
     * to the caller so a PREPARE that cannot be made durable aborts the migration rather than
     * removing the entity with no recovery record.
     */
    private void walRecordPrepare(TransactionState state) {
        if (walPersistence == null) {
            return;
        }
        try {
            walPersistence.recordPrepare(state);
        } catch (IOException e) {
            throw new UncheckedIOException("WAL recordPrepare failed for txn " + state.transactionId(), e);
        }
    }

    /**
     * Luciferase-0frcy.30: record COMMIT to the WAL after the entity has been added to the
     * destination. A COMMIT record prevents recovery from rolling the transaction back. A failed write is
     * thrown to the entity, which retries it once and counts it as unresolved (Luciferase-jv5rh).
     */
    private void walRecordCommit(UUID transactionId) {
        if (walPersistence == null) {
            return;
        }
        try {
            walPersistence.recordCommit(transactionId);
        } catch (IOException e) {
            throw new UncheckedIOException("WAL recordCommit failed for txn " + transactionId, e);
        }
    }

    /**
     * Luciferase-0frcy.30: record ABORT to the WAL once the entity is back at the source, so recovery treats
     * the transaction as resolved. A failed write is thrown to the entity, which counts it as unresolved.
     */
    private void walRecordAbort(UUID transactionId) {
        if (walPersistence == null) {
            return;
        }
        try {
            walPersistence.recordAbort(transactionId);
        } catch (IOException e) {
            throw new UncheckedIOException("WAL recordAbort failed for txn " + transactionId, e);
        }
    }

    /**
     * Luciferase-jv5rh: record ORPHANED to the WAL when the rollback failed or the outcome of the removal or
     * the add is unknown, so the transaction is resolved as needing an operator instead of left dangling.
     */
    private void walRecordOrphaned(UUID transactionId, String reason) {
        if (walPersistence == null) {
            return;
        }
        try {
            walPersistence.recordOrphaned(transactionId, reason);
        } catch (IOException e) {
            throw new UncheckedIOException("WAL recordOrphaned failed for txn " + transactionId, e);
        }
    }

    /**
     * Luciferase-jv5rh: ids of entities with a WAL resolution record (COMMIT, ABORT or ORPHANED) that the WAL
     * refused and that is still waiting to be written. Their PREPARE is open in the WAL. The record is retried
     * before the entity may migrate again (a migration of such an entity fails WAL_UNRESOLVED while the WAL
     * still refuses), on every maintenance pass, and before {@link MigrationRecovery} reads the WAL; an entity
     * leaves the set when its record is written. A non-empty set means the WAL needs attention now.
     *
     * @return a copy of the entity ids
     */
    public Set<String> getUnresolvedWalEntities() {
        var ids = new java.util.HashSet<String>();
        pendingWal.values().forEach(p -> ids.add(p.entityId()));
        return Set.copyOf(ids);
    }

    /** The resolution records the WAL refused and that are still waiting (a copy). */
    public java.util.List<PendingWal> getPendingWalRecords() {
        return java.util.List.copyOf(pendingWal.values());
    }

    /**
     * Retry every WAL record that was refused.
     *
     * @return true when none is left
     */
    @Override
    public boolean retryUnresolvedWal() {
        for (var pending : pendingWal.values()) {
            writePending(pending);
        }
        return pendingWal.isEmpty();
    }

    /** Retry the refused records of one entity; true when it has none left. */
    private boolean walClearFor(String entityId) {
        for (var pending : pendingWal.values()) {
            if (pending.entityId().equals(entityId)) {
                writePending(pending);
            }
        }
        return pendingWal.values().stream().noneMatch(p -> p.entityId().equals(entityId));
    }

    private void writePending(PendingWal pending) {
        try {
            switch (pending.phase()) {
                case COMMIT -> walRecordCommit(pending.transactionId());
                case ABORT -> walRecordAbort(pending.transactionId());
                default -> walRecordOrphaned(pending.transactionId(), pending.reason());
            }
            pendingWal.remove(pending.transactionId());
        } catch (RuntimeException e) {
            log.warn("WAL {} record for entity {} (txn={}) is still refused: {}", pending.phase(), pending.entityId(),
                     pending.transactionId(), e.getMessage());
        }
    }

    /**
     * Whether the store holds the entity: TRUE, FALSE, or null when it cannot say. A static helper of the outer
     * class because the PrimeMover transform of the nested entity cannot resolve {@code EntityStoreOperations$Holding}.
     *
     * @throws RuntimeException if the store cannot be reached
     */
    private static Boolean heldIn(BubbleReference store, String entityId) {
        var holding = ((EntityStoreOperations) store).holding(entityId);
        if (holding == EntityStoreOperations.Holding.HELD) {
            return Boolean.TRUE;
        }
        if (holding == EntityStoreOperations.Holding.NOT_HELD) {
            return Boolean.FALSE;
        }
        return null;
    }

    /**
     * Run a store operation under the mutation locks of the source and destination bubbles, for the bubbles that are
     * in this process, in ascending bubble-id order ({@link MutationLocks}). A static helper of the outer class for
     * the same reason as {@link #heldIn}: the entity holds no reference to the lock types.
     */
    private static <T> T underStoreLocks(BubbleReference a, BubbleReference b, java.util.function.Supplier<T> op) {
        var bubbles = new ArrayList<EnhancedBubble>(2);
        for (var ref : new BubbleReference[] { a, b }) {
            if (ref instanceof EntityStoreOperations store) {
                var scope = store.mutationScope();
                if (scope != null) {
                    bubbles.add(scope);
                }
            }
        }
        try (var ignored = MutationLocks.lock(bubbles)) {
            return op.get();
        }
    }

    /** {@link MigrationRecovery} wrote this transaction's resolution: stop counting it unresolved. */
    @Override
    public void markWalResolved(UUID transactionId) {
        pendingWal.remove(transactionId);
    }

    /**
     * Hold the entity against new migrations: takes the per-entity migration lock, which a migration holds from
     * its lock acquisition until its WAL resolution record is written. {@link MigrationRecovery} decides under it.
     *
     * @return a handle to close, or {@code null} when a migration of the entity is queued or running
     */
    @Override
    public AutoCloseable tryHold(String entityId) {
        if (isTracked(entityId)) {
            return null;
        }
        var lock = getLockForEntity(entityId);
        if (!lock.tryLock()) {
            return null;
        }
        if (isTracked(entityId)) {
            lock.unlock();
            return null;
        }
        return lock::unlock;
    }

    private boolean isTracked(String entityId) {
        return attempts.values().stream().anyMatch(a -> a.entityId.equals(entityId));
    }

    /**
     * Whether the entity's migration lock is held by any thread. For tests: a probe from the migration's own thread
     * cannot see a leaked lock through {@link #tryHold}, because the lock is reentrant.
     */
    boolean isEntityLocked(String entityId) {
        return getLockForEntity(entityId).isLocked();
    }

    /**
     * Get active transaction count (for monitoring).
     *
     * @return Number of active transactions
     */
    public int getActiveTransactionCount() {
        return activeTransactions.size();
    }

    /**
     * Get metrics.
     *
     * @return MigrationMetrics
     */
    public MigrationMetrics getMetrics() {
        return metrics;
    }

    /**
     * Phase 2C: Get orphaned entity IDs (entities that failed rollback).
     * <p>
     * Returns a defensive copy of the orphaned entity set.
     * <p>
     * Orphaned entities are those where:
     * - Migration failed during COMMIT phase
     * - Rollback (restore to source) also failed
     * - Entity may be lost and requires manual intervention
     * <p>
     * Use this API for admin tooling and runbook procedures.
     *
     * @return Immutable set of orphaned entity IDs
     */
    public Set<String> getOrphanedEntities() {
        return Set.copyOf(orphanedEntityIds);
    }

    /**
     * Luciferase-77tn: Get active entity count (for monitoring).
     * <p>
     * Returns the number of migrations accepted and not yet ended.
     * This includes entities in all states: ACQUIRING_LOCK, PREPARE, COMMIT, ABORT.
     * <p>
     * Use this for:
     * - Memory leak detection (should be 0 after all migrations complete)
     * - Operational health monitoring (detect stuck migrations)
     * - Capacity planning (track concurrent migration load)
     *
     * @return Number of active migration entities
     */
    public int getActiveEntityCount() {
        return attempts.size();
    }

    /**
     * Luciferase-77tn: Periodic cleanup of orphaned entities (>5min timeout).
     * <p>
     * This is a safety net for entities that never complete due to:
     * - CompletableFuture never resolved (programming error)
     * - PrimeMover controller shutdown without cleanup
     * - Unhandled exceptions in state machine
     * <p>
     * Runs every 60 seconds. Gives up on migrations accepted more than 5 minutes ago ({@link #giveUp}): one still
     * queued or waiting for the entity lock never runs and fails; one that is running is reported as an unknown
     * outcome and stays tracked until it ends.
     * <p>
     * Normal operations should NOT trigger this cleanup - it indicates
     * a bug if entities are being cleaned up here.
     */
    private void cleanupOrphanedEntities() {
        try {
            var timeout = 5 * 60 * 1000; // 5 minutes

            for (var attempt : attempts.values()) {
                // Aged from acceptance: a queued migration has no phase yet. An entry injected by a test carries no
                // acceptance time and is aged from its phase. Each age is read from the clock that stamped its start
                var age = attempt.acceptedAt >= 0 ? dedup.now() - attempt.acceptedAt
                                                  : clock.currentTimeMillis() - attempt.entity.phaseStartTime;
                if (age > timeout && !attempt.outcome.isDone() && !attempt.answer.isDone()) {
                    log.warn("Cleaning up orphaned entity {} (age={}ms > timeout={}ms) - indicates bug",
                             attempt.entityId, age, timeout);
                    giveUp(attempt, GiveUp.ORPHANED);
                }
            }
        } catch (Exception e) {
            log.error("Error during orphaned entity cleanup", e);
        }
    }

    /**
     * The 60 second maintenance pass: forget finished migration requests (Luciferase-x42ck), retry the WAL records
     * the WAL refused (Luciferase-jv5rh), and clean up orphaned entities (Luciferase-77tn). Each step is isolated.
     */
    private void periodicMaintenance() {
        try {
            dedup.cleanup();
        } catch (RuntimeException e) {
            log.error("Idempotency cleanup failed", e);
        }
        try {
            retryUnresolvedWal();
        } catch (RuntimeException e) {
            log.error("Retry of unresolved WAL records failed", e);
        }
        recoveryPass();
        cleanupOrphanedEntities();
    }

    /**
     * Put WAL recovery on the maintenance pass (Luciferase-jv5rh). Each pass then settles up to {@code maxPerPass}
     * open transactions and retries up to {@code maxPerPass} orphaned ones, against the stores {@code stores} names,
     * and sets {@link MigrationMetrics#getRecoveryEscalated()} to the number of distinct transactions it could not
     * settle (a migration that was running at the pass is counted in {@link MigrationMetrics#getRecoveryInFlight()}
     * instead). A pass that cannot read the WAL sets {@link MigrationMetrics#isRecoveryPassFailed()}. Without this
     * call nothing runs recovery on a schedule. Needs a WAL. Each pass reads the whole WAL once, and the WAL has no
     * compaction: {@code maxPerPass} bounds the transactions processed, not the I/O.
     *
     * @param stores     every bubble store in this process, by bubble id
     * @param maxPerPass the most transactions of each kind to look at per pass
     */
    public void enableRecovery(java.util.function.Supplier<Map<UUID, EntityStoreOperations>> stores, int maxPerPass) {
        if (walPersistence == null) {
            throw new IllegalStateException("recovery needs a WAL");
        }
        if (maxPerPass <= 0) {
            throw new IllegalArgumentException("maxPerPass must be positive, got " + maxPerPass);
        }
        this.recoveryBatch = maxPerPass;
        this.recovery = new MigrationRecovery(walPersistence, stores, this);
    }

    private void recoveryPass() {
        var pass = recovery;
        if (pass == null) {
            return;
        }
        var escalated = new HashSet<UUID>();
        var inFlight = new HashSet<UUID>();
        try {
            for (var r : pass.pass(recoveryBatch)) {
                switch (r.outcome()) {
                    case ESCALATED -> escalated.add(r.transactionId());
                    case IN_FLIGHT -> inFlight.add(r.transactionId());
                    default -> { }
                }
            }
        } catch (IOException | RuntimeException e) {
            // The pass did not complete (the WAL cannot be read): the escalated figure is the last completed pass's,
            // so say that the pass failed
            log.error("Migration recovery pass failed; the WAL transactions were not looked at", e);
            metrics.setRecoveryPassFailed(true);
            return;
        }
        // A transaction counts once however many halves of the pass met it, and a migration that was running does
        // not count as needing attention. Every transaction the pass looked at and could not settle counts, so the
        // figure is a lower bound when there are more than maxPerPass of a kind; the rest are looked at on the
        // following passes
        metrics.setRecoveryPassFailed(false);
        metrics.setRecoveryEscalated(escalated.size());
        metrics.setRecoveryInFlight(inFlight.size());
        if (!escalated.isEmpty()) {
            log.warn("Migration recovery: {} transaction(s) need attention (open in the WAL or recorded ORPHANED); "
                     + "see the 'left open' and 'needs an operator' lines above", escalated.size());
        }
    }

    /** Package-private seam: replace the call that starts a migration entity, to make the start throw in a test. */
    void setEntityStarterForTesting(java.util.function.Consumer<CrossProcessMigrationEntity> starter) {
        this.entityStarter = starter;
    }

    /** Package-private entry point so tests can run the maintenance pass without waiting for the scheduler. */
    void triggerMaintenanceForTesting() {
        periodicMaintenance();
    }

    /**
     * Luciferase-7wzml.41: Package-private entry point so unit tests can trigger orphan cleanup
     * without waiting 60 seconds for the scheduled task to fire.
     */
    void triggerOrphanCleanupForTesting() {
        cleanupOrphanedEntities();
    }

    /**
     * Luciferase-7wzml.41: Package-private accessor for tests that need to inspect or
     * manipulate active-entity state (e.g. force-age an entity to simulate an orphan).
     */
    CrossProcessMigrationEntity getActiveEntityForTesting(String entityId) {
        return attempts.values()
                       .stream()
                       .filter(a -> a.entityId.equals(entityId) && a.entity != null)
                       .map(a -> a.entity)
                       .findFirst()
                       .orElse(null);
    }

    /**
     * Luciferase-7wzml.41: Package-private injection point so tests can insert a pre-built
     * entity with a back-dated {@code phaseStartTime} to simulate an orphan without waiting
     * 5 minutes of real time.
     */
    void injectActiveEntityForTesting(String entityId, CrossProcessMigrationEntity entity) {
        var attempt = new Attempt(UUID.randomUUID(), entityId, -1L, entity.gate, entity.resultFuture,
                                  new CompletableFuture<>(), new CompletableFuture<>());
        attempt.entity = entity;
        attempts.put(attempt.requestId, attempt);
    }

    /**
     * Phase 2C: Recovery state for admin tooling and observability.
     * <p>
     * Provides snapshot of migration recovery state including:
     * - Orphaned entities (rollback failures requiring manual intervention)
     * - Active transactions (in-flight migrations)
     * - Rollback failure count (cumulative)
     * - Concurrent migrations (current gauge)
     * <p>
     * Use this for:
     * - Admin dashboards
     * - Runbook procedures
     * - Alerting and monitoring
     * - Operational health checks
     *
     * @param orphanedEntities   Set of entity IDs that failed rollback
     * @param activeTransactions Count of in-flight migrations
     * @param rollbackFailures   Cumulative count of rollback failures
     * @param concurrentMigrations Current concurrent migration gauge
     */
    public record RecoveryState(
        Set<String> orphanedEntities,
        int activeTransactions,
        long rollbackFailures,
        int concurrentMigrations
    ) {}

    /**
     * Phase 2C: Get current recovery state for admin tooling.
     * <p>
     * Returns comprehensive recovery state including:
     * - Orphaned entities
     * - Active transactions
     * - Rollback failure count
     * - Concurrent migrations
     * <p>
     * Thread-safe. Returns snapshot of current state.
     * <p>
     * <b>Note</b>: The snapshot is not atomic. If migrations complete
     * during this method call, the returned values may be slightly
     * inconsistent across fields. This is acceptable for admin
     * monitoring where exact consistency is not required.
     *
     * @return RecoveryState snapshot
     */
    public RecoveryState getRecoveryState() {
        return new RecoveryState(
            Set.copyOf(orphanedEntityIds),
            activeTransactions.size(),
            metrics.getRollbackFailures(),
            metrics.getConcurrentMigrations()
        );
    }

    /**
     * Phase 4.2.2: Prime-Mover @Entity for event-driven migration execution.
     * <p>
     * Each migration creates a new entity instance that manages the 2PC state machine:
     * ACQUIRING_LOCK → PREPARE → COMMIT → SUCCESS
     *                           ↓ (on failure)
     *                         ABORT → ROLLBACK_COMPLETE
     * <p>
     * The wait for the entity lock blocks the controller's event thread, as the phases do: it is bounded by
     * {@link MigrationConfig#maxLockRetries()} times {@link MigrationConfig#lockRetryIntervalNs()}.
     * Completes the provided CompletableFuture when migration finishes (success or failure).
     *
     * @author hal.hildebrand
     */
    @Entity
    public static class CrossProcessMigrationEntity {

        private enum State {
            ACQUIRING_LOCK, PREPARE, COMMIT, ABORT
        }

        // Migration parameters
        private final String                              entityId;
        private final BubbleReference                     source;
        private final BubbleReference                     dest;
        private final CompletableFuture<MigrationResult>  resultFuture;
        private final ReentrantLock                       migrationLock;

        // State tracking
        private       State                               currentState;
        // Package-private for cleanup access (Luciferase-77tn).
        // Luciferase-7wzml.41: volatile so cleanupOrphanedEntities() reads a consistent value
        // across threads without acquiring a lock (written by state-machine thread, read by
        // cleanup scheduler thread).
        volatile      long                                phaseStartTime;
        // Shared with the coordinator's entry for this migration, which closes it to stop the migration running.
        // Set before the start; fields are used directly because a call on an entity is an event
        AtomicInteger                                     gate = new AtomicInteger(GATE_WAITING);
        // Shared with the coordinator's entry too: holds the thread of the migration's event while it runs
        java.util.Set<Thread>                             tellers = ConcurrentHashMap.newKeySet();
        // What the caller is answered with if the result cannot be built as the migration ends, or a refusal cannot be
        // made: built with the entity, before the lock is taken, so that completing with one of them then allocates no
        // result. Package-private for the tests
        final MigrationResult                             unbuiltSuccess;
        final MigrationResult                             unbuiltFailure;
        // Package-private seam: runs as the result of the migration is about to be built; set before the start
        Runnable                                          beforeResult = () -> {
        };
        // Luciferase-0frcy.31/.32: transaction start time, captured ONCE when the lock is
        // acquired and never overwritten. Used for the total-2PC timeout guard in abort() and
        // for the end-to-end totalLatency metric in commit(), both of which previously measured
        // only a single phase because they reused phaseStartTime.
        private       long                                txnStartTime;
        private       EntitySnapshot                      snapshot;
        private       IdempotencyToken                    token;
        private       UUID                                txnId;
        private       String                              abortReason; // Track why we're aborting
        // prepare() checks that source and dest are EntityStoreOperations before anything else. The entity holds
        // no field or parameter of that type: the PrimeMover transform cannot resolve it there, only in a local.
        // Luciferase-jv5rh: where the migration is, so a failure path can say what happened to the entity
        private       boolean                             prepareLogged;   // the WAL holds this transaction's PREPARE
        private       boolean                             removeAttempted; // removeEntity was called: the entity may have left
        private       boolean                             removedFromSource;
        private       boolean                             destAcked;       // the destination holds the entity: the commit point
        private       boolean                             completed;       // the lock is released and the future completed
        private       boolean                             failureRecorded;
        private       boolean                             concurrentCounted; // incrementConcurrent ran
        private       boolean                             addOutcomeUnknown; // the add threw and the destination could not say
        private       boolean                             restoredToSource;  // the entity was re-added to the source
        private       boolean                             homeResolved;      // the ABORT record was written or queued
        private       boolean                             commitWritten;     // the WAL COMMIT record was written
        private       boolean                             successRecorded;   // the success metric ran to the end
        private       UUID                                destBubbleId;      // read before any phase can fail

        // Dependencies (via suppliers/callbacks)
        private final LongSupplier                        clockSupplier;
        private final Runnable                            incrementConcurrent;
        private final Runnable                            decrementConcurrent;
        private final java.util.function.Consumer<com.hellblazer.luciferase.simulation.distributed.migration.IdempotencyToken> checkAndStoreMigration;
        private final Runnable                            recordDuplicateRejection;
        private final java.util.function.Consumer<String> recordFailure;
        private final java.util.function.Consumer<Long>   recordSuccess;
        private final Runnable                            recordAlreadyMigrating;
        private final Runnable                            recordRollbackFailure;
        private final java.util.function.Consumer<String> recordAbort;
        private final IdempotencyStore                    dedup;
        private final java.util.function.Consumer<String> recordOrphanedEntity; // Phase 2C: Orphan tracking callback
        private final MigrationConfig                     config;  // Luciferase-65qu: Timeout configuration
        // Luciferase-0frcy.30: WAL crash-recovery hooks (no-op when no WAL is wired)
        private final java.util.function.Consumer<TransactionState> walRecordPrepare;
        private final java.util.function.Consumer<UUID>             walRecordCommit;
        private final java.util.function.Consumer<UUID>             walRecordAbort;
        // Luciferase-jv5rh: the ORPHANED tombstone, and the count of WAL records that could not be written
        private final java.util.function.BiConsumer<UUID, String>   walRecordOrphaned;
        private final java.util.function.Consumer<PendingWal>       recordUnresolvedWal;
        // Retries the entity's refused WAL records before a new migration; false while the WAL still refuses
        private final java.util.function.Predicate<String>          walClearFor;

        public CrossProcessMigrationEntity(
            String entityId,
            BubbleReference source,
            BubbleReference dest,
            CompletableFuture<MigrationResult> resultFuture,
            ReentrantLock migrationLock,
            LongSupplier clockSupplier,
            Runnable incrementConcurrent,
            Runnable decrementConcurrent,
            java.util.function.Consumer<com.hellblazer.luciferase.simulation.distributed.migration.IdempotencyToken> checkAndStoreMigration,
            Runnable recordDuplicateRejection,
            java.util.function.Consumer<String> recordFailure,
            java.util.function.Consumer<Long> recordSuccess,
            Runnable recordAlreadyMigrating,
            Runnable recordRollbackFailure,
            java.util.function.Consumer<String> recordAbort,
            IdempotencyStore dedup,
            java.util.function.Consumer<String> recordOrphanedEntity,  // Phase 2C: Orphan tracking
            MigrationConfig config,  // Luciferase-65qu: Timeout configuration
            java.util.function.Consumer<TransactionState> walRecordPrepare,  // Luciferase-0frcy.30
            java.util.function.Consumer<UUID> walRecordCommit,
            java.util.function.Consumer<UUID> walRecordAbort,
            java.util.function.BiConsumer<UUID, String> walRecordOrphaned,  // Luciferase-jv5rh
            java.util.function.Consumer<PendingWal> recordUnresolvedWal,
            java.util.function.Predicate<String> walClearFor
        ) {
            this.entityId = entityId;
            this.source = source;
            this.dest = dest;
            this.resultFuture = resultFuture;
            this.migrationLock = migrationLock;
            this.clockSupplier = clockSupplier;
            this.incrementConcurrent = incrementConcurrent;
            this.decrementConcurrent = decrementConcurrent;
            this.checkAndStoreMigration = checkAndStoreMigration;
            this.recordDuplicateRejection = recordDuplicateRejection;
            this.recordFailure = recordFailure;
            this.recordSuccess = recordSuccess;
            this.recordAlreadyMigrating = recordAlreadyMigrating;
            this.recordRollbackFailure = recordRollbackFailure;
            this.recordAbort = recordAbort;
            this.dedup = dedup;
            this.recordOrphanedEntity = recordOrphanedEntity;  // Phase 2C
            this.config = config;  // Luciferase-65qu
            this.walRecordPrepare = walRecordPrepare;  // Luciferase-0frcy.30
            this.walRecordCommit = walRecordCommit;
            this.walRecordAbort = walRecordAbort;
            this.walRecordOrphaned = walRecordOrphaned;
            this.recordUnresolvedWal = recordUnresolvedWal;
            this.walClearFor = walClearFor;
            this.unbuiltSuccess = new MigrationResult(true, entityId, dest == null ? null : dest.getBubbleId(), null,
                                                      null);
            this.unbuiltFailure = MigrationResult.failure(entityId, "INTERNAL_ERROR");
        }

        /**
         * Start the migration state machine.
         */
        public void startMigration() {
            // The callers are told from this event: a stop() made anywhere in it must not wait for that
            var thread = Thread.currentThread();
            var entered = tellers.add(thread);
            try {
                currentState = State.ACQUIRING_LOCK;
                acquireLock();
            } finally {
                if (entered) {
                    tellers.remove(thread);
                }
            }
        }

        /**
         * ACQUIRING_LOCK state: wait for the entity's lock for as long as the configuration allows. The wait is a real
         * one: a retry posted after {@code Kronos.sleep} from here ran at once, so there was no wait.
         */
        private void acquireLock() {
            if (gate.get() == GATE_ABANDONED) {
                return;  // stop() or the orphan pass ended this request before it ran; its caller has been told
            }
            boolean locked;
            try {
                locked = migrationLock.tryLock(lockWaitNs(), TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                locked = false;
            }
            if (locked) {
                if (!gate.compareAndSet(GATE_WAITING, GATE_RUNNING)) {
                    migrationLock.unlock();
                    return;
                }
                // The lock is held from here: nothing may leave without releasing it and completing the future,
                // not even an Error (Luciferase-jv5rh)
                try {
                    startLocked();
                } catch (Error e) {
                    settleAfterError(e);
                    throw e;
                } catch (RuntimeException e) {
                    // A step before PREPARE threw (a clock, a metrics sink): the phases catch their own exceptions,
                    // so this is the lock-held, nothing-moved case. Fail the migration; do not leave the lock held.
                    settleAfterError(e);
                }
            } else {
                // Lock held by another migration. The lock is not ours: a throw here must only complete the future,
                // which releases the request id (the controller drops an exception from an event)
                // Claim the gate, so that stop() or the orphan pass does not also end and count this request
                if (!gate.compareAndSet(GATE_WAITING, GATE_ABANDONED)) {
                    return;
                }
                try {
                    recordAlreadyMigrating.run();
                    log.debug("Entity {} already being migrated, rejecting concurrent attempt", entityId);
                    resultFuture.complete(MigrationResult.failure(entityId, "ALREADY_MIGRATING"));
                } catch (RuntimeException | Error e) {
                    // The gate is claimed, so nothing else answers the caller, after an Error either
                    // (Luciferase-jv5rh). Answer first, with the result made beforehand: logging allocates
                    resultFuture.complete(unbuiltFailure);
                    log.error("Migration of entity {} failed while waiting for the entity lock: {}", entityId,
                              e.getMessage(), e);
                    if (e instanceof Error error) {
                        throw error;
                    }
                }
            }
        }

        private long lockWaitNs() {
            var retries = config.maxLockRetries();
            var interval = config.lockRetryIntervalNs();
            return interval > Long.MAX_VALUE / retries ? Long.MAX_VALUE : interval * retries;
        }

        /** The first step under the lock: count the migration, store the idempotency key, run PREPARE. */
        private void startLocked() {
            incrementConcurrent.run();
            concurrentCounted = true;
            currentState = State.PREPARE;
            phaseStartTime = clockSupplier.getAsLong();
            // Luciferase-0frcy.31/.32: capture the transaction start time exactly once.
            txnStartTime = phaseStartTime;

            // Generate idempotency token
            destBubbleId = dest.getBubbleId();
            token = new IdempotencyToken(entityId, source.getBubbleId(), destBubbleId,
                                        clockSupplier.getAsLong(), UUID.randomUUID());

            // Check for duplicate migration
            try {
                checkAndStoreMigration.accept(token);
                // If we get here, it's not a duplicate - proceed
            } catch (IllegalStateException e) {
                // Duplicate migration
                recordDuplicateRejection.run();
                log.debug("Duplicate migration for entity {} from {} to {}, rejecting",
                         entityId, source.getBubbleId(), dest.getBubbleId());
                // Luciferase-2yer2: the key belongs to the migration that stored it. Drop our
                // reference so failAndUnlock does not release it and let the next duplicate through.
                token = null;
                failAndUnlock("ALREADY_APPLIED");
                return;
            }
            prepare();
        }

        /**
         * Finish the migration after an {@code Error} stopped a phase: forward if the destination holds the entity,
         * otherwise failed. The lock is released and the future completed whatever the bookkeeping does
         * (Luciferase-jv5rh).
         */
        private void settleAfterError(Throwable error) {
            if (completed) {
                return;
            }
            var forward = destAcked;
            long latency = 0L;
            try {
                if (forward) {
                    log.error("Error after the destination acknowledged entity {} (txn={}); completing as success",
                              entityId, txnId, error);
                    if (prepareLogged && !commitWritten) {
                        // The COMMIT record was not written: queue it for a retry
                        recordUnresolvedWal.accept(
                        new PendingWal(txnId, entityId, TransactionState.MigrationPhase.COMMIT, ""));
                    }
                    latency = recordSuccessOnce();
                } else {
                    log.error("Error during migration of entity {} (txn={}); the lock is released and the outcome reported",
                              entityId, txnId, error);
                    if (restoredToSource) {
                        // The entity is back at the source: a throw after the restore is not a lost entity
                        resolveHome();
                    } else if (removeAttempted) {
                        // The removal may have happened, and the destination did not acknowledge: the entity may be
                        // in no bubble. Say so; MigrationRecovery asks the stores and settles it.
                        orphan("INTERNAL_ERROR: " + error);
                    } else {
                        resolveHome();
                    }
                    recordFailureOnce("INTERNAL_ERROR");
                }
            } catch (RuntimeException secondary) {
                log.error("Bookkeeping after an Error failed for entity {} (txn={}): {}", entityId, txnId,
                          secondary.getMessage(), secondary);
            } finally {
                if (forward) {
                    succeedAndUnlock(latency);
                } else {
                    failAndUnlock("INTERNAL_ERROR");
                }
            }
        }

        /**
         * Count the success once, from the transaction start: the path of a migration that finished normally and the
         * path after an Error both come here, and the second does nothing if the first ran to the end. Returns the
         * latency (0 when the clock or the sink failed).
         */
        private long recordSuccessOnce() {
            long latency = 0L;
            try {
                latency = clockSupplier.getAsLong() - txnStartTime;
                if (!successRecorded) {
                    recordSuccess.accept(latency);
                    successRecorded = true;
                }
            } catch (RuntimeException e) {
                log.error("Success metrics failed for entity {} (txn={}); completing as success: {}",
                          entityId, txnId, e.getMessage(), e);
            }
            return latency;
        }

        /**
         * PREPARE state: Remove entity from source.
         */
        private void prepare() {
            try {
                // Validate destination
                if (dest == null || dest.getBubbleId() == null) {
                    log.warn("Destination null for entity {}", entityId);
                    recordFailureOnce("DESTINATION_NULL");
                    failAndUnlock("UNREACHABLE");
                    return;
                }

                // Both bubbles must expose an entity store. The remote proxy does not: removing and adding
                // across processes needs a remote participant that answers the 2PC messages, and none exists
                // (Luciferase-ut59r). Say so and touch nothing, instead of reporting a migration that moved
                // no entity (Luciferase-jv5rh).
                if (!(source instanceof EntityStoreOperations)
                    || !(dest instanceof EntityStoreOperations)) {
                    log.error("Migration of entity {} refused: {} has no entity store in this process. Cross-process "
                              + "migration needs a remote 2PC participant (Luciferase-ut59r); only bubbles that "
                              + "implement EntityStoreOperations, such as LocalBubbleReference, can take part",
                              entityId, source instanceof EntityStoreOperations ? "destination " + dest.getBubbleId()
                                                                              : "source " + source.getBubbleId());
                    recordFailureOnce("NO_ENTITY_STORE");
                    failAndUnlock("NO_ENTITY_STORE");
                    return;
                }

                // Check if destination is reachable
                if (!((EntityStoreOperations) dest).isReachable()) {
                    log.warn("Destination unreachable for entity {}", entityId);
                    recordFailureOnce("DESTINATION_UNREACHABLE");
                    failAndUnlock("UNREACHABLE");
                    return;
                }

                // An earlier migration of this entity left a WAL record unwritten: write it before this one adds a
                // PREPARE, or a stale PREPARE would sit beside it (Luciferase-jv5rh)
                if (!walClearFor.test(entityId)) {
                    log.error("Migration of entity {} refused: the WAL still refuses a resolution record of an earlier "
                              + "migration", entityId);
                    recordFailureOnce("WAL_UNRESOLVED");
                    failAndUnlock("WAL_UNRESOLVED");
                    return;
                }

                // Create snapshot and transaction ID
                snapshot = createEntitySnapshot(entityId, source, clockSupplier.getAsLong());
                txnId = UUID.randomUUID();
                // Note: Transaction tracking removed to avoid Prime-Mover class resolution issues

                // Luciferase-0frcy.30: durably record PREPARE to the WAL BEFORE removing the
                // entity from the source. If this throws (WAL unwritable), we abort the migration
                // without removing the entity, so there is never a removed-but-unrecorded entity.
                try {
                    walRecordPrepare.accept(new TransactionState(
                        txnId, entityId, source.getBubbleId(), dest.getBubbleId(),
                        source.getBubbleId(), dest.getBubbleId(),
                        TransactionState.SerializedSnapshot.from(snapshot),
                        token != null ? token.toUUID() : null,
                        TransactionState.MigrationPhase.PREPARE, clockSupplier.getAsLong()));
                    prepareLogged = true;
                } catch (RuntimeException walEx) {
                    log.error("WAL PREPARE record failed for entity {} (txn={}); aborting before removal: {}",
                              entityId, txnId, walEx.getMessage(), walEx);
                    recordFailureOnce("WAL_PREPARE_FAILED");
                    failAndUnlock("WAL_PREPARE_FAILED");
                    return;
                }

                // Remove entity from source
                var prepareStart = clockSupplier.getAsLong();
                boolean removed;
                removeAttempted = true;
                try {
                    removed = underStoreLocks(source, dest, () -> ((EntityStoreOperations) source).removeEntity(entityId));
                } catch (Exception removeEx) {
                    // Luciferase-icedt: the remove's outcome is unknown; resolve it before failing.
                    resolveUnknownRemove(removeEx);
                    return;
                }
                removedFromSource = removed;
                var prepareElapsed = clockSupplier.getAsLong() - prepareStart;

                // Check per-phase timeout
                if (prepareElapsed > config.phaseTimeoutMs()) {
                    log.warn("PREPARE phase timed out for entity {} ({}ms > {}ms)",
                            entityId, prepareElapsed, config.phaseTimeoutMs());
                    // Luciferase-icedt: PREPARE precedes the commit point, so aborting is free — but only
                    // if the entity that removeEntity already took out of the source goes back. An entity
                    // that never left needs only its PREPARE resolved. Luciferase-jv5rh: the failure is
                    // counted after the restore, so a count never runs ahead of what happened to the entity.
                    if (removed) {
                        restoreToSource();
                    } else {
                        resolveHome();
                    }
                    recordFailureOnce("PREPARE_TIMEOUT");
                    failAndUnlock("TIMEOUT");
                    return;
                }

                if (!removed) {
                    log.warn("Failed to remove entity {} from source", entityId);
                    resolveHome();
                    recordFailureOnce("PREPARE_FAILED");
                    failAndUnlock("PREPARE_FAILED");
                    return;
                }

                log.debug("PREPARE: Removed entity {} from source {}", entityId, source.getBubbleId());

                // Advance to COMMIT
                currentState = State.COMMIT;
                phaseStartTime = clockSupplier.getAsLong();
                commit();

            } catch (Exception e) {
                log.warn("PREPARE failed for entity {}: {}", entityId, e.getMessage());
                if (completed) {
                    return;
                }
                if (removedFromSource && !destAcked) {
                    // The entity left the source and the migration stopped before the destination took it
                    restoreToSource();
                } else if (prepareLogged && !removeAttempted) {
                    resolveHome();
                }
                recordFailureOnce("PREPARE_FAILED");
                failAndUnlock("PREPARE_FAILED");
            }
        }

        /**
         * source.removeEntity threw, so whether the entity left the source is unknown (Luciferase-icedt).
         * Ask the source: if it still holds the entity nothing is restored (re-adding could duplicate it
         * within the source) and the PREPARE is resolved as an abort; if it no longer holds it, restore from
         * the snapshot. If the source cannot answer — the check throws, or the store exposes no entity state
         * (the PREPARE snapshot was the identity-only fallback) — never re-add blindly: record the
         * transaction ORPHANED, with the snapshot in the WAL PREPARE record for {@link MigrationRecovery}
         * (Luciferase-jv5rh).
         */
        private void resolveUnknownRemove(Exception removeEx) {
            log.warn("source.removeEntity threw for entity {} (txn={}): {}", entityId, txnId,
                     removeEx.getMessage(), removeEx);
            // The check and what follows it run under the bubbles' mutation locks, so a grid move of the entity
            // cannot take it from the source, or put it back, between them.
            // holding() says HELD, NOT_HELD or UNKNOWN; a store that cannot tell an absent entity from one it does not
            // track answers UNKNOWN, and an unknown outcome never re-adds (Luciferase-x42ck)
            underStoreLocks(source, dest, () -> {
                Boolean stillHeld = null;
                try {
                    stillHeld = heldIn(source, entityId);
                } catch (Exception checkEx) {
                    log.error("Cannot check source {} for entity {} after a failed remove: {}",
                              source.getBubbleId(), entityId, checkEx.getMessage(), checkEx);
                }
                if (stillHeld == null) {
                    log.error("Remove outcome UNKNOWN for entity {} - CRITICAL: Manual intervention required "
                              + "(txn={}, source={}, dest={}, snapshot=[epoch={}, position={}, content={}])",
                              entityId, txnId, source.getBubbleId(), dest.getBubbleId(),
                              snapshot.epoch(), snapshot.position(), snapshot.content());
                    orphan("REMOVE_OUTCOME_UNKNOWN: " + removeEx);
                } else if (stillHeld) {
                    resolveHome();
                } else {
                    restoreToSource();
                }
                return null;
            });
            recordFailureOnce("PREPARE_FAILED");
            failAndUnlock("PREPARE_FAILED");
        }

        /**
         * Put the entity back into the source after a PREPARE that overran its timeout (Luciferase-icedt).
         * A failed restore is reported the same way as a failed ABORT rollback, and the transaction is
         * recorded ORPHANED.
         */
        private void restoreToSource() {
            boolean restored;
            try {
                restored = underStoreLocks(source, dest, () -> ((EntityStoreOperations) source).addEntity(snapshot));
            } catch (Exception e) {
                log.error("PREPARE-timeout restore threw for entity {}: {}", entityId, e.getMessage(), e);
                restored = false;
            }
            if (!restored) {
                log.error("PREPARE-timeout restore FAILED for entity {} - CRITICAL: Manual intervention required "
                          + "(txn={}, source={}, dest={}, snapshot=[epoch={}, position={}])",
                          entityId, txnId, source.getBubbleId(), dest.getBubbleId(),
                          snapshot.epoch(), snapshot.position());
                orphan("PREPARE_TIMEOUT_RESTORE_FAILED");
            } else {
                // Entity is home: resolve the PREPARE exactly as a successful abort() does, so recovery
                // does not roll back an entity that is already at the source.
                restoredToSource = true;
                resolveHome();
            }
        }

        /**
         * The entity is at the source: resolve the PREPARE with an ABORT record so that recovery does not
         * roll back an entity that never left (Luciferase-jv5rh). A WAL that cannot take the record is counted
         * as unresolved; {@link MigrationRecovery} settles such a transaction by asking the stores.
         */
        private void resolveHome() {
            if (!prepareLogged) {
                return;
            }
            homeResolved = true;
            writeWal(TransactionState.MigrationPhase.ABORT, "", () -> walRecordAbort.accept(txnId));
        }

        /**
         * The entity may be in no bubble: count the rollback failure, remember the id, and record the
         * transaction ORPHANED in the WAL, a resolution distinct from an abort that
         * {@code MigrationLogPersistence.loadIncomplete()} does not return and {@code loadOrphaned()} does
         * (Luciferase-jv5rh, which replaces the dangling PREPARE of Luciferase-9kjpt).
         */
        private void orphan(String reason) {
            // Each step is isolated and the id is remembered first: a failing metrics sink must not stop the WAL
            // record, and nothing here may throw into a path that would read the throw as "abort" (an orphan is
            // reported, never turned into a rollback on a guess)
            try {
                recordOrphanedEntity.accept(entityId);
            } catch (RuntimeException e) {
                log.error("Could not remember orphaned entity {} (txn={}): {}", entityId, txnId, e.getMessage(), e);
            }
            if (prepareLogged) {
                writeWal(TransactionState.MigrationPhase.ORPHANED, reason, () -> walRecordOrphaned.accept(txnId, reason));
            }
            try {
                recordRollbackFailure.run();
            } catch (RuntimeException e) {
                log.error("Could not count the rollback failure of entity {} (txn={}): {}", entityId, txnId,
                          e.getMessage(), e);
            }
        }

        private void writeWal(TransactionState.MigrationPhase phase, String reason, Runnable write) {
            try {
                write.run();
            } catch (RuntimeException e) {
                log.error("WAL {} record failed for entity {} (txn={}); the PREPARE stays open until a retry: {}",
                          phase, entityId, txnId, e.getMessage(), e);
                recordUnresolvedWal.accept(new PendingWal(txnId, entityId, phase, reason));
            }
        }

        /** Count a failure once per migration, whichever path reaches it. */
        private void recordFailureOnce(String reason) {
            if (failureRecorded) {
                return;
            }
            failureRecorded = true;
            recordFailure.accept(reason);
        }

        /**
         * COMMIT state: Add entity to destination.
         */
        private void commit() {
            try {
                // Add entity to destination
                var commitStart = clockSupplier.getAsLong();
                boolean added;
                // The add, and the check of the destination when it threw, run under the bubbles' mutation locks, so
                // a grid move of the entity cannot take it on from the destination between them
                var thrown = new Exception[1];
                var probed = new Boolean[1];
                var addResult = underStoreLocks(source, dest, () -> {
                    try {
                        return ((EntityStoreOperations) dest).addEntity(snapshot);
                    } catch (Exception addEx) {
                        thrown[0] = addEx;
                        try {
                            probed[0] = heldIn(dest, entityId);
                        } catch (Exception checkEx) {
                            log.error("Cannot check destination {} for entity {} after a failed add: {}",
                                      dest.getBubbleId(), entityId, checkEx.getMessage(), checkEx);
                        }
                        return null;
                    }
                });
                if (thrown[0] == null) {
                    added = addResult;
                    // The ack is the commit point: record it before anything else can throw (Luciferase-jv5rh)
                    destAcked = added;
                } else {
                    // The add threw: the destination may have applied it and lost the reply. It was asked, as a
                    // failed remove asks the source, so the entity is never left in two bubbles
                    // (Luciferase-x42ck, the unknown-outcome state).
                    var held = resolveUnknownAdd(thrown[0], probed[0]);
                    if (held == null) {
                        return;
                    }
                    added = held;
                    destAcked = held;
                }
                var commitElapsed = clockSupplier.getAsLong() - commitStart;

                // Luciferase-icedt: the destination's add is the commit point. An add that returned
                // true is a positive ack, so a late ack still completes the migration forward;
                // aborting would re-add the entity to the source while the destination keeps its copy.
                // Only a refused add is aborted, and a slow refusal reports COMMIT_TIMEOUT.
                var timedOut = commitElapsed > config.phaseTimeoutMs();
                if (timedOut) {
                    log.warn("COMMIT phase exceeded its timeout for entity {} ({}ms > {}ms); destination add {}",
                            entityId, commitElapsed, config.phaseTimeoutMs(),
                            added ? "completed, committing" : "was refused, aborting");
                }

                if (!added) {
                    var reason = timedOut ? "COMMIT_TIMEOUT" : "COMMIT_FAILED";
                    log.warn("Failed to add entity {} to destination ({})", entityId, reason);
                    // COMMIT failed, need to ABORT; the failure is counted after the restore
                    abortReason = reason;
                    currentState = State.ABORT;
                    phaseStartTime = clockSupplier.getAsLong();
                    abort();
                    return;
                }

                log.debug("COMMIT: Added entity {} to destination {} with epoch {}", entityId, dest.getBubbleId(),
                          snapshot.epoch() + 1);

                // Luciferase-icedt: from here the outcome is known — the destination holds the entity.
                // Nothing below may route to abort(): re-adding to the source would leave two copies.
                // Bookkeeping failures are logged and the migration still reports success.
                destAcked = true;
                completeAfterAck();

            } catch (Exception e) {
                if (destAcked) {
                    // Defence in depth: completeAfterAck absorbs its own failures, but the ack is
                    // irrevocable, so even an unexpected throw here must not become an abort.
                    log.error("Post-ack failure for entity {} (destination holds it); completing as success: {}",
                              entityId, e.getMessage(), e);
                    if (!completed) {
                        completeAfterAck();
                    }
                    return;
                }
                if (addOutcomeUnknown) {
                    // The destination could not say whether it holds the entity and the transaction was recorded
                    // for an operator: a throw after that is not a reason to re-add to the source on a guess
                    log.error("Entity {} (txn={}): an exception after an unknown add outcome; the migration fails "
                              + "with the transaction left for an operator, nothing is rolled back: {}", entityId,
                              txnId, e.getMessage(), e);
                    recordFailureOnce("COMMIT_FAILED");
                    failAndUnlock("COMMIT_FAILED");
                    return;
                }
                log.warn("COMMIT failed for entity {}: {}", entityId, e.getMessage());
                // COMMIT failed, need to ABORT
                abortReason = "COMMIT_FAILED";
                currentState = State.ABORT;
                phaseStartTime = clockSupplier.getAsLong();
                abort();
            }
        }

        /**
         * destination.addEntity threw, so whether the entity arrived is unknown (Luciferase-x42ck). Ask the
         * destination: held means the add was applied, so the migration goes forward; not held means it was not, so the
         * caller aborts; if the destination cannot answer (the check throws, or the store exposes no entity state, so
         * it answers UNKNOWN) nothing is restored, since a second copy at the source is worse than a gap: the
         * transaction is recorded ORPHANED and the migration fails, with the snapshot in the WAL PREPARE record for
         * {@link MigrationRecovery}.
         *
         * @param held what the check of the destination found (made under the locks, right after the add threw):
         *             TRUE, FALSE, or null when it could not say
         * @return TRUE if the destination holds the entity, FALSE if it does not, null if the migration was
         *         already failed because the destination could not say
         */
        private Boolean resolveUnknownAdd(Exception addEx, Boolean held) {
            log.warn("destination.addEntity threw for entity {} (txn={}): {}", entityId, txnId, addEx.getMessage(),
                     addEx);
            if (held != null) {
                return held;
            }
            addOutcomeUnknown = true;
            log.error("Add outcome UNKNOWN for entity {} - CRITICAL: Manual intervention required "
                      + "(txn={}, source={}, dest={}, snapshot=[epoch={}, position={}])",
                      entityId, txnId, source.getBubbleId(), dest.getBubbleId(), snapshot.epoch(), snapshot.position());
            // orphan() does not throw; the transaction is left for an operator and never aborted on a guess
            orphan("ADD_OUTCOME_UNKNOWN: " + addEx);
            recordFailureOnce("COMMIT_FAILED");
            failAndUnlock("COMMIT_FAILED");
            return null;
        }

        /**
         * Post-acknowledgement bookkeeping (Luciferase-icedt). Every step is isolated: a failing WAL COMMIT
         * record or metrics sink is logged and does not stop the migration from completing as a success.
         */
        private void completeAfterAck() {
            // Luciferase-0frcy.30: durably record COMMIT after the entity is at the destination so
            // crash recovery does not roll the transaction back. One retry; if the WAL still refuses, the
            // PREPARE stays open with the entity at the destination, counted as unresolved. Recovery settles
            // it by asking the stores (Luciferase-jv5rh).
            try {
                walRecordCommit.accept(txnId);
                commitWritten = true;
            } catch (RuntimeException first) {
                try {
                    walRecordCommit.accept(txnId);
                    commitWritten = true;
                } catch (RuntimeException e) {
                    log.error("WAL COMMIT record failed twice for entity {} (txn={}); the destination holds the "
                              + "entity and the PREPARE stays open, completing as success: {}",
                              entityId, txnId, e.getMessage(), e);
                    recordUnresolvedWal.accept(new PendingWal(txnId, entityId,
                                                              TransactionState.MigrationPhase.COMMIT, ""));
                    commitWritten = true;  // queued: the pending record writes it
                }
            }

            // Luciferase-0frcy.32: measure end-to-end (PREPARE→COMMIT) latency from the transaction
            // start, not the COMMIT-phase start, otherwise the PREPARE half is silently excluded.
            succeedAndUnlock(recordSuccessOnce());
        }

        /**
         * ABORT state: Rollback (restore entity to source).
         * <p>
         * Phase 2C: Enhanced logging with full entity state for observability.
         * <p>
         * NOTE: the snapshot restored on rollback carries the entity's content, velocity, type, sensing radius
         * and added time (Luciferase-zzhsv); content crosses a process boundary as a String only (RDR-004
         * hygiene), which concerns the wire, not this in-process restore.
         * <p>
         * A successful rollback writes a WAL ABORT record: the entity is back at the source. A rollback that
         * fails (the re-add is refused or throws) writes an ORPHANED record instead (Luciferase-jv5rh, which
         * replaces the dangling PREPARE that Luciferase-9kjpt documented): the transaction is resolved, needs
         * an operator, and {@link MigrationRecovery#retryOrphaned()} tries again from the snapshot in the
         * PREPARE record. A WAL that cannot take either record leaves the PREPARE open, counted as
         * unresolved, and {@link MigrationRecovery#recover()} settles it by asking the stores. The WAL write
         * cannot turn a good restore into an orphan.
         * <p>
         * The total timeout does not gate the rollback: an ABORT that starts past it logs the overrun and
         * still restores the entity. It is an alert, not a limit (Luciferase-x42ck).
         */
        private void abort() {
            boolean restored = false;
            try {
                // Phase 2C: Structured logging with full context
                log.info("ABORT: Rolling back entity {} to source {} (txn={}, reason={}, snapshot=[epoch={}, position={}])",
                         entityId, source.getBubbleId(), txnId, abortReason,
                         snapshot.epoch(), snapshot.position());

                // Total timeout: observability only. Luciferase-0frcy.31 measures it from the transaction
                // start so the overrun is detected; Luciferase-icedt: it must never skip the restore,
                // because skipping turns a recoverable entity (removed from the source, snapshot in hand)
                // into a lost one. Always attempt the rollback and log the overrun.
                var totalElapsed = clockSupplier.getAsLong() - txnStartTime;
                if (totalElapsed > config.totalTimeoutMs()) {
                    log.error("ABORT started past the total timeout for entity {} - restoring anyway " +
                              "(txn={}, source={}, dest={}, elapsed={}ms > {}ms, reason={})",
                              entityId, txnId, source.getBubbleId(), dest.getBubbleId(), totalElapsed,
                              config.totalTimeoutMs(), abortReason);
                }

                // Re-add entity to source from snapshot
                restored = underStoreLocks(source, dest, () -> ((EntityStoreOperations) source).addEntity(snapshot));

                if (!restored) {
                    // Phase 2C: Enhanced error logging with full entity state
                    log.error("ABORT/Rollback FAILED for entity {} - CRITICAL: Manual intervention required " +
                              "(txn={}, source={}, dest={}, snapshot=[epoch={}, position={}], reason={})",
                              entityId, txnId, source.getBubbleId(), dest.getBubbleId(),
                              snapshot.epoch(), snapshot.position(), abortReason);
                    orphan("ROLLBACK_REFUSED: " + abortReason);
                } else {
                    // Luciferase-0frcy.109: only log the "Restored entity" success message when the
                    // entity was actually re-added to the source.
                    log.debug("ABORT: Restored entity {} to source {} with epoch {} (txn={}, position={})",
                              entityId, source.getBubbleId(), snapshot.epoch(), txnId, snapshot.position());
                    // Luciferase-0frcy.30: ABORT means "the entity is back at the source".
                    restoredToSource = true;
                    resolveHome();
                }

                // Luciferase-jv5rh: the failure is counted after the restore
                var reason = abortReason != null ? abortReason : "COMMIT_FAILED";
                recordFailureOnce(reason);
                recordAbort.accept(reason);
                // Return the original failure reason, not "ROLLBACK_COMPLETE"
                failAndUnlock(abortReason != null ? abortReason : "ROLLBACK_COMPLETE");

            } catch (Exception e) {
                // Phase 2C: Enhanced exception logging with full state dump
                log.error("ABORT/Rollback FAILED for entity {} - CRITICAL: Manual intervention required " +
                          "(txn={}, source={}, dest={}, snapshot=[epoch={}, position={}], reason={}, exception={})",
                          entityId, txnId, source.getBubbleId(), dest.getBubbleId(),
                          snapshot.epoch(), snapshot.position(), abortReason, e.getMessage(), e);
                // A throw after a good restore is bookkeeping, not a lost entity: no false orphan
                if (!restored) {
                    orphan("ROLLBACK_THREW: " + e);
                    recordAbort.accept("ROLLBACK_FAILED");
                }
                recordFailureOnce(abortReason != null ? abortReason : "COMMIT_FAILED");
                failAndUnlock(restored ? (abortReason != null ? abortReason : "ROLLBACK_COMPLETE") : "ROLLBACK_FAILED");
            }
        }

        /**
         * Complete migration successfully and unlock.
         */
        private void succeedAndUnlock(long latency) {
            if (completed) {
                return;
            }
            completed = true;
            // Luciferase-2yer2: the (entity, source, dest) key guards a migration while it is in flight.
            // Release it on success, before the lock, so a legitimate later migration of the same entity
            // between the same pair (A->B, B->A, A->B) is not rejected until the token expires.
            // A failing release must not skip the unlock or the result (Luciferase-icedt). Luciferase-jv5rh:
            // that holds for an Error too, so the unlock and the result run in a finally.
            try {
                if (token != null) {
                    dedup.removeMigration(token);
                }
            } catch (RuntimeException e) {
                log.error("Idempotency key release failed for entity {}: {}", entityId, e.getMessage(), e);
            } finally {
                releaseAndComplete(true, latency, null);
            }
        }

        /**
         * Complete migration with failure and unlock.
         * Removes migration key from dedup store to allow retries after failures.
         */
        private void failAndUnlock(String reason) {
            if (completed) {
                return;
            }
            completed = true;
            // Remove migration key to allow retry after failure; a failing release must not skip the unlock or the
            // result, an Error included (Luciferase-jv5rh)
            try {
                if (token != null) {
                    dedup.removeMigration(token);
                }
            } catch (RuntimeException e) {
                log.error("Idempotency key release failed for entity {}: {}", entityId, e.getMessage(), e);
            } finally {
                releaseAndComplete(false, 0L, reason);
            }
        }

        /**
         * Release the entity lock, decrement the concurrency gauge and complete the future, each step in a finally
         * of the one before, so a throw from any of them (an unlock on the wrong thread, a failing metrics sink, an
         * Error) skips none of the others. The gauge flag is cleared before the decrement runs. The result is built
         * last, after the lock is free: building it allocates, and what it throws must not leave the entity locked.
         * The lock belongs to the thread that took it, not to this migration: left locked, a later migration of the
         * entity is refused, or, if its event runs on that same thread, takes the reentrant lock again. If the result
         * cannot be built, the future is completed with the one made before the migration ran ({@code unbuiltSuccess}
         * or {@code unbuiltFailure}), so that completing allocates no result, and what was thrown still propagates.
         * <p>
         * Luciferase-zwyf2: guarantee future completion even if unlock() throws (e.g.
         * IllegalMonitorStateException when a PrimeMover continuation resumes on a different thread than the one
         * that locked), or a blocked caller of migrate(...).get() hangs forever.
         */
        private void releaseAndComplete(boolean success, long latency, String reason) {
            try {
                migrationLock.unlock();
            } catch (Exception e) {
                log.error("Error unlocking migration for entity {}: {}", entityId, e.getMessage(), e);
            } finally {
                try {
                    if (concurrentCounted) {
                        concurrentCounted = false;
                        decrementConcurrent.run();
                    }
                } catch (RuntimeException e) {
                    log.error("Concurrency gauge decrement failed for entity {}: {}", entityId, e.getMessage(), e);
                } finally {
                    var result = success ? unbuiltSuccess : unbuiltFailure;
                    try {
                        beforeResult.run();
                        result = success ? MigrationResult.success(entityId, destBubbleId, latency)
                                         : MigrationResult.failure(entityId, reason);
                    } finally {
                        resultFuture.complete(result);
                    }
                }
            }
        }

        /**
         * Capture a snapshot of the entity's real state from the source for rollback
         * (Luciferase-x8pwi).
         * <p>
         * Must be called during PREPARE <em>before</em> the entity is removed from the source.
         * Queries the source store for the entity's actual position, content, epoch, and
         * version. If the source can provide a real snapshot, that snapshot is used verbatim so
         * an aborted migration restores the exact original state.
         * <p>
         * If the source cannot provide full entity state (no entity store wired), an
         * identity-only snapshot is returned with {@code null} position and content rather than
         * fabricated {@code (0,0,0)}/{@code "MockContent"} data. This preserves the entity's
         * identity and authority for rollback bookkeeping while making it unambiguous that no
         * real spatial/content state was captured — eliminating the previous silent
         * garbage-restore.
         */
        private static EntitySnapshot createEntitySnapshot(String entityId, BubbleReference source, long timestamp) {
            if (source instanceof EntityStoreOperations store) {
                var captured = store.getEntitySnapshot(entityId);
                if (captured != null) {
                    log.debug("Captured real entity snapshot for {} from source {} [position={}, epoch={}, version={}]",
                              entityId, source.getBubbleId(), captured.position(), captured.epoch(), captured.version());
                    return captured;
                }
            }
            // No full entity state available: return an honest identity-only snapshot rather
            // than fabricated position/content that would silently corrupt the entity on rollback.
            log.warn("No entity state available to snapshot for {} from source {}; "
                     + "rollback will restore identity only (position/content unavailable)",
                     entityId, source.getBubbleId());
            return new EntitySnapshot(entityId, null, null, source.getBubbleId(), 0L, 0L, timestamp);
        }
    }
}
