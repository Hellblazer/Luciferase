/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.persistence;

import org.slf4j.LoggerFactory;
import ch.qos.logback.core.read.ListAppender;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.Level;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.simulation.causality.EntityMigrationState;
import com.hellblazer.luciferase.simulation.causality.EntityMigrationStateMachine;
import com.hellblazer.luciferase.simulation.causality.FirefliesViewMonitor;
import com.hellblazer.luciferase.simulation.delos.mock.MockFirefliesView;
import com.hellblazer.luciferase.simulation.tumbler.BubbleMigrator;
import com.hellblazer.luciferase.simulation.tumbler.SpatialTumbler;
import com.hellblazer.luciferase.simulation.von.Bubble;
import com.hellblazer.luciferase.simulation.von.Transport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.vecmath.Point3f;
import java.io.DataOutput;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;

/**
 * A bubble migration with a fault at each write of its write-ahead log: the live bubbles and the replay of the log into
 * a fresh state machine must agree, for every entity, on which bubble holds it.
 * <p>
 * The model of replayed state: {@code DEPARTED} means the target holds the entity; no state or {@code MIGRATING_OUT}
 * (a move nobody finished) means the source does. A migration is one decision, so every entity of one migration has the
 * same replayed state.
 */
@Timeout(60)
class BubbleMigratorWalFaultTest {

    private static final int ENTITIES = 4;

    @TempDir
    Path tmp;

    private final Random random = new Random(0x8_2026L);
    private final TestClock clock = new TestClock(1_000L);
    private final UUID nodeId = nextUuid();
    private final List<AutoCloseable> closeables = new ArrayList<>();
    private int directories;

    @AfterEach
    void closeAll() throws Exception {
        for (var c : closeables) {
            c.close();
        }
    }

    // ---------------------------------------------------------------- fault injection

    private enum Fault {
        NONE,
        /** The k-th record write throws and writes nothing; the disk works afterwards. */
        WRITE_FAILS,
        /** The k-th record write leaves half a line and throws; the disk works afterwards. */
        WRITE_TORN,
        /** The k-th forced write throws; the disk works afterwards. */
        SYNC_FAILS,
        /** Every write and force from the k-th write on throws. */
        DISK_DIES,
        /** The k-th forced write throws, and every write and force after it. */
        DISK_DIES_AT_FORCE
    }

    private enum CrashPoint {
        BEFORE_WRITE, MID_WRITE, AFTER_WRITE
    }

    /**
     * Counts record writes and forces, injects one fault, and copies the log directory to model a dead process. For a
     * power loss it keeps apart what forcing a file puts on the disk, that file's bytes, and what forcing the directory
     * puts there, which names lead to which files. A power loss leaves the names of the last directory force, each with
     * the bytes of its file's last force, less the newest delete since: a delete may reach the disk ahead of anything
     * that was not forced, and of the deletes before it.
     */
    private static final class Disk implements WriteAheadLog.Io {
        private final Path walDir;
        /** By file identity, what its last force put on the disk. */
        private final Map<Object, byte[]> forcedData = new HashMap<>();
        /** Segment names and the files they led to at the last directory force. */
        private Map<String, Object> forcedNames = new HashMap<>();
        private String unforcedDelete;
        /** Hard links to every file seen, so that its identity is not given to a later one. */
        private final Path pins;
        private final Set<Object> pinned = new HashSet<>();
        private Fault fault = Fault.NONE;
        private int faultAt;
        private int writes;
        private int syncs;
        private boolean dead;
        private int alsoFailWriteAt;

        private CrashPoint crashPoint;
        private int crashAtWrite;
        private Path crashDir;
        private boolean powerLoss;

        /** Deletes and directory forces, in order. */
        private final List<String> directoryEvents = new ArrayList<>();
        /** When set, the directory is copied before each delete: the states a process dying there leaves. */
        private Supplier<Path> deleteStates;
        private final List<Path> beforeDeletes = new ArrayList<>();
        /** When set, what a power loss right after each delete would leave. */
        private Supplier<Path> powerLossStates;
        private final List<Path> powerLostAtDeletes = new ArrayList<>();
        private int directoryForces;
        private int failDirectoryForceAt;
        private int failingTruncates;
        /** Which truncations fail, counted from 1. */
        private final Set<Integer> failingTruncateCalls = new HashSet<>();
        private int truncates;
        private int tornWriteAt;
        private int failingPublishes;
        private boolean failClose;
        /** Thrown unchecked, once by a force or for as long as it is set by a truncation. */
        private RuntimeException uncheckedAtForce;
        private RuntimeException uncheckedAtTruncate;
        private CountDownLatch forcedAfterwards;
        private int closes;
        private int failingDeletes;
        /** From this force on, forcing a segment fails; everything else works. */
        private int segmentForcesFailFrom = Integer.MAX_VALUE;
        /** A force that fails may have put the bytes on the disk all the same. */
        private boolean failedForceStillReaches;

        /** What is in the directory when the disk is put under the log is on the disk. */
        private Disk(Path walDir) throws IOException {
            this.walDir = walDir;
            pins = Files.createTempDirectory(walDir.getParent(), "pins");
            if (Files.isDirectory(walDir)) {
                forcedNames = segments();
                for (var name : forcedNames.keySet()) {
                    keep(walDir.resolve(name));
                }
            }
        }

        private Object identity(Path file) throws IOException {
            var key = Objects.requireNonNull(Files.readAttributes(file, BasicFileAttributes.class).fileKey());
            if (pinned.add(key)) {
                Files.createLink(pins.resolve(String.valueOf(pinned.size())), file);
            }
            return key;
        }

        private void keep(Path file) throws IOException {
            forcedData.put(identity(file), Files.readAllBytes(file));
        }

        private Map<String, Object> segments() throws IOException {
            var names = new HashMap<String, Object>();
            try (var files = Files.list(walDir)) {
                for (var file : files.filter(f -> f.toString().endsWith(".log")).toList()) {
                    names.put(file.getFileName().toString(), identity(file));
                }
            }
            return names;
        }

        /** The log directory as a power loss now would leave it, written to {@code target}. */
        private Path powerLost(Path target) throws IOException {
            Files.createDirectories(target);
            for (var entry : forcedNames.entrySet()) {
                if (!entry.getKey().equals(unforcedDelete)) {
                    Files.write(target.resolve(entry.getKey()),
                                forcedData.getOrDefault(entry.getValue(), new byte[0]));
                }
            }
            return target;
        }

        @Override
        public void write(DataOutput out, byte[] line) throws IOException {
            writes++;
            if (writes == crashAtWrite && crashPoint == CrashPoint.BEFORE_WRITE) {
                crash();
            }
            if (writes == crashAtWrite && crashPoint == CrashPoint.MID_WRITE) {
                out.write(line, 0, line.length / 2);
                crash();
                out.write(line, line.length / 2, line.length - line.length / 2);
                return;
            }
            if (gone()) {
                throw new IOException("injected: disk is gone at write " + writes);
            }
            if ((fault == Fault.WRITE_FAILS && writes == faultAt) || writes == alsoFailWriteAt) {
                throw new IOException("injected: write " + writes + " failed");
            }
            if ((fault == Fault.WRITE_TORN && writes == faultAt) || writes == tornWriteAt) {
                out.write(line, 0, line.length / 2);
                throw new IOException("injected: write " + writes + " torn");
            }
            out.write(line);
            if (writes == crashAtWrite && crashPoint == CrashPoint.AFTER_WRITE) {
                crash();
            }
        }

        @Override
        public void sync(Path path) throws IOException {
            syncs++;
            if (uncheckedAtForce != null) {
                var unchecked = uncheckedAtForce;
                uncheckedAtForce = null;
                throw unchecked;
            }
            if (forcedAfterwards != null) {
                forcedAfterwards.countDown();
            }
            if (syncs >= segmentForcesFailFrom && path.toString().endsWith(".log")) {
                if (failedForceStillReaches && syncs == segmentForcesFailFrom) {
                    keep(path);
                }
                throw new IOException("injected: segment force " + syncs + " failed");
            }
            if (fault == Fault.SYNC_FAILS && syncs == faultAt) {
                if (failedForceStillReaches) {
                    keep(path);
                }
                throw new IOException("injected: force " + syncs + " failed");
            }
            dead |= fault == Fault.DISK_DIES_AT_FORCE && syncs == faultAt;
            if (gone()) {
                throw new IOException("injected: disk is gone at force " + syncs);
            }
            WriteAheadLog.Io.super.sync(path);
            keep(path);
        }

        @Override
        public void close(RandomAccessFile file) throws IOException {
            closes++;
            WriteAheadLog.Io.super.close(file);
            if (failClose) {
                throw new IOException("injected: cannot close the segment");
            }
        }

        @Override
        public void publish(Path from, Path to) throws IOException {
            if (failingPublishes-- > 0) {
                throw new IOException("injected: cannot rename onto " + to.getFileName());
            }
            WriteAheadLog.Io.super.publish(from, to);
        }

        private boolean gone() {
            return dead || (fault == Fault.DISK_DIES && writes >= faultAt);
        }

        @Override
        public void truncate(RandomAccessFile file, long length) throws IOException {
            truncates++;
            if (uncheckedAtTruncate != null) {
                throw uncheckedAtTruncate;
            }
            if (gone() || failingTruncates-- > 0 || failingTruncateCalls.contains(truncates)) {
                throw new IOException("injected: disk is gone, cannot truncate");
            }
            file.setLength(length);
        }

        @Override
        public void delete(Path file) throws IOException {
            if (failingDeletes-- > 0) {
                throw new IOException("injected: cannot delete " + file.getFileName());
            }
            if (deleteStates != null) {
                crashDir = deleteStates.get();
                beforeDeletes.add(crashDir);
                crash();
            }
            directoryEvents.add("delete " + file.getFileName());
            Files.deleteIfExists(file);
            unforcedDelete = file.getFileName().toString();
            if (powerLossStates != null) {
                powerLostAtDeletes.add(powerLost(powerLossStates.get()));
            }
        }

        @Override
        public void syncDirectory(Path directory) throws IOException {
            directoryForces++;
            if (directoryForces == failDirectoryForceAt) {
                throw new IOException("injected: directory force " + directoryForces + " failed");
            }
            directoryEvents.add("force");
            forcedNames = segments();
            unforcedDelete = null;
            WriteAheadLog.Io.super.syncDirectory(directory);
        }

        /** What a restarted process would find: the directory as it is, or as a power loss would leave it. */
        private void crash() throws IOException {
            if (powerLoss) {
                powerLost(crashDir);
                return;
            }
            Files.createDirectories(crashDir);
            try (var files = Files.list(walDir)) {
                for (var file : files.toList()) {
                    Files.copy(file, crashDir.resolve(file.getFileName()));
                }
            }
        }
    }

    // ---------------------------------------------------------------- one node

