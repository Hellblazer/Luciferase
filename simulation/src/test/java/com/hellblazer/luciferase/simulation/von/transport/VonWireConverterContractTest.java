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

import com.google.protobuf.Descriptors;
import com.hellblazer.luciferase.lucien.von.proto.VonBubbleBounds;
import com.hellblazer.luciferase.lucien.von.proto.VonGhostData;
import com.hellblazer.luciferase.lucien.von.proto.VonMessage;
import com.hellblazer.luciferase.lucien.von.proto.VonMigrationMessage;
import com.hellblazer.luciferase.lucien.von.proto.VonNeighborInfo;
import com.hellblazer.luciferase.lucien.von.proto.VonProto;
import com.hellblazer.luciferase.simulation.von.TransportBubbleBounds;
import com.hellblazer.luciferase.simulation.von.TransportGhostData;
import com.hellblazer.luciferase.simulation.von.TransportMigrationMessage;
import com.hellblazer.luciferase.simulation.von.TransportNeighborInfo;
import com.hellblazer.luciferase.simulation.von.TransportVonMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Contract between the {@code Transport*} records and {@code lucien/von.proto}, enforced by reflection so
 * that adding a component to a record, a field to the schema, or a new {@code Transport*} record type
 * without the matching mapping in {@link VonWireConverter} fails here (RDR-004 Direction B,
 * Luciferase-irh). The converter's silent-drop class of bug (a field that never reaches the wire) is what
 * this guards.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class VonWireConverterContractTest {

    private static final Set<Class<? extends Record>> RECORDS = Set.of(
        TransportVonMessage.class, TransportGhostData.class, TransportNeighborInfo.class,
        TransportBubbleBounds.class, TransportMigrationMessage.class);

    /** String components the converter validates as UUIDs. */
    private static final Set<String> UUID_COMPONENTS = Set.of(
        "sourceBubbleId", "targetBubbleId", "nodeId", "transactionId", "tokSourceProcessId", "tokDestProcessId",
        "tokNonce", "snapAuthorityBubbleId", "sourceId", "destId", "destProcessId", "queryId");

    /** Components the decoder insists on (a missing one is a rejected frame, not a null). */
    private static final Set<String> REQUIRED_COMPONENTS = Set.of(
        "type", "sourceBubbleId", "targetBubbleId", "nodeId", "subtype", "transactionId");

    private static String snake(String camel) {
        return camel.replaceAll("([A-Z])", "_$1").toLowerCase();
    }

    private static Set<String> fieldNames(Descriptors.Descriptor d) {
        return d.getFields().stream().map(Descriptors.FieldDescriptor::getName).collect(Collectors.toCollection(TreeSet::new));
    }

    /** Record components as the proto field names they map to (the ghost's two float triples are Point3f fields). */
    private static Set<String> expectedFieldNames(Class<? extends Record> type) {
        var names = new TreeSet<String>();
        for (var c : type.getRecordComponents()) {
            names.add(snake(c.getName()));
        }
        if (type == TransportGhostData.class) {
            names.removeAll(Set.of("pos_x", "pos_y", "pos_z", "vel_x", "vel_y", "vel_z"));
            names.add("position");
            names.add("velocity");
        }
        return names;
    }

    private static Descriptors.Descriptor descriptorFor(Class<? extends Record> type) {
        if (type == TransportVonMessage.class) return VonMessage.getDescriptor();
        if (type == TransportGhostData.class) return VonGhostData.getDescriptor();
        if (type == TransportNeighborInfo.class) return VonNeighborInfo.getDescriptor();
        if (type == TransportBubbleBounds.class) return VonBubbleBounds.getDescriptor();
        if (type == TransportMigrationMessage.class) return VonMigrationMessage.getDescriptor();
        return fail("no proto message registered for " + type);
    }

    // ---- reflective fill: every component a distinct, non-default value ----

    private int counter;

    private Object fill(Class<? extends Record> type) throws ReflectiveOperationException {
        if (type == TransportBubbleBounds.class) {
            // Bounds are validated (level, rdg order, a key that decodes), so random numbers are not accepted.
            return TransportBubbleBounds.from(++counter % 2 == 0 ? VonWireTestData.bounds2() : VonWireTestData.bounds1());
        }
        var components = type.getRecordComponents();
        var args = new Object[components.length];
        var types = new Class<?>[components.length];
        for (int i = 0; i < components.length; i++) {
            types[i] = components[i].getType();
            args[i] = value(components[i]);
        }
        return type.getDeclaredConstructor(types).newInstance(args);
    }

    @SuppressWarnings("unchecked")
    private Object value(RecordComponent c) throws ReflectiveOperationException {
        int n = ++counter;
        var t = c.getType();
        if (t == String.class) {
            // The converter accepts only known message types and subtypes, so those two take real values.
            return switch (c.getName()) {
                case "type" -> "Migration";
                case "subtype" -> "PrepareRequest";
                default -> UUID_COMPONENTS.contains(c.getName()) ? new UUID(n, n).toString() : "s" + n;
            };
        }
        if (t == long.class || t == Long.class) return 1000L + n;
        if (t == int.class) return 100 + n;
        if (t == byte.class) return (byte) (n % 20 + 1);          // a valid tree level
        if (t == float.class) return n + 0.5f;
        if (t == double.class || t == Double.class) return n + 0.25;
        if (t == Boolean.class || t == boolean.class) return Boolean.TRUE;
        if (t == List.class) {
            var element = (Class<?>) ((ParameterizedType) c.getGenericType()).getActualTypeArguments()[0];
            if (!RECORDS.contains(element)) {
                return fail("component " + c + " is a list of an unmapped type; extend the contract test and converter");
            }
            var list = new ArrayList<Object>();
            list.add(fill((Class<? extends Record>) element));
            list.add(fill((Class<? extends Record>) element));
            return list;
        }
        if (RECORDS.contains(t)) {
            return fill((Class<? extends Record>) t);
        }
        return fail("component " + c + " has a type the wire converter has no mapping for: " + t);
    }

    @Test
    void everyRecordComponentHasAProtoFieldAndEveryProtoFieldHasARecordComponent() {
        for (var type : RECORDS) {
            assertEquals(expectedFieldNames(type), fieldNames(descriptorFor(type)),
                         () -> type.getSimpleName() + " components and its proto message's fields differ");
        }
    }

    @Test
    void everyComponentSetToADistinctValueSurvivesTheConverter() throws Exception {
        // Only the top-level record round-trips through the converter; the nested ones are inside it.
        var original = (TransportVonMessage) fill(TransportVonMessage.class);
        assertEquals(14, TransportVonMessage.class.getRecordComponents().length,
                     "a component was added to TransportVonMessage: the fill and this count must follow");

        var back = VonWireConverter.fromProto(VonWireConverter.toProto(original));

        assertEquals(original, back);
        // Field by field, so a failure names the component rather than printing two long records.
        for (var c : TransportVonMessage.class.getRecordComponents()) {
            assertEquals(c.getAccessor().invoke(original), c.getAccessor().invoke(back), "component " + c.getName());
        }
        for (int i = 0; i < original.ghosts().size(); i++) {
            assertRecordEquals(original.ghosts().get(i), back.ghosts().get(i));
        }
        for (int i = 0; i < original.neighbors().size(); i++) {
            assertRecordEquals(original.neighbors().get(i), back.neighbors().get(i));
        }
        assertRecordEquals(original.bounds(), back.bounds());
        assertRecordEquals(original.migration(), back.migration());
    }

    private static void assertRecordEquals(Record expected, Record actual) throws Exception {
        for (var c : expected.getClass().getRecordComponents()) {
            assertEquals(c.getAccessor().invoke(expected), c.getAccessor().invoke(actual),
                         expected.getClass().getSimpleName() + "." + c.getName());
        }
    }

    /** Each optional component, nulled alone, stays null; nothing turns a null into "" or 0. */
    @Test
    void eachOptionalComponentRoundTripsAsNull() throws Exception {
        var nulled = 0;
        for (var type : List.of(TransportVonMessage.class, TransportGhostData.class, TransportNeighborInfo.class,
                                TransportMigrationMessage.class)) {
            var filled = (Record) fill(type);
            var components = type.getRecordComponents();
            for (int skip = 0; skip < components.length; skip++) {
                var c = components[skip];
                if (c.getType().isPrimitive() || REQUIRED_COMPONENTS.contains(c.getName())
                || c.getName().equals("snapPosY") || c.getName().equals("snapPosZ")) {
                    continue;   // snapPosY and Z are nulled with snapPosX: the snapshot position is all or none
                }
                var args = new Object[components.length];
                var types = new Class<?>[components.length];
                for (int i = 0; i < components.length; i++) {
                    types[i] = components[i].getType();
                    boolean snapPos = c.getName().equals("snapPosX") && components[i].getName().startsWith("snapPos");
                    args[i] = i == skip || snapPos ? null : components[i].getAccessor().invoke(filled);
                    if (c.getName().equals("migration") && components[i].getName().equals("type")) {
                        args[i] = "Leave";   // a Migration message must carry its payload; a Leave need not
                    }
                }
                var variant = (Record) type.getDeclaredConstructor(types).newInstance(args);
                var wrapped = wrap(type, variant);
                var back = VonWireConverter.fromProto(VonWireConverter.toProto(wrapped));
                assertEquals(wrapped, back, () -> type.getSimpleName() + "." + c.getName() + " = null must stay null");
                nulled++;
            }
        }
        assertTrue(nulled >= 30, "expected to null at least 30 optional components; did " + nulled);
    }

    /** Put a nested record inside a valid TransportVonMessage so it can pass through the converter. */
    private TransportVonMessage wrap(Class<? extends Record> type, Record r) throws ReflectiveOperationException {
        var base = (TransportVonMessage) fill(TransportVonMessage.class);
        if (type == TransportVonMessage.class) {
            return (TransportVonMessage) r;
        }
        var wrapperType = type == TransportGhostData.class ? "GhostSync"
                          : type == TransportNeighborInfo.class ? "JoinResponse" : base.type();
        return new TransportVonMessage(
            wrapperType, base.sourceBubbleId(), base.targetBubbleId(), base.posX(), base.posY(), base.posZ(),
            base.entityId(), base.timestamp(),
            type == TransportGhostData.class ? List.of((TransportGhostData) r) : null, base.bucket(),
            type == TransportNeighborInfo.class ? List.of((TransportNeighborInfo) r) : null, base.queryId(), null,
            type == TransportMigrationMessage.class ? (TransportMigrationMessage) r : null);
    }

    /** The schema is closed: no bytes field, no Any, no group, so no serialized object can ride in it. */
    @Test
    void protoSchemaHasNoOpenEndedFields() {
        var messages = VonProto.getDescriptor().getMessageTypes();
        assertTrue(messages.size() >= 8, "expected the envelope, 5 record messages and 2 list messages; got " + messages.size());
        for (var message : messages) {
            for (var field : message.getFields()) {
                assertFalse(field.getType() == Descriptors.FieldDescriptor.Type.BYTES,
                            () -> message.getName() + "." + field.getName() + " is bytes");
                assertFalse(field.getType() == Descriptors.FieldDescriptor.Type.GROUP,
                            () -> message.getName() + "." + field.getName() + " is a group");
                if (field.getType() == Descriptors.FieldDescriptor.Type.MESSAGE) {
                    assertFalse(field.getMessageType().getFullName().equals("google.protobuf.Any"),
                                () -> message.getName() + "." + field.getName() + " is Any");
                }
            }
        }
    }

    /** A new Transport* record type in the von package must be added to RECORDS here and to the converter. */
    @Test
    void everyTransportRecordTypeInTheSourceTreeIsCovered() throws IOException {
        var dir = VonWireSourceGuardTest.vonSourceDir();
        Set<String> onDisk;
        try (var files = Files.list(dir)) {
            onDisk = files.map(p -> p.getFileName().toString())
                          .filter(n -> n.startsWith("Transport") && n.endsWith(".java"))
                          .map(n -> n.substring(0, n.length() - ".java".length()))
                          .collect(Collectors.toCollection(TreeSet::new));
        }
        var covered = RECORDS.stream().map(Class::getSimpleName).collect(Collectors.toCollection(TreeSet::new));
        // TransportVonMessage's package also holds the Transport interface (the send/receive abstraction), not a wire type.
        onDisk.remove("Transport");
        assertEquals(covered, onDisk, "Transport* types in " + dir + " and the types this contract covers differ");
    }

    /**
     * The scan walks every message reachable from {@code VonEnvelope}, which includes messages of other proto
     * files (for example {@code lucien.ghost.Point3f}), so this test walks the same set. A repeated field
     * anywhere in it fails here until {@link VonWire#LIST_LIMITS} gives it a limit, and the scan's per-message
     * bitmask for singular fields needs every field number below 64.
     */
    @Test
    void theRepeatedFieldsReachableFromTheEnvelopeAreExactlyTheOnesTheScanLimits() {
        var repeated = new TreeSet<String>();
        var visited = new TreeSet<String>();
        var queue = new java.util.ArrayDeque<Descriptors.Descriptor>();
        queue.add(com.hellblazer.luciferase.lucien.von.proto.VonEnvelope.getDescriptor());
        while (!queue.isEmpty()) {
            var message = queue.poll();
            if (!visited.add(message.getFullName())) {
                continue;
            }
            for (var field : message.getFields()) {
                assertTrue(field.getNumber() < 64,
                           field.getFullName() + " has number " + field.getNumber()
                           + "; the scan's singular-field bitmask needs every number below 64");
                if (field.isRepeated()) {
                    repeated.add(field.getFullName());
                }
                if (field.getJavaType() == Descriptors.FieldDescriptor.JavaType.MESSAGE) {
                    queue.add(field.getMessageType());
                }
            }
        }
        assertTrue(visited.contains("lucien.von.VonGhostData") && visited.contains("lucien.ghost.Point3f"),
                   "the walk must reach the other proto file's messages; visited " + visited);
        assertEquals(new TreeSet<>(VonWire.LIST_LIMITS.keySet()), repeated, "visited " + visited);
        assertEquals(2, repeated.size(), "the schema has the ghost list and the neighbor list");
    }

    /**
     * {@code MessageConverter.TYPES} is a third copy of the message-kind list, beside the {@code fromTransport}
     * switch and the sealed {@code Message} hierarchy. A new permitted subclass without a type name fails here.
     */
    @Test
    void everyPermittedMessageKindHasATypeNameAndEveryMigrationSubtypeIsKnown() {
        var kinds = new TreeSet<String>();
        for (var permitted : com.hellblazer.luciferase.simulation.von.Message.class.getPermittedSubclasses()) {
            kinds.add(permitted == com.hellblazer.luciferase.simulation.von.MigrationProtocolMessages.class
                      ? "Migration" : permitted.getSimpleName());
        }
        assertEquals(new TreeSet<>(com.hellblazer.luciferase.simulation.von.MessageConverter.TYPES), kinds);

        var subtypes = new TreeSet<String>();
        for (var permitted : com.hellblazer.luciferase.simulation.von.MigrationProtocolMessages.class
                                                                                               .getPermittedSubclasses()) {
            subtypes.add(permitted.getSimpleName());
        }
        assertEquals(new TreeSet<>(com.hellblazer.luciferase.simulation.von.MessageConverter.MIGRATION_SUBTYPES), subtypes);
    }
}
