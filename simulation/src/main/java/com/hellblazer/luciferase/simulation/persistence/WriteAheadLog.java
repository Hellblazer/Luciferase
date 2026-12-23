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
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.FileChannel;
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
 * LOG FORMAT:
 * JSON Lines, one record a line, in segments node-{id}.log, node-{id}-1.log, ... read in that order.
 * {"version":1,"type":"ENTITY_DEPARTURE","timestamp":"2026-01-10T05:47:00Z","sequence":1,...}
 * Every record has version (1) and type; every one but SEGMENTS_REPLACED also has timestamp and sequence.
 * <ul>
 * <li>ENTITY_DEPARTURE: entityId, sourceBubble, targetBubble, state.</li>
 * <li>MIGRATION_COMMIT: entityIds, one record for a whole migration. Terminal: its entities have departed. Earlier
 *     code wrote one record per entity, with entityId; that form is still read.</li>
 * <li>MIGRATION_ABORT: entityIds. The departures before it are not moves.</li>
 * <li>VIEW_SYNC_ACK: entityId, sourceBubble, success. DEFERRED_UPDATE: entityId, position, velocity.</li>
 * <li>ELECTION_START: candidateId, term. VOTE_CAST: voterId, candidateId, term, vote. LEADER_ELECTED: leaderId, term.
 *     TERM_INCREMENT: term.</li>
 * <li>SEGMENTS_REPLACED: no other field. The first line of a segment that compaction wrote, or a clean stop that kept
 *     open departures: no segment before it counts any longer.</li>
 * </ul>
 * <p>
 * Beside the segments, node-{id}.indoubt exists while a MIGRATION_COMMIT that failed could not be cut back out:
 * {"version":1,"segment":"node-{id}.log","offset":512,"entityIds":[...]}. Recovery does not take that record as done: it
 * reports the entities at the source and in doubt. The next write, flush, rotation, compaction or close cuts the record
 * off at the offset and then removes the file. If the disk will not take this file either, a restart reads those
 * entities as departed: that is the limit of what this log records.
 * <p>
 * Reading a log that earlier code wrote (up to commit 14acc1b8, which had no MIGRATION_ABORT, no entityIds, no
 * SEGMENTS_REPLACED and no in-doubt file): departures and single-entity commits read as they did. A compaction of that
 * code cut short between its rename and its deletes has no marker to go by: both copies are read, and recovery can
 * refuse the log for a non-monotonic sequence, as that code does.
 * <p>
 * That earlier code reading a log this code wrote reports committed and rolled-back entities as MIGRATING_OUT: it skips
 * a MIGRATION_COMMIT that has entityIds, ignores MIGRATION_ABORT, never compacts such a move's records away, and deletes
 * the whole log at a clean stop, open departures included. It does not read the in-doubt file. A reader without the
 * SEGMENTS_REPLACED check reads a log caught between a rename and the deletes whole, and can refuse it.
 * Do not downgrade a node whose log still holds records. The version stays 1: that code checks only that the field is
 * there, never its value, so a new number would not make it refuse the log.
 *
 * DURABILITY:
 * - Every record is written through to the file as it is appended; a record whose write or force fails is cut back out
 *   of the file, unless the cut-back also fails (then see the in-doubt file below)
 * - Every force is a FileChannel force, on a channel opened for it: it reaches the device, and an interrupt neither
 *   stops it nor closes the segment
 * - Critical events (migration commit and abort) fsync immediately; the migrator forces its departures
 * - Non-critical events batch fsync every 100ms
 * - Log rotation at 10MB file size; a segment is forced before it is left
 * - The directory is forced after a segment is created, renamed or deleted (not on Windows, which refuses it)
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
    // Where a failed record still starts when it could not be cut back out; -1 when the tail is whole.
    private long uncut = -1;
    // When that record is a MIGRATION_COMMIT, its entities; else null. The log may say they moved.
    private List<String> heldCommit;
    private boolean markerWritten;
    // The entities an in-doubt marker named when this log was opened: in doubt for as long as this process runs.
    private Set<String> doubtAtOpen = Set.of();
    // Bytes in the sealed segments, so that the size is known without opening a file.
    private final AtomicLong sealedBytes = new AtomicLong();
    private volatile Io io;

    private static final boolean WINDOWS = System.getProperty("os.name", "").startsWith("Windows");

    /** How the log reaches the disk. A seam for tests that inject a fault, or look at the directory, at each step. */
    interface Io {
        default void write(DataOutput out, byte[] line) throws IOException {
            out.write(line);
        }

        /**
         * Force {@code file} to the device, through a channel of its own: the log's segments are written through a
         * {@link RandomAccessFile}, and an interrupt closes only the channel opened here. When the interrupt lands in
         * the force it is done again, and the thread keeps its interrupt status.
         */
        default void sync(Path file) throws IOException {
            onOwnChannel(file, StandardOpenOption.WRITE, channel -> force(file, channel));
        }

        /**
         * The one call that makes anything durable. {@link FileChannel#force} empties the drive's cache too on macOS
         * ({@code F_FULLFSYNC}); {@code FileDescriptor.sync()} does not.
         */
        default void force(Path file, FileChannel channel) throws IOException {
            channel.force(true);
        }

        default void truncate(RandomAccessFile file, long length) throws IOException {
            file.setLength(length);
        }

        default void delete(Path file) throws IOException {
            Files.deleteIfExists(file);
        }

        /** Force the directory's entries: a new, renamed or deleted file is not on the disk until then. */
        default void syncDirectory(Path directory) throws IOException {
            if (WINDOWS) {
                return;
            }
            onOwnChannel(directory, StandardOpenOption.READ, channel -> force(directory, channel));
        }

        /** Rename {@code from} over {@code to}. */
        default void publish(Path from, Path to) throws IOException {
            try {
                Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
            }
        }

        default long size(Path file) throws IOException {
            return Files.size(file);
        }

        /** Put the in-doubt marker on the disk: whole and forced, with its directory entry. */
        default void writeMarker(Path marker, byte[] content) throws IOException {
            var temp = marker.resolveSibling(marker.getFileName() + ".tmp");
            Files.write(temp, content);
            sync(temp);
            publish(temp, marker);
            syncDirectory(marker.getParent());
        }
    }

    private interface OnChannel {
        void force(FileChannel channel) throws IOException;
    }

    private static void onOwnChannel(Path path, StandardOpenOption mode, OnChannel action) throws IOException {
        var interrupted = Thread.interrupted();
        try {
            while (true) {
                try (var channel = FileChannel.open(path, mode)) {
                    action.force(channel);
                    return;
                } catch (ClosedByInterruptException e) {
                    interrupted |= Thread.interrupted();
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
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
        this(nodeId, logDirectory, rotationSize, new Io() {
        });
    }

    /** With the disk seam in place from the creation of the first segment on. */
    WriteAheadLog(UUID nodeId, Path logDirectory, long rotationSize, Io io) throws IOException {
        this.io = Objects.requireNonNull(io, "io must not be null");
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
        measureSealed();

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
     * The record is written to the file, not forced to disk. It is in the file whole, or, when this throws, not at all,
     * unless the cut-back also fails: then whatever was written stays until a later append or rotation removes it.
     *
     * @param event Event data as map
     * @throws IOException if write fails
     * @throws IllegalStateException if log is closed
     */
    public synchronized void append(Map<String, Object> event) throws IOException {
        write(event, false);
    }

    /**
     * {@link #append(Map)}, forced to disk before it returns. When this throws, because the write or the force failed, the
     * record is not in the file, unless the cut-back also fails.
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

        cutBack();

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
            var commit = "MIGRATION_COMMIT".equals(event.get("type")) ? entityIds(event) : null;
            try {
                if (segment.length() > before) {
                    io.truncate(segment, before);
                    if (durably) {
                        try {
                            sync();          // the cut, too, should be on the disk
                        } catch (IOException force) {
                            if (commit != null) {
                                throw force; // for a commit, a cut that may not be on the disk has not happened
                            }
                            e.addSuppressed(force);
                        }
                    }
                }
            } catch (IOException cut) {
                uncut = before;
                heldCommit = commit;
                e.addSuppressed(cut);
                log.error("A failed record could not be cut back out of {}", currentLogFile, cut);
                leaveMarker();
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
     * @return whether a record that failed is still in the file because it could not be cut back out. The next append,
     * flush, rotation, compaction, truncation or close tries again.
     */
    synchronized boolean holdsFailedRecord() {
        return uncut >= 0;
    }

    /**
     * Try again to cut a failed record out of the log.
     *
     * @return true if none is left in it
     */
    synchronized boolean cutBackFailedRecord() {
        try {
            cutBack();
            return true;
        } catch (IOException e) {
            log.error("A failed record is still in {}{}", currentLogFile,
                      heldCommit == null ? "" : ": the commit of " + heldCommit + " is IN DOUBT", e);
            return false;
        }
    }

    /**
     * @return the entities whose commit is in doubt: those of a failed commit record that is still in the log, and those
     * an in-doubt marker named when the log was opened
     */
    synchronized Set<String> inDoubtEntities() {
        var doubt = new HashSet<>(doubtAtOpen);
        if (heldCommit != null) {
            doubt.addAll(heldCommit);
        }
        return doubt;
    }

    /** Say beside the log, in a file recovery reads without it, that a commit record in it did not happen. */
    private void leaveMarker() {
        if (heldCommit == null || markerWritten) {
            return;
        }
        var marker = Map.of("version", 1, "segment", currentLogFile.getFileName().toString(), "offset", uncut,
                            "entityIds", heldCommit);
        var file = WalLogReader.inDoubtFile(logDirectory, nodeId);
        try {
            io.writeMarker(file, MAPPER.writeValueAsBytes(marker));
            markerWritten = true;
            log.error("IN DOUBT: a failed MIGRATION_COMMIT is still in {}; {} names its entities: {}",
                      currentLogFile, file, heldCommit);
        } catch (IOException e) {
            log.error("IN DOUBT: a failed MIGRATION_COMMIT is still in {} and {} could not be written either: a "
                      + "restart will read these entities as departed: {}", currentLogFile, file, heldCommit, e);
        }
    }

    /** Take up the marker a process left behind: its entities are in doubt, and its cut-back is still to be done. */
    private void readMarker() throws IOException {
        var marker = WalLogReader.readInDoubt(logDirectory, nodeId);
        if (marker == null) {
            return;
        }
        doubtAtOpen = Set.copyOf(marker.entityIds());
        var offset = Math.min(marker.offset(), segment.length());
        if (marker.segment().equals(currentLogFile.getFileName().toString()) && atMostOneRecordFrom(offset)) {
            uncut = offset;
            heldCommit = marker.entityIds();
            markerWritten = true;
            log.error("IN DOUBT: the commit of these entities failed and may still be in {}: {}", currentLogFile,
                      heldCommit);
        } else {
            log.error("IN DOUBT: {} names {} at {}:{}, which is not where the log ends; nothing is cut, and the marker "
                      + "stays until someone looks", WalLogReader.inDoubtFile(logDirectory, nodeId),
                      marker.entityIds(), marker.segment(), marker.offset());
        }
    }

    private boolean atMostOneRecordFrom(long offset) throws IOException {
        var tail = new byte[Math.toIntExact(segment.length() - offset)];
        segment.seek(offset);
        segment.readFully(tail);
        for (int i = 0; i < tail.length - 1; i++) {
            if (tail[i] == '\n') {
                return false;
            }
        }
        return true;
    }

    /**
     * Force fsync to disk (thread-safe).
     *
     * @throws IOException if flush fails
     */
    public synchronized void flush() throws IOException {
        checkNotClosed();
        cutBack();          // a force would put a failed record on the disk
        sync();
    }

    private void sync() throws IOException {
        var startTime = clock.nanoTime();
        io.sync(currentLogFile);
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
     * Total bytes across all retained log segments for this node (sealed + active). Used by the size-based compaction
     * trigger (RDR-019 Phase 2), ten times a second, so it is kept up to date as the log changes and opens no file.
     *
     * @return summed size in bytes of the node's live segments
     */
    public long retainedLogBytes() {
        return sealedBytes.get() + currentSize.get();
    }

    /** Count the sealed segments afresh, after something other than an append or a rotation changed them. */
    private void measureSealed() {
        try {
            long total = 0;
            for (var seg : findLogFiles()) {
                if (!seg.equals(currentLogFile)) {
                    total += io.size(seg);
                }
            }
            sealedBytes.set(total);
        } catch (IOException e) {
            log.warn("Failed to measure the sealed log segments for node {}", nodeId, e);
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
        cutBack();

        sync();
        var next = logDirectory.resolve("node-" + nodeId + "-" + (rotationCount + 1) + ".log");
        var opened = new RandomAccessFile(next.toFile(), "rw");
        try {
            io.syncDirectory(logDirectory);
        } catch (IOException e) {
            // Left behind, it would make the segment still being written look sealed.
            opened.close();
            Files.deleteIfExists(next);
            throw e;
        }
        var left = segment;
        segment = opened;
        rotationCount++;
        currentLogFile = next;
        sealedBytes.addAndGet(currentSize.getAndSet(0));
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
            readLogFile(logFile).stream()
                                .filter(e -> !WalLogReader.REPLACES_EARLIER.equals(e.get("type")))
                                .forEach(events::add);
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
        if (!isClosed.get()) {
            cutBackFailedRecord();    // what cannot be cut out is left as it is, with its marker
        }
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
            io.syncDirectory(logDirectory);
            currentSize.set(0);
        } else {
            // Segments replaced by a compaction that died before deleting them. Its rename is forced first, below: a
            // delete that reached the disk ahead of it would lose them both.
            var replaced = allSegments();
            replaced.removeAll(logFiles);
            // Forced whatever was replaced: a process may have died between creating or renaming a segment and forcing
            // the directory, and what is appended to it would then not survive a power loss.
            io.syncDirectory(logDirectory);
            delete(replaced);

            // Use most recent log file
            currentLogFile = logFiles.get(logFiles.size() - 1);
            segment = new RandomAccessFile(currentLogFile.toFile(), "rw");
            repairTornTail();
            currentSize.set(segment.length());

            // Set rotation count from file name (robust against UUID hyphens)
            rotationCount = rotationSuffix(currentLogFile);
        }
        readMarker();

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
        io.sync(currentLogFile);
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
     * the checkpoint metadata. RDR-017 P3 (gate O1) clean-shutdown compaction: {@code PersistenceManager.closeClean()}
     * reaches it through {@link #truncateKeepingOpenDepartures()} when nothing is open, after a head-sequence
     * checkpoint. Under RDR-019 full-replay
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
        cutBack();

        segment.close();
        try {
            // Every one, oldest first and each delete forced: what a crash leaves is the newest of them.
            delete(allSegments());
            rotationCount = 0;
            currentLogFile = logDirectory.resolve("node-" + nodeId + ".log");
        } finally {
            reopen();         // also when a delete failed: the log is still to be written
        }
        io.syncDirectory(logDirectory);
        sealedBytes.set(0);

        log.info("WriteAheadLog truncated for node {} (clean-shutdown compaction)", nodeId);
    }

    /**
     * {@link #truncate()} that keeps the departures no commit or abort record has closed: a move that nobody finished (a
     * run that died in the middle of it, or could not write its abort) is still open after a clean stop. With nothing
     * open this is {@code truncate()}. A log with a corrupt line is left as it is, for recovery to refuse.
     *
     * @throws IOException if the log cannot be read or rewritten
     */
    public synchronized void truncateKeepingOpenDepartures() throws IOException {
        checkNotClosed();
        cutBack();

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

        var tempFile = logDirectory.resolve("node-" + nodeId + ".compact.tmp");
        try (var out = new RandomAccessFile(tempFile.toFile(), "rw")) {
            out.setLength(0);
            out.write(replacementLine());
            for (var event : open) {
                out.write((MAPPER.writeValueAsString(event) + System.lineSeparator()).getBytes(StandardCharsets.UTF_8));
            }
        }
        io.sync(tempFile);
        segment.close();
        try {
            io.publish(tempFile, currentLogFile);
            sealedBytes.set(0);      // the renamed file replaces every segment before it
        } finally {
            reopen();
        }
        replaceWith(currentLogFile, logFiles);

        log.warn("WriteAheadLog truncated for node {}, keeping {} open departure(s)", nodeId, open.size());
    }

    private void reopen() throws IOException {
        segment = new RandomAccessFile(currentLogFile.toFile(), "rw");
        currentSize.set(segment.length());
    }

    private byte[] replacementLine() throws IOException {
        var marker = Map.of("version", 1, "type", WalLogReader.REPLACES_EARLIER);
        return (MAPPER.writeValueAsString(marker) + System.lineSeparator()).getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Delete the segments that the file just renamed to {@code published} replaces. Its first line already says they are
     * replaced; the rename is forced before any of them goes.
     */
    private void replaceWith(Path published, List<Path> segments) throws IOException {
        io.syncDirectory(logDirectory);
        delete(segments.stream().filter(s -> !s.equals(published)).toList());
    }

    private void delete(List<Path> segments) throws IOException {
        for (var file : segments) {
            io.delete(file);
            io.syncDirectory(logDirectory);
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
     * fsync'd, then atomically renamed over the newest sealed segment; the rename is forced, and only then are the older
     * sealed segments deleted. The compacted file starts with a line that replaces every segment before it
     * ({@link WalLogReader#REPLACES_EARLIER}), so a crash before the rename leaves the old log and a crash after it the
     * compacted one, whatever was deleted. Without that line a crash before the deletes mixes the two: replay sees
     * sequence numbers go backwards and recovery refuses the log.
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

        // Pass 1: where each entity's last commit or abort is. Departures are closed by position, not by count: an abort,
        // or a departure left open by a crash, would make a count of departures and commits keep the wrong one. A close
        // cannot be sealed while its departure is still in the active segment: the departure precedes it.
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
             var out = new BufferedWriter(new OutputStreamWriter(fos, StandardCharsets.UTF_8))) {
            out.write(new String(replacementLine(), StandardCharsets.UTF_8));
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
        } catch (CompactionAbortException e) {
            log.warn("Compaction aborted (pass 2) for node {}: {} — leaving log intact", nodeId, e.getMessage());
            Files.deleteIfExists(tempFile);
            return new CompactionStats(sealed.size(), 0, 0, 0, true);
        }
        io.sync(tempFile);
        long pruned = counts[0];
        long retained = counts[1];
        long watermark = counts[2];

        // Atomic publish: rename the temp file over the newest sealed segment. Its first line replaces the ones before
        // it, so the rename is the whole change: recovery reads the old log before it and the compacted one after it.
        var target = sealed.getLast();
        io.publish(tempFile, target);
        try {
            replaceWith(target, sealed);
        } finally {
            measureSealed();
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
                if (event != null && !WalLogReader.REPLACES_EARLIER.equals(event.get("type"))) {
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

    /** The segments that make up the log, in replay order: those a compacted segment replaced are left out. */
    private List<Path> findLogFiles() throws IOException {
        var all = allSegments();
        return all.subList(WalLogReader.firstLiveSegment(all), all.size());
    }

    /**
     * Remove a failed record that could not be cut back out when it failed. Done before anything is appended, forced or
     * rewritten, and before the segment is left or closed: the record would otherwise be glued to half a line, sit in the
     * middle of the log, or be followed by records that assume it failed. A commit's cut is forced before its in-doubt
     * marker goes, so while the marker is there nothing has been appended after the record it speaks of.
     */
    private void cutBack() throws IOException {
        if (uncut < 0) {
            return;
        }
        try {
            io.truncate(segment, uncut);
            if (heldCommit != null) {
                sync();
                io.delete(WalLogReader.inDoubtFile(logDirectory, nodeId));
                io.syncDirectory(logDirectory);
            }
        } catch (IOException e) {
            leaveMarker();
            throw e;
        }
        uncut = -1;
        heldCommit = null;
        markerWritten = false;
    }

    /** Every segment on the disk, in rotation order, replaced ones included. */
    private List<Path> allSegments() throws IOException {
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