    private final class Node {
        final Path dir;
        final PersistenceManager pm;
        final Disk disk;
        final BubbleMigrator migrator;
        final SpatialTumbler tumbler = new SpatialTumbler((byte) 5, 16.0);
        final UUID sourceServer = nextUuid();
        final UUID targetServer = nextUuid();

        Node(Path dir) throws IOException {
            this.dir = dir;
            pm = new PersistenceManager(nodeId, dir);
            pm.setClock(clock);
            disk = new Disk(dir);
            pm.writeAheadLog().setIo(disk);
            migrator = new BubbleMigrator(tumbler, Duration.ofSeconds(30), Duration.ZERO, 4);
            migrator.setClock(clock);
            migrator.setNeighborAckTimeout(Duration.ofSeconds(20));
            migrator.setPersistenceManager(pm);
            tumbler.registerServer(sourceServer);
            tumbler.registerServer(targetServer);
            closeables.add(pm);
            closeables.add(migrator::shutdown);
        }

        BubbleMigrator.MigrationResult migrate(Bubble source, Bubble target) throws Exception {
            migrator.setBubbleTransferFactory((server, bubble) -> target);
            return migrator.migrate(source, sourceServer, targetServer).get(30, TimeUnit.SECONDS);
        }
    }

    private UUID nextUuid() {
        return new UUID(random.nextLong(), random.nextLong());
    }

    private Path directory() {
        return tmp.resolve("wal-" + directories++);
    }

    private Bubble sourceBubble(List<String> ids) {
        var bubble = bubble();
        var x = 1f;
        for (var id : ids) {
            bubble.addEntity(id, new Point3f(x++, 1f, 1f), "content-" + id);
        }
        return bubble;
    }

    private Bubble bubble() {
        var bubble = new Bubble(nextUuid(), (byte) 5, 16L, mock(Transport.class));
        closeables.add(bubble::close);
        return bubble;
    }

    private List<String> entityIds() {
        var ids = new ArrayList<String>();
        for (var i = 0; i < ENTITIES; i++) {
            ids.add(nextUuid().toString());
        }
        return ids;
    }

    /** A target whose neighbours never acknowledge, so the migration rolls back after staging. */
    private Bubble unacknowledgedTarget() {
        var target = spy(bubble());
        doReturn(CompletableFuture.<Void>failedFuture(new IllegalStateException("injected: no neighbor ack")))
            .when(target).broadcastMoveAsync();
        return target;
    }

    /** Replay a copy of the log into a fresh state machine, as a restarted node does. */
    private Map<String, EntityMigrationState> replay(Path walDir) throws IOException {
        var copy = copyOf(walDir);
        var fsm = new EntityMigrationStateMachine(new FirefliesViewMonitor(new MockFirefliesView<>()));
        var states = new HashMap<String, EntityMigrationState>();
        var ids = new ArrayList<String>();
        var sink = new MigrationRecoveryStateSink(fsm);
        try (var pm = new PersistenceManager(nodeId, copy, sink)) {
            for (var event : pm.recover().events()) {
                if (event.get("entityId") instanceof String id) {
                    ids.add(id);
                }
                if (event.get("entityIds") instanceof List<?> list) {
                    list.forEach(id -> ids.add((String) id));
                }
            }
        }
        for (var id : ids) {
            var state = fsm.getState(id);
            if (state != null) {
                states.put(id, state);
            }
        }
        return states;
    }

    private Path copyOf(Path walDir) throws IOException {
        var copy = directory();
        Files.createDirectories(copy);
        try (var files = Files.list(walDir)) {
            for (var file : files.toList()) {
                Files.copy(file, copy.resolve(file.getFileName()));
            }
        }
        return copy;
    }

    private static List<UUID> uuids(List<String> ids) {
        return ids.stream().map(UUID::fromString).toList();
    }

    private static Map<String, EntityMigrationState> all(List<String> ids, EntityMigrationState state) {
        return ids.stream().collect(Collectors.toMap(id -> id, id -> state));
    }

    private static Map<String, EntityMigrationState> only(Map<String, EntityMigrationState> states, List<String> ids) {
        var subset = new HashMap<>(states);
        subset.keySet().retainAll(ids);
        return subset;
    }

    private static void assertInTargetOnly(List<String> ids, Bubble target) {
        for (var id : ids) {
            assertTrue(target.getEntities().contains(id), "target lacks " + id);
        }
        assertEquals(ids.size(), target.entityCount());
    }

    private static void assertInSourceOnly(List<String> ids, Bubble source, Bubble target) {
        assertEquals(ids.size(), source.entityCount(), "the source keeps every entity");
        assertEquals(0, target.entityCount(), "the target keeps none");
    }

    /** Writes and forces of one migration with a healthy disk. */
    private int[] countOperations(boolean succeeds) throws Exception {
        var node = new Node(directory());
        var result = node.migrate(sourceBubble(entityIds()), succeeds ? bubble() : unacknowledgedTarget());
        assertEquals(succeeds, result.success(), result.message());
        assertTrue(node.disk.writes >= ENTITIES, "the fault seam must see the records: " + node.disk.writes);
        return new int[] { node.disk.writes, node.disk.syncs };
    }

    // ---------------------------------------------------------------- tests

    @Test
    void successfulMigrationReplaysAsDeparted() throws Exception {
        var node = new Node(directory());
        var ids = entityIds();
        var source = sourceBubble(ids);
        var target = bubble();

        assertTrue(node.migrate(source, target).success());

        assertInTargetOnly(ids, target);
        assertEquals(all(ids, EntityMigrationState.DEPARTED), replay(node.dir));
    }

    @Test
    void aFailedRecordWriteLeavesEveryEntityOnTheSource() throws Exception {
        var writes = countOperations(true)[0];
        for (var fault : List.of(Fault.WRITE_FAILS, Fault.WRITE_TORN)) {
            for (var k = 1; k <= writes; k++) {
                failedMigrationThenHealthyOne(fault, k);
            }
        }
    }

    @Test
    void aFailedForceLeavesEveryEntityOnTheSource() throws Exception {
        var syncs = countOperations(true)[1];
        assertEquals(2, syncs, "the departures and the commit are each forced");
        for (var k = 1; k <= syncs; k++) {
            failedMigrationThenHealthyOne(Fault.SYNC_FAILS, k);
        }
    }

    private void failedMigrationThenHealthyOne(Fault fault, int k) throws Exception {
        var at = fault + " at " + k;
        var node = new Node(directory());
        node.disk.fault = fault;
        node.disk.faultAt = k;
        var ids = entityIds();
        var source = sourceBubble(ids);
        var target = bubble();

        var result = node.migrate(source, target);

        assertFalse(result.success(), at);
        assertInSourceOnly(ids, source, target);
        assertEquals(Map.of(), replay(node.dir), at + ": a rolled-back move is neither completed nor open");

        // The log is still usable, and what was left in it does not disturb a later migration of the same entities.
        node.disk.fault = Fault.NONE;
        var second = bubble();
        assertTrue(node.migrate(source, second).success(), at);
        assertEquals(all(ids, EntityMigrationState.DEPARTED), replay(node.dir), at);
    }

    @Test
    void aDeadDiskNeverLeavesAnEntityLoggedAsDeparted() throws Exception {
        var operations = countOperations(true);
        for (var k = 1; k <= operations[0]; k++) {
            deadDisk(Fault.DISK_DIES, k);
        }
        // A disk that dies at the last force, the commit's, leaves the record in the file: see
        // aCommitThatCanBeNeitherCutOutNorAbortedLeavesTheBubbleInDoubt.
        for (var k = 1; k < operations[1]; k++) {
            deadDisk(Fault.DISK_DIES_AT_FORCE, k);
        }
    }

    /** The rollback cannot be recorded: the departures may stay open, but nothing says the entities left. */
    private void deadDisk(Fault fault, int k) throws Exception {
        var at = fault + " at " + k;
        var node = new Node(directory());
        node.disk.fault = fault;
        node.disk.faultAt = k;
        var ids = entityIds();
        var source = sourceBubble(ids);
        var target = bubble();

        assertFalse(node.migrate(source, target).success(), at);

        assertInSourceOnly(ids, source, target);
        var states = replay(node.dir);
        assertFalse(states.containsValue(EntityMigrationState.DEPARTED), at + ": " + states);
        node.disk.fault = Fault.NONE;          // so that it closes
        node.disk.dead = false;
    }

    @Test
    void restartAfterACrashAtAnyRecordWriteAgreesOnOneOwner() throws Exception {
        var writes = countOperations(true)[0];
        for (var point : CrashPoint.values()) {
            for (var k = 1; k <= writes; k++) {
                var at = point + " of write " + k;
                var node = new Node(directory());
                node.disk.crashPoint = point;
                node.disk.crashAtWrite = k;
                node.disk.crashDir = directory();
                var ids = entityIds();
                var source = sourceBubble(ids);
                // The order the migrator logs the departures in.
                var logged = source.getAllEntityRecords().stream().map(r -> r.id()).toList();
                assertTrue(node.migrate(source, bubble()).success(), at);

                var states = replay(node.disk.crashDir);
                if (k == writes && point == CrashPoint.AFTER_WRITE) {
                    assertEquals(all(ids, EntityMigrationState.DEPARTED), states, at);
                } else {
                    // The commit is the last write; before it, the k-th departure is there only once wholly written.
                    var departures = k == writes ? ENTITIES : point == CrashPoint.AFTER_WRITE ? k : k - 1;
                    assertEquals(all(logged.subList(0, departures), EntityMigrationState.MIGRATING_OUT), states, at);
                }

                // The restarted node goes on writing to that log, and the next restart still reads it.
                var restarted = new Node(node.disk.crashDir);
                var later = entityIds();
                assertTrue(restarted.migrate(sourceBubble(later), bubble()).success(), at);
                var after = replay(restarted.dir);
                assertEquals(all(later, EntityMigrationState.DEPARTED), only(after, later), at);
                assertEquals(states, only(after, ids), at);
            }
        }
    }

    @Test
    void departuresAreForcedBeforeTheMoveIsActedOn() throws Exception {
        var writes = countOperations(true)[0];
        var node = new Node(directory());
        node.disk.crashPoint = CrashPoint.BEFORE_WRITE;
        node.disk.crashAtWrite = writes;          // the commit record
        node.disk.crashDir = directory();
        node.disk.powerLoss = true;
        var ids = entityIds();

        assertTrue(node.migrate(sourceBubble(ids), bubble()).success());

        assertEquals(all(ids, EntityMigrationState.MIGRATING_OUT), replay(node.disk.crashDir),
                     "the departures were on the disk when the move was broadcast");
    }

