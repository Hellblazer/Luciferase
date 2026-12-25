/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.tumbler;

import com.hellblazer.luciferase.common.concurrent.LoggedTask;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.persistence.PersistenceManager;
import com.hellblazer.luciferase.simulation.persistence.WriteAheadLog;
import com.hellblazer.luciferase.simulation.bubble.MutationLocks;
import com.hellblazer.luciferase.simulation.von.Bubble;
import com.hellblazer.luciferase.simulation.von.Manager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * Orchestrates bubble migration between servers for load balancing.
 * <p>
 * Migration Protocol (per v4.0 architecture):
 * <ol>
 *   <li>Bubble B selected for migration from Server1 to Server2</li>
 *   <li>Server2 creates new Bubble B' (same bubbleId)</li>
 *   <li>B' sends VON MOVE to neighbors (position unchanged!)</li>
 *   <li>Neighbors update routing: bubbleId → Server2</li>
 *   <li>Server1 deactivates B after confirmation</li>
 *   <li>Ghost sync re-established with new server</li>
 * </ol>
 * <p>
 * Note: Migration does NOT change bubble position - only server assignment.
 * VON neighbors are notified via overlay maintenance protocol.
 */
public class BubbleMigrator {

    private static final Logger log = LoggerFactory.getLogger(BubbleMigrator.class);

    private volatile Clock clock = Clock.system();

    private final SpatialTumbler tumbler;
    private final Duration migrationTimeout;
    private final Duration cooldownPeriod;
    private final int maxConcurrentMigrations;

    // How long to wait for neighbor ACKs after broadcastMoveAsync().
    // Defaults to half of migrationTimeout so the overall timeout still catches hangs.
    // Settable for testing (TestClock / deterministic scenarios).
    private volatile Duration neighborAckTimeout;

    // Track in-flight migrations
    private final Map<UUID, MigrationState> inFlightMigrations = new ConcurrentHashMap<>();

    // Cooldown tracking (bubbleId -> last migration time)
    private final Map<UUID, Long> migrationCooldowns = new ConcurrentHashMap<>();

    // Bubbles whose failed commit record could not be cut back out of the WAL and could not be followed by an abort
    // (bubbleId -> its entities). The log may say they moved while this process holds them, so they are not moved again
    // by this migrator.
    private final Map<UUID, List<UUID>> inDoubt = new ConcurrentHashMap<>();

    // Fires the migration deadline. A test fires it by hand.
    private volatile Function<Duration, Executor> deadline =
        timeout -> CompletableFuture.delayedExecutor(timeout.toMillis(), TimeUnit.MILLISECONDS);

    // Server-specific managers (serverId -> Manager)
    private final Map<UUID, Manager> serverManagers = new ConcurrentHashMap<>();

    // Bubble factory for creating bubbles on target server
    private BiFunction<UUID, Bubble, Bubble> bubbleTransferFactory;

    // Optional WAL persistence manager. When set, ENTITY_DEPARTURE and MIGRATION_COMMIT
    // events are logged to bracket the transactional commit window (Luciferase-7wzml.45).
    // Null = WAL logging disabled (default).
    private volatile PersistenceManager persistenceManager;

    // Dedicated executor for migration tasks. executeMigration() blocks (it waits for neighbor
    // acknowledgments), so it must NOT run on ForkJoinPool.commonPool() — blocking common-pool
    // workers starves every other async operation in the JVM (Luciferase-0frcy.116). The pool is
    // sized to maxConcurrentMigrations since that is the ceiling of simultaneous in-flight tasks.
    private final ExecutorService migrationExecutor;

    public BubbleMigrator(SpatialTumbler tumbler) {
        this(tumbler, Duration.ofSeconds(1), Duration.ofSeconds(5), 3);
    }

