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

import com.google.protobuf.CodedOutputStream;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.von.proto.VonEnvelope;
import com.hellblazer.luciferase.simulation.von.TransportVonMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.Callable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The decoder of {@link VonWire} driven directly (RDR-004 Direction B, Luciferase-irh): how much memory a
 * hostile frame of the largest legal size can make it allocate, the schema scan, protobuf's nesting limit,
 * short reads and truncation, and the per-frame deadline. Every assertion is on the rule that fired
 * ({@link VonWireException#kind()}), not on message text.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class VonWireDecoderTest {

    private static final long ONE_MIB = 1 << 20;

    // ---- hostile frame builders (also used by the socket test) ----

    private static byte[] varint(int value) throws IOException {
        var out = new ByteArrayOutputStream();
        var coded = CodedOutputStream.newInstance(out);
        coded.writeUInt32NoTag(value);
        coded.flush();
        return out.toByteArray();
    }

    private static byte[] lengthDelimited(int tag, byte[] inner) throws IOException {
        var out = new ByteArrayOutputStream();
        out.write(tag);
        out.writeBytes(varint(inner.length));
        out.writeBytes(inner);
        return out.toByteArray();
    }

    /**
     * An envelope whose message holds one list ({@code ghosts} is field 9, {@code neighbors} field 11) of as
     * many empty entries as fit in the largest legal frame. Each entry is 2 bytes and, parsed, an object.
     */
    static byte[] emptyEntries(int listFieldOfMessage) {
        try {
            int entries = (VonWire.MAX_FRAME_BYTES - 16) / 2;
            var items = new byte[entries * 2];
            for (int i = 0; i < entries; i++) {
                items[2 * i] = 0x0A;   // field 1, length-delimited
                items[2 * i + 1] = 0;  // empty
            }
            var list = lengthDelimited((listFieldOfMessage << 3) | 2, items);
            var body = lengthDelimited(0x0A, list);
            assertTrue(body.length <= VonWire.MAX_FRAME_BYTES, "the hostile frame must be a legal size");
            return body;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * As many varint fields with distinct numbers the schema does not know as fit in the largest legal frame,
     * followed by one valid {@code Leave} message, so the frame is accepted if the unknown fields are skipped.
     */
    static byte[] manyUnknownFieldsThenALeave() {
        try {
            var leave = VonEnvelope.newBuilder().setVonMessage(
                com.hellblazer.luciferase.lucien.von.proto.VonMessage.newBuilder().setType("Leave")
                    .setSourceBubbleId(VonWireTestData.A.toString()).setTargetBubbleId(VonWireTestData.A.toString()))
                                   .build().toByteArray();
            var out = new ByteArrayOutputStream();
            var coded = CodedOutputStream.newInstance(out);
            int number = 100;
            while (out.size() + leave.length + 16 < VonWire.MAX_FRAME_BYTES) {
                coded.writeUInt32(number++, 1);
                coded.flush();
            }
            out.writeBytes(leave);
            assertTrue(out.size() <= VonWire.MAX_FRAME_BYTES, "the hostile frame must be a legal size");
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * An envelope whose message repeats the singular string field {@code type} as many times as fit in the
     * largest legal frame: {@code 0a 01 61} is 3 bytes and, parsed, a decoded String.
     */
    static byte[] repeatedTypeStrings() {
        try {
            int entries = (VonWire.MAX_FRAME_BYTES - 16) / 3;
            var message = new byte[entries * 3];
            for (int i = 0; i < entries; i++) {
                message[3 * i] = 0x0A;      // VonMessage.type, length-delimited
                message[3 * i + 1] = 1;
                message[3 * i + 2] = 'a';
            }
            var body = lengthDelimited(0x0A, message);
            assertTrue(body.length <= VonWire.MAX_FRAME_BYTES, "the hostile frame must be a legal size");
            return body;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** {@code depth} unknown start-group tags, then as many end-group tags. */
    static byte[] deeplyNestedGroups(int depth) {
        try {
            var out = new ByteArrayOutputStream();
            var coded = CodedOutputStream.newInstance(out);
            for (int i = 0; i < depth; i++) {
                coded.writeTag(99, 3);
            }
            for (int i = 0; i < depth; i++) {
                coded.writeTag(99, 4);
            }
            coded.flush();
            assertTrue(out.size() <= VonWire.MAX_FRAME_BYTES, "the hostile frame must be a legal size");
            return out.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A valid {@code Leave} envelope followed by an unknown group nested {@code depth} deep. */
    private static byte[] validPlusGroups(int depth) throws IOException {
        var out = new ByteArrayOutputStream();
        out.writeBytes(VonEnvelope.newBuilder().setVonMessage(
            com.hellblazer.luciferase.lucien.von.proto.VonMessage.newBuilder().setType("Leave")
                .setSourceBubbleId(VonWireTestData.A.toString()).setTargetBubbleId(VonWireTestData.A.toString()))
                           .build().toByteArray());
        out.writeBytes(deeplyNestedGroups(depth));
        return out.toByteArray();
    }

    // ---- allocation measurement ----

    private static long allocatedBy(Callable<?> work) {
        var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        assertTrue(bean.isThreadAllocatedMemorySupported(), "this JVM cannot measure allocation; the bound is unproven");
        long id = Thread.currentThread().threadId();
        long before = bean.getThreadAllocatedBytes(id);
        try {
            work.call();
        } catch (Exception expected) {
            // the work may be rejected; only its allocation counts
        }
        return bean.getThreadAllocatedBytes(id) - before;
    }

    /** Warm up so class loading is not charged to the measured call, then measure. */
    private static long allocatedByDecode(byte[] body) {
        allocatedBy(() -> VonWire.decode(body));
        return allocatedBy(() -> VonWire.decode(body));
    }

    private static long allocatedByPlainParse(byte[] body) {
        allocatedBy(() -> VonEnvelope.parseFrom(body));
        return allocatedBy(() -> VonEnvelope.parseFrom(body));
    }

    private static VonWireException rejected(byte[] body) {
        return assertThrows(VonWireException.class, () -> VonWire.decode(body));
    }

    private void assertBounded(byte[] body, VonWireException.Kind kind) {
        assertEquals(kind, rejected(body).kind());
        long plain = allocatedByPlainParse(body);
        long guarded = allocatedByDecode(body);
        // The control: the unguarded parser really does build several MiB from this frame, so a low figure
        // for the guarded decode shows the scan stopped the frame and not that the measure reads low.
        assertTrue(plain > 4 * ONE_MIB, "control: a plain parse of this frame should allocate over 4 MiB; was " + plain);
        assertTrue(guarded < ONE_MIB, "decode must reject this frame before building objects; allocated " + guarded);
    }

    @Test
    void aFrameOfEmptyGhostEntriesIsStoppedBeforeTheParser() {
        assertBounded(emptyEntries(9), VonWireException.Kind.LIST_LIMIT);
    }

    @Test
    void aFrameOfEmptyNeighborEntriesIsStoppedBeforeTheParser() {
        assertBounded(emptyEntries(11), VonWireException.Kind.LIST_LIMIT);
    }

    @Test
    void aFrameOfRepeatedSingularStringsIsStoppedBeforeTheParser() {
        // Each entry is a known field with the right wire type, so only the one-occurrence rule stops it.
        var body = repeatedTypeStrings();
        assertEquals(VonWireException.Kind.MALFORMED, rejected(body).kind());
        long plain = allocatedByPlainParse(body);
        long guarded = allocatedByDecode(body);
        assertTrue(plain > 2 * ONE_MIB, "control: a plain parse of this frame should allocate over 2 MiB; was " + plain);
        assertTrue(guarded < ONE_MIB, "decode must reject this frame before decoding its strings; allocated " + guarded);
    }

    /**
     * Fields the schema does not know are skipped by the parser without being built, so they are not counted:
     * a newer peer that adds a field to every ghost is still accepted.
     */
    @Test
    void aFrameOfManyUnknownFieldsIsSkippedWithoutBuildingThem() throws VonWireException {
        var body = manyUnknownFieldsThenALeave();
        assertEquals("Leave", VonWire.decode(body).type());
        long plain = allocatedByPlainParse(body);
        long guarded = allocatedByDecode(body);
        assertTrue(plain > 4 * ONE_MIB, "control: a plain parse of this frame should allocate over 4 MiB; was " + plain);
        assertTrue(guarded < ONE_MIB, "unknown fields must be skipped, not built; allocated " + guarded);
    }

    // ---- the scan ----

    /** One envelope whose message holds one ghost list of {@code count} empty entries. */
    private static byte[] ghostEntries(int count) throws IOException {
        var items = new byte[count * 2];
        for (int i = 0; i < count; i++) {
            items[2 * i] = 0x0A;
        }
        return lengthDelimited(0x0A, lengthDelimited((9 << 3) | 2, items));
    }

    @Test
    void theScanLimitsEntriesPerFrameAtExactlyTheLimit() throws IOException {
        VonWire.scan(ghostEntries(VonWireConverter.MAX_GHOSTS));
        assertEquals(VonWireException.Kind.LIST_LIMIT,
                     assertThrows(VonWireException.class,
                                  () -> VonWire.scan(ghostEntries(VonWireConverter.MAX_GHOSTS + 1))).kind());
    }

    @Test
    void theSameListSentTwiceInOneMessageIsRefusedNotMerged() throws IOException {
        // Protobuf would merge the two occurrences of VonMessage.ghosts into one list of 1200 entries; splitting
        // 600 + 600 must not get past a limit of 1024.
        var items = new byte[600 * 2];
        for (int i = 0; i < 600; i++) {
            items[2 * i] = 0x0A;
        }
        var twice = new ByteArrayOutputStream();
        twice.writeBytes(lengthDelimited((9 << 3) | 2, items));
        twice.writeBytes(lengthDelimited((9 << 3) | 2, items));
        var body = lengthDelimited(0x0A, twice.toByteArray());
        assertEquals(VonWireException.Kind.MALFORMED, assertThrows(VonWireException.class, () -> VonWire.scan(body)).kind());
    }

    @Test
    void aSingularFieldMayNotOccurTwiceInOneMessage() throws IOException {
        // Two occurrences of VonMessage.type: legal protobuf (the last wins), but no encoder sends it.
        var twice = lengthDelimited(0x0A, new byte[] {0x0A, 1, 'a', 0x0A, 1, 'b'});
        assertEquals(VonWireException.Kind.MALFORMED, assertThrows(VonWireException.class, () -> VonWire.scan(twice)).kind());
        // Different fields of one message, and one entry of a list, are not repeats.
        VonWire.scan(ghostEntries(1));
        // A repeated message-typed singular field, here VonEnvelope.von_message, is also refused.
        var envelopeTwice = new ByteArrayOutputStream();
        envelopeTwice.writeBytes(lengthDelimited(0x0A, new byte[0]));
        envelopeTwice.writeBytes(lengthDelimited(0x0A, new byte[0]));
        assertEquals(VonWireException.Kind.MALFORMED,
                     assertThrows(VonWireException.class, () -> VonWire.scan(envelopeTwice.toByteArray())).kind());
    }

    @Test
    void aKnownFieldWithTheWrongWireTypeIsSkippedNotCounted() throws IOException {
        // VonGhostList.items is field 1, length-delimited. Sent as a varint (tag 0x08) it is an unknown field to
        // the parser, so 2000 of them are neither counted against the limit nor built.
        var items = new byte[2000 * 2];
        for (int i = 0; i < 2000; i++) {
            items[2 * i] = 0x08;
            items[2 * i + 1] = 1;
        }
        var body = lengthDelimited(0x0A, lengthDelimited((9 << 3) | 2, items));
        VonWire.scan(body);
        var decoded = VonWire.decode(withValidType(body));
        assertEquals(0, decoded.ghosts().size());
    }

    /** The same envelope with a valid type and ids in the message, so that the converter accepts it. */
    private static byte[] withValidType(byte[] envelopeWithGhosts) throws IOException {
        // Field 9 (ghosts) is already inside the message; add type and ids as extra top-level message content.
        var parsed = VonEnvelope.parseFrom(envelopeWithGhosts);
        return parsed.toBuilder().setVonMessage(parsed.getVonMessage().toBuilder()
                                                      .setType("GhostSync")
                                                      .setSourceBubbleId(VonWireTestData.A.toString())
                                                      .setTargetBubbleId(VonWireTestData.A.toString()))
                     .build().toByteArray();
    }

    @Test
    void aRepeatedFieldWithNoRegisteredLimitIsRefusedAsMalformedNotAnUncheckedException() throws IOException {
        // ListValue.values is a repeated message field that LIST_LIMITS does not know.
        // Met while decoding a peer's frame it is a VonWireException, not an unchecked exception that would end
        // the connection thread. The contract test is what fails the build when the schema gains such a field.
        var body = lengthDelimited(0x0A, new byte[0]);
        var ex = assertThrows(VonWireException.class,
                              () -> VonWire.scan(body, com.google.protobuf.ListValue.getDescriptor()));
        assertEquals(VonWireException.Kind.MALFORMED, ex.kind());
        assertTrue(ex.getMessage().contains("ListValue.values"), ex.getMessage());
    }

    // ---- nesting ----

    @Test
    void anUnknownGroupNestedWithinTheLimitIsDroppedAndTheMessageSurvives() throws IOException {
        int allowed = VonWire.MAX_NESTING - 2;
        var decoded = VonWire.decode(validPlusGroups(allowed));
        assertEquals("Leave", decoded.type());
    }

    @Test
    void anUnknownGroupNestedJustPastTheLimitIsRejected() throws IOException {
        // Well under protobuf's default limit of 100, so only MAX_NESTING stops it.
        var ex = rejected(validPlusGroups(VonWire.MAX_NESTING + 4));
        assertEquals(VonWireException.Kind.MALFORMED, ex.kind());
    }

    @Test
    void fiftyThousandNestedGroupsAreRejectedWithoutOverflowingTheStack() {
        assertEquals(VonWireException.Kind.MALFORMED, rejected(deeplyNestedGroups(50_000)).kind());
    }

    @Test
    void theDeepestLegitimateMessageFitsTheNestingLimit() throws IOException {
        // envelope > message > ghosts > item > position is 5 messages; a full round trip passes the decoder.
        var ghost = VonWireTestData.ghost(1);
        var msg = new TransportVonMessage("GhostSync", VonWireTestData.A.toString(), VonWireTestData.A.toString(),
                                          0, 0, 0, "", 1L, new ArrayList<>(java.util.List.of(ghost)), 1L, null, null);
        assertEquals(msg, VonWire.decode(VonWireConverter.toProto(msg).toByteArray()));
    }

    // ---- the unset body, observable by rule ----

    @Test
    void anEnvelopeWithNoMessageIsAnUnknownKind() {
        assertEquals(VonWireException.Kind.UNKNOWN_KIND, rejected(new byte[0]).kind());
    }

    // ---- reading a frame ----

    private static byte[] validFrame() throws IOException {
        var out = new ByteArrayOutputStream();
        VonWire.writeFrame(out, new TransportVonMessage("Leave", VonWireTestData.A.toString(),
                                                        VonWireTestData.A.toString(), 0, 0, 0, "", 5L));
        return out.toByteArray();
    }

    @Test
    void readFrameReportsAStreamThatEndsInsideAFrame() throws IOException {
        var full = validFrame();
        for (int cut = 1; cut < full.length; cut++) {
            var prefix = Arrays.copyOf(full, cut);
            var ex = assertThrows(VonWireException.class, () -> VonWire.readFrame(new ByteArrayInputStream(prefix)));
            assertEquals(VonWireException.Kind.TRUNCATED, ex.kind(), "cut at " + cut);
        }
        assertNull(VonWire.readFrame(new ByteArrayInputStream(new byte[0])), "no bytes at all is a clean end");
        assertNotNull(VonWire.readFrame(new ByteArrayInputStream(full)));
    }

    /** Hands out the bytes {@code chunk} at a time, as a network stream may. */
    private static final class ChunkedStream extends InputStream {
        private final byte[] bytes;
        private final int chunk;
        private int position;

        ChunkedStream(byte[] bytes, int chunk) {
            this.bytes = bytes;
            this.chunk = chunk;
        }

        @Override
        public int read() {
            return position < bytes.length ? bytes[position++] & 0xFF : -1;
        }

        @Override
        public int read(byte[] buffer, int off, int len) {
            if (len == 0) {
                return 0;
            }
            if (position >= bytes.length) {
                return -1;
            }
            int n = Math.min(Math.min(chunk, len), bytes.length - position);
            System.arraycopy(bytes, position, buffer, off, n);
            position += n;
            return n;
        }
    }

    @Test
    void aFrameArrivingInTinyPiecesIsReadWhole() throws IOException {
        var full = validFrame();
        for (int chunk : new int[] {1, 2, 3, 5}) {
            var decoded = VonWire.readFrame(new ChunkedStream(full, chunk));
            assertEquals("Leave", decoded.type(), "chunk size " + chunk);
            assertEquals(5L, decoded.timestamp());
        }
    }

    // ---- the per-frame deadline ----

    /** Each read of the stream moves the clock by {@code stepMs}, like a peer that is that slow. */
    private static final class SlowStream extends InputStream {
        private final InputStream inner;
        private final TestClock clock;
        private final long stepMs;

        SlowStream(byte[] bytes, TestClock clock, long stepMs) {
            this.inner = new ByteArrayInputStream(bytes);
            this.clock = clock;
            this.stepMs = stepMs;
        }

        @Override
        public int read() throws IOException {
            return inner.read();   // the first byte of a frame: the deadline starts after it
        }

        @Override
        public int read(byte[] buffer, int off, int len) throws IOException {
            clock.advance(stepMs);
            return inner.read(buffer, off, Math.min(1, len));   // one byte per read
        }
    }

    @Test
    void aPeerSendingOneByteEvery29SecondsIsCutOffAtTheFrameDeadline() throws IOException {
        var clock = new TestClock(0L);
        var ex = assertThrows(VonWireException.class,
                              () -> VonWire.readFrame(new SlowStream(validFrame(), clock, 29_000), clock, 10_000, null));
        assertEquals(VonWireException.Kind.TOO_SLOW, ex.kind());
        assertTrue(clock.currentTimeMillis() <= 3 * 29_000, "it must stop within a few reads, not after the whole frame");
    }

    @Test
    void theSameBytesAtTheSamePaceWithNoSlownessAreAccepted() throws IOException {
        var clock = new TestClock(0L);
        var decoded = VonWire.readFrame(new SlowStream(validFrame(), clock, 0), clock, 10_000, null);
        assertEquals("Leave", decoded.type());
    }

    @Test
    void theReadTimeoutNeverExceedsWhatIsLeftOfTheDeadline() throws IOException {
        var clock = new TestClock(0L);
        var timeouts = new ArrayList<Integer>();
        // 1 s per read against a 10 s deadline: the frame (a few dozen bytes, one per read) overruns it.
        assertThrows(VonWireException.class,
                     () -> VonWire.readFrame(new SlowStream(validFrame(), clock, 1_000), clock, 10_000, timeouts::add));
        assertTrue(timeouts.size() >= 3, "the timeout is set before each read; was set " + timeouts.size() + " times");
        assertEquals(10_000, timeouts.get(0), "nothing has elapsed at the first read");
        for (int i = 1; i < timeouts.size(); i++) {
            assertEquals(timeouts.get(i - 1) - 1_000, timeouts.get(i), "each read leaves one second less");
        }
    }

    // ---- the largest frame that passes the scan, in the case the hostile shapes do not reach ----

    /**
     * 1024 neighbors with valid bounds: the converter runs {@code TetreeKey.create(..).toTet().tmIndex()} for each,
     * then the {@code MessageConverter.fromTransport} dry run. The ceiling is generous (the figure is in the
     * VonWire Javadoc); it exists so a change that makes this path allocate far more is seen. No wall-clock
     * bound is asserted.
     */
    @Test
    void aFrameOfTheMostNeighborsWithValidBoundsDecodesWithinABoundedAllocation() throws Exception {
        var bounds = new com.hellblazer.luciferase.simulation.von.TransportBubbleBounds[] {
            com.hellblazer.luciferase.simulation.von.TransportBubbleBounds.from(VonWireTestData.bounds1()),
            com.hellblazer.luciferase.simulation.von.TransportBubbleBounds.from(VonWireTestData.bounds2())};
        var neighbors = new ArrayList<com.hellblazer.luciferase.simulation.von.TransportNeighborInfo>();
        for (int i = 0; i < VonWireConverter.MAX_NEIGHBORS; i++) {
            neighbors.add(new com.hellblazer.luciferase.simulation.von.TransportNeighborInfo(
                java.util.UUID.randomUUID().toString(), i, i + 0.5, i + 0.25, bounds[i % 2]));
        }
        var message = new TransportVonMessage("JoinResponse", VonWireTestData.A.toString(), VonWireTestData.B.toString(),
                                              1, 2, 3, null, 4L, null, 5L, neighbors, null, null, null);
        var body = VonWireConverter.toProto(message).toByteArray();
        assertTrue(body.length <= VonWire.MAX_FRAME_BYTES, "the frame is legal: " + body.length);

        assertEquals(VonWireConverter.MAX_NEIGHBORS, VonWire.decode(body).neighbors().size());
        long allocated = allocatedByDecode(body);
        assertTrue(allocated < 32 * ONE_MIB, "decode of 1024 neighbors allocated " + allocated);
    }

    /**
     * The converter does not forbid a message that carries both lists (no sender produces one, but the wire format
     * allows it). This is a frame of 1024 typical ghosts and 1024 neighbors with valid bounds; the test asserts it
     * is under the frame bound and pins the same generous ceiling on its decode allocation. Frames with fatter
     * ghosts are possible and are not measured.
     */
    @Test
    void aFrameCarryingBothListsDecodesWithinTheSameCeiling() throws Exception {
        var bounds = com.hellblazer.luciferase.simulation.von.TransportBubbleBounds.from(VonWireTestData.bounds1());
        var neighbors = new ArrayList<com.hellblazer.luciferase.simulation.von.TransportNeighborInfo>();
        for (int i = 0; i < VonWireConverter.MAX_NEIGHBORS; i++) {
            neighbors.add(new com.hellblazer.luciferase.simulation.von.TransportNeighborInfo(
                java.util.UUID.randomUUID().toString(), i, i + 0.5, i + 0.25, bounds));
        }
        var ghosts = new ArrayList<com.hellblazer.luciferase.simulation.von.TransportGhostData>();
        for (int i = 0; i < VonWireConverter.MAX_GHOSTS; i++) {
            ghosts.add(new com.hellblazer.luciferase.simulation.von.TransportGhostData(
                java.util.UUID.randomUUID().toString(), i, i, i, "java.lang.String", "value-" + i,
                java.util.UUID.randomUUID().toString(), 1L, 2L, 3L, 0f, 0f, 0f));
        }
        var message = new TransportVonMessage("GhostSync", VonWireTestData.A.toString(), VonWireTestData.B.toString(),
                                              1, 2, 3, null, 4L, ghosts, 5L, neighbors, null, null, null);
        var body = VonWireConverter.toProto(message).toByteArray();
        assertTrue(body.length <= VonWire.MAX_FRAME_BYTES, "the frame is under the frame bound: " + body.length);
        assertTrue(body.length > 150_000, "the frame is a large one, not an empty shell: " + body.length);

        var decoded = VonWire.decode(body);
        assertEquals(VonWireConverter.MAX_GHOSTS, decoded.ghosts().size());
        assertEquals(VonWireConverter.MAX_NEIGHBORS, decoded.neighbors().size());
        long allocated = allocatedByDecode(body);
        assertTrue(allocated < 32 * ONE_MIB,
                   "decode of both lists (" + body.length + " bytes) allocated " + allocated);
    }

    // ---- deadline arithmetic ----

    /** A stream that first moves the clock back an hour, as an NTP step would, then delivers one byte per read. */
    private static final class BackwardStepStream extends InputStream {
        private final InputStream inner;
        private final TestClock clock;
        private boolean stepped;

        BackwardStepStream(byte[] bytes, TestClock clock) {
            this.inner = new ByteArrayInputStream(bytes);
            this.clock = clock;
        }

        @Override
        public int read() throws IOException {
            return inner.read();
        }

        @Override
        public int read(byte[] buffer, int off, int len) throws IOException {
            if (!stepped) {
                stepped = true;
                clock.setTime(clock.currentTimeMillis() - 3_600_000L);
            }
            return inner.read(buffer, off, Math.min(1, len));
        }
    }

    /**
     * The counter jumps back an hour on the first read. If elapsed time could go negative, the remaining time
     * would be an hour over the deadline and so would the timeout; no timeout exceeds the deadline, and the first
     * one equals it.
     */
    @Test
    void aClockThatStepsBackwardNeverRaisesTheReadTimeoutAboveTheDeadline() throws IOException {
        var clock = new TestClock(10_000_000L);
        var timeouts = new ArrayList<Integer>();
        var decoded = VonWire.readFrame(new BackwardStepStream(validFrame(), clock), clock, 10_000, timeouts::add);
        assertEquals("Leave", decoded.type());
        assertTrue(timeouts.size() > 3, "the timeout is set before every read");
        assertEquals(10_000, timeouts.get(0), "before the step nothing has elapsed");
        for (int t : timeouts) {
            assertTrue(t <= 10_000, "read timeout " + t + " exceeds the 10 s deadline");
        }
    }

    /**
     * One byte per read. The first read after the header's first byte lets 9 s pass; the next steps the counter
     * back an hour; every later read lets 0.5 s pass.
     */
    private static final class StepBackAfterNineSeconds extends InputStream {
        private final InputStream inner;
        private final TestClock clock;
        private final long startNanos;
        int reads;

        StepBackAfterNineSeconds(byte[] bytes, TestClock clock) {
            this.inner = new ByteArrayInputStream(bytes);
            this.clock = clock;
            this.startNanos = clock.nanoTime();
        }

        @Override
        public int read() throws IOException {
            return inner.read();
        }

        @Override
        public int read(byte[] buffer, int off, int len) throws IOException {
            reads++;
            if (reads == 1) {
                clock.advanceNanos(9_000_000_000L);
            } else if (reads == 2) {
                clock.setNanos(startNanos - 3_600_000_000_000L);
            } else {
                clock.advanceNanos(500_000_000L);
            }
            return inner.read(buffer, off, Math.min(1, len));
        }
    }

    /**
     * 9 s of a 10 s deadline pass, then the counter steps back an hour. The peer must not get a fresh 10 s, and the
     * deadline must not stall until the counter climbs back past its old value: 1 s of forward movement after the
     * step ends the frame as TOO_SLOW, and no read timeout goes over what is left.
     */
    @Test
    void aCounterThatStepsBackAfterNineSecondsDoesNotRestartOrStallTheDeadline() throws IOException {
        var clock = new TestClock(10_000_000L);
        var timeouts = new ArrayList<Integer>();
        var stream = new StepBackAfterNineSeconds(validFrame(), clock);

        var ex = assertThrows(VonWireException.class, () -> VonWire.readFrame(stream, clock, 10_000, timeouts::add));

        assertEquals(VonWireException.Kind.TOO_SLOW, ex.kind());
        assertTrue(stream.reads <= 6, "ended within 1 s of forward movement after the step; reads " + stream.reads);
        assertEquals(10_000, timeouts.get(0));
        for (int t : timeouts.subList(1, timeouts.size())) {
            assertTrue(t <= 1_000, "after 9 s only 1 s is left; the timeout was " + t);
        }
    }

    /** A clock whose wall time can be stepped back (an NTP correction) while its monotonic counter runs on. */
    private static final class SteppableWallClock extends TestClock {
        private volatile long wallOffsetMs;

        SteppableWallClock(long initialTime) {
            super(initialTime);
        }

        void stepWallBack(long ms) {
            wallOffsetMs = ms;
        }

        @Override
        public long currentTimeMillis() {
            return super.currentTimeMillis() - wallOffsetMs;
        }
    }

    /** One byte per read; every read lets 9 s pass on the monotonic counter, and the first one steps the wall back. */
    private static final class TrickleWithBackwardWallStep extends InputStream {
        private final InputStream inner;
        private final SteppableWallClock clock;
        private boolean stepped;

        TrickleWithBackwardWallStep(byte[] bytes, SteppableWallClock clock) {
            this.inner = new ByteArrayInputStream(bytes);
            this.clock = clock;
        }

        @Override
        public int read() throws IOException {
            return inner.read();
        }

        @Override
        public int read(byte[] buffer, int off, int len) throws IOException {
            if (!stepped) {
                stepped = true;
                clock.stepWallBack(3_600_000L);
            }
            clock.advanceNanos(9_000_000_000L);
            return inner.read(buffer, off, Math.min(1, len));
        }
    }

    @Test
    void aWallClockStepBackwardDoesNotLetATricklingPeerHoldTheFrameOpen() {
        var clock = new SteppableWallClock(10_000_000L);
        var ex = assertThrows(VonWireException.class,
                              () -> VonWire.readFrame(new TrickleWithBackwardWallStep(validFrame(), clock), clock, 10_000, null));
        assertEquals(VonWireException.Kind.TOO_SLOW, ex.kind(),
                     "the deadline is measured on the monotonic counter: 18 s passed on it, whatever the wall clock says");
    }

    @Test
    void aDeadlineSoLargeThatItWouldOverflowIsAcceptedAsNeverExpiring() throws IOException {
        var clock = new TestClock(5_000L);
        var timeouts = new ArrayList<Integer>();
        var decoded = VonWire.readFrame(new SlowStream(validFrame(), clock, 0), clock, Long.MAX_VALUE, timeouts::add);
        assertEquals("Leave", decoded.type(), "a Long.MAX_VALUE deadline must never expire");
        assertEquals(Integer.MAX_VALUE, timeouts.get(0));
    }

    @Test
    void aSocketTimeoutInsideAFrameWithADeadlineIsTooSlow() {
        var stalls = new InputStream() {
            private boolean first = true;

            @Override
            public int read() {
                if (first) {
                    first = false;
                    return 0;
                }
                throw new IllegalStateException("only the first byte is read singly");
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                throw new java.net.SocketTimeoutException("Read timed out");
            }
        };
        var ex = assertThrows(VonWireException.class, () -> VonWire.readFrame(stalls, new TestClock(0L), 10_000, null));
        assertEquals(VonWireException.Kind.TOO_SLOW, ex.kind());
        // Without a deadline the caller's own timeout is passed through unchanged.
        var plain = new InputStream() {
            private boolean first = true;

            @Override
            public int read() {
                first = false;
                return 0;
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                throw new java.net.SocketTimeoutException("Read timed out");
            }
        };
        assertThrows(java.net.SocketTimeoutException.class, () -> VonWire.readFrame(plain));
    }
}