    @Test
    void aRolledBackMigrationReplaysAsNoMoveAtEveryFaultOfTheRollback() throws Exception {
        var writes = countOperations(false)[0];
        assertTrue(writes > ENTITIES, "a rollback writes a record: " + writes);

        var clean = new Node(directory());
        var cleanIds = entityIds();
        var cleanSource = sourceBubble(cleanIds);
        var cleanTarget = unacknowledgedTarget();
        assertFalse(clean.migrate(cleanSource, cleanTarget).success());
        assertInSourceOnly(cleanIds, cleanSource, cleanTarget);
        assertEquals(Map.of(), replay(clean.dir));

        // An abort that could not be forced is still in the file.
        var unforced = new Node(directory());
        unforced.disk.fault = Fault.SYNC_FAILS;
        unforced.disk.faultAt = 2;                  // departures, then the abort
        assertFalse(unforced.migrate(sourceBubble(entityIds()), unacknowledgedTarget()).success());
        assertEquals(2, unforced.disk.syncs, "the abort is forced");
        assertEquals(Map.of(), replay(unforced.dir));

        // A fault while writing the abort leaves the departures open, never committed.
        for (var k = ENTITIES + 1; k <= writes; k++) {
            var node = new Node(directory());
            node.disk.fault = Fault.WRITE_FAILS;
            node.disk.faultAt = k;
            var ids = entityIds();
            var source = sourceBubble(ids);
            var target = unacknowledgedTarget();

            assertFalse(node.migrate(source, target).success(), "write " + k);

            assertInSourceOnly(ids, source, target);
            assertEquals(all(ids, EntityMigrationState.MIGRATING_OUT), replay(node.dir), "write " + k);
        }
    }

    @Test
    void anAbortThatCannotBeWrittenAfterNoCommitLeavesTheDeparturesOpen() throws Exception {
        var writes = countOperations(false)[0];
        var node = new Node(directory());
        node.disk.fault = Fault.WRITE_FAILS;
        node.disk.faultAt = writes;                  // the abort
        var ids = entityIds();
        var source = sourceBubble(ids);

        var result = node.migrate(source, unacknowledgedTarget());

        assertFalse(result.success());
        assertFalse(result.message().startsWith("IN DOUBT"), result.message());
        assertFalse(node.migrator.isInDoubt(source.id()), "nothing says these entities moved");
        assertEquals(all(ids, EntityMigrationState.MIGRATING_OUT), replay(node.dir));
        assertTrue(node.migrate(source, bubble()).success(), "so the bubble can be moved");
    }

    @Test
    void aCommitThatCanBeNeitherCutOutNorAbortedLeavesTheBubbleInDoubt() throws Exception {
        var node = new Node(directory());
        node.disk.fault = Fault.DISK_DIES_AT_FORCE;
        node.disk.faultAt = 2;                      // the commit: departures are forced first
        var ids = entityIds();
        var source = sourceBubble(ids);
        var target = bubble();

        var result = node.migrate(source, target);

        assertFalse(result.success());
        assertTrue(result.message().startsWith("IN DOUBT"), result.message());
        assertTrue(node.migrator.isInDoubt(source.id()));
        assertInSourceOnly(ids, source, target);
        // The doubt: the record is in the file, and a commit record is terminal.
        assertEquals(all(ids, EntityMigrationState.DEPARTED), replay(node.dir));
        var written = node.disk.writes;
        var again = node.migrate(source, bubble());
        assertFalse(again.success(), "a bubble in doubt is not moved again");
        assertTrue(again.message().startsWith("IN DOUBT"), again.message());
        assertEquals(written, node.disk.writes, "and nothing more is logged for it");

        // A process that gets its disk back before it stops cuts the record out.
        node.disk.fault = Fault.NONE;
        node.disk.dead = false;
        node.pm.compact();
        assertEquals(all(ids, EntityMigrationState.MIGRATING_OUT), replay(node.dir));
    }

    @Test
    void aCommitNotCutOutAtOnceIsCutOutAheadOfTheAbort() throws Exception {
        for (var abortFails : List.of(false, true)) {
            var writes = countOperations(true)[0];
            var node = new Node(directory());
            node.disk.fault = Fault.SYNC_FAILS;
            node.disk.faultAt = 2;                      // the commit
            node.disk.failingTruncates = 1;             // and its cut-back, but not the retry
            node.disk.alsoFailWriteAt = abortFails ? writes + 1 : 0;
            var ids = entityIds();
            var source = sourceBubble(ids);
            var target = bubble();

            var result = node.migrate(source, target);

            var at = "abort fails: " + abortFails;
            assertFalse(result.success(), at);
            assertInSourceOnly(ids, source, target);
            assertFalse(node.migrator.isInDoubt(source.id()), at + ": no commit record stands");
            assertEquals(abortFails ? all(ids, EntityMigrationState.MIGRATING_OUT) : Map.of(), replay(node.dir), at);
        }
    }

    // ---------------------------------------------------------------- a commit record that cannot be cut back out

    /** The commit's force fails and nothing can be cut: the source keeps its entities and the log holds the commit. */
    private Stuck stuckCommit() throws Exception {
        var node = new Node(directory());
        node.disk.fault = Fault.SYNC_FAILS;
        node.disk.faultAt = 2;                      // the commit: departures are forced first
        node.disk.failingTruncates = Integer.MAX_VALUE;
        node.disk.failedForceStillReaches = true;
        var ids = entityIds();
        var source = sourceBubble(ids);
        var target = bubble();

        var result = node.migrate(source, target);

        assertTrue(result.message().startsWith("IN DOUBT"), result.message());
        assertInSourceOnly(ids, source, target);
        assertTrue(node.migrator.isInDoubt(source.id()));
        return new Stuck(node, ids, source);
    }

    private record Stuck(Node node, List<String> ids, Bubble source) {
    }

    private Map<String, byte[]> segmentBytes(Path dir) throws IOException {
        var bytes = new HashMap<String, byte[]>();
        try (var files = Files.list(dir)) {
            for (var file : files.filter(f -> f.toString().endsWith(".log")).toList()) {
                bytes.put(file.getFileName().toString(), Files.readAllBytes(file));
            }
        }
        return bytes;
    }

    @Test
    void aStopThatStillCannotCutWritesNothingAndLeavesTheCommit() throws Exception {
        var stuck = stuckCommit();
        var node = stuck.node();
        var logged = segmentBytes(node.dir);

        node.pm.closeClean();

        var after = segmentBytes(node.dir);
        assertEquals(logged.keySet(), after.keySet(), "nothing is compacted");
        logged.forEach((name, bytes) -> assertArrayEquals(bytes, after.get(name), name));
        // The loss case: the source held these, and a restart reads them as departed.
        assertEquals(all(stuck.ids(), EntityMigrationState.DEPARTED), replay(node.dir));
    }

    private interface Touch {
        void accept(Node node) throws IOException;
    }

    /** Runs {@code action} inside the next clean stop, between its check for a failed record and its compaction. */
    private void duringTheNextStop(PersistenceManager pm, Runnable action) {
        var done = new AtomicBoolean();
        pm.setClock(new Clock() {
            @Override
            public long currentTimeMillis() {
                if (done.compareAndSet(false, true)) {
                    action.run();
                }
                return clock.currentTimeMillis();
            }

            @Override
            public long nanoTime() {
                return clock.nanoTime();
            }
        });
    }

    @Test
    void aStopWhoseCompactionIsRefusedClosesTheManagerAndTheLog() throws Exception {
        var node = new Node(directory());
        var ids = entityIds().stream().map(UUID::fromString).toList();
        node.pm.logEntityDeparture(ids.get(0), nextUuid(), nextUuid());
        node.pm.logMigrationCommit(ids.get(0));         // closed: compaction would drop it
        node.pm.logEntityDeparture(ids.get(1), nextUuid(), nextUuid());
        var logged = new HashMap<String, byte[]>();
        duringTheNextStop(node.pm, () -> {
            node.disk.fault = Fault.SYNC_FAILS;
            node.disk.faultAt = node.disk.syncs + 1;
            node.disk.failingTruncates = Integer.MAX_VALUE;
            node.disk.failedForceStillReaches = true;
            assertThrows(IOException.class, () -> node.pm.logMigrationCommit(ids.get(1)));
            try {
                logged.putAll(segmentBytes(node.dir));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });

        assertThrows(IOException.class, node.pm::closeClean);

        var closed = assertThrows(IllegalStateException.class,
                                  () -> node.pm.logViewSynchronyAck(ids.get(2), nextUuid(), true));
        assertTrue(closed.getMessage().contains("closed"), closed.getMessage());
        node.disk.failingTruncates = 0;
        node.pm.closeClean();                           // the manager is closed: nothing to do
        var after = segmentBytes(node.dir);
        assertEquals(logged.keySet(), after.keySet());
        logged.forEach((name, bytes) -> assertArrayEquals(bytes, after.get(name), name));
    }

    @Test
    void aStopThatFailsAndThenCannotCloseReportsTheStopAndSuppressesTheClose() throws Exception {
        var node = new Node(directory());
        node.pm.logEntityDeparture(nextUuid(), nextUuid(), nextUuid());     // open: the stop rewrites the log
        node.disk.failingPublishes = 1;                                     // the compaction
        node.disk.segmentForcesFailFrom = node.disk.syncs + 1;              // and the close's flush

        var stop = assertThrows(IOException.class, node.pm::closeClean);

        assertTrue(stop.getMessage().contains("rename"), stop.getMessage());
        assertEquals(1, stop.getSuppressed().length, stop.getMessage());
        assertTrue(stop.getSuppressed()[0].getMessage().contains("segment force"),
                   stop.getSuppressed()[0].getMessage());
    }

    private void assertLogClosed(PersistenceManager pm) {
        var closed = assertThrows(IllegalStateException.class,
                                  () -> pm.logViewSynchronyAck(nextUuid(), nextUuid(), true));
        assertTrue(closed.getMessage().contains("closed"), closed.getMessage());
    }

    @Test
    void aCloseWhoseFlushFailsStillClosesTheLog() throws Exception {
        var node = new Node(directory());
        node.pm.logEntityDeparture(nextUuid(), nextUuid(), nextUuid());
        node.disk.segmentForcesFailFrom = node.disk.syncs + 1;

        var failed = assertThrows(IOException.class, node.pm::close);

        assertTrue(failed.getMessage().contains("segment force"), failed.getMessage());
        assertEquals(0, failed.getSuppressed().length);
        assertEquals(1, node.disk.closes);
        assertLogClosed(node.pm);
        node.pm.close();                                    // closed: nothing to do
        assertEquals(1, node.disk.closes);
    }

    @Test
    void aCloseWhoseFlushAndLogCloseBothFailThrowsTheFirst() throws Exception {
        var node = new Node(directory());
        node.pm.logEntityDeparture(nextUuid(), nextUuid(), nextUuid());
        node.disk.segmentForcesFailFrom = node.disk.syncs + 1;
        node.disk.failClose = true;

        var failed = assertThrows(IOException.class, node.pm::close);

        assertTrue(failed.getMessage().contains("segment force"), failed.getMessage());
        assertEquals(1, failed.getSuppressed().length, failed.getMessage());
        assertTrue(failed.getSuppressed()[0].getMessage().contains("cannot close"),
                   failed.getSuppressed()[0].getMessage());
        node.pm.close();
        assertEquals(1, node.disk.closes);
    }

    @Test
    void aLogThatCannotBeOpenedLeavesNoSegmentOpen() throws Exception {
        var dir = directory();
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("node-" + nodeId + ".log"), "{\"version\":1,\"ty");     // a torn tail
        var disk = new Disk(dir);
        disk.segmentForcesFailFrom = 1;                     // its repair is forced after the segment is opened

        assertThrows(IOException.class, () -> new WriteAheadLog(nodeId, dir, Long.MAX_VALUE, disk));

        assertEquals(1, disk.closes);
    }