    public BubbleMigrator(SpatialTumbler tumbler, Duration migrationTimeout,
                          Duration cooldownPeriod, int maxConcurrentMigrations) {
        this.tumbler = tumbler;
        this.migrationTimeout = migrationTimeout;
        this.cooldownPeriod = cooldownPeriod;
        this.maxConcurrentMigrations = maxConcurrentMigrations;
        // Floor at 50 ms: integer division produces 0 when migrationTimeout < 2 ms, which
        // causes ~100% migration failure because every neighbor-ack times out immediately.
        this.neighborAckTimeout = Duration.ofMillis(Math.max(50, migrationTimeout.toMillis() / 2));
        this.migrationExecutor = Executors.newFixedThreadPool(
            Math.max(1, maxConcurrentMigrations),
            r -> {
                var t = new Thread(r, "bubble-migrator");
                t.setDaemon(true);
                return t;
            });
        log.info("BubbleMigrator created: timeout={}ms, cooldown={}ms, maxConcurrent={}",
                 migrationTimeout.toMillis(), cooldownPeriod.toMillis(), maxConcurrentMigrations);
    }

    /**
     * Shut down the dedicated migration executor immediately, interrupting in-flight migrations.
     * Test/abrupt cleanup path — production shutdown goes through
     * {@link #shutdownGracefully(Duration)} via the lifecycle adapter so in-flight WAL brackets
     * complete before the WAL closes (Luciferase-n6jrh.2).
     */
    public void shutdown() {
        migrationExecutor.shutdownNow();
    }

