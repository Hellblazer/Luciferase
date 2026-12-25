/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase Simulation Framework.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program.  If not, see
 * <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.simulation.persistence;

import com.hellblazer.luciferase.common.concurrent.FailureLog;
import com.hellblazer.luciferase.common.concurrent.PeriodicTask;
import com.hellblazer.luciferase.common.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * PersistenceManager - Checkpoint and recovery orchestration (Phase 7G Day 2)
 *
 * High-level API for persistence operations. Coordinates WriteAheadLog and EventRecovery
 * to provide durable state management with crash recovery.
 *
 * FEATURES:
 * - Clean-shutdown checkpoint and compaction (closeClean; no periodic checkpoint — RDR-019 gate O1): the log is
 *   truncated when nothing is open, else it keeps the open departures
 * - Batch fsync for non-critical events (every 100ms)
 * - Immediate fsync for critical events (migration commit)
 * - Recovery from crash with integrity validation
 * - Integration with OptimisticMigratorImpl
 *
 * THREAD SAFETY:
 * Uses concurrent primitives and scheduled executor for batch flushing.
 *
 * @author hal.hildebrand
 */
public class PersistenceManager implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(PersistenceManager.class);
    private static final long BATCH_FLUSH_INTERVAL_MS = 100;
    /** Default retained-log size that triggers automatic compaction (RDR-019 Phase 2). 16 MB. */
    private static final long DEFAULT_COMPACTION_THRESHOLD_BYTES = 16L * 1024 * 1024;

    private final UUID nodeId;
    private final WriteAheadLog writeAheadLog;
    private final RecoveryStateSink recoverySink;
    private final ScheduledExecutorService executor;
    private final AtomicBoolean recoveryInProgress;
    private final AtomicBoolean schedulersStarted = new AtomicBoolean(false);
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private volatile Clock clock = Clock.system();
    private final PeriodicTask batchFlushTask;
    private final FailureLog   compactionFailures;
    private long               compactionRetryAtMs = Long.MIN_VALUE;      // scheduler thread only
    private volatile long compactionThresholdBytes = DEFAULT_COMPACTION_THRESHOLD_BYTES;
    // Churn guard for the size trigger: once a compaction prunes nothing, suppress further auto-compaction
    // until retainedLogBytes() exceeds this mark (set to the log size at the no-op). 0 = not suppressed.
    private volatile long suppressCompactionUntilBytes = 0;

    /**
     * Set the clock source for deterministic testing.
     */
    public void setClock(Clock clock) {
        this.clock = clock;
    }

    /**
     * Create PersistenceManager with default settings and a no-op recovery sink.
     *
     * <p>Use {@link #PersistenceManager(UUID, Path, RecoveryStateSink)} to provide a real sink
     * so that {@link #recover()} reconstructs actual state (migration FSM, entity positions)
     * rather than silently discarding replayed events.
     *
     * @param nodeId       Node UUID
     * @param logDirectory Directory for log files
     * @throws IOException if log initialization fails
     */
    public PersistenceManager(UUID nodeId, Path logDirectory) throws IOException {
        this(nodeId, logDirectory, RecoveryStateSink.NOOP);
    }

    /**
     * Create PersistenceManager with a real recovery sink.
     *
     * <p>The {@code recoverySink} receives every replayed WAL event during {@link #recover()} so
     * that real state (migration FSM, entity positions) can be reconstructed on crash recovery.
     * Pass {@link RecoveryStateSink#NOOP} if recovery state reconstruction is intentionally
     * deferred (but prefer this overload in production so callers cannot silently lose state).
     *
     * @param nodeId        Node UUID
     * @param logDirectory  Directory for log files
     * @param recoverySink  sink that receives replayed events during recovery (must not be null)
     * @throws IOException if log initialization fails
     */
    public PersistenceManager(UUID nodeId, Path logDirectory, RecoveryStateSink recoverySink) throws IOException {
        this.nodeId = Objects.requireNonNull(nodeId, "nodeId must not be null");
        this.recoverySink = Objects.requireNonNull(recoverySink, "recoverySink must not be null");
        this.writeAheadLog = new WriteAheadLog(nodeId, logDirectory);
        this.batchFlushTask = PeriodicTask.reportingEachChange("Batch flush for node " + nodeId, log,
                                                               () -> clock.currentTimeMillis(), () -> {
                                                                   writeAheadLog.flush();
                                                                   maybeCompact();
                                                               }, writeAheadLog::inDoubt, writeAheadLog::isClosed);
        this.compactionFailures = FailureLog.oncePerInterval("Auto-compaction for node " + nodeId, log,
                                                             () -> clock.currentTimeMillis());
        this.executor = Executors.newScheduledThreadPool(1, r -> {
            var thread = new Thread(r, "PersistenceManager-" + nodeId);
            thread.setDaemon(true);
            return thread;
        });
        this.recoveryInProgress = new AtomicBoolean(false);

        // RDR-017 P1 (Luciferase-pf1iu): the batch-flush scheduler is NO LONGER started here.
        // Starting it in the constructor let a batch flush (every 100ms) fire before recover() ran —
        // overwriting an unrecovered WAL. It is now started by PersistenceManagerAdapter.doStart() via
        // startSchedulers(), strictly AFTER recover() completes.
        // RDR-019 (Luciferase-punhr, gate O1): there is NO periodic checkpoint scheduler. A periodic
        // checkpoint at the live sequence with no durable snapshot behind it silently bounded recovery
        // replay (recover() skipped events at/below the checkpoint), dropping in-flight migrations on
        // restart. The ONLY checkpoint is closeClean()'s. closeClean() truncates when nothing is open and
        // otherwise keeps the open departures; replay is full either way, so no checkpoint bounds it.
        //
        // Precise hazard (Phase 1 vs Phase 2): under Phase 1 full-replay, a mid-run checkpoint() call is
        // harmless on its own — it only updates the metadata sequence and does NOT bound replay
        // (EventRecovery.recover always reads the full log). The data-loss regression returns only if a
        // mid-run/periodic checkpoint AND a checkpoint-bounded replay are present together. Not every
        // checkpoint is backed by truncation or compaction: a clean stop that keeps open departures leaves
        // them below its checkpoint. That is safe because replay is full. Compaction removes records from
        // the disk and bounds nothing by the checkpoint. Do NOT re-introduce a periodic/mid-run checkpoint,
        // and do NOT bound replay by one.
        log.info("PersistenceManager constructed for node {} at {} (schedulers idle until startSchedulers())",
                 nodeId, logDirectory);
    }

    /**
     * Start the batch-flush background scheduler.
     * <p>
     * RDR-017 P1: called by {@link com.hellblazer.luciferase.simulation.lifecycle.PersistenceManagerAdapter}
     * ({@code doStart()}) <b>after</b> {@link #recover()} completes, so the scheduler cannot run against an
     * unrecovered WAL. RDR-019 (gate O1): there is no periodic checkpoint scheduler. Idempotent: repeated
     * calls are a no-op.
     */
    public void startSchedulers() {
        if (schedulersStarted.compareAndSet(false, true)) {
            startBatchFlushScheduler();
            // RDR-019 (gate O1): no periodic checkpoint scheduler — see constructor note.
            log.info("PersistenceManager schedulers started for node {}", nodeId);
        }
    }

    /**
     * @return whether the background schedulers have been started (RDR-017 P1)
     */
    public boolean isSchedulersStarted() {
        return schedulersStarted.get();
    }

    /**
     * @return the number of tasks currently queued on the scheduler executor. Zero before
     *         {@link #startSchedulers()} runs; one once the batch-flush scheduler is scheduled
     *         (RDR-019 removed the periodic checkpoint scheduler — gate O1). Package-private
     *         test-support: the scheduler-relocation regression (RDR-017 P1) uses it to prove no
     *         scheduler is queued in the constructor — catching a re-introduction of any scheduler.
     */
    int scheduledTaskCount() {
        if (executor instanceof java.util.concurrent.ScheduledThreadPoolExecutor stpe) {
            return stpe.getQueue().size();
        }
        return -1;
    }

    /**
     * Log entity departure event.
     *
     * @param entityId Entity being migrated
     * @param sourceBubble Source bubble UUID
     * @param targetBubble Target bubble UUID
     * @throws IOException if log write fails
     */
    public void logEntityDeparture(UUID entityId, UUID sourceBubble, UUID targetBubble) throws IOException {
        Objects.requireNonNull(entityId, "entityId must not be null");
        Objects.requireNonNull(sourceBubble, "sourceBubble must not be null");
        Objects.requireNonNull(targetBubble, "targetBubble must not be null");

        var event = createEvent("ENTITY_DEPARTURE");
        event.put("entityId", entityId.toString());
        event.put("sourceBubble", sourceBubble.toString());
        event.put("targetBubble", targetBubble.toString());
        event.put("state", "MIGRATING_OUT");

        writeAheadLog.append(event);

        log.debug("Logged ENTITY_DEPARTURE: entity={}, source={}, target={}",
                 entityId, sourceBubble, targetBubble);
    }

    /**
     * Log view synchrony acknowledgement.
     *
     * @param entityId Entity being acknowledged
     * @param sourceBubble Source bubble UUID
     * @param success Whether acknowledgement was successful
     * @throws IOException if log write fails
     */
    public void logViewSynchronyAck(UUID entityId, UUID sourceBubble, boolean success) throws IOException {
        Objects.requireNonNull(entityId, "entityId must not be null");
        Objects.requireNonNull(sourceBubble, "sourceBubble must not be null");

        var event = createEvent("VIEW_SYNC_ACK");
        event.put("entityId", entityId.toString());
        event.put("sourceBubble", sourceBubble.toString());
        event.put("success", success);

        writeAheadLog.append(event);

        log.debug("Logged VIEW_SYNC_ACK: entity={}, success={}", entityId, success);
    }

    /**
     * Log deferred physics update.
     *
     * @param entityId Entity being updated
     * @param position Updated position [x, y, z]
     * @param velocity Updated velocity [vx, vy, vz]
     * @throws IOException if log write fails
     */
    public void logDeferredUpdate(UUID entityId, float[] position, float[] velocity) throws IOException {
        Objects.requireNonNull(entityId, "entityId must not be null");
        Objects.requireNonNull(position, "position must not be null");
        Objects.requireNonNull(velocity, "velocity must not be null");

        if (position.length != 3) {
            throw new IllegalArgumentException("position must have 3 components");
        }
        if (velocity.length != 3) {
            throw new IllegalArgumentException("velocity must have 3 components");
        }

        var event = createEvent("DEFERRED_UPDATE");
        event.put("entityId", entityId.toString());
        event.put("position", new float[]{position[0], position[1], position[2]});
        event.put("velocity", new float[]{velocity[0], velocity[1], velocity[2]});

        writeAheadLog.append(event);

        log.debug("Logged DEFERRED_UPDATE: entity={}, pos=[{}, {}, {}]",
                 entityId, position[0], position[1], position[2]);
    }

    /**
     * Log migration commit (critical event - fsync immediately).
     *
     * @param entityId Entity being committed
     * @throws IOException if the write fails, or the force after it. Either way the record is cut back out of the log,
     *                     unless that fails too
     */
    public void logMigrationCommit(UUID entityId) throws IOException {
        Objects.requireNonNull(entityId, "entityId must not be null");
        logMigrationCommit(List.of(entityId));
    }

    /**
     * Log the commit of one migration of several entities, as ONE record: the log holds the commit of all of them or of
     * none. The record is forced to disk before this returns. A commit record in the log is terminal (RDR-019): recovery
     * reads its entities as departed.
     *
     * @param entityIds entities being committed, at least one
     * @throws IOException if the write fails, or the force after it. Either way the record is cut back out of the log;
     *                     if the cut-back fails too it stays there, and this throws a
     *                     {@link WriteAheadLog.RecordLeftInLogException}
     */
    public void logMigrationCommit(Collection<UUID> entityIds) throws IOException {
        // Durably or not at all: the caller rolls back when this throws, so the record must not stay.
        writeAheadLog.appendDurably(migrationOutcome("MIGRATION_COMMIT", entityIds));
        log.debug("Logged MIGRATION_COMMIT: {} entities (fsynced)", entityIds.size());
    }

    /**
     * @return whether the record of that failure is still in the log. Every later write, rotation or close tries to cut
     * it out first.
     */
    public boolean stillInLog(WriteAheadLog.RecordLeftInLogException failure) {
        return writeAheadLog.stillInLog(failure);
    }

    /**
     * Log the rollback of a migration, as one record, forced to disk: the departures it names are not moves, neither
     * completed nor open, and a commit record before it is cancelled.
     *
     * @param entityIds entities whose departure is cancelled, at least one
     * @throws IOException if the write fails: the record is then not in the log (unless the cut-back also fails) and the
     *                     departures stay open. Or if the force after it fails: the record is then in the log, where
     *                     recovery reads it, but a power loss may lose it
     */
    public void logMigrationAbort(Collection<UUID> entityIds) throws IOException {
        // Written, then forced, not appendDurably: the rollback happens whatever this throws, so a record that could not
        // be forced is still better left in the file.
        writeAheadLog.append(migrationOutcome("MIGRATION_ABORT", entityIds));
        writeAheadLog.flush();
        log.debug("Logged MIGRATION_ABORT: {} entities (fsynced)", entityIds.size());
    }

    private Map<String, Object> migrationOutcome(String type, Collection<UUID> entityIds) {
        Objects.requireNonNull(entityIds, "entityIds must not be null");
        if (entityIds.isEmpty()) {
            throw new IllegalArgumentException("entityIds must not be empty");
        }

        var event = createEvent(type);
        event.put("entityIds", entityIds.stream().map(UUID::toString).toList());
        return event;
    }

    /**
     * Force everything logged so far to disk.
     *
     * @throws IOException if the force fails
     */
    public void force() throws IOException {
        writeAheadLog.flush();
    }

    /**
     * Create recovery checkpoint.
     *
     * @throws IOException if checkpoint creation fails
     */
    public void checkpoint() throws IOException {
        // RDR-019 Gap 4 (Luciferase-punhr): source the checkpoint sequence from the WAL's restored
        // global high-water mark, NOT a session-local counter that resets to 0 on each restart. A
        // reset counter checkpoints below the true high-water, silently bounding recovery replay and
        // dropping durably-logged events.
        var seq = writeAheadLog.getSequence();
        var timestamp = Instant.ofEpochMilli(clock.currentTimeMillis());

        writeAheadLog.checkpoint(seq, timestamp);

        log.info("Checkpoint created: seq={}, timestamp={}", seq, timestamp);
    }

    /**
     * Recover state from log.
     *
     * @return Recovered state with events and metadata
     * @throws IOException if recovery fails
     */
    public RecoveredState recover() throws IOException {
        if (!recoveryInProgress.compareAndSet(false, true)) {
            throw new IllegalStateException("Recovery already in progress");
        }

        try {
            var recovery = new EventRecovery(writeAheadLog.logDirectory, recoverySink);
            var recovered = recovery.recover(nodeId);

            log.info("Recovery completed: {} events replayed, {} skipped, {} corrupt WAL lines",
                    recovered.totalEventsReplayed(), recovered.skippedEvents(), recovered.skippedCorrupt());

            return recovered;
        } finally {
            recoveryInProgress.set(false);
        }
    }

    /**
     * Compact the write-ahead log: bound replay cost by pruning whole, completed migration cycles
     * (a {@code ENTITY_DEPARTURE} and the {@code MIGRATION_COMMIT} or {@code MIGRATION_ABORT} that closes it) from the
     * retained log, while guaranteeing no open migration is ever dropped.
     * <p>
     * <b>RDR-019 Phase 2 (gate S2) crash-safety contract</b> — the implementation (Luciferase-0ejd2) MUST:
     * <ul>
     *   <li><b>Seal the active segment first</b> (roll to a fresh segment) and then compact ONLY sealed
     *       segments — never rewrite the live segment the batch-flush scheduler is appending to
     *       (concurrent-write data loss).</li>
     *   <li>Prune only closed migration cycles per entity — never an open {@code DEPARTURE}, one with no later
     *       {@code COMMIT} or {@code ABORT} (an entity that re-migrates keeps its open cycle).</li>
     *   <li>Retain non-migration event types ({@code DEFERRED_UPDATE}, {@code VIEW_SYNC_ACK}, consensus)
     *       conservatively (gate O3).</li>
     *   <li><b>Gate S1 (Luciferase-gg28h) — ACCEPTED GAP, no recency watermark.</b> Completed pairs are
     *       pruned regardless of recency. Per RDR-019 gate S1 decision B this is benign: a pruned entity
     *       is owned at the target (no ownership violation); only source-side ghost adjacency tracking is
     *       lost, and that is re-derivable by the neighbor layer. The seal boundary provides a natural
     *       buffer (the active segment, holding the most recent events, is never compacted). If a workload
     *       ever needs recently-departed pairs retained, add an age/sequence watermark here (gg28h).</li>
     *   <li>Be crash-safe via write-new-then-rename.</li>
     * </ul>
     *
     * @return statistics describing the compaction
     * @throws IOException if compaction I/O fails
     */
    public WriteAheadLog.CompactionStats compact() throws IOException {
        return writeAheadLog.compactCompletedMigrations();
    }

    // ========== Consensus Event Logging (Phase 7G Day 3.2) ==========

    /**
     * Log consensus election start event.
     *
     * @param candidateId UUID of the candidate starting election
     * @param term Election term number
     * @throws IOException if logging fails
     */
    public void logElectionStart(UUID candidateId, long term) throws IOException {
        Objects.requireNonNull(candidateId, "candidateId must not be null");

        var event = createEvent("ELECTION_START");
        event.put("candidateId", candidateId.toString());
        event.put("term", term);

        writeAheadLog.append(event);

        log.debug("Election start logged: candidate={}, term={}", candidateId, term);
    }

    /**
     * Log vote cast by node.
     *
     * @param voterId UUID of node casting vote
     * @param candidateId UUID of candidate receiving vote
     * @param term Election term
     * @param vote true if vote granted, false if denied
     * @throws IOException if logging fails
     */
    public void logVoteCast(UUID voterId, UUID candidateId, long term, boolean vote) throws IOException {
        Objects.requireNonNull(voterId, "voterId must not be null");
        Objects.requireNonNull(candidateId, "candidateId must not be null");

        var event = createEvent("VOTE_CAST");
        event.put("voterId", voterId.toString());
        event.put("candidateId", candidateId.toString());
        event.put("term", term);
        event.put("vote", vote);

        writeAheadLog.append(event);

        log.debug("Vote cast logged: voter={}, candidate={}, term={}, vote={}", voterId, candidateId, term, vote);
    }

    /**
     * Log leader election completion.
     *
     * @param leaderId UUID of elected leader
     * @param term Election term
     * @throws IOException if logging fails
     */
    public void logLeaderElected(UUID leaderId, long term) throws IOException {
        Objects.requireNonNull(leaderId, "leaderId must not be null");

        var event = createEvent("LEADER_ELECTED");
        event.put("leaderId", leaderId.toString());
        event.put("term", term);

        writeAheadLog.append(event);

        log.info("Leader elected logged: leader={}, term={}", leaderId, term);
    }

    /**
     * Log term number increment.
     *
     * @param term New term number
     * @throws IOException if logging fails
     */
    public void logTermIncrement(long term) throws IOException {
        var event = createEvent("TERM_INCREMENT");
        event.put("term", term);

        writeAheadLog.append(event);

        log.debug("Term increment logged: term={}", term);
    }

    /**
     * Clean-shutdown close (RDR-017 P3, gate O1): checkpoint at the current sequence, compact the log to what is still
     * open, then close. The log is truncated when nothing is open.
     * <p>
     * <b>Why this is safe under RDR-019 full-replay.</b> Recovery always FULL-replays the retained log
     * (it does NOT skip pre-checkpoint events), so the checkpoint bounds nothing: what a clean stop removes is removed
     * from disk. The checkpoint metadata survives to carry the high-water sequence forward
     * (see {@link WriteAheadLog#truncate()} / {@code restoreSequenceCounter}).
     * <p>
     * <b>Retention semantics.</b> A clean shutdown drops every closed migration and every other record, and keeps only
     * departures that no commit or abort record closed: with the migrator drained first (RDR-017 P2) those come from an
     * earlier run that died in the middle of a move, or from a rollback whose abort could not be written. With none, the
     * log is left empty and the next start recovers nothing. This is distinct from {@link #close()} (the crash-safe
     * path), which flushes and closes WITHOUT checkpoint or compaction so a crash retains the full WAL tail for
     * recovery. Use this from the lifecycle stop path; use {@link #close()} on abort/error paths.
     * <p>
     * If a failed record is still in the log and cannot be cut out, nothing is checkpointed or compacted: this closes
     * as {@link #close()} does, after an ERROR.
     * <p>
     * A stop whose checkpoint or compaction fails closes the manager all the same, and then throws.
     * <p>
     * Idempotent: a no-op if the manager is already closed.
     *
     * @throws IOException if checkpoint, truncate, or close fails; a failure to close after one of the others is
     *                     suppressed in it
     */
    public void closeClean() throws IOException {
        if (closed.get()) {
            return;
        }
        try (Closeable closing = this::close) {
            if (!writeAheadLog.cutBackFailedRecord()) {
                // Nothing further is written, so that the failed record stays the last one in the log.
                log.error("Node {} is stopping with a failed record in its log; not compacting", nodeId);
                return;
            }
            checkpoint();
            writeAheadLog.truncateKeepingOpenDepartures();
        }
    }

    /**
     * Crash-safe close: flush and close WITHOUT checkpoint/truncate, so a crash retains the full WAL for
     * recovery. For clean lifecycle shutdown use {@link #closeClean()} (checkpoint + truncate compaction).
     *
     * @throws IOException if the flush or the log's close fails. The log is closed either way; when both fail, the
     *                     second is suppressed in the first
     */
    @Override
    public void close() throws IOException {
        // Idempotent (RDR-017 P1): the corrupt-WAL abort path closes the PM from doStart(), and a
        // caller's finally block may close again — a second close must not throw "WAL is closed".
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        log.info("Shutting down PersistenceManager for node {}", nodeId);

        // Shutdown executor
        executor.shutdown();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }

        // Final flush and close WAL
        try (var wal = writeAheadLog) {
            if (wal.cutBackFailedRecord()) {
                wal.flush();
            }
        }

        log.info("PersistenceManager closed for node {}", nodeId);
    }

    /** The log this manager writes, for tests that inject faults into it. */
    WriteAheadLog writeAheadLog() {
        return writeAheadLog;
    }

    // ========== Private Helper Methods ==========

    private Map<String, Object> createEvent(String type) {
        var event = new HashMap<String, Object>();
        event.put("version", 1);
        event.put("timestamp", Instant.ofEpochMilli(clock.currentTimeMillis()).toString());
        event.put("type", type);
        return event;
    }

    private void startBatchFlushScheduler() {
        executor.scheduleAtFixedRate(this::batchFlush, BATCH_FLUSH_INTERVAL_MS, BATCH_FLUSH_INTERVAL_MS,
                                     TimeUnit.MILLISECONDS);
    }

    /**
     * One tick of the batch-flush scheduler. An exception does not end the schedule, and is reported by
     * {@link PeriodicTask}: once, then counted, so that it does not bury the ERROR naming the entities of a commit in
     * doubt. A changed {@code IOException}, or another commit left in the log, is reported at once. An
     * {@link Error} is logged and does end the schedule. A tick that meets the closed log of a closed manager is not
     * reported. {@link #close()} flushes and throws what fails, except when the log holds a failed record that cannot
     * be cut out: it then does not flush, and {@link WriteAheadLog#close()} logs the ERROR.
     */
    void batchFlush() {
        batchFlushTask.run();
    }

    /**
     * Size-based compaction trigger (RDR-019 Phase 2, item 4). When the retained log grows beyond
     * {@link #compactionThresholdBytes}, run {@link #compact()} to prune completed migration cycles and
     * bound replay. Disabled when the threshold is {@code <= 0}. Invoked from the batch-flush scheduler,
     * so it runs on the same single scheduler thread (never concurrently with itself); {@code compact()}
     * seals the active segment and is synchronized on the WAL, so it is safe against in-flight appends
     * (gate S2). A clean shutdown compacts maximally in {@code closeClean()}: all but the open departures goes.
     */
    private void maybeCompact() {
        var threshold = compactionThresholdBytes;
        if (threshold <= 0) {
            return;
        }
        var retained = writeAheadLog.retainedLogBytes();
        if (retained < threshold) {
            return;
        }
        // Churn guard: if the previous attempt found nothing prunable (e.g. the log is all in-flight
        // migrations) and the log has not grown since, do NOT compact again — each compact() seals
        // (rotates) the active segment, so a repeating no-op trigger would create an empty segment every
        // batch-flush tick, exhausting inodes. Re-arm only once new events grow the log past that mark.
        if (suppressCompactionUntilBytes > 0 && retained <= suppressCompactionUntilBytes) {
            return;
        }
        // A failed attempt has already sealed a segment, so the next one waits a minute
        if (clock.currentTimeMillis() < compactionRetryAtMs) {
            return;
        }
        try {
            var stats = writeAheadLog.compactCompletedMigrations();
            compactionFailures.succeeded();
            if (stats.prunedEvents() > 0) {
                suppressCompactionUntilBytes = 0;
                log.info("Auto-compaction (size trigger) for node {}: pruned {} events, retained {}",
                         nodeId, stats.prunedEvents(), stats.retainedEvents());
            } else {
                // Nothing prunable now; suppress until the log grows beyond its current size.
                suppressCompactionUntilBytes = writeAheadLog.retainedLogBytes();
            }
        } catch (IOException | RuntimeException e) {
            // As for the flush: an unchecked exception against the closed log is only the manager shutting down
            if (!(e instanceof IOException) && writeAheadLog.isClosed()) {
                log.debug("Auto-compaction for node {} met the closed log", nodeId, e);
                return;
            }
            compactionRetryAtMs = clock.currentTimeMillis() + FailureLog.REPORT_INTERVAL_MS;
            compactionFailures.failed(e);
        }
    }

    /**
     * Set the retained-log byte threshold that triggers automatic compaction from the batch-flush
     * scheduler. {@code <= 0} disables the size trigger (explicit {@link #compact()} still works).
     *
     * @param bytes threshold in bytes (default {@value #DEFAULT_COMPACTION_THRESHOLD_BYTES})
     */
    public void setCompactionThresholdBytes(long bytes) {
        this.compactionThresholdBytes = bytes;
    }

}
