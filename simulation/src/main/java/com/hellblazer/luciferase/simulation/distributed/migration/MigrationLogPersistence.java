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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.*;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Write-Ahead Log (WAL) for crash recovery of in-flight migrations.
 * <p>
 * Persists migration transactions using JSONL format (one JSON object per line):
 * - Location: `.luciferase/migration-wal/<processId>/transactions.jsonl`
 * - Atomic writes: Write to temp file, fsync, then rename to prevent corruption
 * - Bounded memory: Only loads incomplete transactions (PREPARE state)
 * - No compaction: the file only grows. Every read ({@code loadIncomplete}, {@code loadOrphaned},
 *   {@code loadRecoveryView}, {@code loadResolutions}) reads and parses the whole file under the read lock, and a
 *   record write waits for a read in progress. A recovery pass reads it once ({@code loadRecoveryView}); the
 *   per-pass limit bounds the transactions processed, not this I/O
 * <p>
 * Protocol:
 * 1. recordPrepare() - Write transaction to WAL at PREPARE phase
 * 2. recordCommit() - Update transaction status to COMMIT (prevents rollback)
 * 3. recordAbort() - Remove transaction from WAL (cleanup)
 * 4. loadIncomplete() - Load only transactions still in PREPARE state for recovery
 * <p>
 * Thread-safe: All methods synchronized with ReentrantReadWriteLock.
 * <p>
 * WAL Format Example:
 * <pre>
 * {"transactionId":"550e8400-e29b-41d4-a716-446655440000","phase":"PREPARE",...}
 * {"transactionId":"550e8400-e29b-41d4-a716-446655440000","phase":"COMMIT",...}
 * </pre>
 * <p>
 * On recovery, only PREPARE entries without matching COMMIT are rolled back.
 *
 * @author hal.hildebrand
 */
public class MigrationLogPersistence {
    private static final Logger log = LoggerFactory.getLogger(MigrationLogPersistence.class);
    private static final String WAL_DIR_PREFIX = ".luciferase/migration-wal";
    private static final String WAL_FILE_NAME = "transactions.jsonl";

    private final Path walDirectory;
    private final Path walFile;
    private final ObjectMapper mapper;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private FileChannel channel;
    // The last resolution record of each transaction, built by the first resolutionOf call and kept current by the
    // record* methods; null until then. Guarded by the lock (Luciferase-jv5rh)
    private Map<UUID, TransactionState.MigrationPhase> resolutionIndex;

    /**
     * Create a new MigrationLogPersistence instance.
     * <p>
     * Initializes WAL directory and opens writer for append-only operations.
     *
     * @param processId Process UUID (used for WAL directory isolation)
     * @throws IOException If directory creation or file open fails
     */
    public MigrationLogPersistence(UUID processId) throws IOException {
        this(processId, Path.of(WAL_DIR_PREFIX));
    }

    /**
     * Create a new MigrationLogPersistence instance with custom base directory (for testing).
     * <p>
     * Initializes WAL directory and opens writer for append-only operations.
     *
     * @param processId  Process UUID (used for WAL directory isolation)
     * @param baseDir    Base directory for WAL (defaults to .luciferase/migration-wal)
     * @throws IOException If directory creation or file open fails
     */
    protected MigrationLogPersistence(UUID processId, Path baseDir) throws IOException {
        this.walDirectory = baseDir.resolve(processId.toString());
        this.walFile = walDirectory.resolve(WAL_FILE_NAME);
        this.mapper = new ObjectMapper();

        // Create directory if not exists
        Files.createDirectories(walDirectory);

        // Open an append-mode FileChannel so each WAL record can be fsync'd via force(true)
        // (Luciferase-0frcy.33). PrintWriter.flush() only pushed bytes to the OS page cache and
        // could lose a record on crash; force(true) guarantees the record is on stable storage
        // before the write call returns.
        this.channel = FileChannel.open(walFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                                        StandardOpenOption.APPEND);

        log.debug("MigrationLogPersistence initialized: {}", walFile);
    }

