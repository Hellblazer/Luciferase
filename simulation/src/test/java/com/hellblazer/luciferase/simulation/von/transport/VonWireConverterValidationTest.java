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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

    @BeforeEach
    void startDropWarningsAgain() {
        VonWireConverter.resetDropWarnings();   // the dropped-ghost warning is rate-limited by a counter
    }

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

    private static VonWireException rejected(VonMessage.Builder m, VonWireException.Kind kind) {
        var ex = rejected(m);
        assertEquals(kind, ex.kind(), ex.getMessage());
        return ex;
    }

    private static VonWireException rejectedOnSend(TransportVonMessage m) {
        return assertThrows(VonWireException.class, () -> VonWireConverter.toProto(m));
    }

    private static TransportVonMessage simple(String source, String target, double x) {
        return new TransportVonMessage("Leave", source, target, x, 0, 0, "", 1L);
    }

    @Test
    void aValidMinimalEnvelopeIsAccepted() {
        var message = assertDoesNotThrow(() -> VonWireConverter.fromProto(env(validWire())));
        assertEquals("Leave", message.type());
        assertEquals(A, message.sourceBubbleId());
        assertEquals(B, message.targetBubbleId());
        assertEquals(1L, message.timestamp());
    }

    // ---- unset / unknown message kind ----

    @Test
    void anEnvelopeWithNoBodyIsAnUnknownKind() {
        var ex = assertThrows(VonWireException.class, () -> VonWireConverter.fromProto(VonEnvelope.getDefaultInstance()));
        assertEquals(VonWireException.Kind.UNKNOWN_KIND, ex.kind(), ex.getMessage());
    }

    @Test
    void anEnvelopeWithOnlyAnUnknownFieldIsAnUnknownKind() {
        var future = VonEnvelope.newBuilder().setUnknownFields(
            UnknownFieldSet.newBuilder().addField(99, UnknownFieldSet.Field.newBuilder().addVarint(1).build()).build())
                                .build();
        assertEquals(VonWireException.Kind.UNKNOWN_KIND,
                     assertThrows(VonWireException.class, () -> VonWireConverter.fromProto(future)).kind());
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
        rejected(validWire().setPosX(Double.NaN), VonWireException.Kind.INVALID_FIELD);
        rejected(validWire().setPosY(Double.POSITIVE_INFINITY), VonWireException.Kind.INVALID_FIELD);
        rejected(validWire().setNeighbors(VonNeighborList.newBuilder().addItems(
            VonNeighborInfo.newBuilder().setNodeId(A).setPosZ(Double.NEGATIVE_INFINITY))), VonWireException.Kind.INVALID_FIELD);
        rejected(validWire().setMigration(VonMigrationMessage.newBuilder().setSubtype("PrepareRequest")
                                                             .setTransactionId(A).setSnapPosX(Double.NaN)
                                                             .setSnapPosY(0).setSnapPosZ(0)),
                 VonWireException.Kind.INVALID_FIELD);
    }

    @Test
    void nonFiniteNumbersAreRefusedOnSend() {
        assertEquals(VonWireException.Kind.INVALID_FIELD, rejectedOnSend(simple(A, B, Double.NaN)).kind());
    }

    // ---- a ghost with a non-finite number is dropped, not the message (Luciferase-8kgil) ----

    private static TransportGhostData ghost(float x, float velY) {
        return new TransportGhostData("g", x, 0, 0, "java.lang.String", "v", "t", 1, 2, 3, 0, velY, 0);
    }

    @Test
    void aGhostWithANonFiniteNumberIsDroppedOnSendWithOneWarning() throws Exception {
        var good1 = ghost(1, 0);
        var good2 = ghost(2, 0);
        var msg = new TransportVonMessage("GhostSync", A, A, 0, 0, 0, "", 1L,
                                          List.of(good1, ghost(Float.POSITIVE_INFINITY, 0), good2, ghost(3, Float.NaN)),
                                          1L, null, null);
        try (var logs = new LogCapture(VonWireConverter.class)) {
            var back = VonWireConverter.fromProto(VonWireConverter.toProto(msg));
            assertEquals(List.of(good1, good2), back.ghosts(), "only the two finite ghosts remain, in order");
            var warnings = logs.containing("Dropped");
            assertEquals(1, warnings.size(), "one warning for the message, not one per ghost");
            assertTrue(warnings.get(0).getFormattedMessage().contains("2 of 4"), warnings.get(0).getFormattedMessage());
        }
    }

    @Test
    void theDropWarningNamesTheFirstDroppedEntityAndCutsAHostileId() throws Exception {
        var bad1 = new TransportGhostData("first-bad\nforged line " + "x".repeat(200), Float.NaN, 0, 0, "c", "v", "t", 1, 2, 3, 0, 0, 0);
        var bad2 = new TransportGhostData("second-bad", Float.NaN, 0, 0, "c", "v", "t", 1, 2, 3, 0, 0, 0);
        var msg = new TransportVonMessage("GhostSync", A, A, 0, 0, 0, "", 1L, List.of(ghost(1, 0), bad1, bad2), 1L, null, null);
        try (var logs = new LogCapture(VonWireConverter.class)) {
            VonWireConverter.toProto(msg);
            var warning = logs.containing("Dropped").get(0).getFormattedMessage();
            assertTrue(warning.contains("entityId=first-bad?forged line"), warning);
            assertFalse(warning.contains("second-bad"), "only the first dropped entity is named: " + warning);
            assertFalse(warning.contains("\n"), "a line break in the id must not reach the log");
            assertTrue(warning.length() < 400, "the id is cut: " + warning.length());
        }
    }

    @Test
    void theDropWarningIsRateLimited() throws Exception {
        var msg = new TransportVonMessage("GhostSync", A, A, 0, 0, 0, "", 1L, List.of(ghost(Float.NaN, 0)), 1L, null, null);
        try (var logs = new LogCapture(VonWireConverter.class)) {
            for (int i = 0; i < 2 * VonWireConverter.DROP_WARN_EVERY + 5; i++) {
                VonWireConverter.toProto(msg);
            }
            var warnings = logs.containing("Dropped");
            // Messages 1, 100 and 200 are logged; the 202 others are not.
            assertEquals(3, warnings.size(), "one in " + VonWireConverter.DROP_WARN_EVERY + " plus the first");
            assertTrue(warnings.get(1).getFormattedMessage().contains(VonWireConverter.DROP_WARN_EVERY + " messages"),
                       warnings.get(1).getFormattedMessage());
        }
    }

    @Test
    void aGhostWithANonFiniteNumberIsDroppedOnReceiveWithOneWarning() throws Exception {
        var pos = Point3f.newBuilder().setX(1);
        var ok = VonGhostData.newBuilder().setPosition(pos).setVelocity(pos);
        var nanVelocity = VonGhostData.newBuilder().setPosition(Point3f.newBuilder())
                                      .setVelocity(Point3f.newBuilder().setY(Float.NaN));
        var wire = validWire().setType("GhostSync")
                              .setGhosts(VonGhostList.newBuilder().addItems(ok).addItems(nanVelocity).addItems(ok));
        try (var logs = new LogCapture(VonWireConverter.class)) {
            var back = VonWireConverter.fromProto(env(wire));
            assertEquals(2, back.ghosts().size());
            assertEquals(1, logs.containing("Dropped").size());
        }
    }

    @Test
    void aMessageOfOnlyNonFiniteGhostsIsAnEmptyListNotAnError() throws Exception {
        var msg = new TransportVonMessage("GhostSync", A, A, 0, 0, 0, "", 1L,
                                          List.of(ghost(Float.NaN, 0)), 1L, null, null);
        var back = VonWireConverter.fromProto(VonWireConverter.toProto(msg));
        assertEquals(List.of(), back.ghosts());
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

    /**
     * The count is checked before any entry is converted: the first entry here is invalid, so a converter that
     * converted first would fail with INVALID_FIELD, not LIST_LIMIT.
     */
    @Test
    void theListLimitIsCheckedBeforeTheEntriesAreConverted() {
        var ghosts = VonGhostList.newBuilder().addItems(VonGhostData.newBuilder());   // no position or velocity
        var okGhost = VonGhostData.newBuilder().setPosition(Point3f.newBuilder()).setVelocity(Point3f.newBuilder());
        for (int i = 0; i < VonWireConverter.MAX_GHOSTS; i++) {
            ghosts.addItems(okGhost);
        }
        rejected(validWire().setGhosts(ghosts), VonWireException.Kind.LIST_LIMIT);

        var neighbors = VonNeighborList.newBuilder().addItems(VonNeighborInfo.newBuilder());   // no nodeId
        for (int i = 0; i < VonWireConverter.MAX_NEIGHBORS; i++) {
            neighbors.addItems(VonNeighborInfo.newBuilder().setNodeId(A));
        }
        rejected(validWire().setNeighbors(neighbors), VonWireException.Kind.LIST_LIMIT);
    }

    @Test
    void exactlyTheLimitIsAccepted() {
        var ghosts = VonGhostList.newBuilder();
        var ghost = VonGhostData.newBuilder().setPosition(Point3f.newBuilder()).setVelocity(Point3f.newBuilder());
        for (int i = 0; i < VonWireConverter.MAX_GHOSTS; i++) {
            ghosts.addItems(ghost);
        }
        var message = assertDoesNotThrow(() -> VonWireConverter.fromProto(env(validWire().setGhosts(ghosts))));
        assertEquals(VonWireConverter.MAX_GHOSTS, message.ghosts().size(), "none is dropped");
    }

    @Test
    void boundsLevelOutsideTheTreeRangeIsRejected() {
        // 261 and 517 are 5 modulo 256: a byte cast before the range check would accept them as level 5.
        for (int level : new int[] {-1, 22, 127, 128, 261, 517, 1000, Integer.MIN_VALUE}) {
            rejected(validWire().setBounds(VonBubbleBounds.newBuilder().setLevel(level)), VonWireException.Kind.INVALID_FIELD);
        }
        assertDoesNotThrow(() -> VonWireConverter.fromProto(env(validWire().setBounds(VonBubbleBounds.newBuilder().setLevel(5)))));
    }

    @Test
    void boundsWithMinAboveMaxOnAnAxisAreRejected() {
        var real = com.hellblazer.luciferase.simulation.von.TransportBubbleBounds.from(VonWireTestData.bounds1());
        var ok = VonBubbleBounds.newBuilder().setLevel(real.level()).setLowBits(real.lowBits()).setHighBits(real.highBits())
                                .setRdgMinX(0).setRdgMinY(0).setRdgMinZ(0).setRdgMaxX(5).setRdgMaxY(5).setRdgMaxZ(5);
        assertDoesNotThrow(() -> VonWireConverter.fromProto(env(validWire().setBounds(ok))));
        rejected(validWire().setBounds(ok.clone().setRdgMinX(6)), VonWireException.Kind.INVALID_FIELD);
        rejected(validWire().setBounds(ok.clone().setRdgMinY(6)), VonWireException.Kind.INVALID_FIELD);
        rejected(validWire().setBounds(ok.clone().setRdgMinZ(6)), VonWireException.Kind.INVALID_FIELD);
    }

    @Test
    void boundsWhoseKeyIsNotTheKeyOfATetrahedronAreRejected() {
        var real = com.hellblazer.luciferase.simulation.von.TransportBubbleBounds.from(VonWireTestData.bounds1());
        var ok = VonBubbleBounds.newBuilder().setLevel(real.level()).setLowBits(real.lowBits()).setHighBits(real.highBits());
        assertDoesNotThrow(() -> VonWireConverter.fromProto(env(validWire().setBounds(ok))));
        // A tetrahedron type of 7 (only 0..5 exist), and a bit set above the 6 * level bits the key uses.
        rejected(validWire().setBounds(ok.clone().setLowBits(real.lowBits() | 0x7L)), VonWireException.Kind.INVALID_FIELD);
        int used = 6 * real.level();
        assertTrue(used < 128, "the sample key must leave a bit above the used range");
        var stray = used < 64 ? ok.clone().setLowBits(real.lowBits() | (1L << used))
                              : ok.clone().setHighBits(real.highBits() | (1L << (used - 64)));
        rejected(validWire().setBounds(stray), VonWireException.Kind.INVALID_FIELD);
        rejected(validWire().setBounds(ok.clone().setHighBits(real.highBits() ^ (1L << 63))), VonWireException.Kind.INVALID_FIELD);
        rejected(validWire().setBounds(ok.clone().setLowBits(-1L)), VonWireException.Kind.INVALID_FIELD);
        // Key bits at a level too shallow to hold them.
        rejected(validWire().setBounds(VonBubbleBounds.newBuilder().setLevel(1).setLowBits(real.lowBits())),
                 VonWireException.Kind.INVALID_FIELD);
    }

    // ---- the known sets, and what each kind needs ----

    @Test
    void unknownTypesAndSubtypesAreRejectedBothWays() {
        rejected(validWire().setType("Bogus"), VonWireException.Kind.INVALID_FIELD);
        rejected(validWire().setType("leave"), VonWireException.Kind.INVALID_FIELD);   // case matters
        rejected(validWire().setType("Migration").setMigration(
            VonMigrationMessage.newBuilder().setSubtype("Bogus").setTransactionId(A)), VonWireException.Kind.INVALID_FIELD);
        assertEquals(VonWireException.Kind.INVALID_FIELD,
                     rejectedOnSend(new TransportVonMessage("Bogus", A, A, 0, 0, 0, "", 1L)).kind());
        var badSubtype = new TransportMigrationMessage("Bogus", A, 1L, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        assertEquals(VonWireException.Kind.INVALID_FIELD,
                     rejectedOnSend(new TransportVonMessage("Migration", A, A, 0, 0, 0, "", 1L, null, null, null, null,
                                                            null, badSubtype)).kind());
    }

    @Test
    void migrationWithoutItsPayloadIsRejectedBothWays() {
        rejected(validWire().setType("Migration"), VonWireException.Kind.INVALID_FIELD);
        assertEquals(VonWireException.Kind.INVALID_FIELD,
                     rejectedOnSend(new TransportVonMessage("Migration", A, A, 0, 0, 0, "", 1L)).kind());
    }

    @Test
    void queryAndResponseNeedAUuidQueryId() {
        for (var type : List.of("Query", "QueryResponse")) {
            rejected(validWire().setType(type).setEntityId("x"), VonWireException.Kind.INVALID_FIELD);                   // none
            rejected(validWire().setType(type).setEntityId("x").setQueryId("q-1"), VonWireException.Kind.INVALID_FIELD); // not a UUID
            assertDoesNotThrow(() -> VonWireConverter.fromProto(env(validWire().setType(type).setEntityId("x").setQueryId(A))));
            assertEquals(VonWireException.Kind.INVALID_FIELD,
                         rejectedOnSend(new TransportVonMessage(type, A, B, 0, 0, 0, "x", 1L)).kind());
        }
        // Another type may carry a queryId, but it must still be a UUID.
        rejected(validWire().setQueryId("q-1"), VonWireException.Kind.INVALID_FIELD);
    }

    @Test
    void theSnapshotPositionIsAllThreeCoordinatesOrNone() {
        var base = VonMigrationMessage.newBuilder().setSubtype("PrepareRequest").setTransactionId(A);
        for (var partial : List.<java.util.function.UnaryOperator<VonMigrationMessage.Builder>>of(
            m -> m.setSnapPosX(1), m -> m.setSnapPosY(1), m -> m.setSnapPosZ(1),
            m -> m.setSnapPosX(1).setSnapPosY(1), m -> m.setSnapPosX(1).setSnapPosZ(1), m -> m.setSnapPosY(1).setSnapPosZ(1))) {
            rejected(validWire().setType("Migration").setMigration(partial.apply(base.clone())),
                     VonWireException.Kind.INVALID_FIELD);
        }
        var all = base.clone().setSnapPosX(1).setSnapPosY(2).setSnapPosZ(3);
        assertDoesNotThrow(() -> VonWireConverter.fromProto(env(validWire().setType("Migration").setMigration(all))));
        assertDoesNotThrow(() -> VonWireConverter.fromProto(env(validWire().setType("Migration").setMigration(base.clone()))));
    }

    // ---- every optional UUID field, one at a time ----

    private record UuidField(String label, BiConsumer<VonMigrationMessage.Builder, String> set) {
        @Override
        public String toString() {
            return label;
        }
    }

    static Stream<UuidField> migrationUuidFields() {
        return Stream.of(
            new UuidField("migration.transactionId", VonMigrationMessage.Builder::setTransactionId),
            new UuidField("migration.tokSourceProcessId", VonMigrationMessage.Builder::setTokSourceProcessId),
            new UuidField("migration.tokDestProcessId", VonMigrationMessage.Builder::setTokDestProcessId),
            new UuidField("migration.tokNonce", VonMigrationMessage.Builder::setTokNonce),
            new UuidField("migration.snapAuthorityBubbleId", VonMigrationMessage.Builder::setSnapAuthorityBubbleId),
            new UuidField("migration.sourceId", VonMigrationMessage.Builder::setSourceId),
            new UuidField("migration.destId", VonMigrationMessage.Builder::setDestId),
            new UuidField("migration.destProcessId", VonMigrationMessage.Builder::setDestProcessId));
    }

    @ParameterizedTest
    @MethodSource("migrationUuidFields")
    void aMigrationUuidFieldThatIsNotAUuidIsRejectedNamingTheField(UuidField field) {
        var migration = VonMigrationMessage.newBuilder().setSubtype("PrepareResponse").setTransactionId(A);
        field.set().accept(migration, "not-a-uuid");
        // The label in the message shows the field's own check fired, not a later catch-all.
        var ex = rejected(validWire().setType("Migration").setMigration(migration), VonWireException.Kind.INVALID_FIELD);
        assertTrue(ex.getMessage().contains(field.label()), ex.getMessage());

        field.set().accept(migration, VonWireTestData.C.toString());
        assertDoesNotThrow(() -> VonWireConverter.fromProto(env(validWire().setType("Migration").setMigration(migration))));
    }

    @ParameterizedTest
    @MethodSource("migrationUuidFields")
    void aMigrationUuidFieldThatIsNotAUuidIsRefusedOnSend(UuidField field) {
        // Build the record through the converter's own mapping, from a wire message with a valid UUID.
        var wire = VonMigrationMessage.newBuilder().setSubtype("PrepareResponse").setTransactionId(A);
        field.set().accept(wire, VonWireTestData.C.toString());
        var good = assertDoesNotThrowValue(() -> VonWireConverter.fromProto(env(validWire().setType("Migration").setMigration(wire))));
        var bad = replaceMigrationField(good.migration(), field.label());
        var ex = rejectedOnSend(new TransportVonMessage("Migration", A, B, 0, 0, 0, "", 1L, null, null, null, null, null, bad));
        assertTrue(ex.getMessage().contains(field.label()), ex.getMessage());
    }

    private static <T> T assertDoesNotThrowValue(org.junit.jupiter.api.function.ThrowingSupplier<T> supplier) {
        return assertDoesNotThrow(supplier);
    }

    private static TransportMigrationMessage replaceMigrationField(TransportMigrationMessage m, String label) {
        var junk = "not-a-uuid";
        return new TransportMigrationMessage(
            m.subtype(), label.endsWith("transactionId") ? junk : m.transactionId(), m.timestamp(), m.tokEntityId(),
            label.endsWith("tokSourceProcessId") ? junk : m.tokSourceProcessId(),
            label.endsWith("tokDestProcessId") ? junk : m.tokDestProcessId(), m.tokTimestamp(),
            label.endsWith("tokNonce") ? junk : m.tokNonce(), m.snapEntityId(), m.snapPosX(), m.snapPosY(), m.snapPosZ(),
            m.snapContent(), label.endsWith("snapAuthorityBubbleId") ? junk : m.snapAuthorityBubbleId(), m.snapEpoch(),
            m.snapVersion(), m.snapTimestamp(), label.endsWith("sourceId") ? junk : m.sourceId(),
            label.endsWith("destId") ? junk : m.destId(), m.success(), m.reason(),
            label.endsWith("destProcessId") && !label.endsWith("tokDestProcessId") ? junk : m.destProcessId(), m.confirmed());
    }

    // ---- no string from the frame reaches an exception ----

    @Test
    void noRejectionCarriesAStringTakenFromTheFrameInItsMessageOrCauseChain() {
        var marker = "PEER-TEXT-MARKER";
        var attempts = new ArrayList<VonMessage.Builder>();
        attempts.add(validWire().setSourceBubbleId(marker));                              // not a UUID
        attempts.add(validWire().setTargetBubbleId(marker));
        attempts.add(validWire().setType(marker));                                         // not a known type
        attempts.add(validWire().setType("Migration")
                                .setMigration(VonMigrationMessage.newBuilder().setSubtype(marker).setTransactionId(A)));
        attempts.add(validWire().setType("Migration")
                                .setMigration(VonMigrationMessage.newBuilder().setSubtype("PrepareRequest")
                                                                 .setTransactionId(marker)));
        attempts.add(validWire().setType("GhostSync").setGhosts(VonGhostList.newBuilder().addItems(
            VonGhostData.newBuilder().setEntityId(marker.repeat(30)).setPosition(Point3f.getDefaultInstance())
                        .setVelocity(Point3f.getDefaultInstance()))));
        for (var attempt : attempts) {
            var ex = rejected(attempt);
            for (Throwable t = ex; t != null; t = t.getCause()) {
                assertFalse(String.valueOf(t.getMessage()).contains(marker),
                            ex.kind() + " carries peer text: " + t.getMessage());
            }
        }
    }

    // ---- id-like strings are bounded ----

    @Test
    void idLikeStringsLongerThanTheLimitAreRefusedBothWays() {
        var max = "x".repeat(VonWireConverter.MAX_ID_CHARS);
        var tooLong = "x".repeat(VonWireConverter.MAX_ID_CHARS + 1);
        var ok = new TransportGhostData(max, 0, 0, 0, max, "v", max, 1, 2, 3, 0, 0, 0);
        assertDoesNotThrow(() -> VonWireConverter.toProto(
            new TransportVonMessage("GhostSync", A, A, 0, 0, 0, "", 1L, List.of(ok), 1L, null, null)));
        for (var bad : List.of(
            new TransportGhostData(tooLong, 0, 0, 0, "c", "v", "t", 1, 2, 3, 0, 0, 0),
            new TransportGhostData("e", 0, 0, 0, tooLong, "v", "t", 1, 2, 3, 0, 0, 0),
            new TransportGhostData("e", 0, 0, 0, "c", "v", tooLong, 1, 2, 3, 0, 0, 0))) {
            var msg = new TransportVonMessage("GhostSync", A, A, 0, 0, 0, "", 1L, List.of(bad), 1L, null, null);
            assertEquals(VonWireException.Kind.INVALID_FIELD, rejectedOnSend(msg).kind());
            // And on receipt, from the wire form of the same ghost built by hand.
            var pos = Point3f.newBuilder();
            var wire = VonGhostData.newBuilder().setPosition(pos).setVelocity(pos).setEntityId(bad.entityId())
                                   .setContentClass(bad.contentClass()).setSourceTreeId(bad.sourceTreeId());
            rejected(validWire().setType("GhostSync").setGhosts(VonGhostList.newBuilder().addItems(wire)),
                     VonWireException.Kind.INVALID_FIELD);
        }
        var longEntity = VonMigrationMessage.newBuilder().setSubtype("PrepareRequest").setTransactionId(A)
                                            .setTokEntityId(tooLong);
        rejected(validWire().setType("Migration").setMigration(longEntity), VonWireException.Kind.INVALID_FIELD);
        var longSnap = VonMigrationMessage.newBuilder().setSubtype("PrepareRequest").setTransactionId(A)
                                          .setSnapEntityId(tooLong);
        rejected(validWire().setType("Migration").setMigration(longSnap), VonWireException.Kind.INVALID_FIELD);
    }

    @Test
    void freeTextValuesHaveCapsAndAnythingOverTheCapIsRefusedBothWays() throws Exception {
        var pos = Point3f.newBuilder();
        // ghost content value
        for (int len : new int[] {VonWireConverter.MAX_CONTENT_CHARS, VonWireConverter.MAX_CONTENT_CHARS + 1}) {
            boolean ok = len <= VonWireConverter.MAX_CONTENT_CHARS;
            var wire = VonGhostData.newBuilder().setPosition(pos).setVelocity(pos).setEntityId("e")
                                   .setContentValue("c".repeat(len));
            var send = new TransportGhostData("e", 0, 0, 0, "java.lang.String", "c".repeat(len), "t", 1, 2, 3, 0, 0, 0);
            var sendMsg = new TransportVonMessage("GhostSync", A, A, 0, 0, 0, "", 1L, List.of(send), 1L, null, null);
            if (ok) {
                assertDoesNotThrow(() -> VonWireConverter.fromProto(env(
                    validWire().setType("GhostSync").setGhosts(VonGhostList.newBuilder().addItems(wire)))));
                assertDoesNotThrow(() -> VonWireConverter.toProto(sendMsg));
            } else {
                rejected(validWire().setType("GhostSync").setGhosts(VonGhostList.newBuilder().addItems(wire)),
                         VonWireException.Kind.INVALID_FIELD);
                assertEquals(VonWireException.Kind.INVALID_FIELD, rejectedOnSend(sendMsg).kind());
            }
        }
        // migration snapshot content and reason
        for (int len : new int[] {VonWireConverter.MAX_CONTENT_CHARS, VonWireConverter.MAX_CONTENT_CHARS + 1}) {
            var m = VonMigrationMessage.newBuilder().setSubtype("PrepareRequest").setTransactionId(A)
                                       .setSnapContent("c".repeat(len));
            if (len <= VonWireConverter.MAX_CONTENT_CHARS) {
                assertDoesNotThrow(() -> VonWireConverter.fromProto(env(validWire().setType("Migration").setMigration(m))));
            } else {
                rejected(validWire().setType("Migration").setMigration(m), VonWireException.Kind.INVALID_FIELD);
            }
        }
        for (int len : new int[] {VonWireConverter.MAX_REASON_CHARS, VonWireConverter.MAX_REASON_CHARS + 1}) {
            var m = VonMigrationMessage.newBuilder().setSubtype("PrepareRequest").setTransactionId(A)
                                       .setReason("r".repeat(len));
            if (len <= VonWireConverter.MAX_REASON_CHARS) {
                assertDoesNotThrow(() -> VonWireConverter.fromProto(env(validWire().setType("Migration").setMigration(m))));
            } else {
                rejected(validWire().setType("Migration").setMigration(m), VonWireException.Kind.INVALID_FIELD);
            }
        }
        // message-level entityId: a QueryResponse that carries 1024 neighbor UUIDs must fit
        var responseData = String.join(",", java.util.Collections.nCopies(VonWireConverter.MAX_NEIGHBORS, A));
        assertTrue(responseData.length() <= VonWireConverter.MAX_MESSAGE_TEXT_CHARS, "the data of a full neighbor reply fits");
        var query = validWire().setType("QueryResponse").setQueryId(B);
        assertDoesNotThrow(() -> VonWireConverter.fromProto(env(query.clone().setEntityId(responseData))));
        rejected(query.clone().setEntityId("q".repeat(VonWireConverter.MAX_MESSAGE_TEXT_CHARS + 1)),
                 VonWireException.Kind.INVALID_FIELD);
    }

    private static TransportVonMessage migrationWith(String snapContent, String reason) {
        var m = new TransportMigrationMessage("PrepareRequest", A, 1L, null, null, null, null, null, null, null, null,
                                              null, snapContent, null, null, null, null, null, null, null, reason,
                                              null, null);
        return new TransportVonMessage("Migration", A, A, 0, 0, 0, "", 1L, null, null, null, null, null, m);
    }

    /** One test per cap on the send side: a value at the cap is accepted, one character more is refused. */
    @Test
    void theGhostContentCapIsEnforcedOnSend() {
        for (int len : new int[] {VonWireConverter.MAX_CONTENT_CHARS, VonWireConverter.MAX_CONTENT_CHARS + 1}) {
            var g = new TransportGhostData("e", 0, 0, 0, "java.lang.String", "c".repeat(len), "t", 1, 2, 3, 0, 0, 0);
            var msg = new TransportVonMessage("GhostSync", A, A, 0, 0, 0, "", 1L, List.of(g), 1L, null, null);
            if (len <= VonWireConverter.MAX_CONTENT_CHARS) {
                assertDoesNotThrow(() -> VonWireConverter.toProto(msg));
            } else {
                assertEquals(VonWireException.Kind.INVALID_FIELD, rejectedOnSend(msg).kind());
            }
        }
    }

    @Test
    void theSnapshotContentCapIsEnforcedOnSend() {
        assertDoesNotThrow(() -> VonWireConverter.toProto(migrationWith("c".repeat(VonWireConverter.MAX_CONTENT_CHARS), null)));
        assertEquals(VonWireException.Kind.INVALID_FIELD,
                     rejectedOnSend(migrationWith("c".repeat(VonWireConverter.MAX_CONTENT_CHARS + 1), null)).kind());
    }

    @Test
    void theReasonCapIsEnforcedOnSend() {
        assertDoesNotThrow(() -> VonWireConverter.toProto(migrationWith(null, "r".repeat(VonWireConverter.MAX_REASON_CHARS))));
        assertEquals(VonWireException.Kind.INVALID_FIELD,
                     rejectedOnSend(migrationWith(null, "r".repeat(VonWireConverter.MAX_REASON_CHARS + 1))).kind());
    }

    @Test
    void theMessageTextCapIsEnforcedOnSendAndAFullNeighborsReplyFitsIt() {
        var reply = String.join(",", java.util.Collections.nCopies(VonWireConverter.MAX_NEIGHBORS, A));
        assertTrue(reply.length() <= VonWireConverter.MAX_MESSAGE_TEXT_CHARS, "a reply of MAX_NEIGHBORS UUIDs: " + reply.length());
        for (int len : new int[] {VonWireConverter.MAX_MESSAGE_TEXT_CHARS, VonWireConverter.MAX_MESSAGE_TEXT_CHARS + 1}) {
            var msg = new TransportVonMessage("QueryResponse", A, A, 0, 0, 0, "q".repeat(len), 1L, null, null, null, B);
            if (len <= VonWireConverter.MAX_MESSAGE_TEXT_CHARS) {
                assertDoesNotThrow(() -> VonWireConverter.toProto(msg));
            } else {
                assertEquals(VonWireException.Kind.INVALID_FIELD, rejectedOnSend(msg).kind());
            }
        }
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
