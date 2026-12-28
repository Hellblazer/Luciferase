/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.delos.cryptography.Digest;
import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.luciferase.lucien.ownership.proto.HandoverStateRecord;
import com.hellblazer.luciferase.simulation.consensus.choam.EntityHistory.Incarnation;
import com.hellblazer.luciferase.simulation.consensus.ownership.Batch;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * What a node is sent by others and cannot read. A state message is dropped, since losing one can only make an entity
 * wait (RDR-025, "The state message"). A checkpoint that cannot be read is a failure the node reports, not one thrown
 * into CHOAM.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class OwnershipNodeInputTest {

    private static final Digest SELF   = DigestAlgorithm.DEFAULT.digest("A");
    private static final Digest SENDER = DigestAlgorithm.DEFAULT.digest("B");

    @TempDir
    private Path directory;

    private ChoamOwnershipLog log;

    private OwnershipNode node() {
        log = new ChoamOwnershipLog(directory, Duration.ofSeconds(1));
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
        }
    }

    @Test
    void aCheckpointThatCannotBeReadIsReportedAsAFailure() {
        var node = node();
        assertDoesNotThrow(() -> log.restore(new byte[] { 1, 2, 3 }, 7));
        assertNotNull(node.failure());
        assertEquals(7, node.failure().height());
    }
}