    /**
     * Durably append a single JSONL line to the WAL: write the bytes, then fsync the channel
     * (and its metadata) via {@link FileChannel#force(boolean)} before returning. Caller must
     * hold the write lock.
     */
    private void appendDurable(String json) throws IOException {
        var bytes = (json + System.lineSeparator()).getBytes(StandardCharsets.UTF_8);
        var buf = ByteBuffer.wrap(bytes);
        while (buf.hasRemaining()) {
            channel.write(buf);
        }
        channel.force(true);
    }

    /**
     * Record a transaction in PREPARE phase.
     * <p>
     * Writes transaction to WAL with atomic semantics:
     * - Write to in-memory buffer
     * - Flush to disk
     * - Record is persistent after this call
     *
     * @param state TransactionState to persist
     * @throws IOException If write fails
     */
    public void recordPrepare(TransactionState state) throws IOException {
        if (state.phase() != TransactionState.MigrationPhase.PREPARE) {
            throw new IllegalArgumentException("Expected PREPARE phase, got " + state.phase());
        }

        lock.writeLock().lock();
        try {
            String json = mapper.writeValueAsString(state);
            appendDurable(json);
            log.trace("Recorded PREPARE for transaction {}", state.transactionId());
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Record transaction completion in COMMIT phase.
     * <p>
     * Appends a commit record to WAL. This prevents rollback during recovery
     * (if COMMIT record exists, assume migration succeeded on destination).
     *
     * @param transactionId Transaction UUID to mark as committed
     * @throws IOException If write fails
     */
    public void recordCommit(UUID transactionId) throws IOException {
        lock.writeLock().lock();
        try {
            // Write a minimal commit record (only transactionId and phase)
            String json = String.format(
                "{\"transactionId\":\"%s\",\"phase\":\"COMMIT\"}",
                transactionId
            );
            appendDurable(json);
            noteResolution(transactionId, TransactionState.MigrationPhase.COMMIT);
            log.trace("Recorded COMMIT for transaction {}", transactionId);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Record transaction abortion (cleanup from WAL).
     * <p>
     * Appends an abort record to WAL, marking transaction as fully resolved.
     *
     * @param transactionId Transaction UUID to mark as aborted
     * @throws IOException If write fails
     */
    public void recordAbort(UUID transactionId) throws IOException {
        lock.writeLock().lock();
        try {
            String json = String.format(
                "{\"transactionId\":\"%s\",\"phase\":\"ABORT\"}",
                transactionId
            );
            appendDurable(json);
            noteResolution(transactionId, TransactionState.MigrationPhase.ABORT);
            log.trace("Recorded ABORT for transaction {}", transactionId);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Record that a transaction ended with the entity possibly in no bubble: the rollback failed, or whether
     * the removal happened is unknown (Luciferase-jv5rh). The PREPARE record is kept (it holds the entity's
     * snapshot); this record resolves it as needing an operator, so {@link #loadIncomplete()} no longer
     * returns it and {@link #loadOrphaned()} does.
     *
     * @param transactionId Transaction UUID to mark as orphaned
     * @param reason        Why, for the operator (no quotes or control characters are needed; they are escaped)
     * @throws IOException If write fails
     */
    public void recordOrphaned(UUID transactionId, String reason) throws IOException {
        lock.writeLock().lock();
        try {
            var node = mapper.createObjectNode();
            node.put("transactionId", transactionId.toString());
            node.put("phase", "ORPHANED");
            node.put("reason", reason == null ? "" : reason);
            appendDurable(mapper.writeValueAsString(node));
            noteResolution(transactionId, TransactionState.MigrationPhase.ORPHANED);
            log.trace("Recorded ORPHANED for transaction {}", transactionId);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Record that a transaction's PREPARE is stale: the entity is in exactly one bubble, and it is neither the
     * transaction's source nor its destination, so a later migration or move has already taken it on. The
     * transaction is resolved (it is not incomplete and nothing is rebuilt), and the note says where the entity was
     * found (Luciferase-jv5rh, written by {@link MigrationRecovery}).
     *
     * @param transactionId Transaction UUID to mark as superseded
     * @param note          Where the entity was found, for the operator
     * @throws IOException If write fails
     */
    public void recordSuperseded(UUID transactionId, String note) throws IOException {
        lock.writeLock().lock();
        try {
            var node = mapper.createObjectNode();
            node.put("transactionId", transactionId.toString());
            node.put("phase", "SUPERSEDED");
            node.put("reason", note == null ? "" : note);
            appendDurable(mapper.writeValueAsString(node));
            noteResolution(transactionId, TransactionState.MigrationPhase.SUPERSEDED);
            log.trace("Recorded SUPERSEDED for transaction {}", transactionId);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * The last resolution record of each transaction that has one: COMMIT, ABORT, SUPERSEDED or ORPHANED. A
     * transaction with only a PREPARE record is not in the map. This tells COMMIT from ABORT, which
     * {@link #loadIncomplete()} cannot.
     *
     * @return resolution phase by transaction id
     * @throws IOException If read fails or the WAL has interior corruption (see {@link #loadIncomplete()})
     */
    public Map<UUID, TransactionState.MigrationPhase> loadResolutions() throws IOException {
        lock.readLock().lock();
        try {
            return Map.copyOf(scan().resolutions);
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * The last resolution record of one transaction, without reading the WAL: {@code null} when it has only a
     * PREPARE record. The first call reads the WAL once; after that the answer is kept current by this
     * instance's own {@code record*} calls, which are the only writers of the file. {@link MigrationRecovery}
     * asks it for each transaction after taking the entity, so a transaction another path resolved since the
     * pass read the WAL is not acted on twice.
     *
     * @param transactionId the transaction
     * @return COMMIT, ABORT, SUPERSEDED or ORPHANED, or {@code null}
     * @throws IOException If the first read fails or the WAL has interior corruption
     */
    public TransactionState.MigrationPhase resolutionOf(UUID transactionId) throws IOException {
        lock.readLock().lock();
        try {
            if (resolutionIndex != null) {
                return resolutionIndex.get(transactionId);
            }
        } finally {
            lock.readLock().unlock();
        }
        lock.writeLock().lock();
        try {
            if (resolutionIndex == null) {
                resolutionIndex = new HashMap<>(scan().resolutions);
            }
            return resolutionIndex.get(transactionId);
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** A record* call wrote a resolution; keep the index, if it was built, current. The caller holds the write lock. */
    private void noteResolution(UUID transactionId, TransactionState.MigrationPhase phase) {
        if (resolutionIndex != null) {
            resolutionIndex.put(transactionId, phase);
        }
    }

    /**
     * A transaction recorded as ORPHANED: its PREPARE record and the reason.
     *
     * @param state  The PREPARE record, with the entity's snapshot
     * @param reason Why the coordinator gave the transaction up
     */
    public record OrphanedTransaction(TransactionState state, String reason) {
    }

    /**
     * What recovery needs from the WAL, from one read of it: the open transactions and the orphaned ones.
     *
     * @param incomplete transactions with a PREPARE record and no resolution record
     * @param orphaned   transactions recorded ORPHANED and not later resolved
     */
    public record RecoveryView(List<TransactionState> incomplete, List<OrphanedTransaction> orphaned) {
    }

    /**
     * The open and the orphaned transactions from one read of the WAL. The WAL is read whole each time and has no
     * compaction, so a recovery pass reads it once, here, and not once per list.
     *
     * @return the open and the orphaned transactions
     * @throws IOException If read fails or the WAL has interior corruption (see {@link #loadIncomplete()})
     */
    public RecoveryView loadRecoveryView() throws IOException {
        lock.readLock().lock();
        try {
            var scan = scan();
            return new RecoveryView(incompleteOf(scan), orphanedOf(scan));
        } finally {
            lock.readLock().unlock();
        }
    }

    /**
     * The transactions recorded as ORPHANED and not later resolved by an ABORT or COMMIT record: the ones an
     * operator, or {@link MigrationRecovery} when a bubble can take the entity, has still to settle.
     *
     * @return orphaned transactions with their PREPARE records
     * @throws IOException If read fails or the WAL has interior corruption (see {@link #loadIncomplete()})
     */
    public List<OrphanedTransaction> loadOrphaned() throws IOException {
        lock.readLock().lock();
        try {
            return orphanedOf(scan());
        } finally {
            lock.readLock().unlock();
        }
    }

    private static List<OrphanedTransaction> orphanedOf(Scan scan) {
        var result = new ArrayList<OrphanedTransaction>();
        for (var entry : scan.orphaned.entrySet()) {
            var state = scan.transactions.get(entry.getKey());
            if (state != null && !scan.completed.contains(entry.getKey())) {
                result.add(new OrphanedTransaction(state, entry.getValue()));
            }
        }
        return result;
    }

    private static List<TransactionState> incompleteOf(Scan scan) {
        // Only PREPARE transactions with no COMMIT, ABORT, SUPERSEDED or ORPHANED record
        var incomplete = new ArrayList<TransactionState>();
        for (var entry : scan.transactions.entrySet()) {
            if (!scan.completed.contains(entry.getKey()) && !scan.orphaned.containsKey(entry.getKey())) {
                incomplete.add(entry.getValue());
            }
        }
        return incomplete;
    }

    /** What one pass over the WAL found. */
    private record Scan(Map<UUID, TransactionState> transactions, Set<UUID> completed, Map<UUID, String> orphaned,
                        Map<UUID, TransactionState.MigrationPhase> resolutions) {
    }

    /**
     * Load incomplete transactions from WAL for crash recovery.
     * <p>
     * Scans WAL and returns only transactions in PREPARE state that don't have
     * a corresponding COMMIT, ABORT or ORPHANED record. These are the transactions that
     * {@link MigrationRecovery} has still to settle.
     * <p>
     * Recovery strategy: a PREPARE-only transaction does not say where the entity is, so it is not rolled back
     * on the WAL's word alone. {@link MigrationRecovery} asks the local bubbles' stores which of them holds the
     * entity and writes the COMMIT, ABORT or ORPHANED record that settles it, rebuilding the entity at the source
     * from the PREPARE snapshot only when no store holds it. A transaction with a COMMIT, ABORT or ORPHANED
     * record is not returned here.
     * <p>
     * Torn-tail vs mid-corruption discipline (mirrors WalLogReader, Luciferase-7wzml.198):
     * A malformed <em>final</em> physical line is tolerated as an expected crash-flush artifact
     * (the process died mid-write on the last append). Any malformed line that is <em>not</em>
     * the final physical line is interior corruption — silently skipping it would drop
     * recovery-critical PREPARE records (RDR-004-class silent data loss). Such interior
     * corruption causes this method to throw {@link IOException} so the operator is forced to
     * intervene before recovery proceeds.
     *
     * @return List of incomplete transactions (PREPARE state)
     * @throws IOException If read fails, or if an interior (non-final) malformed line is found
     */
    public List<TransactionState> loadIncomplete() throws IOException {
        lock.readLock().lock();
        try {
            var scan = scan();
            var incomplete = incompleteOf(scan);
            // Every recovery pass reads the WAL: say so at INFO only when it found something
            if (incomplete.isEmpty()) {
                log.debug("WAL read: no incomplete transactions (total: {}, completed: {}, orphaned: {})",
                          scan.transactions.size(), scan.completed.size(), scan.orphaned.size());
            } else {
                log.info("Loaded {} incomplete transactions from WAL (total: {}, completed: {}, orphaned: {})",
                         incomplete.size(), scan.transactions.size(), scan.completed.size(), scan.orphaned.size());
            }
            return incomplete;
        } finally {
            lock.readLock().unlock();
        }
    }

    /** One pass over the WAL; the caller holds the read lock. */
    private Scan scan() throws IOException {
        {
            var transactions = new HashMap<UUID, TransactionState>();
            var completed = new HashSet<UUID>();
            var orphaned = new HashMap<UUID, String>();
            var resolutions = new HashMap<UUID, TransactionState.MigrationPhase>();

            if (!Files.exists(walFile)) {
                return new Scan(transactions, completed, orphaned, resolutions);  // No WAL file yet
            }

            // Physical-position torn-tail discipline (Luciferase-7wzml.198 S3 fix):
            //
            // A parse failure is a legitimate torn tail ONLY if:
            //   (a) the failed line is the LAST PHYSICAL line in the file, AND
            //   (b) the file does NOT end with a newline (the last write was truncated mid-line).
            //
            // If the file ends with '\n' every line is newline-terminated (complete write), so
            // ANY parse failure is real corruption → throw. If a corrupt line is followed by
            // trailing blank lines it is NOT the last physical line → interior → throw.
            //
            // Using blank-stripped index (i == rawLines.size()-1) was wrong: a mid-file corrupt
            // line followed by trailing blank lines is the last NON-BLANK entry but not the last
            // PHYSICAL line, causing it to be silently tolerated as a torn tail.
            var rawFileBytes = Files.readAllBytes(walFile);
            boolean fileEndsWithNewline = rawFileBytes.length > 0
                && (rawFileBytes[rawFileBytes.length - 1] == '\n'
                    || rawFileBytes[rawFileBytes.length - 1] == '\r');

            // Collect ALL physical non-empty lines (preserving physical order/index).
            // We still need blank-line skipping for empty separator lines, but we track whether
            // a non-blank line is ALSO the last physical line by checking file-ends-with-newline.
            var rawLines = new ArrayList<String>();
            try (var br = new BufferedReader(new FileReader(walFile.toFile(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (!line.isBlank()) {
                        rawLines.add(line);
                    }
                }
            }

            for (int i = 0; i < rawLines.size(); i++) {
                var line = rawLines.get(i);
                // A line qualifies as a torn tail only if it is the last non-blank entry AND
                // the file does not end with a newline (truncated last write). If the file ends
                // with a newline, the write completed; any parse failure is real corruption.
                boolean isLastNonBlankLine = (i == rawLines.size() - 1);
                boolean isTornTailCandidate = isLastNonBlankLine && !fileEndsWithNewline;
                try {
                    // Parse JSON to extract transactionId and phase
                    var jsonObject = mapper.readTree(line);
                    var txnId = UUID.fromString(jsonObject.get("transactionId").asText());
                    var phaseStr = jsonObject.get("phase").asText();
                    var phase = TransactionState.MigrationPhase.valueOf(phaseStr);

                    if (phase == TransactionState.MigrationPhase.PREPARE) {
                        // Full transaction record
                        var state = mapper.treeToValue(jsonObject, TransactionState.class);
                        transactions.put(txnId, state);
                    } else if (phase == TransactionState.MigrationPhase.COMMIT ||
                               phase == TransactionState.MigrationPhase.ABORT ||
                               phase == TransactionState.MigrationPhase.SUPERSEDED) {
                        // Mark as completed/aborted/superseded
                        completed.add(txnId);
                        resolutions.put(txnId, phase);
                    } else if (phase == TransactionState.MigrationPhase.ORPHANED) {
                        var reason = jsonObject.get("reason");
                        orphaned.put(txnId, reason == null ? "" : reason.asText());
                        resolutions.put(txnId, phase);
                    }
                } catch (Exception e) {
                    if (isTornTailCandidate) {
                        // Torn tail — process crashed mid-write on the last append (file not
                        // newline-terminated, so the last write was truncated). This is an
                        // expected artifact of append-only logs; do not count as corruption.
                        log.debug("Ignoring torn tail at {}:{} (likely crash-flush truncation) - {}",
                                  walFile, i + 1, e.getMessage());
                    } else {
                        // Interior malformed line (or newline-terminated final line): the write
                        // completed (file ends with '\n') but the content is corrupt, OR this
                        // line has valid trailing lines after it. Either way, silently skipping
                        // could drop a recovery-critical PREPARE record — fail loud.
                        throw new IOException(
                            "Interior malformed WAL line at " + walFile + ":" + (i + 1)
                            + " — mid-file corruption detected; recovery aborted to prevent "
                            + "silent data loss of in-flight migrations. Cause: " + e.getMessage(), e);
                    }
                }
            }

            return new Scan(transactions, completed, orphaned, resolutions);
        }
    }

    /**
     * Close WAL writer and release resources.
     */
    public void close() {
        lock.writeLock().lock();
        try {
            if (channel != null) {
                try {
                    channel.close();
                } catch (IOException e) {
                    log.warn("Error closing WAL channel {}: {}", walFile, e.getMessage());
                }
                log.debug("MigrationLogPersistence closed: {}", walFile);
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    /**
     * Get the WAL file path (for testing and debugging).
     *
     * @return Path to WAL file
     */
    public Path getWalFile() {
        return walFile;
    }

    /**
     * Get the WAL directory path (for testing and debugging).
     *
     * @return Path to WAL directory
     */
    public Path getWalDirectory() {
        return walDirectory;
    }
}