    /**
     * Drain in-flight migrations, then shut down the executor (Luciferase-n6jrh.2). New
     * migrations are rejected immediately; in-flight ones run to completion so their WAL
     * bracket (ENTITY_DEPARTURE … MIGRATION_COMMIT) lands on an open WAL. Falls back to
     * {@code shutdownNow()} when the grace period elapses. An interrupt rolls a migration back only where it is seen,
     * in a neighbor-ack wait still pending; a migration past that wait carries on and may commit. Either way the log
     * gets one commit record for the whole migration or none, so it never half-commits.
     *
     * @param grace how long to wait for in-flight migrations. The lifecycle adapter uses {@code migrationTimeout}, which
     *              does not bound the work: see {@link #migrationTimeout()}
     * @return true if all in-flight migrations drained within the grace period
     */
    public boolean shutdownGracefully(Duration grace) {
        var inFlightAtDrain = inFlightMigrations.size();
        migrationExecutor.shutdown();
        try {
            if (migrationExecutor.awaitTermination(grace.toMillis(), TimeUnit.MILLISECONDS)) {
                return true;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        log.warn("BubbleMigrator drain incomplete after {}ms; interrupting (had {} in-flight at drain start)",
                 grace.toMillis(), inFlightAtDrain);
        migrationExecutor.shutdownNow();
        return false;
    }

    /**
     * @return whether the migration executor has been shut down (gracefully or not)
     */
    public boolean isShutdown() {
        return migrationExecutor.isShutdown();
    }

    /**
     * @return whether the migration executor has fully terminated — shut down AND every
     * in-flight task completed. Once true it is true forever: no migration can ever write to
     * the WAL again. {@code PersistenceManagerAdapter} uses this as the clean-shutdown gate
     * (Luciferase-n6jrh.2): a clean stop may only compact the WAL when this holds.
     */
    public boolean isTerminated() {
        return migrationExecutor.isTerminated();
    }

    /**
     * @return the configured per-migration timeout: how long until a migration that has not begun to commit reports
     * failure and can no longer commit. It does not bound the worker, whose lock waits, log writes, forces and commit
     * take as long as they take (the neighbor-ack wait has its own timeout). The lifecycle adapter uses it as the
     * default drain grace
     */
    public Duration migrationTimeout() {
        return migrationTimeout;
    }

    /**
     * Set the clock source for deterministic testing.
     */
    public void setClock(Clock clock) {
        this.clock = clock;
    }

    /**
     * Override the neighbor-ack timeout. Default is half of migrationTimeout.
     * Use in tests to set an explicit window (e.g., very short for timeout tests).
     */
    public void setNeighborAckTimeout(Duration timeout) {
        this.neighborAckTimeout = timeout;
    }

    /** Replace what runs a migration's deadline after its timeout, for tests. */
    void setDeadlineExecutor(Function<Duration, Executor> deadline) {
        this.deadline = deadline;
    }

    /**
     * @return whether a commit of this bubble failed and its record could not be cut back out of the WAL, so that no
     * abort could be written behind it. Its entities are still the source's, and this migrator instance refuses a bubble
     * with this id in {@link #migrate} for as long as the instance lives, also once a later cut succeeds.
     * <p>
     * <b>The loss case.</b> A commit record in the log is terminal. If a commit's write or force fails and the record
     * cannot be cut out (and the cut forced) before the process stops, or the process dies after the record is written
     * and before it is cut, the source held the entities but a restart may read them as departed. It reads them at the
     * source where only a torn half of the line was written, or where the cut was made but not forced and the process
     * stopped without the machine losing power. No abort can be written behind such a record: every append cuts it first
     * and fails if it cannot. So a disk that will not shorten the file ends here, even one that would still take
     * appends. Nothing recovers this. A commit that cannot be cut, and a stop that still cannot cut it, log an ERROR
     * naming the entity ids for an operator; a process that dies before that logs none.
     * <p>
     * Open departures do not stop a bubble from being migrated again. An open departure is a move with no commit on
     * record, and the commit is forced before the source closes, so the source never closed. Nothing acts on an open
     * departure: {@code PersistenceManagerAdapter} drops the recovered state, and a {@code MigrationRecoveryStateSink},
     * where one is installed, marks a state machine that this class does not read. The next migration's commit or abort
     * closes the earlier departure too.
     */
    public boolean isInDoubt(UUID bubbleId) {
        return inDoubt.containsKey(bubbleId);
    }

    /**
     * Register a Manager for a server.
     */
    public void registerServerManager(UUID serverId, Manager manager) {
        serverManagers.put(serverId, manager);
    }

    /**
     * Set the factory for transferring bubbles between servers.
     * The factory takes (targetServerId, sourceBubble) and returns
     * the new bubble on the target server.
     */
    public void setBubbleTransferFactory(BiFunction<UUID, Bubble, Bubble> factory) {
        this.bubbleTransferFactory = factory;
    }

    /**
     * Set an optional PersistenceManager for WAL-bracketed migration commit logging.
     * When set, ENTITY_DEPARTURE events are written and forced before entity staging, one MIGRATION_COMMIT record for
     * the whole migration is written at the commit point (after ACKs, before source.close()), and a rollback writes a
     * MIGRATION_ABORT record. Null disables WAL logging (default).
     */
    public void setPersistenceManager(PersistenceManager persistenceManager) {
        this.persistenceManager = persistenceManager;
    }

    /**
     * Execute a single migration.
     *
     * @param bubble         the bubble to migrate
     * @param sourceServerId the server currently hosting the bubble; used to decrement source metrics
     *                       after a successful migration (Luciferase-7wzml.44)
     * @param targetServerId the destination server
     * @return CompletableFuture with migration result. It reports a timeout only for a migration that has not started
     * to commit, and that one never commits; its slot is held until its worker has stopped. A migration past its commit
     * point has no deadline: the future completes with its real outcome when that arrives. A caller that will wait only
     * so long uses {@link #awaitOutcome}, which says whether the migration has reached its commit.
     */
    public CompletableFuture<MigrationResult> migrate(Bubble bubble, UUID sourceServerId, UUID targetServerId) {
        var bubbleId = bubble.id();

        // Check cooldown (read-only, safe before reservation)
        var cooling = cooldownRefusal(bubbleId);
        if (cooling != null) {
            return CompletableFuture.completedFuture(new MigrationResult(bubbleId, targetServerId, false, cooling, 0));
        }

        // Luciferase-0frcy.38: atomically reserve the in-flight slot. The previous code did a
        // containsKey() check, a size() check, and a put() as three separate operations on the
        // ConcurrentHashMap — two threads racing on the same bubbleId could both observe
        // containsKey=false and both proceed, the second put() silently overwriting the first
        // (duplicate migration). putIfAbsent makes the duplicate guard atomic.
        long startTime = clock.nanoTime();
        var state = new MigrationState(startTime);
        var existing = inFlightMigrations.putIfAbsent(bubbleId, state);
        if (existing != null) {
            return CompletableFuture.completedFuture(
                new MigrationResult(bubbleId, targetServerId, false, "Already migrating", 0)
            );
        }

        // Checked again now that the slot is held: another migration of this bubble may have run, from start to finish,
        // since the check above. A worker records all of this before it frees the slot.
        var refusal = refusal(bubble);
        if (refusal != null) {
            inFlightMigrations.remove(bubbleId, state);
            return CompletableFuture.completedFuture(new MigrationResult(bubbleId, targetServerId, false, refusal, 0));
        }

        // Check concurrent migration limit AFTER reserving, then back out if we exceeded it. Our
        // own entry is included in size(), so the limit is honored: the (maxConcurrent+1)-th
        // concurrent reservation removes itself and is rejected.
        if (inFlightMigrations.size() > maxConcurrentMigrations) {
            inFlightMigrations.remove(bubbleId, state);
            return CompletableFuture.completedFuture(
                new MigrationResult(bubbleId, targetServerId, false,
                                    "Max concurrent migrations reached", 0)
            );
        }

        var result = new MigrationFuture(state);
        try {
            CompletableFuture.supplyAsync(() -> {
                try {
                    return executeMigration(bubble, sourceServerId, targetServerId, state);
                } finally {
                    // Luciferase-0frcy.38: value-conditional removal so we only clear OUR reservation,
                    // never a subsequent re-reservation of the same bubbleId by another thread.
                    // Only here: a migration that timed out keeps its slot until its worker has stopped.
                    inFlightMigrations.remove(bubbleId, state);
                }
            }, migrationExecutor) // dedicated pool — never block ForkJoinPool.commonPool (0frcy.116)
                             .whenComplete((outcome, ex) -> result.complete(
                                 ex == null ? outcome
                                            : new MigrationResult(bubbleId, targetServerId, false,
                                                                  "Timeout or error: " + ex.getMessage(), 0)));
        } catch (java.util.concurrent.RejectedExecutionException ree) {
            // Migrator drained/shut down (Luciferase-n6jrh.2): reject as a clean failed result
            // rather than throwing at the caller mid-shutdown.
            inFlightMigrations.remove(bubbleId, state);
            return CompletableFuture.completedFuture(
                new MigrationResult(bubbleId, targetServerId, false, "Migrator is shut down", 0));
        }
        // The deadline reports failure only if it gets there before the commit: see MigrationState.
        deadline.apply(migrationTimeout).execute(new LoggedTask("Deadline of the migration of bubble " + bubbleId, log, () -> {
            if (result.isDone()) {
                return;
            }
            if (state.timeOut()) {
                try {
                    log.warn("Migration of bubble {} to server {} timed out after {}ms; it will not commit",
                             bubbleId, targetServerId, migrationTimeout.toMillis());
                } finally {
                    // Nothing else reports a migration that will not commit while its worker is held
                    result.complete(new MigrationResult(
                        bubbleId, targetServerId, false,
                        "Timeout or error: migration timed out after " + migrationTimeout.toMillis() + "ms", 0));
                }
            } else {
                log.warn("Migration of bubble {} to server {} is committing after {}ms; its outcome will follow",
                         bubbleId, targetServerId, migrationTimeout.toMillis());
            }
        }));
        return result;
    }

    private String cooldownRefusal(UUID bubbleId) {
        var lastMigration = migrationCooldowns.get(bubbleId);
        if (lastMigration == null) {
            return null;
        }
        var remaining = cooldownPeriod.toMillis() - (clock.currentTimeMillis() - lastMigration);
        return remaining > 0 ? "In cooldown (" + remaining + "ms remaining)" : null;
    }

    /** Why a bubble whose slot is held may not be migrated, or null. */
    private String refusal(Bubble bubble) {
        var cooling = cooldownRefusal(bubble.id());
        if (cooling != null) {
            return cooling;
        }
        if (bubble.isClosed()) {
            return "Bubble is closed";
        }
        var doubted = inDoubt.get(bubble.id());
        return doubted == null ? null : "IN DOUBT: an earlier commit of " + doubted.size()
                                        + " entities failed and may still be in the log";
    }

    /** Where a bounded wait for a migration ended, see {@link #awaitOutcome}. */
    public enum Waited {
        /** The future is complete: it holds the outcome. */
        FINISHED,
        /** No outcome yet, and the migration has not begun to commit: it commits or times out. */
        RUNNING,
        /** No outcome yet: the migration has reached its commit and will not time out; the future carries the outcome. */
        COMMIT_IN_PROGRESS
    }

    /**
     * Wait up to {@code wait} for a migration. Giving up on the wait does not touch the migration, and the future still
     * completes with the real outcome later.
     *
     * @param migration a future that {@link #migrate} returned
     * @param wait      the longest the caller will wait
     * @return whether the outcome is there, and if not, whether the migration has reached its commit
     * @throws InterruptedException if the caller is interrupted while waiting
     */
    public Waited awaitOutcome(CompletableFuture<MigrationResult> migration, Duration wait)
    throws InterruptedException {
        try {
            migration.get(wait.toNanos(), TimeUnit.NANOSECONDS);
        } catch (ExecutionException | CancellationException e) {
            // Finished, exceptionally or cancelled: the future says how.
        } catch (TimeoutException e) {
            if (!migration.isDone()) {
                return migration instanceof MigrationFuture running && running.state.committing()
                       ? Waited.COMMIT_IN_PROGRESS : Waited.RUNNING;
            }
        }
        return Waited.FINISHED;
    }

    /**
     * Execute the actual migration protocol.
     *
     * <p><b>Transactional guarantee (Luciferase-7wzml.45):</b> entities are never visible in
     * BOTH bubbles simultaneously at any observable point. The protocol uses a
     * WAL-bracketed two-phase commit:
     * <ol>
     *   <li>Snapshot source entities (outside the try — no side-effects yet).</li>
     *   <li>WAL bracket open: ENTITY_DEPARTURE logged per entity, then forced to disk (if persistenceManager set).
     *       A WAL error rolls the migration back.</li>
     *   <li>Stage entities onto target (addEntity per entity). Inside the try — if addEntity
     *       throws mid-loop the catch removes all already-staged entities and leaves source open.</li>
     *   <li>Target broadcasts MOVE + waits for neighbor ACKs (the "pre-commit" window).
     *       Source is still authoritative here.</li>
     *   <li>COMMIT POINT: one WAL MIGRATION_COMMIT record naming every entity is written and forced (if
     *       persistenceManager set), then source.close() — source deactivated. Target becomes the sole authoritative
     *       copy.</li>
     *   <li>Source metrics decremented exactly once (.44 behavior preserved).</li>
     * </ol>
     * On ANY exception before the commit point: a MIGRATION_ABORT record cancels the departures logged, the entities
     * this migration staged are removed from the target bubble and the source bubble is left open. A failure after
     * the commit point is logged and does not roll back. Only the staged ones: an id the target already held, and that
     * {@code putRecord} refused, is the target's own and stays (Luciferase-onv6v).
     * Metrics are never updated on rollback so they cannot double-count.
     * <p>
     * The migration holds both bubbles' {@link MutationLocks} from the snapshot to the commit or the rollback, so a
     * split, merge or move of either bubble does not interleave with it.
     */
    private MigrationResult executeMigration(Bubble sourceBubble, UUID sourceServerId, UUID targetServerId,
                                             MigrationState state) {
        var bubbleId = sourceBubble.id();
        var startTime = state.startTimeNanos;
        if (state.timedOut()) {
            return new MigrationResult(bubbleId, targetServerId, false, "Timeout or error: timed out in the queue", 0);
        }

        log.info("Starting migration of bubble {} to server {}", bubbleId, targetServerId);

        // Step 1: Create bubble on target server (before acquiring entity snapshot)
        if (bubbleTransferFactory == null) {
            return new MigrationResult(bubbleId, targetServerId, false,
                                       "No bubble transfer factory configured", 0);
        }

        var targetBubble = bubbleTransferFactory.apply(targetServerId, sourceBubble);
        if (targetBubble == null) {
            return new MigrationResult(bubbleId, targetServerId, false,
                                       "Failed to create bubble on target server", 0);
        }

        // Both bubbles' mutation locks, in the order every writer takes them (MutationLocks), from the snapshot to the
        // commit or the rollback: a split or move of either bubble cannot run between the snapshot and the close of
        // the source, so an entity the snapshot holds is not changed or taken away under it. The neighbour ACK wait
        // is inside, so the two bubbles' writers wait for it too.
        try (var ignored = MutationLocks.lock(sourceBubble, targetBubble)) {
            // Step 2: Snapshot entities from source (source still authoritative).
            var entities = sourceBubble.getAllEntityRecords();

            // Steps 2b–5 run inside a try/catch so any failure (including a mid-staging
            // addEntity throw) rolls back the staging.
            // On exception: remove all staged entities from target (rollback); leave source open.
            // Metrics are NEVER updated in the rollback path — no double-count possible.
            var staged = new java.util.ArrayList<String>(entities.size());
            var wal = persistenceManager;
            var departed = new ArrayList<UUID>(entities.size());
            WriteAheadLog.RecordLeftInLogException uncutCommit = null;    // this migration's commit, if left in
            try {
                // WAL bracket open: ENTITY_DEPARTURE logged and forced to disk before staging. Fail loud: when
                // persistence is enabled the WAL bracket MUST be durable (RDR-016 R2).
                if (wal != null) {
                    for (var entity : entities) {
                        try {
                            var entityId = UUID.fromString(entity.id());
                            wal.logEntityDeparture(entityId, bubbleId, targetBubble.id());
                            departed.add(entityId);
                        } catch (java.io.IOException | IllegalArgumentException walEx) {
                            throw new RuntimeException(
                                "WAL ENTITY_DEPARTURE log failed for entity " + entity.id() + " in bubble "
                                + bubbleId + ": " + walEx.getMessage(), walEx);
                        }
                    }
                    if (!departed.isEmpty()) {
                        wal.force();
                    }
                }

                // Stage entities onto target — source still authoritative (not yet closed).
                // If putRecord throws mid-loop the catch below removes the entities this migration staged,
                // and only those: the target may already hold an id of its own, which putRecord refuses.
                for (var entity : entities) {
                    targetBubble.putRecord(entity);
                    staged.add(entity.id());
                }
                log.debug("Staged {} entities onto target {} (source {} still authoritative)",
                          entities.size(), targetBubble.id(), bubbleId);

                // Step 3: Target bubble sends MOVE to neighbors (position unchanged) and
                // Step 4: Wait for neighbor ACKs with a clock-derived deadline.
                // broadcastMoveAsync fires sendToNeighborAsync per neighbor and returns a
                // CompletableFuture<Void> that completes when all ACKs arrive (or
                // immediately when there are no neighbors).
                // On timeout we treat the migration as failed — no silent success when
                // neighbors haven't confirmed the server change (mt7hi clock-injection sweep).
                var ackTimeoutMs = neighborAckTimeout.toMillis();
                var ackDeadline = clock.currentTimeMillis() + ackTimeoutMs;
                try {
                    targetBubble.broadcastMoveAsync()
                                .get(ackTimeoutMs, TimeUnit.MILLISECONDS);
                } catch (TimeoutException ackTimeout) {
                    var elapsed = clock.currentTimeMillis() - (ackDeadline - ackTimeoutMs);
                    log.warn("Neighbor ACK timeout after {}ms for bubble {} migration to server {}",
                             elapsed, bubbleId, targetServerId);
                    throw new RuntimeException("neighbor ack timeout after " + elapsed + "ms");
                } catch (ExecutionException ackEx) {
                    log.warn("Neighbor ACK failed for bubble {} migration to server {}: {}",
                             bubbleId, targetServerId, ackEx.getCause().getMessage());
                    throw new RuntimeException("neighbor ack failed: " + ackEx.getCause().getMessage(), ackEx.getCause());
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new RuntimeException("neighbor ack interrupted", ie);
                }
                // ackDeadline used only for the elapsed-time log message above; no raw sleep.

                // The deadline and the commit exclude each other, decided here: a migration the caller has been told
                // timed out does not commit.
                if (!state.claimCommit()) {
                    throw new IllegalStateException("migration timed out before its commit");
                }

                // COMMIT POINT: one MIGRATION_COMMIT record for the whole migration, so the log holds the commit of
                // every entity or of none. A failure here aborts the migration (RDR-016 R2): the source must not close
                // with no durable commit record.
                if (wal != null && !departed.isEmpty()) {
                    try {
                        wal.logMigrationCommit(departed);
                    } catch (java.io.IOException walEx) {
                        if (walEx instanceof WriteAheadLog.RecordLeftInLogException left) {
                            uncutCommit = left;
                        }
                        throw new RuntimeException(
                            "WAL MIGRATION_COMMIT log failed for bubble " + bubbleId
                            + " — aborting migration before source close: " + walEx.getMessage(), walEx);
                    }
                }
            } catch (Exception e) {
                // ROLLBACK: cancel the logged departures, then remove all staged entities from target so no entity
                // exists in both bubbles. Source is left open (close() was not called); it remains authoritative.
                log.warn("Migration of bubble {} failed, rolling back {} staged entities from target {}: {}",
                         bubbleId, staged.size(), targetBubble.id(), e.getMessage());
                var failure = "Error: " + e.getMessage();
                if (wal != null && !departed.isEmpty()) {
                    try {
                        wal.logMigrationAbort(departed);
                    } catch (Exception walEx) {
                        // A failed write leaves no abort in the log; after a failed force alone it is there. The abort's
                        // write first retries the cut-back of a failed commit, so whether it is still there tells the two
                        // apart.
                        if (uncutCommit != null && wal.stillInLog(uncutCommit)) {
                            // The log may say the entities moved while this process keeps them. Fail closed.
                            inDoubt.put(bubbleId, List.copyOf(departed));
                            failure = "IN DOUBT: the failed commit could not be cut out of the log ("
                                      + walEx.getMessage() + "); " + failure;
                            log.error("IN DOUBT: bubble {} moving to server {}: a restart may read these entities as "
                                      + "moved, though the source keeps them: {}",
                                      bubbleId, targetServerId, departed, walEx);
                        } else {
                            // No commit record stands: recovery reads the departures as open, or the abort.
                            log.error("WAL MIGRATION_ABORT log failed for bubble {} moving to server {}; entities {}",
                                      bubbleId, targetServerId, departed, walEx);
                        }
                    }
                }
                staged.forEach(targetBubble::removeEntity);
                log.info("Rollback complete: {} entities removed from target {}; source {} remains authoritative",
                         staged.size(), targetBubble.id(), bubbleId);
                return new MigrationResult(bubbleId, targetServerId, false, failure, 0);
            }

            // Past the commit point: the move has happened, and nothing below may roll it back.
            // Record cooldown
            migrationCooldowns.put(bubbleId, clock.currentTimeMillis());
            try {
                // Step 5: Deactivate source bubble — target is now the sole authoritative copy.
                sourceBubble.close();

                // Step 6: Update metrics — sourceServerId is threaded in from the caller who knows
                // which server owns the bubble. This replaces the hollow getServerForBubble() stub that
                // unconditionally returned null, which caused the source ServerMetrics to never be
                // decremented after a migration (Luciferase-7wzml.44).
                // Runs exactly once on the success path; skipped entirely on rollback.
                var sourceMetrics = tumbler.getServerMetrics(sourceServerId);
                var targetMetrics = tumbler.getServerMetrics(targetServerId);

                if (sourceMetrics != null) {
                    sourceMetrics.removeBubble(sourceBubble.entityCount());
                }
                if (targetMetrics != null) {
                    targetMetrics.addBubble(targetBubble.entityCount());
                }
            } catch (RuntimeException e) {
                log.error("Bubble {} moved to server {}, but the clean-up after the commit failed",
                          bubbleId, targetServerId, e);
            }

            long durationMs = (clock.nanoTime() - startTime) / 1_000_000;
            log.info("Migration complete: bubble {} to server {} in {}ms",
                     bubbleId, targetServerId, durationMs);

            return new MigrationResult(bubbleId, targetServerId, true, "Success", durationMs);
        }
    }

    /**
     * Run a migration cycle based on current load imbalance.
     *
     * @return Number of migrations initiated
     */
    public int runMigrationCycle(Map<UUID, List<Bubble>> serverBubbles) {
        var candidates = tumbler.findMigrationCandidates();
        if (candidates.isEmpty()) {
            return 0;
        }

        int initiated = 0;
        for (var candidate : candidates) {
            var sourceBubbles = serverBubbles.get(candidate.sourceServer());
            if (sourceBubbles == null || sourceBubbles.isEmpty()) {
                continue;
            }

            // Select a bubble to migrate (prefer most loaded)
            var bubble = selectBubbleForMigration(sourceBubbles);
            if (bubble == null) {
                continue;
            }

            migrate(bubble, candidate.sourceServer(), candidate.targetServer());
            initiated++;

            if (initiated >= maxConcurrentMigrations) {
                break;
            }
        }

        return initiated;
    }

    /**
     * Select a bubble for migration from a list.
     * Prefers bubbles with more entities (higher load contribution).
     */
    private Bubble selectBubbleForMigration(List<Bubble> bubbles) {
        return bubbles.stream()
                      .filter(b -> !inFlightMigrations.containsKey(b.id()))
                      .filter(b -> !inDoubt.containsKey(b.id()))
                      .filter(b -> !b.isClosed())    // refused by migrate: do not pick it again each cycle
                      .filter(b -> !isInCooldown(b.id()))
                      .max(Comparator.comparingInt(Bubble::entityCount))
                      .orElse(null);
    }

    private boolean isInCooldown(UUID bubbleId) {
        var lastMigration = migrationCooldowns.get(bubbleId);
        if (lastMigration == null) {
            return false;
        }
        return (clock.currentTimeMillis() - lastMigration) < cooldownPeriod.toMillis();
    }

    /**
     * Get count of in-flight migrations.
     */
    public int inFlightCount() {
        return inFlightMigrations.size();
    }

    /**
     * Clean up stale cooldown entries.
     */
    public void cleanupCooldowns() {
        long now = clock.currentTimeMillis();
        long threshold = cooldownPeriod.toMillis() * 2;
        migrationCooldowns.entrySet().removeIf(e -> (now - e.getValue()) > threshold);
    }

    /**
     * One migration in flight, and the one point where its deadline and its commit are decided against each other:
     * whichever claims it first has it.
     */
    private static final class MigrationState {
        private final long startTimeNanos;
        private final AtomicReference<Decision> decision = new AtomicReference<>(Decision.OPEN);

        private MigrationState(long startTimeNanos) {
            this.startTimeNanos = startTimeNanos;
        }

        private boolean claimCommit() {
            return decision.compareAndSet(Decision.OPEN, Decision.COMMIT);
        }

        private boolean timeOut() {
            return decision.compareAndSet(Decision.OPEN, Decision.TIMED_OUT);
        }

        private boolean timedOut() {
            return decision.get() == Decision.TIMED_OUT;
        }

        private boolean committing() {
            return decision.get() == Decision.COMMIT;
        }

        private enum Decision {
            OPEN, COMMIT, TIMED_OUT
        }
    }

    private static final class MigrationFuture extends CompletableFuture<MigrationResult> {
        private final MigrationState state;

        private MigrationFuture(MigrationState state) {
            this.state = state;
        }
    }

    /**
     * Migration result.
     */
    public record MigrationResult(
        UUID bubbleId,
        UUID targetServerId,
        boolean success,
        String message,
        long durationMs
    ) {
    }
}
