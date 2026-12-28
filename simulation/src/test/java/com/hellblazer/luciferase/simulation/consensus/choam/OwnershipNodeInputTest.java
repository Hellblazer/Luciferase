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
import com.hellblazer.luciferase.simulation.consensus.choam.EntityHistory.Incarnation;
import com.hellblazer.luciferase.simulation.consensus.ownership.Batch;
import com.hellblazer.luciferase.simulation.consensus.ownership.BatchId;
import com.hellblazer.luciferase.simulation.consensus.ownership.EntityState;
import com.hellblazer.luciferase.simulation.consensus.ownership.HandoverState;
import com.hellblazer.luciferase.simulation.consensus.ownership.Move;
import com.hellblazer.luciferase.simulation.consensus.ownership.OwnershipCodec;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3f;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a node is sent by others and cannot read, or not at once. A state message is dropped, since losing one can only make an entity
 * wait (RDR-025, "The state message"). A checkpoint that cannot be read is a failure the node reports, not one thrown
 * into CHOAM.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class OwnershipNodeInputTest {

    private static final Digest      SELF   = DigestAlgorithm.DEFAULT.digest("A");
    private static final Digest      SENDER = DigestAlgorithm.DEFAULT.digest("B");
    private static final EntityState STATE  = new EntityState(new Point3d(1, 1, 1), new Vector3f(1, 0, 0),
                                                              EntityType.PREY, 0, 0, null, null, null);

    @TempDir
    private Path directory;

    private ChoamOwnershipLog log;

    private OwnershipNode node() {
        return node(directory);
    }

    private OwnershipNode node(Path files) {
        log = new ChoamOwnershipLog(files, Duration.ofSeconds(1));
        return new OwnershipNode(new EntityHistory(), new Incarnation(SELF, 0), log, 1L, OwnershipNode.Fault.NONE,
                                 (from, target, message) -> {
                                 });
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
        for (var message : new byte[][] { { 1, 2, 3 }, unknownFormat.toByteArray(),
                                          neitherStateNorRemoval.toByteArray(), noVersion.toByteArray() }) {
            assertDoesNotThrow(() -> node.receive(SENDER, message));
            assertNull(node.failure(), "the node goes on");
        }
    }

    @Test
    void aStateThatSaysRemovedIsTakenUpAndNothingRunsIt() {
        var node = nodeThatWaitsFor("left", "came");
        assertEquals(Set.of(), node.glance().running(), "both are waited for");

        assertDoesNotThrow(() -> node.receive(SENDER, OwnershipCodec.encode(new HandoverState("left", 1, null))));
        node.receive(SENDER, OwnershipCodec.encode(new HandoverState("came", 1, STATE)));
        assertNull(node.failure());
        assertEquals(Set.of("came"), node.glance().running());
        assertNotNull(node.glance().owned().get("left").awaited(), "no arrival is applied for it");
    }

    /** The state is kept, and the next message, or the next tick, takes it in: thousands may come while the log is busy. */
    @Test
    void aStateThatComesWhileTheLockIsHeldIsTakenInLaterAndTheSenderDoesNotWait() throws Exception {
        var node = nodeThatWaitsFor("first", "second");
        log.lock().lock();
        try {
            var sender = Thread.ofVirtual().start(
            () -> node.receive(SENDER, OwnershipCodec.encode(new HandoverState("first", 1, STATE))));
            assertTrue(sender.join(Duration.ofSeconds(10)), "it waits for the lock");
        } finally {
            log.lock().unlock();
        }
        assertEquals(Set.of(), node.glance().running(), "nothing has taken it in yet");

        node.receive(SENDER, OwnershipCodec.encode(new HandoverState("second", 1, STATE)));
        assertEquals(Set.of("first", "second"), node.glance().running());
    }

    /** Moves of these entities to this node are applied, and their states have not come. */
    private OwnershipNode nodeThatWaitsFor(String... entities) {
        var node = node();
        var space = new OwnershipSpace(List.of(SELF, SENDER));
        node.attach(null, space); // no member of a group: it applies what the test gives it, and does not tick
        var run = new Random(1L).nextLong(); // the node's, from its seed
        var bubble = space.placement().stream().filter(e -> e.node().equals(SELF)).findFirst().orElseThrow().bubble();
        node.decided(new Batch(Batch.FORMAT, new BatchId(SENDER, 5, 0), false, space.placement(), null, 0, List.of(),
                               List.of(), 0), 1);
        node.decided(new Batch(Batch.FORMAT, new BatchId(SELF, run, 0), false, List.of(), null, 0, List.of(),
                               List.of(), 0), 2);
        var moves = Stream.of(entities).map(id -> new Move(id, 0, SENDER, SELF, bubble, STATE, null)).toList();
        node.decided(new Batch(Batch.FORMAT, new BatchId(SENDER, 5, 1), false, List.of(), null, 0, moves, List.of(),
                               0), 3);
        return node;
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
