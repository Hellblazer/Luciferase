/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.choam.proto.Block;
import com.hellblazer.delos.choam.proto.Checkpoint;
import com.hellblazer.delos.choam.proto.Header;
import com.hellblazer.delos.choam.support.CheckpointState;
import com.hellblazer.delos.choam.support.HashedBlock;
import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.lucien.ownership.proto.HandoverStateRecord;
import com.hellblazer.luciferase.lucien.ownership.proto.NodeMessageRecord;
import com.hellblazer.luciferase.simulation.consensus.choam.EntityHistory.Incarnation;
import com.hellblazer.luciferase.simulation.consensus.ownership.Arrival;
import com.hellblazer.luciferase.simulation.consensus.ownership.Batch;
import com.hellblazer.luciferase.simulation.consensus.ownership.BatchId;
import com.hellblazer.luciferase.simulation.consensus.ownership.EntityState;
import com.hellblazer.luciferase.simulation.consensus.ownership.HandoverState;
import com.hellblazer.luciferase.simulation.consensus.ownership.Move;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipCodec;
import com.hellblazer.luciferase.simulation.consensus.ownership.Removal;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3f;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a node is sent by others and cannot read, or not at once. A state message is dropped, since losing one can only
 * make an entity wait (RDR-025, "The state message"). A checkpoint that cannot be read is a failure the node reports, not one thrown
 * into CHOAM.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class OwnershipNodeInputTest {

    private static final Digest      SELF   = DigestAlgorithm.DEFAULT.digest("A");
    private static final Digest      SENDER = DigestAlgorithm.DEFAULT.digest("B");
    private static final Digest      OTHER  = DigestAlgorithm.DEFAULT.digest("C");
    private static final EntityState STATE  = new EntityState(new Point3d(1, 1, 1), new Vector3f(1, 0, 0),
                                                              EntityType.PREY, 0, 0, null, null, null);

    @TempDir
    private Path directory;

    private ChoamOwnershipLog log;

    /** The entities whose states the node has sent, in order. */
    private final List<String> sent = new ArrayList<>();

    /** What the node of {@link #capturing} has submitted. */
    private final BlockingQueue<Batch> submitted = new LinkedBlockingQueue<>();

    private PointNode node() {
        return node(directory);
    }

    private PointNode node(Path files) {
        return node(files, behind -> behind);
    }

    private PointNode node(Path files, Function<ChoamOwnershipLog, NodeLog> as) {
        log = new ChoamOwnershipLog(files, Duration.ofSeconds(1));
        return new PointNode(new EntityHistory(), new Incarnation(SELF, 0), as.apply(log), 1L, PointNode.Fault.NONE,
                                 (from, target, message) -> sent.add(((HandoverState) OwnershipCodec.decodeMessage(message)).entityId()));
    }

    @Test
    void aStateMessageThatCannotBeReadIsDropped() {
        var node = node();
        var unknownFormat = HandoverStateRecord.newBuilder()
                                               .setFormat(Batch.FORMAT + 1)
                                               .setEntityId("e")
                                               .setVersion(1)
                                               .setRemoved(true)
                                               .build();
        var neitherStateNorRemoval = HandoverStateRecord.newBuilder().setFormat(Batch.FORMAT).setEntityId("e")
                                                        .setVersion(1).build();
        var noVersion = HandoverStateRecord.newBuilder().setFormat(Batch.FORMAT).setEntityId("e").setRemoved(true)
                                           .build();
        for (var message : new byte[][] { { 1, 2, 3 }, wrapped(unknownFormat), wrapped(neitherStateNorRemoval),
                                          wrapped(noVersion) }) {
            assertDoesNotThrow(() -> node.receive(SENDER, message));
            assertNull(node.failure(), "the node goes on");
        }
    }

    private static byte[] wrapped(HandoverStateRecord state) {
        return NodeMessageRecord.newBuilder().setFormat(state.getFormat()).setState(state).build().toByteArray();
    }

    /** An entity whose source says it is gone is not said to have arrived: its removal is what the node submits. */
    @Test
    void aStateThatSaysRemovedIsTakenUpAndNothingRunsIt() throws InterruptedException {
        var node = node(directory, this::capturing);
        space = new OwnershipSpace(List.of(SELF, SENDER));
        node.attach(() -> Set.of(SELF, SENDER), space, null);
        // the node opens its run itself, so that what it submits later is its next batch
        node.tick(() -> 0);
        node.decided(nextSubmitted(), 1);
        node.decided(new Batch(Batch.FORMAT, new BatchId(SENDER, 5, 0), false, List.of(), null, 0, List.of(),
                               List.of(), 0), 2);
        move(node, List.of("left", "came"), 3);
        assertEquals(Set.of(), node.glance().running(), "both are waited for");

        assertDoesNotThrow(() -> node.receive(SENDER, OwnershipCodec.encodeMessage(new HandoverState("left", 1, null))));
        node.receive(SENDER, state("came"));
        assertNull(node.failure());
        assertEquals(Set.of("came"), node.glance().running());
        node.tick(() -> 0);
        var batch = nextSubmitted();
        assertEquals(List.of(new Arrival("came", 1)), batch.arrivals(), "no arrival for the one that is gone");
        assertEquals(List.of("left"), batch.removals().stream().map(Removal::entityId).toList());
    }

    private Batch nextSubmitted() throws InterruptedException {
        var batch = submitted.poll(10, TimeUnit.SECONDS);
        assertNotNull(batch, "the node submits a batch");
        return batch;
    }

    /** A log that keeps what is submitted to it, with all of the group in it. */
    private NodeLog capturing(ChoamOwnershipLog behind) {
        return new NodeLog() {
            @Override
            public ReentrantLock lock() {
                return behind.lock();
            }

            @Override
            public void checkpointed(Checkpointed state) {
                behind.checkpointed(state);
            }

            @Override
            public CompletableFuture<Void> submit(Batch batch) {
                submitted.add(batch);
                return new CompletableFuture<>();
            }

            @Override
            public void subscribe(Subscriber subscriber) {
                behind.subscribe(subscriber);
            }

            @Override
            public Set<Digest> members() {
                return Set.of(SELF, SENDER);
            }

            @Override
            public long height() {
                return behind.height();
            }
        };
    }

    /**
     * Many messages for a node whose lock is held, each state ten times over: no sender waits, one of each is kept, and
     * the next message that has the lock takes all of them in.
     */
    @Test
    void statesThatFloodABusyNodeDoNotWaitAndAreTakenInAtOnce() throws InterruptedException {
        var node = attached();
        var entities = IntStream.range(0, 200).mapToObj(i -> "e" + i).toList();
        applyMoves(node, entities);
        log.lock().lock();
        try {
            var sender = Thread.ofVirtual()
                               .start(() -> IntStream.range(0, 10)
                                                     .forEach(n -> entities.forEach(
                                                     id -> node.receive(SENDER, state(id)))));
            assertTrue(sender.join(Duration.ofSeconds(10)), "a message waits for the lock");
            assertEquals(entities.size(), node.statesToTakeIn(), "one of each entity from each sender");
        } finally {
            log.lock().unlock();
        }
        assertEquals(Set.of(), node.glance().running(), "nothing has taken them in yet");

        node.receive(SENDER, state("e0"));
        assertEquals(0, node.statesToTakeIn());
        assertEquals(entities.stream().collect(Collectors.toSet()), node.glance().running());
    }

    /**
     * The entity went to the node, back and to it again, and the map waits for the state of the third move. While the lock
     * is held its sender's late copy of the first move's state comes, then the state that is waited for, and then one from
     * a node that owes nothing. What is kept is the newest from each sender: the oldest, or the last to come from anyone,
     * would leave the entity waiting.
     */
    @Test
    void ofTheStatesThatWaitTheNewestOfEachSenderIsKept() throws InterruptedException {
        var node = attached();
        var run = applyMoves(node, List.of("e")); // to the node: version 1
        sayItHasAndGiveBack(node, new BatchId(SELF, run, 1), SENDER, 1);
        sayItHasAndGiveBack(node, new BatchId(SENDER, 5, 2), SELF, 2);
        assertEquals(3, node.glance().owned().get("e").awaited().version());

        log.lock().lock();
        try {
            var sender = Thread.ofVirtual().start(() -> {
                node.receive(SENDER, state("e", 1));
                node.receive(SENDER, state("e", 3));
                node.receive(OTHER, state("e", 3));
            });
            assertTrue(sender.join(Duration.ofSeconds(10)), "a message waits for the lock");
            assertEquals(2, node.statesToTakeIn(), "one from each sender");
        } finally {
            log.lock().unlock();
        }
        node.receive(SENDER, state("unrelated"));
        assertEquals(Set.of("e"), node.glance().running());
    }

    /** The block that applies the move takes the state in: it does not wait for another message. */
    @Test
    void aStateThatCameBeforeItsMoveWhileTheLockWasHeldIsTakenUpWhenTheMoveIsApplied() throws InterruptedException {
        var node = attached();
        log.lock().lock();
        try {
            var sender = Thread.ofVirtual().start(() -> node.receive(SENDER, state("early")));
            assertTrue(sender.join(Duration.ofSeconds(10)), "a message waits for the lock");
        } finally {
            log.lock().unlock();
        }

        applyMoves(node, List.of("early"));
        assertEquals(Set.of("early"), node.glance().running());
    }

    /** The message is from the thread that holds the lock, which could take it again: it leaves it to the one waiting. */
    @Test
    void aMessageDoesNotGoAheadOfOneThatWaitsForTheLock() throws InterruptedException {
        var node = attached();
        applyMoves(node, List.of("e"));
        Thread waiting;
        log.lock().lock();
        try {
            waiting = Thread.ofPlatform().start(() -> {
                log.lock().lock();
                log.lock().unlock();
            });
            var deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (!log.lock().hasQueuedThread(waiting) && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertTrue(log.lock().hasQueuedThread(waiting));
            node.receive(SENDER, state("e"));
            assertEquals(1, node.statesToTakeIn());
        } finally {
            log.lock().unlock();
        }
        assertTrue(waiting.join(Duration.ofSeconds(10)));
    }

    private static byte[] state(String entity) {
        return state(entity, 1);
    }

    private static byte[] state(String entity, long version) {
        return OwnershipCodec.encodeMessage(new HandoverState(entity, version, STATE));
    }

    private OwnershipSpace space;

    /** A node with a place in a space of two. No member of a group: it applies what the test gives it, and does not tick. */
    private PointNode attached() {
        var node = node();
        space = new OwnershipSpace(List.of(SELF, SENDER));
        node.attach(null, space);
        return node;
    }

    /**
     * The first state is still waited for when the second entity moves: it is not sent with that move too. One that did so
     * sent hundreds of states with each block for as long as their target was away.
     */
    @Test
    void aStateGoesOutWithItsOwnMoveAndNotWithTheNext() {
        var node = attached();
        var run = applyMoves(node, List.of("e", "f"));
        node.receive(SENDER, state("e"));
        node.receive(SENDER, state("f"));
        assertEquals(List.of(), sent);

        giveBack(node, new BatchId(SELF, run, 1), "e");
        assertEquals(List.of("e"), sent);
        giveBack(node, new BatchId(SELF, run, 2), "f");
        assertEquals(List.of("e", "f"), sent);
    }

    private void giveBack(PointNode node, BatchId batch, String entity) {
        node.decided(new Batch(Batch.FORMAT, batch, false, List.of(), null, 0,
                               List.of(new Move(entity, 1, bubbleOf(SELF), 1, bubbleOf(SENDER), STATE)), List.of(),
                               List.of(new Arrival(entity, 1)), List.of(), 0), batch.sequence() + 3);
    }

    /** The owner of {@code e} says in this batch that it has the state of that version, and moves it to the other. */
    private void sayItHasAndGiveBack(PointNode node, BatchId batch, Digest to, long version) {
        node.decided(new Batch(Batch.FORMAT, batch, false, List.of(), null, 0,
                               List.of(new Move("e", version, bubbleOf(batch.node()), 1, bubbleOf(to), STATE)), List.of(),
                               List.of(new Arrival("e", version)), List.of(), 0), version + 3);
    }

    private UUID bubbleOf(Digest owner) {
        return space.placement().stream().filter(e -> e.node().equals(owner)).findFirst().orElseThrow().bubble();
    }

    /**
     * Moves of these entities to the node are applied, and their states have not come.
     *
     * @return the node's run
     */
    private long applyMoves(PointNode node, List<String> entities) {
        var run = new Random(1L).nextLong(); // the node's, from its seed
        node.decided(new Batch(Batch.FORMAT, new BatchId(SENDER, 5, 0), false, space.placement(), null, 0, List.of(),
                               List.of(), 0), 1);
        node.decided(new Batch(Batch.FORMAT, new BatchId(SELF, run, 0), false, List.of(), null, 0, List.of(),
                               List.of(), 0), 2);
        move(node, entities, 3);
        return run;
    }

    /** The other node, whose run is open, moves these entities to this one. */
    private void move(PointNode node, List<String> entities, long height) {
        var bubble = bubbleOf(SELF);
        var moves = entities.stream().map(id -> new Move(id, 0, bubbleOf(SENDER), 1, bubble, STATE)).toList();
        node.decided(new Batch(Batch.FORMAT, new BatchId(SENDER, 5, 1), false, List.of(), null, 0, moves, List.of(),
                               0), height);
    }

    @Test
    void aCheckpointThatCannotBeReadIsReportedAsAFailure() {
        var node = node();
        assertDoesNotThrow(() -> log.restore(new byte[] { 1, 2, 3 }, 7));
        assertNotNull(node.failure());
        assertEquals(7, node.failure().height());
    }

    /** The segments cannot be written out, or there is nothing to assemble: CHOAM's thread gets no exception. */
    @Test
    void aCheckpointThatCannotBeAssembledIsReportedAsAFailure() throws ReflectiveOperationException {
        var block = new HashedBlock(DigestAlgorithm.DEFAULT,
                                    Block.newBuilder().setHeader(Header.newBuilder().setHeight(7)).build());
        // Built reflectively: the constructor's second parameter is an H2 MVMap, and naming that type here
        // would make H2 a dependency of this module's tests, which dependency:analyze refuses.
        var unwritable = (CheckpointState) CheckpointState.class.getConstructors()[0]
                                                                .newInstance(Checkpoint.getDefaultInstance(), null);
        for (var checkpoint : Arrays.asList(unwritable, null)) {
            var node = node(directory.resolve("missing"));
            assertDoesNotThrow(() -> log.restorer().accept(block, checkpoint));
            assertNotNull(node.failure());
            assertEquals(7, node.failure().height());
        }
    }
}