    /** What the manager logs, kept for the rest of the test. */
    private ListAppender<ILoggingEvent> managerLog() {
        return linesOf(PersistenceManager.class);
    }

    private ListAppender<ILoggingEvent> linesOf(Class<?> source) {
        var logger = (Logger) LoggerFactory.getLogger(source);
        var level = logger.getLevel();
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.setLevel(Level.INFO);
        logger.addAppender(appender);
        closeables.add(() -> {
            logger.detachAppender(appender);
            logger.setLevel(level);
        });
        return appender;
    }

    private static List<ILoggingEvent> flushLines(ListAppender<ILoggingEvent> log) {
        return log.list.stream().filter(e -> e.getFormattedMessage().startsWith("Batch flush")).toList();
    }

    private static void assertInDoubtError(ILoggingEvent line, List<String> ids) {
        assertEquals(Level.ERROR, line.getLevel());
        assertNotNull(line.getThrowableProxy(), line.getFormattedMessage());
        assertTrue(line.getFormattedMessage().contains("IN DOUBT"), line.getFormattedMessage());
        ids.forEach(id -> assertTrue(line.getFormattedMessage().contains(id), line.getFormattedMessage()));
    }

    @Test
    void aFlushThatKeepsFailingIsLoggedOnceThenByTheMinute() throws Exception {
        var log = managerLog();
        var stuck = stuckCommit();
        var node = stuck.node();

        for (var tick = 0; tick < 20; tick++) {
            node.pm.batchFlush();
        }
        assertEquals(1, flushLines(log).size(), flushLines(log).toString());
        assertInDoubtError(flushLines(log).get(0), stuck.ids());

        clock.advance(59_999);
        node.pm.batchFlush();
        assertEquals(1, flushLines(log).size(), "not a minute yet");
        clock.advance(1);
        node.pm.batchFlush();
        node.pm.batchFlush();
        assertEquals(2, flushLines(log).size(), flushLines(log).toString());
        var repeated = flushLines(log).get(1);
        assertEquals(Level.WARN, repeated.getLevel());
        assertTrue(repeated.getFormattedMessage().contains(" 21 more "), repeated.getFormattedMessage());

        node.disk.failingTruncates = 0;
        node.pm.batchFlush();
        node.pm.batchFlush();
        assertEquals(3, flushLines(log).size(), flushLines(log).toString());
        assertEquals(Level.INFO, flushLines(log).get(2).getLevel());

        // The same failure again, after a success: it is new.
        node.disk.failingTruncates = Integer.MAX_VALUE;
        node.disk.segmentForcesFailFrom = node.disk.syncs + 1;
        var ids = stuck.ids().stream().map(UUID::fromString).toList();
        assertThrows(IOException.class, () -> node.pm.logMigrationCommit(ids));
        node.pm.batchFlush();
        assertEquals(4, flushLines(log).size(), flushLines(log).toString());
        assertInDoubtError(flushLines(log).get(3), stuck.ids());
    }

    @Test
    void aFlushThatFailsOverAnotherCommitIsLoggedAtOnce() throws Exception {
        var log = managerLog();
        var stuck = stuckCommit();
        var node = stuck.node();
        node.pm.batchFlush();
        node.disk.failingTruncates = 0;
        node.pm.logViewSynchronyAck(nextUuid(), nextUuid(), true);      // cuts the first commit out
        node.disk.failingTruncates = Integer.MAX_VALUE;
        node.disk.segmentForcesFailFrom = node.disk.syncs + 1;
        var others = entityIds().stream().map(id -> nextUuid()).toList();
        var wal = linesOf(WriteAheadLog.class);
        assertThrows(IOException.class, () -> node.pm.logMigrationCommit(others));
        // The new commit's ids are on record at once from the log itself, before any flush
        assertTrue(wal.list.stream().anyMatch(line -> line.getLevel() == Level.ERROR && others.stream()
                                                                                             .allMatch(id -> line.getFormattedMessage()
                                                                                                                 .contains(id.toString()))),
                   wal.list.toString());

        node.pm.batchFlush();

        assertEquals(2, flushLines(log).size(), flushLines(log).toString());
        assertInDoubtError(flushLines(log).get(1), others.stream().map(UUID::toString).toList());
    }

    @Test
    void anUncheckedFlushFailureDoesNotEndTheSchedule() throws Exception {
        var log = managerLog();
        var node = new Node(directory());
        var later = new CountDownLatch(1);
        node.disk.uncheckedAtForce = new UncheckedIOException(new IOException("injected"));
        node.disk.forcedAfterwards = later;

        node.pm.startSchedulers();

        assertTrue(later.await(10, TimeUnit.SECONDS), "the tick after the one that threw");
        node.pm.close();
        var errors = flushLines(log).stream().filter(e -> e.getLevel() == Level.ERROR).toList();
        assertEquals(1, errors.size(), errors.toString());
    }

    @Test
    void anUncheckedFlushFailureIsReportedWithTheIdsOfACommitInDoubt() throws Exception {
        var log = managerLog();
        var stuck = stuckCommit();
        var node = stuck.node();
        node.disk.uncheckedAtTruncate = new IllegalStateException("injected");

        node.pm.batchFlush();
        node.pm.batchFlush();

        assertEquals(1, flushLines(log).size(), flushLines(log).toString());
        assertInDoubtError(flushLines(log).get(0), stuck.ids());
        node.disk.uncheckedAtTruncate = null;
        node.disk.failingTruncates = 0;
    }

    @Test
    void aFailedAutoCompactionWaitsAMinuteBeforeTheNextAttempt() throws Exception {
        var log = managerLog();
        var node = new Node(directory());
        departedThenCommittedInALaterSegment(node, entityIds(), entityIds());
        node.disk.failingPublishes = Integer.MAX_VALUE;           // every compaction fails at its rename
        node.pm.setCompactionThresholdBytes(1);
        var segments = segmentBytes(node.dir).size();

        for (var tick = 0; tick < 20; tick++) {
            node.pm.batchFlush();
        }
        assertEquals(1, compactionLines(log).size(), compactionLines(log).toString());
        assertEquals(Level.ERROR, compactionLines(log).get(0).getLevel());
        assertEquals(segments + 1, segmentBytes(node.dir).size(), "one attempt, one segment sealed");

        clock.advance(60_000);
        node.pm.batchFlush();
        node.pm.batchFlush();
        assertEquals(segments + 2, segmentBytes(node.dir).size(), "a minute on it is tried again, once");
        assertEquals(List.of(Level.ERROR, Level.WARN),
                     compactionLines(log).stream().map(ILoggingEvent::getLevel).toList());

        node.disk.failingPublishes = 0;
        clock.advance(60_000);
        node.pm.batchFlush();
        assertEquals("Auto-compaction for node " + nodeId + " succeeds again",
                     compactionLines(log).get(2).getFormattedMessage());
    }

    private static List<ILoggingEvent> compactionLines(ListAppender<ILoggingEvent> log) {
        return log.list.stream()
                       .filter(e -> e.getFormattedMessage().startsWith("Auto-compaction for node")
                                    && e.getLevel() != Level.DEBUG)
                       .filter(e -> !e.getFormattedMessage().contains("size trigger"))
                       .toList();
    }

    @Test
    void aCompactionThatMeetsTheClosedLogIsNotAnError() throws Exception {
        var log = managerLog();
        ((Logger) LoggerFactory.getLogger(PersistenceManager.class)).setLevel(Level.DEBUG);   // put back with the capture
        var node = new Node(directory());
        departedThenCommittedInALaterSegment(node, entityIds(), entityIds());
        node.pm.close();                                          // a tick that outlasted close()'s wait
        node.pm.setCompactionThresholdBytes(1);
        var compact = PersistenceManager.class.getDeclaredMethod("maybeCompact");
        compact.setAccessible(true);

        compact.invoke(node.pm);

        assertEquals(List.of(), compactionLines(log).stream().map(ILoggingEvent::getFormattedMessage).toList());
        assertTrue(log.list.stream().anyMatch(e -> e.getFormattedMessage().contains("met the closed log")),
                   "the compaction was tried, and met the closed log");
    }

    @Test
    void anUncheckedFlushFailureWhileTheManagerIsClosingIsStillAnError() throws Exception {
        var log = managerLog();
        var node = new Node(directory());
        var closing = PersistenceManager.class.getDeclaredField("closed");
        closing.setAccessible(true);
        var closed = (AtomicBoolean) closing.get(node.pm);
        closed.set(true);                                         // close() has begun, the log is still open
        node.disk.uncheckedAtForce = new IllegalStateException("injected");
        try {
            node.pm.batchFlush();
        } finally {
            closed.set(false);
        }

        assertEquals(1, flushLines(log).stream().filter(e -> e.getLevel() == Level.ERROR).count(),
                     flushLines(log).toString());
    }

    @Test
    void aFlushTickThatRacesCloseIsNotAnError() throws Exception {
        var log = managerLog();
        ((Logger) LoggerFactory.getLogger(PersistenceManager.class)).setLevel(Level.DEBUG);
        var node = new Node(directory());
        node.pm.close();

        node.pm.batchFlush();

        assertEquals(List.of(), flushLines(log).stream().filter(e -> e.getLevel() != Level.DEBUG).toList());
        assertTrue(flushLines(log).stream().anyMatch(e -> e.getFormattedMessage().contains("failed while stopping")),
                   "the tick was tried, and met the closed log");
    }

