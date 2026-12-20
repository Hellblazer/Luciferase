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

import com.hellblazer.luciferase.simulation.von.MessageConverter;
import com.hellblazer.luciferase.simulation.von.TransportGhostData;
import com.hellblazer.luciferase.simulation.von.TransportVonMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Frame-level round trips of the VoN wire (RDR-004 Direction B, Luciferase-irh), in memory. This replaces
 * {@code SerializationRoundTripTest}, which exercised Java serialization of {@code TransportVonMessage};
 * the Java-serialization performance test and the serialVersionUID test are gone with the serialization.
 * The same messages over real sockets are in {@link VonWireSocketRoundTripTest}.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class VonWireRoundTripTest {

    private static byte[] frame(TransportVonMessage message) throws IOException {
        var out = new ByteArrayOutputStream();
        VonWire.writeFrame(out, message);
        return out.toByteArray();
    }

    private static TransportVonMessage read(byte[] bytes) throws IOException {
        return VonWire.readFrame(new ByteArrayInputStream(bytes));
    }

    @Test
    void messageRoundTripsFieldByField() throws IOException {
        var original = new TransportVonMessage(
            "Move", VonWireTestData.A.toString(), VonWireTestData.B.toString(),
            10.5, 20.25, 30.75, "entity-42", 1_700_000_000_123L);

        var recovered = read(frame(original));

        assertEquals(original.type(), recovered.type(), "Type must match");
        assertEquals(original.sourceBubbleId(), recovered.sourceBubbleId(), "Source bubble ID must match");
        assertEquals(original.targetBubbleId(), recovered.targetBubbleId(), "Target bubble ID must match");
        assertEquals(original.entityId(), recovered.entityId(), "Entity ID must match");
        assertEquals(original.timestamp(), recovered.timestamp(), "Timestamp must match");
        assertEquals(original.posX(), recovered.posX(), "Position X must match exactly");
        assertEquals(original.posY(), recovered.posY(), "Position Y must match exactly");
        assertEquals(original.posZ(), recovered.posZ(), "Position Z must match exactly");
        assertEquals(original.position(), recovered.position(), "Reconstructed position must match");
        assertEquals(original, recovered);
    }

    /** The empty string and null are different values on the wire. */
    @Test
    void emptyStringAndNullStayDistinct() throws IOException {
        var empty = new TransportVonMessage("Leave", VonWireTestData.A.toString(), VonWireTestData.B.toString(),
                                            0, 0, 0, "", 12345L);
        var nullEntity = new TransportVonMessage("Leave", VonWireTestData.A.toString(), VonWireTestData.B.toString(),
                                                 0, 0, 0, null, 12345L);

        assertEquals("", read(frame(empty)).entityId(), "empty entity id must stay empty");
        assertNull(read(frame(nullEntity)).entityId(), "null entity id must stay null");
    }

    /** A null list and an empty list are different values, and the converter's equality sees the difference. */
    @Test
    void nullListAndEmptyListStayDistinct() throws IOException {
        var base = new TransportVonMessage("GhostSync", VonWireTestData.A.toString(), VonWireTestData.A.toString(),
                                           0, 0, 0, "", 1L, null, null, null, null);
        var emptyLists = new TransportVonMessage("GhostSync", VonWireTestData.A.toString(),
                                                 VonWireTestData.A.toString(), 0, 0, 0, "", 1L, new ArrayList<>(),
                                                 0L, new ArrayList<>(), null);

        var a = read(frame(base));
        var b = read(frame(emptyLists));
        assertNull(a.ghosts());
        assertNull(a.neighbors());
        assertNull(a.bucket());
        assertEquals(List.of(), b.ghosts());
        assertEquals(List.of(), b.neighbors());
        assertEquals(0L, b.bucket(), "bucket 0 is not null");
    }

    @Test
    void doublePrecisionPositionSurvives() throws IOException {
        var msg = new TransportVonMessage("Move", VonWireTestData.A.toString(), VonWireTestData.A.toString(),
                                          123.456789012345, -789.012345678901, 0.1 + 0.2, "e1", 0L);
        var back = read(frame(msg));
        assertEquals(msg.posX(), back.posX());
        assertEquals(msg.posY(), back.posY());
        assertEquals(msg.posZ(), back.posZ(), "0.1 + 0.2 is not 0.3 and must not be rounded to float");
    }

    /** Every message kind the converter produces passes through the frame and rebuilds the same domain message. */
    @Test
    void everyConverterProducedMessageKindRoundTrips() throws IOException {
        var kinds = VonWireTestData.everyMessageKind();
        assertEquals(16, kinds.size(), "sample set must cover every Message subtype and the empty variants");
        for (var message : kinds) {
            var wire = MessageConverter.toTransport(message);
            var back = read(frame(wire));
            assertEquals(wire, back, () -> message.getClass().getSimpleName() + " wire form must survive the frame");
            assertEquals(message, MessageConverter.fromTransport(back),
                         () -> message.getClass().getSimpleName() + " must rebuild the same domain message");
        }
    }

    @Test
    void positionReconstructionAccuracy() {
        var msg = new TransportVonMessage("Move", "src", "tgt", 123.456f, -789.012f, 0.00001f, "e1", 0L);

        var pos = msg.position();
        assertEquals(123.456f, pos.x, 0.0001f);
        assertEquals(-789.012f, pos.y, 0.0001f);
        assertEquals(0.00001f, pos.z, 0.0001f);
    }

    /** The largest legitimate GhostSync (one neighbor's worth, 1000 ghosts) fits the 256 KiB frame bound. */
    @Test
    void largestGhostSyncFitsTheFrameBound() throws IOException {
        var ghosts = new ArrayList<TransportGhostData>();
        for (int i = 0; i < 1000; i++) {
            ghosts.add(new TransportGhostData(UUID.randomUUID().toString(), i, i, i, "java.lang.String", "value-" + i,
                                              UUID.randomUUID().toString(), 1L, 2L, 3L, 0f, 0f, 0f));
        }
        var msg = new TransportVonMessage("GhostSync", VonWireTestData.A.toString(), VonWireTestData.A.toString(),
                                          1, 2, 3, "", 4L, ghosts, 42L, null, null);

        var bytes = frame(msg);

        // About 133 bytes per ghost: 1000 need about 130 KB and the 1024-ghost limit about 136 KB of the 256 KiB bound.
        assertTrue(bytes.length - 4 < VonWire.MAX_FRAME_BYTES * 6 / 10,
                   "1000 ghosts should leave at least 40% of the frame bound free; used " + (bytes.length - 4));
        assertEquals(msg, read(bytes));
    }

    /** A message that encodes to more than the frame bound is refused before any byte is written. */
    @Test
    void oversizeMessageIsRefusedOnSendAndNothingIsWritten() {
        // Ten ghosts, each with the longest content value the converter accepts: every string is within its cap,
        // so only the size of the whole frame is wrong.
        var content = "x".repeat(VonWireConverter.MAX_CONTENT_CHARS);
        var ghosts = new java.util.ArrayList<TransportGhostData>();
        for (int i = 0; i < 10; i++) {
            ghosts.add(new TransportGhostData("e" + i, 0, 0, 0, "java.lang.String", content, "t", 1, 2, 3, 0, 0, 0));
        }
        var msg = new TransportVonMessage("GhostSync", VonWireTestData.A.toString(), VonWireTestData.A.toString(),
                                          0, 0, 0, "", 1L, ghosts, 1L, null, null);
        var out = new ByteArrayOutputStream();

        var ex = assertThrows(VonWireException.class, () -> VonWire.writeFrame(out, msg));
        assertEquals(VonWireException.Kind.BAD_LENGTH, ex.kind(), "refused for its size, not for another reason");
        assertEquals(0, out.size(), "nothing may be written for a refused message");
    }

    @Test
    void cleanEndOfStreamBetweenFramesReadsAsNull() throws IOException {
        var one = frame(new TransportVonMessage("Leave", VonWireTestData.A.toString(), VonWireTestData.A.toString(),
                                                0, 0, 0, "", 1L));
        var in = new ByteArrayInputStream(one);

        assertNotNull(VonWire.readFrame(in));
        assertNull(VonWire.readFrame(in), "end of stream on a frame boundary is a clean disconnect");
    }
}
