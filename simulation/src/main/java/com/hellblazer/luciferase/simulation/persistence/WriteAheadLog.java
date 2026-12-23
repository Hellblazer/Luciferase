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

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hellblazer.luciferase.common.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * WriteAheadLog - Durable event logging to disk (Phase 7G Day 2)
 *
 * Provides append-only log file with thread-safe operations, fsync on critical events,
 * and log rotation by size. Uses JSONL format (JSON Lines) for human readability.
 *
 * LOG FORMAT (JSONL):
 * {"version":1,"timestamp":"2026-01-10T05:47:00Z","type":"ENTITY_DEPARTURE",...}
 * {"version":1,"timestamp":"2026-01-10T05:47:01Z","type":"VIEW_SYNC_ACK",...}
 *
 * DURABILITY:
 * - Every record is written through to the file as it is appended; a write that fails is cut back out of the file
 * - Critical events (migration commit and abort) fsync immediately; the migrator forces its departures
 * - Non-critical events batch fsync every 100ms
 * - Log rotation at 10MB file size; a segment is forced before it is left
 * - Metadata file tracks recovery checkpoints
 *
 * THREAD SAFETY:
 * All operations are thread-safe via synchronized methods on the writer.
 *
 * @author hal.hildebrand
 */
public class WriteAheadLog implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(WriteAheadLog.class);
    private static final long DEFAULT_ROTATION_SIZE = 10 * 1024 * 1024; // 10MB
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final UUID nodeId;
    final Path logDirectory; // package-private for EventRecovery
    private final Path metadataFile;
    private final AtomicBoolean isClosed;
    private final AtomicLong currentSize;
    private final AtomicLong sequenceCounter;  // Event sequence number
    private final long rotationSize;
    private volatile Clock clock = Clock.system();

    private Path currentLogFile;
    // The active segment. A RandomAccessFile, not a channel: an interrupted thread (a migration cancelled by
    // shutdownNow) must still be able to write its abort record, and a channel closes itself under interrupt.
    private RandomAccessFile segment;
    private int rotationCount;
    private volatile Io io = new Io() {
    };

    /** How records reach the disk. A seam for tests that inject a fault at a write or a force. */
    interface Io {
        default void write(DataOutput out, byte[] line) throws IOException {
            out.write(line);
        }

        default void sync(FileDescriptor fd) throws IOException {
            fd.sync();
        }
    }

    void setIo(Io io) {
        this.io = Objects.requireNonNull(io, "io must not be null");
    }

    /**
     * Create WriteAheadLog with default rotation size.
     *
     * @param nodeId Node UUID for log file naming
     * @param logDirectory Directory to store log files
     * @throws IOException if log file cannot be created
     */
    public WriteAheadLog(UUID nodeId, Path logDirectory) throws IOException {
        this(nodeId, logDirectory, DEFAULT_ROTATION_SIZE);
    }

    /**
     * Create WriteAheadLog with custom rotation size.
     *
     * @param nodeId Node UUID for log file naming
     * @param logDirectory Directory to store log files
     * @param rotationSize Size in bytes to trigger rotation
     * @throws IOException if log file cannot be created
     */
    public WriteAheadLog(UUID nodeId, Path logDirectory, long rotationSize) throws IOException {
        this.nodeId = Objects.requireNonNull(nodeId, "nodeId must not be null");
        this.logDirectory = Objects.requireNonNull(logDirectory, "logDirectory must not be null");
        this.rotationSize = rotationSize;
        this.isClosed = new AtomicBoolean(false);
        this.currentSize = new AtomicLong(0);
        this.sequenceCounter = new AtomicLong(0);  // Start sequences at 0
        this.rotationCount = 0;

        // Ensure log directory exists
        Files.createDirectories(logDirectory);

        // Initialize metadata file
        this.metadataFile = logDirectory.resolve("node-" + nodeId + ".meta");

        // Initialize log file
        initializeLogFile();

        log.debug("WriteAheadLog initialized for node {} at {}", nodeId, logDirectory);
    }

    /**
     * Set Clock implementation for deterministic testing.
     *
     * @param clock Clock implementation
     */
    public void setClock(Clock clock) {
        this.clock = clock;
    }

    /**
     * Append event to log (thread-safe).
     * Automatically adds "sequence" field to event for ordering and filtering.
     * <p>
     * The record is written to the file, not forced to disk. It is in the file whole, or, when this throws, not at all.
     *
     * @param event Event data as map
     * @throws IOException if write fails
     * @throws IllegalStateException if log is closed
     */
    public synchronized void append(Map<String, Object> event) throws IOException {
        write(event, false);
    }

    /**
     * {@link #append(Map)}, forced to disk before it returns. When this throws, the record is not in the file.
     *
     * @param event Event data as map
     * @throws IOException if the write or the force fails
     */
    public synchronized void appendDurably(Map<String, Object> event) throws IOException {
        write(event, true);
    }

    private void write(Map<String, Object> event, boolean durably) throws IOException {
        Objects.requireNonNull(event, "event must not be null");
        checkNotClosed();

        // Add sequence number to event (1-indexed)
        var sequence = sequenceCounter.incrementAndGet();
        event.put("sequence", sequence);

        // Serialize event to JSON line
        var line = (MAPPER.writeValueAsString(event) + System.lineSeparator()).getBytes(StandardCharsets.UTF_8);

        var before = segment.length();
        try {
            segment.seek(before);
            io.write(segment, line);
            if (durably) {
                sync();
            }
        } catch (IOException e) {
            // Half a line would be glued to the next record, and a record the caller was told had failed would be
            // replayed as done.
            try {
                segment.setLength(before);
            } catch (IOException truncation) {
                e.addSuppressed(truncation);
                log.error("A failed record could not be cut back out of {}", currentLogFile, truncation);
            }
            throw e;
        }
        currentSize.addAndGet(line.length);

        // Check if rotation needed. The record is written: a rotation that fails must not report it as failed.
        if (currentSize.get() >= rotationSize) {
            try {
                rotate();
            } catch (IOException e) {
                log.warn("Log rotation failed for node {}; still writing to {}", nodeId, currentLogFile, e);
            }
        }
    }

    /**
     * Force fsync to disk (thread-safe).
     *
     * @throws IOException if flush fails
     */
    public synchronized void flush() throws IOException {
        checkNotClosed();
        sync();
    }

    private void sync() throws IOException {
        var startTime = clock.nanoTime();
        io.sync(segment.getFD());
        var elapsed = clock.nanoTime() - startTime;
        log.trace("fsync completed in {}ns", elapsed);
    }

    /**
     * The current global event sequence (high-water mark).
     * <p>
     * This is the authoritative sequence counter, restored from the persisted log (and checkpoint
     * metadata) on construction via {@link #restoreSequenceCounter()} so it remains monotonic across
     * process restarts. RDR-019 Gap 4: {@link PersistenceManager#checkpoint()} must source the
     * checkpoint sequence from this value, NOT from a session-local counter that resets to 0 on each
     * restart (a reset counter checkpoints below the true high-water, silently bounding recovery
     * replay and dropping durably-logged events).
     *
     * @return the highest sequence number assigned so far (0 if no events have ever been appended)
     */
    public long getSequence() {
        return sequenceCounter.get();
    }

    /**
     * Total bytes across all retained log segments for this node (sealed + active). Used by the
     * size-based compaction trigger (RDR-019 Phase 2). Returns 0 if the directory cannot be listed.
     *
     * @return summed size in bytes of all {@code node-<id>*.log} segments
     */
    public long retainedLogBytes() {
        try {
            long total = 0;
            for (var seg : findLogFiles()) {
                total += Files.size(seg);
            }
            return total;
        } catch (IOException e) {
            log.warn("Failed to measure retained log bytes for node {}", nodeId, e);
            return 0;
        }
    }

    /**
     * Mark recovery checkpoint in metadata file.
     *
     * @param sequenceNumber Sequence number for checkpoint
     * @param timestamp Checkpoint timestamp
     * @throws IOException if metadata write fails
     */
    public synchronized void checkpoint(long sequenceNumber, Instant timestamp) throws IOException {
        checkNotClosed();

        var metadata = new HashMap<String, Object>();
        metadata.put("sequenceNumber", sequenceNumber);
        metadata.put("timestamp", timestamp.toString());
        metadata.put("nodeId", nodeId.toString());

        var json = MAPPER.writeValueAsString(metadata);
        Files.writeString(metadataFile, json, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);

        log.debug("Checkpoint created: seq={}, timestamp={}", sequenceNumber, timestamp);
    }

    /**
     * Rotate to new log file (thread-safe). The segment being left is forced to disk first: nothing forces it later.
     * When this throws, the log keeps writing to the segment it was on.
     *
     * @throws IOException if rotation fails
     */
    public synchronized void rotate() throws IOException {
        checkNotClosed();

        sync();
        var next = logDirectory.resolve("node-" + nodeId + "-" + (rotationCount + 1) + ".log");
        var opened = new RandomAccessFile(next.toFile(), "rw");
        var left = segment;
        segment = opened;
        rotationCount++;
        currentLogFile = next;
        currentSize.set(0);
        left.close();

        log.debug("Log rotated to {}", currentLogFile);
    }

    /**
     * Read all events from log files (for recovery).
     *
     * @return List of all events in log order
     * @throws IOException if read fails
     */
    public List<Map<String, Object>> readAllEvents() throws IOException {
        var events = new ArrayList<Map<String, Object>>();

        // Find all log files for this node
        var logFiles = findLogFiles();

        // Read each log file in order
        for (var logFile : logFiles) {
            events.addAll(readLogFile(logFile));
        }

        return events;
    }

    /**
     * Read events since specific sequence number.
     * Returns events with sequence > sequenceNumber (exclusive).
     *
     * @param sequenceNumber Starting sequence number (exclusive)
     * @return List of events after sequence number
     * @throws IOException if read fails
     */
    public List<Map<String, Object>> readEventsSince(long sequenceNumber) throws IOException {
        var allEvents = readAllEvents();
        var filtered = new ArrayList<Map<String, Object>>();

        for (var event : allEvents) {
            var eventSeq = event.get("sequence");
            if (eventSeq instanceof Number) {
                var seq = ((Number) eventSeq).longValue();
                if (seq > sequenceNumber) {
                    filtered.add(event);
                }
            }
        }

        return filtered;
    }

    /**
     * Close log and release resources (thread-safe).
     *
     * @throws IOException if close fails
     */
    @Override
    public synchronized void close() throws IOException {
        if (isClosed.compareAndSet(false, true)) {
            if (segment != null) {
                segment.close();
                segment = null;
            }
            log.debug("WriteAheadLog closed for node {}", nodeId);
        }
    }

    // ========== Private Helper Methods ==========

    private void initializeLogFile() throws IOException {
        // Find existing log files or create new one
        var logFiles = findLogFiles();

        if (logFiles.isEmpty()) {
            // No existing logs, create new one
            currentLogFile = logDirectory.resolve("node-" + nodeId + ".log");
            segment = new RandomAccessFile(currentLogFile.toFile(), "rw");
            currentSize.set(0);
        } else {
            // Use most recent log file
            currentLogFile = logFiles.get(logFiles.size() - 1);
            segment = new RandomAccessFile(currentLogFile.toFile(), "rw");
            repairTornTail();
            currentSize.set(segment.length());

            // Set rotation count from file name (robust against UUID hyphens)
            rotationCount = rotationSuffix(currentLogFile);
        }

        // Restore sequence counter from existing log content so sequence numbers remain
        // globally monotonic across process restarts (otherwise they restart at 1,2,3...
        // and collide with prior runs, breaking readEventsSince filtering).
        restoreSequenceCounter();
    }

    /**
     * A process that died while writing leaves a last line with no end. The next record would be appended to it, and
     * the two together are mid-file corruption that stops every later recovery. A complete record gets its end of line;
     * anything else is cut off, as recovery ignores it anyway.
     */
    private void repairTornTail() throws IOException {
        var length = segment.length();
        if (length == 0) {
            return;
        }
        segment.seek(length - 1);
        if (segment.read() == '\n') {
            return;
        }
        var bytes = Files.readAllBytes(currentLogFile);
        var start = bytes.length;
        while (start > 0 && bytes[start - 1] != '\n') {
            start--;
        }
        try {
            MAPPER.readValue(bytes, start, bytes.length - start, new TypeReference<Map<String, Object>>() {});
            segment.seek(length);
            segment.write(System.lineSeparator().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            log.warn("Cutting a torn last record off {} ({} bytes)", currentLogFile, bytes.length - start);
            segment.setLength(start);
        }
        segment.getFD().sync();
    }

    /**
     * Scan all existing log files for this node and initialize the sequence counter to the
     * highest persisted sequence number, so subsequently-appended events continue the
     * monotonic sequence rather than colliding with prior-run sequence numbers.
     */
    private void restoreSequenceCounter() {
        long maxSequence = 0;
        try {
            for (var event : readAllEvents()) {
                var seq = event.get("sequence");
                if (seq instanceof Number n) {
                    maxSequence = Math.max(maxSequence, n.longValue());
                }
            }
        } catch (IOException e) {
            log.warn("Failed to scan existing log for sequence restoration on node {}; starting at 0", nodeId, e);
            return;
        }
        // RDR-017 P3 (gate O1): a clean shutdown checkpoints then truncates the log files, so after a
        // clean restart the logs are empty but the checkpoint .meta still records the high-water
        // sequence. Seed from max(log max, checkpoint seq) so newly-appended events continue PAST the
        // checkpoint rather than restarting at 1 and colliding below it (which readEventsSince would
        // then silently filter out on the next recovery).
        maxSequence = Math.max(maxSequence, readCheckpointSequence());
        sequenceCounter.set(maxSequence);
        if (maxSequence > 0) {
            log.debug("Restored WAL sequence counter to {} for node {}", maxSequence, nodeId);
        }
    }

    /**
     * Read the checkpoint sequence number from the metadata file, or 0 if none exists / unreadable.
     */
    private long readCheckpointSequence() {
        if (!Files.exists(metadataFile)) {
            return 0L;
        }
        try {
            var json = Files.readString(metadataFile);
            var meta = MAPPER.readValue(json, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
            var seq = meta.get("sequenceNumber");
            return seq instanceof Number n ? n.longValue() : 0L;
        } catch (IOException e) {
            log.warn("Failed to read checkpoint metadata for node {}; sequence seed from log only", nodeId, e);
            return 0L;
        }
    }

    /**
     * Truncate the write-ahead log: delete all log segment files and start an empty base log, retaining
     * the checkpoint metadata. RDR-017 P3 (gate O1) clean-shutdown compaction — called by
     * {@code PersistenceManager.closeClean()} after a head-sequence checkpoint. Under RDR-019 full-replay
     * semantics, recovery replays the ENTIRE retained log (it does not skip pre-checkpoint events);
     * discarding the segments here is safe because it leaves the log <em>empty</em>, so the next start's
     * full replay reads zero events — not because recovery would skip them. The high-water sequence
     * survives in the checkpoint metadata (see {@link #readCheckpointSequence()}), so a later restart
     * continues the monotonic sequence rather than restarting at 1 and colliding below the checkpoint.
     *
     * @throws IOException if segment deletion or base-log recreation fails
     */
    public synchronized void truncate() throws IOException {
        checkNotClosed();

        segment.close();

        for (var logFile : findLogFiles()) {
            Files.deleteIfExists(logFile);
        }

        rotationCount = 0;
        currentLogFile = logDirectory.resolve("node-" + nodeId + ".log");
        segment = new RandomAccessFile(currentLogFile.toFile(), "rw");
        currentSize.set(0);

        log.info("WriteAheadLog truncated for node {} (clean-shutdown compaction)", nodeId);
    }

    /**
     * {@link #truncate()} that keeps the departures no commit or abort record has closed: a move that nobody finished,
     * from a run that died in the middle of it or could not write its abort, is still open after a clean stop. With none
     * open this is {@code truncate()}. A log with a corrupt line is left as it is, for recovery to refuse.
     *
     * @throws IOException if the log cannot be read or rewritten
     */
    public synchronized void truncateKeepingOpenDepartures() throws IOException {
        checkNotClosed();

        var logFiles = findLogFiles();
        var lastClose = new HashMap<String, Integer>();
        var open = new ArrayList<Map<String, Object>>();
        try {
            forEachEvent(logFiles, (position, event) -> noteClose(lastClose, position, event));
            forEachEvent(logFiles, (position, event) -> {
                if ("ENTITY_DEPARTURE".equals(event.get("type")) && !closedDeparture(lastClose, position, event)) {
                    open.add(event);
                }
            });
        } catch (CompactionAbortException e) {
            log.warn("WriteAheadLog for node {} not truncated: {}", nodeId, e.getMessage());
            return;
        }
        if (open.isEmpty()) {
            truncate();
            return;
        }

        // Over the newest segment, so that a crash before the older ones are deleted replays them first.
        var tempFile = logDirectory.resolve("node-" + nodeId + ".compact.tmp");
        try (var out = new RandomAccessFile(tempFile.toFile(), "rw")) {
            out.setLength(0);
            for (var event : open) {
                out.write((MAPPER.writeValueAsString(event) + System.lineSeparator()).getBytes(StandardCharsets.UTF_8));
            }
            out.getFD().sync();
        }
        segment.close();
        publish(tempFile, currentLogFile);
        for (var logFile : logFiles) {
            if (!logFile.equals(currentLogFile)) {
                Files.deleteIfExists(logFile);
            }
        }
        segment = new RandomAccessFile(currentLogFile.toFile(), "rw");
        currentSize.set(segment.length());

        log.warn("WriteAheadLog truncated for node {}, keeping {} open departure(s)", nodeId, open.size());
    }

    private static void publish(Path tempFile, Path target) throws IOException {
        try {
            Files.move(tempFile, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(tempFile, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** The entities a record is about: {@code entityId}, or {@code entityIds} for a whole migration's record. */
    static List<String> entityIds(Map<String, Object> event) {
        if (event.get("entityIds") instanceof List<?> list) {
            return list.stream().map(String::valueOf).toList();
        }
        var single = event.get("entityId");
        return single == null ? List.of() : List.of(single.toString());
    }

    private static boolean closesMoves(Map<String, Object> event) {
        var type = event.get("type");
        return "MIGRATION_COMMIT".equals(type) || "MIGRATION_ABORT".equals(type);
    }

    /** Keep, for each entity, the position of its last commit or abort record: it closes every departure before it. */
    private static void noteClose(Map<String, Integer> lastClose, int position, Map<String, Object> event) {
        if (closesMoves(event)) {
            entityIds(event).forEach(id -> lastClose.put(id, position));
        }
    }

    private static boolean closedDeparture(Map<String, Integer> lastClose, int position, Map<String, Object> event) {
        if (!"ENTITY_DEPARTURE".equals(event.get("type"))) {
            return false;
        }
        var ids = entityIds(event);
        return !ids.isEmpty() && lastClose.getOrDefault(ids.getFirst(), -1) > position;
    }

    private interface EventVisitor {
        void visit(int position, Map<String, Object> event) throws IOException;
    }

    /** Visit the events of the segments in log order, one segment in memory at a time. Returns how many there were. */
    private int forEachEvent(List<Path> segments, EventVisitor visitor) throws IOException, CompactionAbortException {
        int position = 0;
        for (int i = 0; i < segments.size(); i++) {
            for (var event : parseSegmentForCompaction(segments.get(i), i == segments.size() - 1)) {
                visitor.visit(position++, event);
            }
        }
        return position;
    }

    /**
     * Result of a {@link #compactCompletedMigrations()} run.
     *
     * @param sealedSegments  number of sealed segments scanned
     * @param prunedEvents    number of events removed (whole completed DEPARTURE+COMMIT pairs)
     * @param retainedEvents  number of events kept (in-flight departures + non-migration events)
     * @param watermark       highest sequence number pruned (0 if nothing pruned)
     * @param aborted         true if compaction made no changes (e.g. corrupt sealed segment); the log
     *                        is left intact so recovery can fail loud on the corruption
     */
    public record CompactionStats(int sealedSegments, long prunedEvents, long retainedEvents,
                                  long watermark, boolean aborted) {}

    /**
     * Mid-run compaction (RDR-019 Phase 2, gate S2): bound the retained log by pruning WHOLE closed
     * migration cycles — an {@code ENTITY_DEPARTURE} together with the {@code MIGRATION_COMMIT} or
     * {@code MIGRATION_ABORT} that closes it — while never dropping an open departure or a non-migration event.
     *
     * <p><b>Gate S2 — concurrent-write safety.</b> The active segment is SEALED first (roll to a fresh
     * segment via {@link #rotate()}); compaction then scans and rewrites ONLY the now-sealed segments.
     * The live segment that subsequent {@link #append(Map)} calls write to is never rewritten. (This
     * method is also {@code synchronized} on the WAL monitor, so no append interleaves — belt and
     * suspenders; the seal-then-compact-sealed design is the load-bearing guarantee.)
     *
     * <p><b>Pruning rule (Q2 order constraint).</b> A commit or abort record closes every departure of its entities
     * that precedes it. Among the sealed events, the closed departures and every commit and abort record are dropped;
     * a departure with no later commit or abort is kept. Non-migration events ({@code DEFERRED_UPDATE},
     * {@code VIEW_SYNC_ACK}, consensus types) are kept (gate O3; no recovery consumer, so never assumed prunable).
     * Relative order of retained events is preserved.
     *
     * <p><b>Bounded replay without logical filtering.</b> Pruned events are physically removed from disk,
     * so the next recovery's FULL replay (RDR-019 Phase 1 contract) is naturally bounded — there is no
     * watermark-filtered replay. This is deliberate: re-introducing a logical replay bound is the exact
     * RDR-019 data-loss class. The watermark is recorded in metadata for diagnostics/versioning only.
     *
     * <p><b>Crash safety.</b> Write-new-then-rename: retained sealed events are streamed to a temp file,
     * fsync'd, then atomically renamed over the base segment; the other sealed segments are deleted only
     * afterwards. A crash at any point leaves a fully recoverable (possibly un- or partially-compacted)
     * log with no event loss — replay is idempotent (duplicate migrations are deduped on recovery).
     *
     * <p><b>Corruption.</b> If a sealed segment contains a mid-file corrupt line, compaction ABORTS
     * (returns {@code aborted=true}, no changes) so the corruption survives for the recovery fail-loud
     * gate rather than being silently rewritten away. A torn final line of the last sealed segment
     * (crash-flush) is tolerated and dropped, mirroring recovery.
     *
     * @return statistics describing the compaction
     * @throws IOException if compaction I/O fails
     */
    public synchronized CompactionStats compactCompletedMigrations() throws IOException {
        checkNotClosed();

        // Seal the active segment: everything that exists before this roll becomes sealed (read-only);
        // appends after this point land in the fresh active segment, which compaction never touches.
        rotate();
        var activeSegment = currentLogFile;

        var sealed = new ArrayList<Path>();
        for (var f : findLogFiles()) {
            if (!f.equals(activeSegment)) {
                sealed.add(f);
            }
        }
        if (sealed.isEmpty()) {
            return new CompactionStats(0, 0, 0, 0, false);
        }

        // Pass 1: where each entity's last commit or abort is. Departures are closed by position, not by count: an
        // abort, or a departure left open by a crash, would make a count of departures and commits keep the wrong one.
        // A close cannot be sealed while its departure is still in the active segment: the departure precedes it.
        var lastClose = new HashMap<String, Integer>();
        int total;
        try {
            total = forEachEvent(sealed, (position, event) -> noteClose(lastClose, position, event));
        } catch (CompactionAbortException e) {
            log.warn("Compaction aborted for node {}: {} — leaving log intact for fail-loud recovery",
                     nodeId, e.getMessage());
            return new CompactionStats(sealed.size(), 0, 0, 0, true);
        }
        if (lastClose.isEmpty()) {
            // Nothing closed anywhere in sealed → nothing prunable (every departure is open).
            // The seal already happened (harmless empty active segment).
            return new CompactionStats(sealed.size(), 0, total, 0, false);
        }

        // Pass 2: stream the retained events to a temp file (no full in-memory rewrite), preserving order.
        var tempFile = logDirectory.resolve("node-" + nodeId + ".compact.tmp");
        var counts = new long[3]; // pruned, retained, watermark
        try (var fos = new FileOutputStream(tempFile.toFile(), false);
             var ch = fos.getChannel();
             var out = new BufferedWriter(new OutputStreamWriter(fos, StandardCharsets.UTF_8))) {
            forEachEvent(sealed, (position, event) -> {
                if (closesMoves(event) || closedDeparture(lastClose, position, event)) {
                    counts[0]++;
                    if (event.get("sequence") instanceof Number n) {
                        counts[2] = Math.max(counts[2], n.longValue());
                    }
                    return;
                }
                out.write(MAPPER.writeValueAsString(event));
                out.write(System.lineSeparator());
                counts[1]++;
            });
            out.flush();
            ch.force(true);
        } catch (CompactionAbortException e) {
            log.warn("Compaction aborted (pass 2) for node {}: {} — leaving log intact", nodeId, e.getMessage());
            Files.deleteIfExists(tempFile);
            return new CompactionStats(sealed.size(), 0, 0, 0, true);
        }
        long pruned = counts[0];
        long retained = counts[1];
        long watermark = counts[2];

        // Atomic publish: rename temp over the base segment, then delete the other (now superseded)
        // sealed segments. Order matters for crash-safety: the rename happens BEFORE deletion so a crash
        // between the two leaves duplicate (but never missing) events, which recovery dedupes.
        var baseSegment = logDirectory.resolve("node-" + nodeId + ".log");
        publish(tempFile, baseSegment);
        for (var seg : sealed) {
            if (!seg.equals(baseSegment)) {
                Files.deleteIfExists(seg);
            }
        }

        writeCompactionWatermark(watermark);
        log.info("WriteAheadLog compacted for node {}: {} sealed segment(s), {} pruned, {} retained, watermark={}",
                 nodeId, sealed.size(), pruned, retained, watermark);
        return new CompactionStats(sealed.size(), pruned, retained, watermark, false);
    }

    /** Signals that compaction must abort and leave the log intact (mid-file corruption). */
    private static final class CompactionAbortException extends Exception {
        CompactionAbortException(String message) { super(message); }
    }

    /**
     * Parse a sealed segment for compaction. A torn final line of the LAST sealed segment (crash-flush)
     * is tolerated and skipped; any other parse failure is mid-file corruption and aborts compaction
     * (so it survives for the recovery fail-loud gate rather than being silently rewritten away).
     */
    private List<Map<String, Object>> parseSegmentForCompaction(Path segment, boolean isLastSealed)
            throws IOException, CompactionAbortException {
        var rawLines = new ArrayList<String>();
        try (var reader = Files.newBufferedReader(segment)) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (!line.isEmpty()) {
                    rawLines.add(line);
                }
            }
        }
        var events = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < rawLines.size(); i++) {
            boolean isFinalLine = (i == rawLines.size() - 1);
            try {
                Map<String, Object> event = MAPPER.readValue(rawLines.get(i), new TypeReference<Map<String, Object>>() {});
                if (event != null) {
                    events.add(event);
                }
            } catch (Exception e) {
                if (isLastSealed && isFinalLine) {
                    log.debug("Compaction tolerating torn tail at {}:{} - {}", segment, i + 1, e.getMessage());
                } else {
                    throw new CompactionAbortException(
                        "mid-file corrupt line at " + segment + ":" + (i + 1) + " - " + e.getMessage());
                }
            }
        }
        return events;
    }

    /** Stamp the compaction watermark + format version into metadata (diagnostics/versioning only). */
    private void writeCompactionWatermark(long watermark) {
        try {
            var meta = new HashMap<String, Object>();
            meta.put("watermark", watermark);
            meta.put("formatVersion", 1);
            meta.put("nodeId", nodeId.toString());
            meta.put("timestamp", Instant.ofEpochMilli(clock.currentTimeMillis()).toString());
            var file = logDirectory.resolve("node-" + nodeId + ".compaction.meta");
            Files.writeString(file, MAPPER.writeValueAsString(meta),
                              StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        } catch (IOException e) {
            // Watermark metadata is diagnostic only; failure to write it must not fail compaction.
            log.warn("Failed to write compaction watermark metadata for node {}", nodeId, e);
        }
    }

    private List<Path> findLogFiles() throws IOException {
        var prefix = "node-" + nodeId;
        var logFiles = new ArrayList<Path>();

        try (var stream = Files.list(logDirectory)) {
            // Sort by numeric rotation suffix (base=0, node-UUID-N.log=N) so replay is chronological.
            // Plain lexicographic .sorted() is WRONG: ASCII '-'(45) < '.'(46) puts node-UUID-1.log
            // before node-UUID.log, and orders -10 before -2, inverting causal order.
            stream.filter(p -> p.getFileName().toString().startsWith(prefix))
                  .filter(p -> p.getFileName().toString().endsWith(".log"))
                  .sorted(Comparator.comparingInt(this::rotationSuffix))
                  .forEach(logFiles::add);
        } catch (IOException e) {
            // Directory might not exist yet
            return List.of();
        }

        return logFiles;
    }

    /**
     * Extract the numeric rotation suffix from a log file path.
     * The base file ({@code node-UUID.log}) returns 0; rotated files ({@code node-UUID-N.log})
     * return N. The node id is a UUID (which itself contains hyphens), so the suffix is parsed
     * relative to the fixed {@code node-UUID} prefix rather than by splitting on '-'.
     *
     * @param path log file path
     * @return rotation number (base=0), or 0 if the name does not match the rotated pattern
     */
    private int rotationSuffix(Path path) {
        var fileName = path.getFileName().toString();
        var base = "node-" + nodeId; // node-<UUID>
        if (!fileName.startsWith(base) || !fileName.endsWith(".log")) {
            return 0;
        }
        var middle = fileName.substring(base.length(), fileName.length() - ".log".length());
        if (middle.isEmpty()) {
            return 0; // base file: node-UUID.log
        }
        if (middle.startsWith("-")) {
            try {
                return Integer.parseInt(middle.substring(1));
            } catch (NumberFormatException e) {
                return 0;
            }
        }
        return 0;
    }

    private List<Map<String, Object>> readLogFile(Path logFile) throws IOException {
        var events = new ArrayList<Map<String, Object>>();

        // Collect non-empty lines first so we can detect torn-tail (final line only) vs
        // mid-file corruption. This method is used internally (restoreSequenceCounter) and
        // does not propagate a corrupt count; use WalLogReader for recovery paths.
        var rawLines = new ArrayList<String>();
        try (var reader = Files.newBufferedReader(logFile)) {
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (!line.isEmpty()) {
                    rawLines.add(line);
                }
            }
        }

        for (int i = 0; i < rawLines.size(); i++) {
            var line = rawLines.get(i);
            boolean isFinalLine = (i == rawLines.size() - 1);
            try {
                Map<String, Object> event = MAPPER.readValue(line, new TypeReference<Map<String, Object>>(){});
                if (event != null) {
                    events.add(event);
                }
            } catch (Exception e) {
                if (isFinalLine) {
                    log.debug("Ignoring torn tail at {}:{} (likely crash-flush truncation) - {}",
                              logFile, i + 1, e.getMessage());
                } else {
                    log.warn("Mid-file parse failure at {}:{} (corrupt WAL line) - {}",
                             logFile, i + 1, e.getMessage());
                }
            }
        }

        return events;
    }

    private void checkNotClosed() {
        if (isClosed.get()) {
            throw new IllegalStateException("WriteAheadLog is closed");
        }
    }
}