    @Test
    void everyWayOfTouchingTheLogCutsAFailedCommitFirst() throws Exception {
        var ways = new LinkedHashMap<String, Touch>();
        ways.put("append", node -> node.pm.logViewSynchronyAck(nextUuid(), nextUuid(), true));
        ways.put("flush", node -> node.pm.force());
        ways.put("rotate", node -> node.pm.writeAheadLog().rotate());
        ways.put("compact", node -> node.pm.compact());
        ways.put("close", node -> node.pm.close());
        ways.put("clean stop", node -> node.pm.closeClean());
        for (var way : ways.entrySet()) {
            var stuck = stuckCommit();
            var node = stuck.node();
            node.disk.failingTruncates = 0;

            way.getValue().accept(node);

            assertEquals(all(stuck.ids(), EntityMigrationState.MIGRATING_OUT), only(replay(node.dir), stuck.ids()),
                         way.getKey());
            if (!way.getKey().equals("close") && !way.getKey().equals("clean stop")) {
                var again = node.migrate(stuck.source(), bubble());
                assertFalse(again.success(), way.getKey() + ": refused for as long as this process runs");
                assertTrue(again.message().startsWith("IN DOUBT"), again.message());
            }
        }
    }

    @Test
    void closingTheLogItselfCutsAFailedCommitAndForcesTheCut() throws Exception {
        var dir = directory();
        Files.createDirectories(dir);
        var disk = new Disk(dir);
        var wal = new WriteAheadLog(nodeId, dir, Long.MAX_VALUE, disk);
        disk.fault = Fault.SYNC_FAILS;
        disk.faultAt = 1;
        disk.failingTruncates = 1;
        disk.failedForceStillReaches = true;
        assertThrows(IOException.class, () -> wal.appendDurably(record("MIGRATION_COMMIT", entityIds().get(0))));
        assertEquals(1, wal.readAllEvents().size(), "the failed commit is still in the log");

        wal.close();

        assertEquals(Map.of(), replay(dir));
        assertEquals(Map.of(), replay(disk.powerLost(directory())), "the cut is on the disk");
    }

    @Test
    void aCutThatCannotBeForcedIsNotACut() throws Exception {
        var node = new Node(directory());
        node.disk.segmentForcesFailFrom = 2;        // the commit's force, and every one after it; truncation works
        var ids = entityIds();
        var source = sourceBubble(ids);

        var result = node.migrate(source, bubble());

        assertTrue(result.message().startsWith("IN DOUBT"), result.message());
        assertTrue(node.migrator.isInDoubt(source.id()));
    }

    @Test
    void aBubbleInDoubtStaysRefusedOnceTheDiskIsBackAndTheCommitIsCut() throws Exception {
        var stuck = stuckCommit();
        var node = stuck.node();
        node.disk.failingTruncates = 0;

        node.pm.force();

        assertEquals(all(stuck.ids(), EntityMigrationState.MIGRATING_OUT), replay(node.dir), "the commit is cut out");
        var again = node.migrate(stuck.source(), bubble());
        assertFalse(again.success(), "refused for as long as this process runs");
        assertTrue(again.message().startsWith("IN DOUBT"), again.message());
        assertTrue(node.migrator.isInDoubt(stuck.source().id()));
    }

    @Test
    void aMigrationWhoseCommitWasNeverWrittenIsNotInDoubt() throws Exception {
        var node = new Node(directory());
        var secondIds = entityIds();
        var second = sourceBubble(secondIds);
        var secondTarget = spy(bubble());
        var waiting = new CountDownLatch(1);
        var acknowledged = new CompletableFuture<Void>();
        doAnswer(invocation -> {
            waiting.countDown();
            return acknowledged;
        }).when(secondTarget).broadcastMoveAsync();
        var first = sourceBubble(entityIds().stream().map(id -> nextUuid().toString()).toList());
        var firstTarget = bubble();
        node.migrator.setBubbleTransferFactory((server, bubble) -> bubble == second ? secondTarget : firstTarget);
        var secondResult = node.migrator.migrate(second, node.sourceServer, node.targetServer);
        assertTrue(waiting.await(10, TimeUnit.SECONDS), "the second has logged its departures");

        node.disk.fault = Fault.SYNC_FAILS;
        node.disk.faultAt = node.disk.syncs + 2;    // the first one's commit
        node.disk.failingTruncates = Integer.MAX_VALUE;
        node.disk.failedForceStillReaches = true;
        var firstResult = node.migrator.migrate(first, node.sourceServer, node.targetServer).get(30, TimeUnit.SECONDS);
        assertTrue(firstResult.message().startsWith("IN DOUBT"), firstResult.message());
        acknowledged.complete(null);                // the second reaches its commit, which cannot be written
        var result = secondResult.get(30, TimeUnit.SECONDS);

        assertFalse(result.success());
        assertTrue(result.message().contains("MIGRATION_COMMIT log failed"), result.message());
        assertFalse(result.message().startsWith("IN DOUBT"), result.message());
        assertFalse(node.migrator.isInDoubt(second.id()), "its commit is not in the log");
        assertInSourceOnly(secondIds, second, secondTarget);
        node.disk.failingTruncates = 0;
        assertTrue(node.migrate(second, bubble()).success(), "an ordinary failed migration can be tried again");
    }

    @Test
    void aCommitThatWasCutOutIsNotInDoubtBecauseItsAbortIsStuckInItsPlace() throws Exception {
        var node = new Node(directory());
        var ids = entityIds();
        var source = sourceBubble(ids);
        var target = bubble();
        node.disk.fault = Fault.SYNC_FAILS;
        node.disk.faultAt = 2;                              // the commit's force
        node.disk.tornWriteAt = ids.size() + 2;             // departures, the commit, then the abort
        node.disk.failingTruncateCalls.addAll(Set.of(1, 3)); // the commit's cut, not the retry, then the abort's cut

        var result = node.migrate(source, target);

        assertFalse(result.success());
        assertFalse(result.message().startsWith("IN DOUBT"), result.message());
        assertFalse(node.migrator.isInDoubt(source.id()), "the commit is cut out; what is stuck is the abort");
        assertInSourceOnly(ids, source, target);
        node.pm.force();
        assertEquals(all(ids, EntityMigrationState.MIGRATING_OUT), replay(node.dir));
    }

    @Test
    void neitherTruncationGoesAheadOverACommitThatCannotBeCutOut() throws Exception {
        var truncations = new LinkedHashMap<String, Truncation>();
        truncations.put("truncate", WriteAheadLog::truncate);
        truncations.put("keeping open departures", WriteAheadLog::truncateKeepingOpenDepartures);
        for (var truncation : truncations.entrySet()) {
            var dir = directory();
            Files.createDirectories(dir);
            var disk = new Disk(dir);
            var id = entityIds().get(0);
            try (var wal = new WriteAheadLog(nodeId, dir, Long.MAX_VALUE, disk)) {
                wal.appendDurably(record("ENTITY_DEPARTURE", id));
                disk.fault = Fault.SYNC_FAILS;
                disk.faultAt = disk.syncs + 1;
                disk.failingTruncates = Integer.MAX_VALUE;
                disk.failedForceStillReaches = true;
                assertThrows(IOException.class, () -> wal.appendDurably(record("MIGRATION_COMMIT", id)));
                var logged = segmentBytes(dir);

                assertThrows(IOException.class, () -> truncation.getValue().apply(wal), truncation.getKey());
                var after = segmentBytes(dir);
                assertEquals(logged.keySet(), after.keySet(), truncation.getKey());
                logged.forEach((name, bytes) -> assertArrayEquals(bytes, after.get(name), truncation.getKey()));

                disk.failingTruncates = 0;
                truncation.getValue().apply(wal);
                // Cut first, so the departure is still open: compaction over the commit would have dropped it.
                assertEquals(truncation.getKey().equals("truncate")
                             ? Map.of() : all(List.of(id), EntityMigrationState.MIGRATING_OUT),
                             replay(dir), truncation.getKey());
            }
        }
    }

    private interface Truncation {
        void apply(WriteAheadLog wal) throws IOException;
    }

    @Test
    void theCycleSkipsAClosedBubbleAndMovesAnother() throws Exception {
        var node = new Node(directory());
        var tumbler = spy(new SpatialTumbler((byte) 5, 16.0));
        var from = nextUuid();
        var to = nextUuid();
        doReturn(List.of(new SpatialTumbler.MigrationCandidate(0L, from, to, 0.9, 0.1)))
            .when(tumbler).findMigrationCandidates();
        var migrator = new BubbleMigrator(tumbler, Duration.ofSeconds(30), Duration.ZERO, 4);
        closeables.add(migrator::shutdown);
        var closed = sourceBubble(entityIds());
        var live = sourceBubble(entityIds().subList(0, 1));
        var target = bubble();
        migrator.setBubbleTransferFactory((server, bubble) -> target);
        closed.close();

        assertEquals(1, migrator.runMigrationCycle(Map.of(from, List.of(closed, live))),
                     "the live one, though the closed one is bigger");
        awaitNoneInFlight(migrator);
        assertTrue(live.isClosed(), "moved");
    }

    @Test
    void theCycleSkipsARefusedBubbleAndMovesAnother() throws Exception {
        var node = new Node(directory());
        var tumbler = spy(new SpatialTumbler((byte) 5, 16.0));
        var from = nextUuid();
        var to = nextUuid();
        doReturn(List.of(new SpatialTumbler.MigrationCandidate(0L, from, to, 0.9, 0.1)))
            .when(tumbler).findMigrationCandidates();
        var migrator = new BubbleMigrator(tumbler, Duration.ofSeconds(30), Duration.ZERO, 4);
        closeables.add(migrator::shutdown);
        migrator.setPersistenceManager(node.pm);
        var big = sourceBubble(entityIds());
        var small = sourceBubble(entityIds().subList(0, 1));
        var target = bubble();
        migrator.setBubbleTransferFactory((server, bubble) -> target);
        node.disk.fault = Fault.SYNC_FAILS;
        node.disk.faultAt = 2;
        node.disk.failingTruncates = 2;             // the commit's cut and the abort's
        assertTrue(migrator.migrate(big, from, to).get(30, TimeUnit.SECONDS).message().startsWith("IN DOUBT"));
        var servers = Map.of(from, List.of(big, small));

        assertEquals(1, migrator.runMigrationCycle(servers), "the next bubble, though the refused one is bigger");
        awaitNoneInFlight(migrator);
        assertTrue(small.isClosed(), "moved");
        assertFalse(big.isClosed());

        assertEquals(0, migrator.runMigrationCycle(servers), "one is in doubt and the other has moved");
    }

