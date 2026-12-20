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

package com.hellblazer.luciferase.simulation.von.transport;

import com.google.protobuf.UnknownFieldSet;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.Point3f;
import com.hellblazer.luciferase.lucien.von.proto.VonBubbleBounds;
import com.hellblazer.luciferase.lucien.von.proto.VonEnvelope;
import com.hellblazer.luciferase.lucien.von.proto.VonGhostData;
import com.hellblazer.luciferase.lucien.von.proto.VonGhostList;
import com.hellblazer.luciferase.lucien.von.proto.VonMessage;
import com.hellblazer.luciferase.lucien.von.proto.VonMigrationMessage;
import com.hellblazer.luciferase.lucien.von.proto.VonNeighborInfo;
import com.hellblazer.luciferase.lucien.von.proto.VonNeighborList;
import com.hellblazer.luciferase.simulation.von.TransportGhostData;
import com.hellblazer.luciferase.simulation.von.TransportMigrationMessage;
import com.hellblazer.luciferase.simulation.von.TransportNeighborInfo;
import com.hellblazer.luciferase.simulation.von.TransportVonMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Validation rules of {@link VonWireConverter}, in both directions (RDR-004 Direction B, Luciferase-irh):
 * required fields, UUID strings, finite numbers, list and level limits, and the unset message kind.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class VonWireConverterValidationTest {

    private static final String A = VonWireTestData.A.toString();
    private static final String B = VonWireTestData.B.toString();

    /** A message that passes every rule; each test breaks one thing. */
    private static VonMessage.Builder validWire() {
        return VonMessage.newBuilder().setType("Leave").setSourceBubbleId(A).setTargetBubbleId(B).setTimestamp(1L);
    }

    private static VonEnvelope env(VonMessage.Builder m) {
        return VonEnvelope.newBuilder().setVonMessage(m).build();
    }

    private static VonWireException rejected(VonMessage.Builder m) {
        return assertThrows(VonWireException.class, () -> VonWireConverter.fromProto(env(m)));
    }

    private static TransportVonMessage simple(String source, String target, double x) {
        return new TransportVonMessage("Leave", source, target, x, 0, 0, "", 1L);
    }

    @Test
    void aValidMinimalEnvelopeIsAccepted() {
        assertDoesNotThrow(() -> VonWireConverter.fromProto(env(validWire())));
    }

    // ---- unset / unknown message kind ----

    @Test
    void anEnvelopeWithNoBodyIsAnUnknownKind() {
        var ex = assertThrows(VonWireException.class, () -> VonWireConverter.fromProto(VonEnvelope.getDefaultInstance()));
        assertTrue(ex.getMessage().contains("message kind"), ex.getMessage());
    }

    @Test
    void anEnvelopeWithOnlyAnUnknownFieldIsAnUnknownKind() {
        var future = VonEnvelope.newBuilder().setUnknownFields(
            UnknownFieldSet.newBuilder().addField(99, UnknownFieldSet.Field.newBuilder().addVarint(1).build()).build())
                                .build();
        assertThrows(VonWireException.class, () -> VonWireConverter.fromProto(future));
    }

    // ---- required fields ----

    @Test
    void missingTypeSourceOrTargetIsRejected() {
        rejected(VonMessage.newBuilder().setSourceBubbleId(A).setTargetBubbleId(B));
        rejected(VonMessage.newBuilder().setType("Leave").setTargetBubbleId(B));
        rejected(VonMessage.newBuilder().setType("Leave").setSourceBubbleId(A));
    }

    @Test
    void ghostsMissingPositionOrVelocityAreRejectedAndACompleteOneIsNot() {
        var pos = Point3f.newBuilder().setX(1);
        var noPos = VonGhostData.newBuilder().setVelocity(pos);
        var noVel = VonGhostData.newBuilder().setPosition(pos);
        var ok = VonGhostData.newBuilder().setPosition(pos).setVelocity(pos);
        rejected(validWire().setGhosts(VonGhostList.newBuilder().addItems(noPos)));
        rejected(validWire().setGhosts(VonGhostList.newBuilder().addItems(noVel)));
        assertDoesNotThrow(() -> VonWireConverter.fromProto(env(
            validWire().setGhosts(VonGhostList.newBuilder().addItems(ok)))));
    }

    @Test
    void neighborWithoutNodeIdIsRejected() {
        rejected(validWire().setNeighbors(VonNeighborList.newBuilder().addItems(VonNeighborInfo.newBuilder())));
    }

    @Test
    void migrationWithoutSubtypeOrTransactionIdIsRejected() {
        rejected(validWire().setMigration(VonMigrationMessage.newBuilder().setTransactionId(A)));
        rejected(validWire().setMigration(VonMigrationMessage.newBuilder().setSubtype("PrepareRequest")));
    }

    // ---- UUID strings ----

    @Test
    void nonUuidIdsAreRejectedOnReceive() {
        rejected(validWire().setSourceBubbleId("not-a-uuid"));
        rejected(validWire().setTargetBubbleId("b2"));
        rejected(validWire().setNeighbors(VonNeighborList.newBuilder()
                                                         .addItems(VonNeighborInfo.newBuilder().setNodeId("n1"))));
        rejected(validWire().setMigration(VonMigrationMessage.newBuilder().setSubtype("CommitRequest")
                                                             .setTransactionId("tx")));
        rejected(validWire().setMigration(VonMigrationMessage.newBuilder().setSubtype("PrepareRequest")
                                                             .setTransactionId(A).setSourceId("nope")));
    }

    @Test
    void nonUuidIdsAreRefusedOnSend() {
        assertThrows(VonWireException.class, () -> VonWireConverter.toProto(simple("src", B, 0)));
        assertThrows(VonWireException.class, () -> VonWireConverter.toProto(simple(A, "", 0)));
    }

    // ---- finite numbers ----

    @Test
    void nonFiniteNumbersAreRejectedOnReceive() {
        rejected(validWire().setPosX(Double.NaN));
        rejected(validWire().setPosY(Double.POSITIVE_INFINITY));
        rejected(validWire().setNeighbors(VonNeighborList.newBuilder().addItems(
            VonNeighborInfo.newBuilder().setNodeId(A).setPosZ(Double.NEGATIVE_INFINITY))));
        var nanVelocity = VonGhostData.newBuilder().setPosition(Point3f.newBuilder())
                                      .setVelocity(Point3f.newBuilder().setY(Float.NaN));
        rejected(validWire().setGhosts(VonGhostList.newBuilder().addItems(nanVelocity)));
        rejected(validWire().setMigration(VonMigrationMessage.newBuilder().setSubtype("PrepareRequest")
                                                             .setTransactionId(A).setSnapPosX(Double.NaN)));
    }

    @Test
    void nonFiniteNumbersAreRefusedOnSend() {
        assertThrows(VonWireException.class, () -> VonWireConverter.toProto(simple(A, B, Double.NaN)));
        var ghost = new TransportGhostData("g", Float.POSITIVE_INFINITY, 0, 0, "c", "v", "t", 1, 2, 3, 0, 0, 0);
        var msg = new TransportVonMessage("GhostSync", A, A, 0, 0, 0, "", 1L, List.of(ghost), 1L, null, null);
        assertThrows(VonWireException.class, () -> VonWireConverter.toProto(msg));
    }

    // ---- limits ----

    @Test
    void listsOverTheLimitAreRejectedBothWays() {
        var ghosts = VonGhostList.newBuilder();
        var ghost = VonGhostData.newBuilder().setPosition(Point3f.newBuilder()).setVelocity(Point3f.newBuilder());
        for (int i = 0; i <= VonWireConverter.MAX_GHOSTS; i++) {
            ghosts.addItems(ghost);
        }
        rejected(validWire().setGhosts(ghosts));

        var neighbors = VonNeighborList.newBuilder();
        for (int i = 0; i <= VonWireConverter.MAX_NEIGHBORS; i++) {
            neighbors.addItems(VonNeighborInfo.newBuilder().setNodeId(A));
        }
        rejected(validWire().setNeighbors(neighbors));

        var sendGhosts = new ArrayList<TransportGhostData>();
        for (int i = 0; i <= VonWireConverter.MAX_GHOSTS; i++) {
            sendGhosts.add(new TransportGhostData("g", 0, 0, 0, "c", "v", "t", 1, 2, 3, 0, 0, 0));
        }
        var msg = new TransportVonMessage("GhostSync", A, A, 0, 0, 0, "", 1L, sendGhosts, 1L, null, null);
        assertThrows(VonWireException.class, () -> VonWireConverter.toProto(msg));
    }

    @Test
    void exactlyTheLimitIsAccepted() {
        var ghosts = VonGhostList.newBuilder();
        var ghost = VonGhostData.newBuilder().setPosition(Point3f.newBuilder()).setVelocity(Point3f.newBuilder());
        for (int i = 0; i < VonWireConverter.MAX_GHOSTS; i++) {
            ghosts.addItems(ghost);
        }
        assertDoesNotThrow(() -> VonWireConverter.fromProto(env(validWire().setGhosts(ghosts))));
    }

    @Test
    void boundsLevelOutsideTheTreeRangeIsRejected() {
        for (int level : new int[] {-1, 22, 127, 128, 1000, Integer.MIN_VALUE}) {
            rejected(validWire().setBounds(VonBubbleBounds.newBuilder().setLevel(level)));
        }
        assertDoesNotThrow(() -> VonWireConverter.fromProto(env(validWire().setBounds(VonBubbleBounds.newBuilder().setLevel(5)))));
    }

    @Test
    void nullOrEmptyInputIsRefusedWithoutARuntimeException() {
        assertThrows(VonWireException.class, () -> VonWireConverter.toProto(null));
        assertThrows(VonWireException.class, () -> VonWireConverter.fromProto(null));
    }

    @Test
    void aMessageHoldingNullListEntriesIsRefused() {
        var withNullGhost = new TransportVonMessage("GhostSync", A, A, 0, 0, 0, "", 1L,
                                                    java.util.Collections.singletonList((TransportGhostData) null), 1L,
                                                    null, null);
        var withNullNeighbor = new TransportVonMessage("JoinResponse", A, A, 0, 0, 0, "", 1L, null, null,
                                                       java.util.Collections.singletonList((TransportNeighborInfo) null), null);
        assertThrows(VonWireException.class, () -> VonWireConverter.toProto(withNullGhost));
        assertThrows(VonWireException.class, () -> VonWireConverter.toProto(withNullNeighbor));
    }

    @Test
    void migrationMessageWithNonUuidIsRefusedOnSend() {
        var bad = new TransportMigrationMessage("PrepareRequest", "tx-1", 1L, null, null, null, null, null, null, null,
                                                null, null, null, null, null, null, null, null, null, null, null, null,
                                                null);
        var msg = new TransportVonMessage("Migration", A, A, 0, 0, 0, "", 1L, null, null, null, null, null, bad);
        assertThrows(VonWireException.class, () -> VonWireConverter.toProto(msg));
    }
}