    private static void awaitNoneInFlight(BubbleMigrator migrator) throws InterruptedException {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (migrator.inFlightCount() > 0 && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertEquals(0, migrator.inFlightCount());
    }

    @Test
    void anOpenDepartureDoesNotStopTheBubbleBeingMigratedAgain() throws Exception {
        var node = new Node(directory());
        var ids = entityIds();
        for (var id : ids) {
            node.pm.logEntityDeparture(UUID.fromString(id), nextUuid(), nextUuid());
        }
        node.pm.closeClean();                       // a move nobody finished is still open
        assertEquals(all(ids, EntityMigrationState.MIGRATING_OUT), replay(node.dir));

        var restarted = new Node(node.dir);
        restarted.pm.recover();
        var source = sourceBubble(ids);

        assertFalse(restarted.migrator.isInDoubt(source.id()));
        assertTrue(restarted.migrate(source, bubble()).success());
        assertEquals(all(ids, EntityMigrationState.DEPARTED), replay(node.dir), "which closes the earlier departure");
    }

    // ---------------------------------------------------------------- one bubble, two migrations

    @Test
    void twoMigrationsOfOneBubbleDoNotBothSucceed() throws Exception {
        for (var cooldown : List.of(Duration.ZERO, Duration.ofSeconds(60))) {
            var migrator = new BubbleMigrator(new SpatialTumbler((byte) 5, 16.0), Duration.ofSeconds(30), cooldown, 4);
            closeables.add(migrator::shutdown);
            var passedTheCooldownCheck = new CountDownLatch(1);
            var theFirstHasFinished = new CountDownLatch(1);
            var late = new Thread[1];
            migrator.setClock(new Clock() {
                @Override
                public long currentTimeMillis() {
                    return 1_000L;
                }

                @Override
                public long nanoTime() {
                    // Read between the cooldown check and the reservation of the slot.
                    if (Thread.currentThread() == late[0]) {
                        passedTheCooldownCheck.countDown();
                        try {
                            assertTrue(theFirstHasFinished.await(30, TimeUnit.SECONDS));
                        } catch (InterruptedException e) {
                            throw new AssertionError(e);
                        }
                    }
                    return 1_000_000L;
                }
            });
            var ids = entityIds();
            var source = sourceBubble(ids);
            var target = bubble();
            migrator.setBubbleTransferFactory((server, bubble) -> target);
            var second = new CompletableFuture<BubbleMigrator.MigrationResult>();
            late[0] = new Thread(() -> second.complete(
                migrator.migrate(source, nextUuid(), nextUuid()).join()));
            late[0].start();
            assertTrue(passedTheCooldownCheck.await(30, TimeUnit.SECONDS));

            var first = migrator.migrate(source, nextUuid(), nextUuid()).get(30, TimeUnit.SECONDS);
            theFirstHasFinished.countDown();
            var result = second.get(30, TimeUnit.SECONDS);

            assertTrue(first.success(), first.message());
            assertFalse(result.success(), "the bubble has moved: " + result.message());
            assertTrue(result.message().startsWith(cooldown.isZero() ? "Bubble is closed" : "In cooldown"),
                       result.message());
            assertInTargetOnly(ids, target);
        }
    }

    // ---------------------------------------------------------------- forces

    /** Notes each file that is forced through a {@link FileChannel}, the only way the log makes anything durable. */
    private static final class Forces implements WriteAheadLog.Io {
        private final List<String> forced = new ArrayList<>();
        private int interruptAt;

        @Override
        public void force(Path file, FileChannel channel) throws IOException {
            forced.add(file.getFileName().toString());
            if (forced.size() == interruptAt) {
                Thread.currentThread().interrupt();
            }
            WriteAheadLog.Io.super.force(file, channel);
        }

        private List<String> since(int mark) {
            return List.copyOf(forced.subList(mark, forced.size()));
        }
    }

    @Test
    void everyDurableRecordIsForcedThroughAFileChannel() throws Exception {
        var dir = directory();
        var ids = uuids(entityIds());
        var base = "node-" + nodeId + ".log";
        var temp = "node-" + nodeId + ".compact.tmp";
        var forces = new Forces();
        try (var pm = new PersistenceManager(nodeId, dir)) {
            var wal = pm.writeAheadLog();
            wal.setIo(forces);
            pm.logEntityDeparture(ids.get(0), nextUuid(), nextUuid());
            assertEquals(List.of(), forces.since(0), "a departure is forced with the others, not by itself");
            pm.force();
            assertEquals(List.of(base), forces.since(0), "departures");
            var mark = forces.forced.size();
            pm.logMigrationCommit(List.of(ids.get(0)));
            assertEquals(List.of(base), forces.since(mark), "commit");
            mark = forces.forced.size();
            pm.logMigrationAbort(List.of(ids.get(1)));
            assertEquals(List.of(base), forces.since(mark), "abort");

            mark = forces.forced.size();
            wal.rotate();
            assertEquals(List.of(base, dir.getFileName().toString()), forces.since(mark), "rotation");
            pm.logEntityDeparture(ids.get(2), nextUuid(), nextUuid());
            pm.logViewSynchronyAck(ids.get(3), nextUuid(), true);
            mark = forces.forced.size();
            pm.compact();
            assertTrue(forces.since(mark).contains(temp), "compacted segment: " + forces.since(mark));
            mark = forces.forced.size();
            pm.closeClean();
            assertTrue(forces.since(mark).contains(temp), "clean stop: " + forces.since(mark));
        }

        var torn = new Forces();
        var segment = lastSegment(dir);
        Files.writeString(segment, "{\"half", StandardOpenOption.APPEND);
        new WriteAheadLog(nodeId, dir, Long.MAX_VALUE, torn).close();
        assertTrue(torn.forced.contains(segment.getFileName().toString()), "torn tail repair: " + torn.forced);
    }

    private Path lastSegment(Path dir) throws IOException {
        try (var files = Files.list(dir)) {
            return files.filter(f -> f.toString().endsWith(".log")).sorted().reduce((a, b) -> b).orElseThrow();
        }
    }

    @Test
    void anInterruptedThreadForcesAndCanStillWrite() throws Exception {
        var dir = directory();
        var ids = entityIds();
        var forces = new Forces();
        try (var wal = new WriteAheadLog(nodeId, dir, Long.MAX_VALUE, forces)) {
            Thread.currentThread().interrupt();
            try {
                var mark = forces.forced.size();
                wal.appendDurably(record("MIGRATION_COMMIT", ids.get(0)));
                wal.rotate();
                wal.appendDurably(record("MIGRATION_COMMIT", ids.get(1)));
                assertEquals(4, forces.forced.size() - mark, forces.since(mark).toString());
                assertTrue(Thread.currentThread().isInterrupted(), "the thread is still interrupted");
            } finally {
                Thread.interrupted();
            }

            // An interrupt that lands in the force itself: done again, and kept.
            var mark = forces.forced.size();
            forces.interruptAt = mark + 1;
            try {
                wal.appendDurably(record("MIGRATION_COMMIT", ids.get(2)));
                assertEquals(2, forces.forced.size() - mark, forces.since(mark).toString());
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
            wal.appendDurably(record("MIGRATION_COMMIT", ids.get(3)));
        }
        assertEquals(all(ids, EntityMigrationState.DEPARTED), replay(dir));
    }

    @Test
    void aMigrationAndARollbackEachForceTwice() throws Exception {
        for (var succeeds : List.of(true, false)) {
            var node = new Node(directory());
            var directoryForces = node.disk.directoryForces;

            var result = node.migrate(sourceBubble(entityIds()), succeeds ? bubble() : unacknowledgedTarget());

            assertEquals(succeeds, result.success(), result.message());
            assertEquals(2, node.disk.syncs, "departures, then the commit or the abort");
            assertEquals(directoryForces, node.disk.directoryForces);
        }
    }

    // ---------------------------------------------------------------- opening, failing, measuring

    @Test
    void openingForcesTheDirectoryBeforeAnythingIsAppendedDurably() throws Exception {
        var dir = directory();
        var ids = entityIds();
        Files.createDirectories(dir);
        var disk = new Disk(dir);
        disk.failDirectoryForceAt = 1;               // the first segment's entry never reaches the disk
        assertThrows(IOException.class, () -> new WriteAheadLog(nodeId, dir, Long.MAX_VALUE, disk));

        try (var wal = new WriteAheadLog(nodeId, dir, Long.MAX_VALUE, disk)) {
            wal.appendDurably(record("MIGRATION_COMMIT", ids.get(0)));
            assertEquals(all(ids.subList(0, 1), EntityMigrationState.DEPARTED), replay(disk.powerLost(directory())));
        }
    }

    @Test
    void openingForcesTheDirectoryBeforeItDeletesReplacedSegments() throws Exception {
        var node = new Node(directory());
        var moved = entityIds();
        var open = entityIds();
        departedThenCommittedInALaterSegment(node, moved, open);
        node.disk.failDirectoryForceAt = node.disk.directoryForces + 2;
        assertThrows(IOException.class, node.pm::compact);
        node.pm.close();
        var mark = node.disk.directoryEvents.size();

        new WriteAheadLog(nodeId, node.dir, Long.MAX_VALUE, node.disk).close();

        var events = node.disk.directoryEvents.subList(mark, node.disk.directoryEvents.size());
        assertEquals("force", events.get(0), events.toString());
        assertTrue(events.stream().anyMatch(e -> e.startsWith("delete ")), events.toString());
    }

    @Test
    void aCompactionWhoseRenameFailsLeavesTheLogWritable() throws Exception {
        var node = new Node(directory());
        var moved = entityIds();
        var open = entityIds();
        departedThenCommittedInALaterSegment(node, moved, open);
        node.disk.failingPublishes = 1;

        assertThrows(IOException.class, node.pm.writeAheadLog()::truncateKeepingOpenDepartures);
        var later = UUID.fromString(entityIds().get(0));
        node.pm.logEntityDeparture(later, nextUuid(), nextUuid());
        node.pm.close();

        var replayed = replay(node.dir);
        assertEquals(all(open, EntityMigrationState.MIGRATING_OUT), only(replayed, open));
        assertEquals(EntityMigrationState.MIGRATING_OUT, replayed.get(later.toString()));
    }

    @Test
    void aTruncationWhoseDeleteFailsLeavesTheLogWritable() throws Exception {
        var node = new Node(directory());
        var ids = entityIds();
        var wal = node.pm.writeAheadLog();
        wal.append(record("MIGRATION_COMMIT", ids.get(0)));
        node.disk.failingDeletes = 1;

        assertThrows(IOException.class, wal::truncate);
        wal.appendDurably(record("MIGRATION_COMMIT", ids.get(1)));
        node.pm.close();

        assertEquals(all(ids.subList(0, 2), EntityMigrationState.DEPARTED), replay(node.dir));
    }

    @Test
    void theRetainedSizeIsKeptWithoutOpeningFiles() throws Exception {
        var dir = directory();
        var ids = entityIds();
        try (var wal = new WriteAheadLog(nodeId, dir, Long.MAX_VALUE)) {
            wal.append(record("ENTITY_DEPARTURE", ids.get(0)));
            assertEquals(onDisk(dir), wal.retainedLogBytes(), "after an append");
            wal.rotate();
            wal.appendDurably(record("ENTITY_DEPARTURE", ids.get(1)));
            wal.appendDurably(record("MIGRATION_COMMIT", ids.get(1)));
            assertEquals(onDisk(dir), wal.retainedLogBytes(), "after a rotation");
            wal.compactCompletedMigrations();
            assertEquals(onDisk(dir), wal.retainedLogBytes(), "after a compaction");
            wal.truncateKeepingOpenDepartures();
            assertEquals(onDisk(dir), wal.retainedLogBytes(), "after a clean stop's rewrite");
            wal.rotate();
        }
        try (var wal = new WriteAheadLog(nodeId, dir, Long.MAX_VALUE)) {
            var size = wal.retainedLogBytes();
            assertEquals(onDisk(dir), size, "after reopening");
            // A sealed segment changed behind the log's back: the figure does not come from reading it.
            Path sealed;
            try (var files = Files.list(dir)) {       // the one with records: the segment being written is empty
                sealed = files.filter(f -> f.toString().endsWith(".log") && f.toFile().length() > 0).findFirst()
                              .orElseThrow();
            }
            Files.writeString(sealed, "x", StandardOpenOption.APPEND);
            assertEquals(size, wal.retainedLogBytes());
            wal.truncate();
            assertEquals(0, wal.retainedLogBytes());
        }
    }

    private long onDisk(Path dir) throws IOException {
        try (var files = Files.list(dir)) {
            long total = 0;
            for (var file : files.filter(f -> f.toString().endsWith(".log")).toList()) {
                total += Files.size(file);
            }
            return total;
        }
    }

    // ---------------------------------------------------------------- history, validation, the old form

    @Test
    void aHistoryReplaysTheSameBeforeAndAfterCompactionAndACleanStop() throws Exception {
        for (var ending : List.of("commit", "abort", "open")) {
            var dir = directory();
            var ids = entityIds();
            var one = UUID.fromString(ids.get(0));
            var two = UUID.fromString(ids.get(1));
            try (var pm = new PersistenceManager(nodeId, dir)) {
                pm.logEntityDeparture(one, nextUuid(), nextUuid());
                pm.logEntityDeparture(two, nextUuid(), nextUuid());
                pm.logMigrationCommit(List.of(one, two));
                pm.writeAheadLog().rotate();
                pm.logEntityDeparture(one, nextUuid(), nextUuid());
                if (ending.equals("commit")) {
                    pm.logMigrationCommit(List.of(one));
                } else if (ending.equals("abort")) {
                    pm.logMigrationAbort(List.of(one));
                }
                pm.force();
                var before = replay(dir);
                assertEquals(EntityMigrationState.DEPARTED, before.get(ids.get(1)), ending);
                pm.compact();
                assertSameOwners(before, replay(dir), ids, ending + ", compacted");
                pm.closeClean();
                assertSameOwners(before, replay(dir), ids, ending + ", clean stop");
            }
        }
    }

    /** Compaction drops closed moves, so departed and unknown are one answer; open must stay open. */
    private static void assertSameOwners(Map<String, EntityMigrationState> before,
                                         Map<String, EntityMigrationState> after, List<String> ids, String at) {
        for (var id : ids) {
            var open = before.get(id) == EntityMigrationState.MIGRATING_OUT;
            assertEquals(open, after.get(id) == EntityMigrationState.MIGRATING_OUT, at + ": " + id);
            assertTrue(open || after.get(id) == null || after.get(id) == EntityMigrationState.DEPARTED, at);
        }
    }

    @Test
    void validatingAFullReplayAgainstTheCheckpointFailsAfterACleanStopThatKeptOpenDepartures() throws Exception {
        var dir = directory();
        try (var pm = new PersistenceManager(nodeId, dir)) {
            pm.logEntityDeparture(UUID.fromString(entityIds().get(0)), nextUuid(), nextUuid());
            pm.closeClean();
        }
        var recovery = new EventRecovery(dir);
        var recovered = recovery.recover(nodeId);      // itself checks against a zero checkpoint, and passes

        assertFalse(recovery.validateRecoveryIntegrity(recovered), "it validates a tail after the checkpoint");
        assertTrue(recovery.validateRecoveryIntegrity(
            new RecoveredState(CheckpointMetadata.now(0, clock), recovered.events(), 1, 0)));
    }

    @Test
    void aSingleEntityCommitIsWrittenAsAListAndTheOldFormIsStillRead() throws Exception {
        var written = directory();
        var id = UUID.fromString(entityIds().get(0));
        try (var pm = new PersistenceManager(nodeId, written)) {
            pm.logMigrationCommit(id);
        }
        var line = Files.readString(written.resolve("node-" + nodeId + ".log"));
        assertTrue(line.contains("\"entityIds\"") && !line.contains("\"entityId\""), line);

        var old = directory();
        Files.createDirectories(old);
        var earlier = "{\"version\":1,\"type\":\"%s\",\"timestamp\":\"2026-01-10T05:47:00Z\",\"sequence\":%d,"
                      + "\"entityId\":\"" + id + "\"%s}\n";
        Files.writeString(old.resolve("node-" + nodeId + ".log"),
                          earlier.formatted("ENTITY_DEPARTURE", 1, ",\"state\":\"MIGRATING_OUT\"")
                          + earlier.formatted("MIGRATION_COMMIT", 2, ""));
        assertEquals(Map.of(id.toString(), EntityMigrationState.DEPARTED), replay(old));
        try (var pm = new PersistenceManager(nodeId, old)) {
            assertEquals(2, pm.compact().prunedEvents());
        }
    }

    @Test
    void compactionCutShortBetweenItsRenameAndItsDeletesReplaysTheSame() throws Exception {
        var node = new Node(directory());
        var moved = entityIds();
        var open = entityIds();
        departedThenCommittedInALaterSegment(node, moved, open);
        node.disk.deleteStates = this::directory;

        node.pm.compact();

        assertFalse(node.disk.beforeDeletes.isEmpty(), "compaction deletes the segments it replaced");
        assertOwners(withEnd(node.disk.beforeDeletes, node.dir), moved, open);
    }

    @Test
    void aCleanStopCutShortBetweenItsRenameAndItsDeletesReplaysTheSame() throws Exception {
        for (var openCount : List.of(0, ENTITIES)) {
            var node = new Node(directory());
            var moved = entityIds();
            var open = entityIds().subList(0, openCount);
            departedThenCommittedInALaterSegment(node, moved, open);
            node.disk.deleteStates = this::directory;

            node.pm.closeClean();

            assertFalse(node.disk.beforeDeletes.isEmpty(), "a clean stop deletes segments");
            assertOwners(withEnd(node.disk.beforeDeletes, node.dir), moved, open);
        }
    }

    private void departedThenCommittedInALaterSegment(Node node, List<String> moved, List<String> open)
    throws IOException {
        for (var id : uuids(moved)) {
            node.pm.logEntityDeparture(id, nextUuid(), nextUuid());
        }
        for (var id : uuids(open.subList(0, open.size() / 2))) {
            node.pm.logEntityDeparture(id, nextUuid(), nextUuid());
        }
        node.pm.writeAheadLog().rotate();
        node.pm.logMigrationCommit(uuids(moved));
        for (var id : uuids(open.subList(open.size() / 2, open.size()))) {
            node.pm.logEntityDeparture(id, nextUuid(), nextUuid());
        }
        node.pm.force();
    }

    private static List<Path> withEnd(List<Path> states, Path end) {
        var all = new ArrayList<>(states);
        all.add(end);
        return all;
    }

    /** At every state the log was in, and at the end: nothing committed reads as open, nothing open is lost. */
    private void assertOwners(List<Path> states, List<String> moved, List<String> open) throws IOException {
        for (var state : states) {
            var replayed = replay(state);
            assertEquals(all(open, EntityMigrationState.MIGRATING_OUT), only(replayed, open), state.toString());
            assertFalse(only(replayed, moved).containsValue(EntityMigrationState.MIGRATING_OUT),
                        state + ": " + replayed);

            // Opening the log there removes what the compacted segment replaced, and changes nothing else.
            var reopened = copyOf(state);
            new PersistenceManager(nodeId, reopened).close();
            assertEquals(replayed, replay(reopened), state.toString());
            try (var files = Files.list(reopened)) {
                assertTrue(files.filter(f -> f.toString().endsWith(".log")).count() <= 2, state.toString());
            }
        }
    }

    @Test
    void aRecordForcedIntoASegmentSurvivesPowerLoss() throws Exception {
        var dir = directory();
        var disk = new Disk(dir);
        var ids = entityIds();
        try (var wal = new WriteAheadLog(nodeId, dir, Long.MAX_VALUE, disk)) {
            wal.appendDurably(record("MIGRATION_COMMIT", ids.get(0)));
            assertEquals(all(ids.subList(0, 1), EntityMigrationState.DEPARTED), replay(disk.powerLost(directory())),
                         "in the first segment");

            wal.append(record("MIGRATION_COMMIT", ids.get(1)));     // not forced: leaving the segment forces it
            wal.rotate();
            wal.appendDurably(record("MIGRATION_COMMIT", ids.get(2)));
            assertEquals(all(ids.subList(0, 3), EntityMigrationState.DEPARTED), replay(disk.powerLost(directory())),
                         "in a segment rotated to");

            wal.truncate();
            wal.appendDurably(record("MIGRATION_COMMIT", ids.get(3)));
            assertEquals(all(ids.subList(3, 4), EntityMigrationState.DEPARTED), replay(disk.powerLost(directory())),
                         "in the segment a truncation starts");
        }
    }

    @Test
    void powerLossWhileCompactionReplacesSegmentsLosesNothing() throws Exception {
        var node = new Node(directory());
        var moved = entityIds();
        var open = entityIds();
        departedThenCommittedInALaterSegment(node, moved, open);
        node.disk.powerLossStates = this::directory;

        node.pm.compact();

        assertFalse(node.disk.powerLostAtDeletes.isEmpty(), "compaction deletes the segments it replaced");
        assertOwners(withEnd(node.disk.powerLostAtDeletes, node.disk.powerLost(directory())), moved, open);
    }

    @Test
    void powerLossDuringACleanStopNeitherLosesAnOpenMoveNorReopensACommittedOne() throws Exception {
        for (var openCount : List.of(0, ENTITIES)) {
            var node = new Node(directory());
            var moved = entityIds();
            var open = entityIds().subList(0, openCount);
            departedThenCommittedInALaterSegment(node, moved, open);
            node.disk.powerLossStates = this::directory;

            node.pm.closeClean();

            assertFalse(node.disk.powerLostAtDeletes.isEmpty(), "a clean stop deletes segments");
            assertOwners(withEnd(node.disk.powerLostAtDeletes, node.disk.powerLost(directory())), moved, open);
        }
    }

    @Test
    void aRenameNeverForcedIsForcedBeforeTheSegmentsItReplacedAreDeleted() throws Exception {
        var node = new Node(directory());
        var moved = entityIds();
        var open = entityIds();
        departedThenCommittedInALaterSegment(node, moved, open);
        node.disk.failDirectoryForceAt = node.disk.directoryForces + 2;    // compaction's rename, after its rotation
        assertThrows(IOException.class, node.pm::compact);
        node.pm.close();
        node.disk.powerLossStates = this::directory;

        new WriteAheadLog(nodeId, node.dir, Long.MAX_VALUE, node.disk).close();

        assertFalse(node.disk.powerLostAtDeletes.isEmpty(), "reopening deletes what was replaced");
        assertOwners(withEnd(node.disk.powerLostAtDeletes, node.disk.powerLost(directory())), moved, open);
    }

    @Test
    void theDirectoryIsForcedAfterASegmentIsCreatedRenamedOrDeleted() throws Exception {
        var dir = directory();
        var disk = new Disk(dir);
        var base = "node-" + nodeId + ".log";
        try (var wal = new WriteAheadLog(nodeId, dir, Long.MAX_VALUE, disk)) {
            assertEquals(List.of("force"), disk.directoryEvents, "the first segment");

            wal.append(record("ENTITY_DEPARTURE", nextUuid().toString()));
            disk.directoryEvents.clear();
            wal.rotate();
            assertEquals(List.of("force"), disk.directoryEvents, "rotation");

            var moved = nextUuid().toString();
            wal.append(record("ENTITY_DEPARTURE", moved));
            wal.append(record("MIGRATION_COMMIT", moved));
            disk.directoryEvents.clear();
            wal.compactCompletedMigrations();
            // Its own rotation, the rename, then each delete: none before the rename is on the disk.
            assertEquals(List.of("force", "force", "delete " + base, "force"), disk.directoryEvents);

            disk.directoryEvents.clear();
            wal.truncateKeepingOpenDepartures();
            assertEquals("force", disk.directoryEvents.getFirst(), "the rename: " + disk.directoryEvents);
            assertEquals("force", disk.directoryEvents.getLast(), disk.directoryEvents.toString());

            disk.directoryEvents.clear();
            wal.truncate();
            assertEquals(List.of("delete node-" + nodeId + "-2.log", "force", "force"), disk.directoryEvents,
                         "delete, then create");
        }
    }

    @Test
    void aDirectoryThatCannotBeForcedKeepsEverySegment() throws Exception {
        var dir = directory();
        var disk = new Disk(dir);
        var moved = nextUuid().toString();
        try (var wal = new WriteAheadLog(nodeId, dir, Long.MAX_VALUE, disk)) {
            wal.append(record("ENTITY_DEPARTURE", moved));
            wal.rotate();
            wal.append(record("MIGRATION_COMMIT", moved));
            disk.failDirectoryForceAt = disk.directoryForces + 2;       // after compaction's rename

            assertThrows(IOException.class, wal::compactCompletedMigrations);

            assertTrue(Files.exists(dir.resolve("node-" + nodeId + ".log")), "the replaced segment is kept");

            disk.failDirectoryForceAt = disk.directoryForces + 1;       // at the next rotation
            assertThrows(IOException.class, wal::rotate);
            assertFalse(Files.exists(dir.resolve("node-" + nodeId + "-3.log")), "no empty segment is left behind");
        }
        assertEquals(Map.of(), replay(dir), "the compacted log: the completed move is pruned");
    }

    @Test
    void aRetryAfterARollbackIsNotDroppedAsADuplicate() throws Exception {
        var node = new Node(directory());
        var ids = entityIds();
        var source = sourceBubble(ids);
        assertFalse(node.migrate(source, unacknowledgedTarget()).success());

        // The retry dies before its commit record.
        node.disk.crashPoint = CrashPoint.BEFORE_WRITE;
        node.disk.crashAtWrite = node.disk.writes + ENTITIES + 1;
        node.disk.crashDir = directory();
        assertTrue(node.migrate(source, bubble()).success());

        assertEquals(all(ids, EntityMigrationState.MIGRATING_OUT), replay(node.disk.crashDir));
    }

    @Test
    void compactionAfterARollbackAndASuccessKeepsNothing() throws Exception {
        var node = new Node(directory());
        var ids = entityIds();
        var source = sourceBubble(ids);
        assertFalse(node.migrate(source, unacknowledgedTarget()).success());
        assertTrue(node.migrate(source, bubble()).success());

        node.pm.compact();

        // A completed move is pruned (RDR-019): it must not come back as an open one.
        assertEquals(Map.of(), replay(node.dir));
    }

    @Test
    void compactionAfterARollbackPrunesItAndKeepsAnOpenDeparture() throws Exception {
        var node = new Node(directory());
        var rolledBack = entityIds();
        assertFalse(node.migrate(sourceBubble(rolledBack), unacknowledgedTarget()).success());
        var open = entityIds();
        for (var id : open) {
            node.pm.logEntityDeparture(UUID.fromString(id), nextUuid(), nextUuid());
        }

        var stats = node.pm.compact();

        assertEquals(open.size(), stats.retainedEvents(), "only the open departures remain");
        assertEquals(all(open, EntityMigrationState.MIGRATING_OUT), replay(node.dir));
    }

    @Test
    void aCleanStopKeepsAnOpenDepartureAndDropsClosedOnes() throws Exception {
        var node = new Node(directory());
        var open = entityIds();
        for (var id : open) {
            node.pm.logEntityDeparture(UUID.fromString(id), nextUuid(), nextUuid());
        }
        assertFalse(node.migrate(sourceBubble(entityIds()), unacknowledgedTarget()).success());
        assertTrue(node.migrate(sourceBubble(entityIds()), bubble()).success());

        node.pm.closeClean();

        assertEquals(all(open, EntityMigrationState.MIGRATING_OUT), replay(node.dir));

        // And it survives a second stop.
        var restarted = new Node(node.dir);
        restarted.pm.closeClean();
        assertEquals(all(open, EntityMigrationState.MIGRATING_OUT), replay(node.dir));
    }

    @Test
    void aFailureAfterTheCommitPointDoesNotRollBack() throws Exception {
        var node = new Node(directory());
        var ids = entityIds();
        var source = spy(sourceBubble(ids));
        doThrow(new IllegalStateException("injected: close failed")).when(source).close();
        var target = bubble();

        var result = node.migrate(source, target);

        assertTrue(result.success(), "the commit record is written: " + result.message());
        assertInTargetOnly(ids, target);
        assertEquals(all(ids, EntityMigrationState.DEPARTED), replay(node.dir));
    }

    @Test
    void anInterruptedMigrationRecordsItsRollbackAndLeavesTheLogOpen() throws Exception {
        var node = new Node(directory());
        var ids = entityIds();
        var source = sourceBubble(ids);
        var target = spy(bubble());
        var waiting = new CountDownLatch(1);
        doAnswer(invocation -> {
            waiting.countDown();
            return new CompletableFuture<Void>();
        }).when(target).broadcastMoveAsync();
        node.migrator.setBubbleTransferFactory((server, bubble) -> target);
        var migration = node.migrator.migrate(source, node.sourceServer, node.targetServer);
        assertTrue(waiting.await(30, TimeUnit.SECONDS));

        node.migrator.shutdown();

        assertFalse(migration.get(30, TimeUnit.SECONDS).success());
        assertInSourceOnly(ids, source, target);
        assertEquals(Map.of(), replay(node.dir));
        var after = nextUuid();
        node.pm.logMigrationCommit(after);
        assertEquals(EntityMigrationState.DEPARTED, replay(node.dir).get(after.toString()));
    }

    @Test
    void rotationForcesTheSegmentItLeaves() throws Exception {
        var dir = directory();
        try (var wal = new WriteAheadLog(nodeId, dir, 1L)) {
            var disk = new Disk(dir);
            wal.setIo(disk);

            wal.append(record("ENTITY_DEPARTURE", nextUuid().toString()));

            assertEquals(1, disk.syncs, "the rotated-out segment is never forced again, so it is forced here");
        }
    }

    @Test
    void aFailedRotationDoesNotFailTheRecordItFollows() throws Exception {
        var dir = directory();
        var first = nextUuid().toString();
        var second = nextUuid().toString();
        try (var wal = new WriteAheadLog(nodeId, dir, 1L)) {
            var blocker = dir.resolve("node-" + nodeId + "-1.log");
            Files.createDirectory(blocker);          // the next segment cannot be opened

            wal.append(record("MIGRATION_COMMIT", first));

            Files.delete(blocker);
            wal.append(record("MIGRATION_COMMIT", second));
        }
        assertEquals(Map.of(first, EntityMigrationState.DEPARTED, second, EntityMigrationState.DEPARTED), replay(dir));
    }

    private static Map<String, Object> record(String type, String entityId) {
        var event = new HashMap<String, Object>();
        event.put("version", 1);
        event.put("type", type);
        event.put("entityId", entityId);
        return event;
    }

    @Test
    void nothingIsAppendedAfterARecordThatCouldNotBeCutBackOut() throws Exception {
        var dir = directory();
        var disk = new Disk(dir);
        var kept = nextUuid().toString();
        var next = nextUuid().toString();
        try (var wal = new WriteAheadLog(nodeId, dir, Long.MAX_VALUE, disk)) {
            wal.append(record("MIGRATION_COMMIT", kept));
            disk.fault = Fault.WRITE_TORN;
            disk.faultAt = disk.writes + 1;
            disk.failingTruncates = 2;                  // at the failure, and at the next append
            assertThrows(IOException.class, () -> wal.append(record("MIGRATION_COMMIT", nextUuid().toString())));
            assertThrows(IOException.class, () -> wal.append(record("MIGRATION_COMMIT", next)));

            wal.append(record("MIGRATION_COMMIT", next));

            disk.faultAt = disk.writes + 1;             // the same again, and the segment is left before any append
            disk.failingTruncates = 1;
            assertThrows(IOException.class, () -> wal.append(record("MIGRATION_COMMIT", nextUuid().toString())));
            wal.rotate();
        }
        assertEquals(Map.of(kept, EntityMigrationState.DEPARTED, next, EntityMigrationState.DEPARTED), replay(dir));
    }

    @Test
    void aTornTailIsRepairedWhenTheLogIsReopened() throws Exception {
        var dir = directory();
        var kept = nextUuid().toString();
        var next = nextUuid().toString();
        try (var wal = new WriteAheadLog(nodeId, dir)) {
            wal.append(record("MIGRATION_COMMIT", kept));
        }
        var file = dir.resolve("node-" + nodeId + ".log");
        Files.writeString(file, "{\"version\":1,\"type\":\"MIGR", StandardCharsets.UTF_8,
                          StandardOpenOption.APPEND);

        try (var wal = new WriteAheadLog(nodeId, dir)) {
            wal.append(record("MIGRATION_COMMIT", next));
            wal.append(record("MIGRATION_COMMIT", next));
        }

        assertEquals(Map.of(kept, EntityMigrationState.DEPARTED, next, EntityMigrationState.DEPARTED), replay(dir));
    }
}
