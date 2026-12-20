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

import ch.qos.logback.classic.Level;
import com.google.protobuf.UnknownFieldSet;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.von.proto.VonEnvelope;
import com.hellblazer.luciferase.lucien.von.proto.VonMessage;
import com.hellblazer.luciferase.lucien.von.proto.VonMigrationMessage;
import com.hellblazer.luciferase.simulation.von.TransportVonMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.net.Socket;
import java.net.SocketException;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Hostile input on the real {@link SocketServer} socket (RDR-004 Direction B, Luciferase-irh). For each
 * kind of bad input the server must close that connection, hand nothing to the message handler, log the
 * rejection once with the rule that fired, deserialize no Java object, and still serve a valid client
 * afterwards.
 * <p>
 * "Deserialize no Java object" is checked with {@link Probe}, a serializable class whose {@code readObject}
 * flips a flag: if any Java deserialization ran on the bytes, the flag would be set.
 * <p>
 * The server logs the rejection before it closes the connection, so a client that has seen the close can
 * rely on the WARN already being captured. The tests still wait for it with a deadline ({@link LogCapture})
 * so the check does not depend on that ordering alone.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class VonWireHostileInputTest {

    private static final AtomicBoolean PROBE_DESERIALIZED = new AtomicBoolean(false);
    private static final String REJECTED = "Rejected malformed frame";
    private static final String A = VonWireTestData.A.toString();
    private static final String B = VonWireTestData.B.toString();

    /** Stands in for a gadget: deserializing it has a side effect. */
    static final class Probe implements Serializable {
        private static final long serialVersionUID = 1L;

        @java.io.Serial
        private void readObject(java.io.ObjectInputStream in) throws IOException, ClassNotFoundException {
            in.defaultReadObject();
            PROBE_DESERIALIZED.set(true);
        }
    }

    /** The shape of the old Java-serialized wire record, with a probe inside. */
    record LegacyTransportVonMessage(String type, String sourceBubbleId, String targetBubbleId, double posX,
                                     double posY, double posZ, String entityId, long timestamp, Probe probe)
        implements Serializable {
        private static final long serialVersionUID = 6L;
    }

    private final BlockingQueue<TransportVonMessage> received = new LinkedBlockingQueue<>();
    private LogCapture logs;
    private SocketServer server;

    @BeforeEach
    void start() throws IOException {
        PROBE_DESERIALIZED.set(false);
        logs = new LogCapture(SocketServer.class);
        server = new SocketServer(ProcessAddress.localhost("server", 0), received::add);
        server.start();
    }

    @AfterEach
    void stop() throws IOException {
        server.shutdown();
        logs.close();
    }

    private static byte[] javaSerialized(Object o) throws IOException {
        var out = new ByteArrayOutputStream();
        try (var oos = new ObjectOutputStream(out)) {
            oos.writeObject(o);
        }
        return out.toByteArray();
    }

    private static byte[] header(int length) {
        return new byte[] {(byte) (length >>> 24), (byte) (length >>> 16), (byte) (length >>> 8), (byte) length};
    }

    private static byte[] framed(byte[] body) {
        var out = new ByteArrayOutputStream();
        out.writeBytes(header(body.length));
        out.writeBytes(body);
        return out.toByteArray();
    }

    private static TransportVonMessage leave(long timestamp) {
        return new TransportVonMessage("Leave", A, A, 0, 0, 0, "", timestamp);
    }

    private static byte[] validFrame(long timestamp) throws IOException {
        var out = new ByteArrayOutputStream();
        VonWire.writeFrame(out, leave(timestamp));
        return out.toByteArray();
    }

    private static VonMessage.Builder wire(String type) {
        return VonMessage.newBuilder().setType(type).setSourceBubbleId(A).setTargetBubbleId(B).setTimestamp(1L);
    }

    private static byte[] framedMessage(VonMessage.Builder m) {
        return framed(VonEnvelope.newBuilder().setVonMessage(m).build().toByteArray());
    }

    private Socket raw() throws IOException {
        var s = new Socket("127.0.0.1", server.getPort());
        s.setSoTimeout(10_000);   // hang guard: a server that fails to close makes the read time out and the test fail
        return s;
    }

    /** Send the bytes, optionally half-close, and wait for the server to close its side. */
    private void sendAndAwaitClose(byte[] bytes, boolean halfClose) throws IOException {
        try (var s = raw()) {
            s.getOutputStream().write(bytes);
            s.getOutputStream().flush();
            if (halfClose) {
                s.shutdownOutput();
            }
            try {
                while (s.getInputStream().read() != -1) {
                    // the server never writes; this loop ends at its close
                }
            } catch (SocketException reset) {
                // closing a socket that still holds unread input resets it; that is a close
            }
        }
    }

    /**
     * The connection is gone, nothing was delivered or deserialized, the rule that fired was logged once at
     * WARN, and a fresh client still gets through.
     */
    private void assertRejectedAndStillServing(VonWireException.Kind kind) throws Exception {
        var rejections = logs.await(REJECTED, 1, 10_000);
        assertEquals(1, rejections.size(), "the rejection is logged once");
        assertEquals(Level.WARN, rejections.get(0).getLevel());
        assertTrue(rejections.get(0).getFormattedMessage().contains("(" + kind + ")"),
                   "expected rule " + kind + " in: " + rejections.get(0).getFormattedMessage());
        assertTrue(received.isEmpty(), "nothing from a bad frame may reach the handler: " + received);
        assertFalse(PROBE_DESERIALIZED.get(), "no Java object may be deserialized");

        var client = new SocketClient(ProcessAddress.localhost("server", server.getPort()), m -> {});
        client.connect();
        try {
            var valid = leave(4242L);
            client.send(valid);
            var got = received.poll(10, TimeUnit.SECONDS);
            assertNotNull(got, "the server must still serve a valid client");
            assertEquals(valid, got);
        } finally {
            client.close();
        }
        assertEquals(1, logs.containing(REJECTED).size(), "the good client added no rejection");
        assertTrue(server.isRunning());
    }

    // ---- bytes that are not a frame ----

    @Test
    void aJavaSerializedPriorityQueueIsRejected() throws Exception {
        sendAndAwaitClose(javaSerialized(new PriorityQueue<>(List.of("a", "b", "c"))), false);
        assertRejectedAndStillServing(VonWireException.Kind.BAD_LENGTH);
    }

    @Test
    void aJavaSerializedProbeIsNeverDeserialized() throws Exception {
        sendAndAwaitClose(javaSerialized(new Probe()), false);
        assertRejectedAndStillServing(VonWireException.Kind.BAD_LENGTH);
    }

    @Test
    void aJavaSerializedOldTransportRecordIsRejected() throws Exception {
        var legacy = new LegacyTransportVonMessage("Leave", A, A, 1, 2, 3, "e", 99L, new Probe());
        sendAndAwaitClose(javaSerialized(legacy), false);
        assertRejectedAndStillServing(VonWireException.Kind.BAD_LENGTH);
    }

    @Test
    void randomBytesAreRejected() throws Exception {
        var bytes = new byte[2048];
        new Random(20261220L).nextBytes(bytes);
        bytes[0] |= (byte) 0x80;   // a negative length: the outcome does not depend on the seed
        sendAndAwaitClose(bytes, false);
        assertRejectedAndStillServing(VonWireException.Kind.BAD_LENGTH);
    }

    @Test
    void randomBytesBehindAValidLengthAreRejected() throws Exception {
        var body = new byte[512];
        new Random(77L).nextBytes(body);
        body[0] = (byte) 0xFF;   // a tag that continues into random bytes
        sendAndAwaitClose(framed(body), false);
        assertRejectedAndStillServing(VonWireException.Kind.MALFORMED);
    }

    @Test
    void aFrameDeclaringMoreThanTheBoundIsRejectedWithoutReadingItsBody() throws Exception {
        sendAndAwaitClose(header(VonWire.MAX_FRAME_BYTES + 1), false);
        assertRejectedAndStillServing(VonWireException.Kind.BAD_LENGTH);
    }

    @Test
    void aFrameDeclaringTwoGigabytesIsRejectedBeforeAnyAllocation() throws Exception {
        sendAndAwaitClose(header(Integer.MAX_VALUE), false);
        assertRejectedAndStillServing(VonWireException.Kind.BAD_LENGTH);
    }

    @Test
    void aFrameWithZeroLengthIsRejected() throws Exception {
        sendAndAwaitClose(header(0), false);
        assertRejectedAndStillServing(VonWireException.Kind.BAD_LENGTH);
    }

    // ---- truncation: prefixes of a real, valid frame ----

    @Test
    void everyProperPrefixOfAValidFrameIsRejectedAsTruncated() throws Exception {
        var full = validFrame(1L);
        assertTrue(full.length > 8, "the sample frame must have a body to cut");
        int[] cuts = {1, 2, 3, 4, 5, 4 + (full.length - 4) / 2, full.length - 1};
        int expected = 0;
        for (int cut : cuts) {
            var prefix = java.util.Arrays.copyOf(full, cut);
            sendAndAwaitClose(prefix, true);
            expected++;
            var rejections = logs.await(REJECTED, expected, 10_000);
            assertEquals(expected, rejections.size(), "cut at " + cut + " is rejected once");
            assertTrue(rejections.get(expected - 1).getFormattedMessage().contains("(TRUNCATED)"),
                       "cut at " + cut + ": " + rejections.get(expected - 1).getFormattedMessage());
        }
        assertTrue(received.isEmpty(), "no truncated frame may reach the handler");
    }

    // ---- frames that parse but are not accepted ----

    @Test
    void aValidFrameWithAnUnknownMessageKindIsRejected() throws Exception {
        var unknownKind = VonEnvelope.newBuilder().setUnknownFields(
            UnknownFieldSet.newBuilder().addField(42, UnknownFieldSet.Field.newBuilder().addVarint(7).build()).build())
                                     .build();
        sendAndAwaitClose(framed(unknownKind.toByteArray()), false);
        assertRejectedAndStillServing(VonWireException.Kind.UNKNOWN_KIND);
    }

    @Test
    void aValidFrameWithAFieldThatFailsValidationIsRejected() throws Exception {
        sendAndAwaitClose(framedMessage(wire("Leave").setSourceBubbleId("not-a-uuid")), false);
        assertRejectedAndStillServing(VonWireException.Kind.INVALID_FIELD);
    }

    @Test
    void anUnknownMessageTypeIsRejectedOnTheWireNotInTheHandler() throws Exception {
        sendAndAwaitClose(framedMessage(wire("Bogus")), false);
        assertRejectedAndStillServing(VonWireException.Kind.INVALID_FIELD);
    }

    @Test
    void anUnknownMigrationSubtypeIsRejected() throws Exception {
        var migration = VonMigrationMessage.newBuilder().setSubtype("Bogus").setTransactionId(A);
        sendAndAwaitClose(framedMessage(wire("Migration").setMigration(migration)), false);
        assertRejectedAndStillServing(VonWireException.Kind.INVALID_FIELD);
    }

    @Test
    void aMigrationMessageWithoutItsPayloadIsRejected() throws Exception {
        sendAndAwaitClose(framedMessage(wire("Migration")), false);
        assertRejectedAndStillServing(VonWireException.Kind.INVALID_FIELD);
    }

    @Test
    void aQueryWithoutAUuidQueryIdIsRejected() throws Exception {
        sendAndAwaitClose(framedMessage(wire("Query").setQueryId("not-a-uuid").setEntityId("position")), false);
        assertRejectedAndStillServing(VonWireException.Kind.INVALID_FIELD);
    }

    @Test
    void aQueryWithNoQueryIdIsRejected() throws Exception {
        sendAndAwaitClose(framedMessage(wire("QueryResponse").setEntityId("{}")), false);
        assertRejectedAndStillServing(VonWireException.Kind.INVALID_FIELD);
    }

    @Test
    void aMigrationSnapshotPositionWithOnlyOneCoordinateIsRejected() throws Exception {
        var migration = VonMigrationMessage.newBuilder().setSubtype("PrepareRequest").setTransactionId(A)
                                           .setSnapPosX(1.0);
        sendAndAwaitClose(framedMessage(wire("Migration").setMigration(migration)), false);
        assertRejectedAndStillServing(VonWireException.Kind.INVALID_FIELD);
    }

    @Test
    void aTreeLevelThatWrapsThroughAByteCastIsRejected() throws Exception {
        // 261 = 256 + 5: cast to a byte it is a valid level 5.
        var bounds = com.hellblazer.luciferase.lucien.von.proto.VonBubbleBounds.newBuilder().setLevel(261);
        sendAndAwaitClose(framedMessage(wire("Move").setBounds(bounds)), false);
        assertRejectedAndStillServing(VonWireException.Kind.INVALID_FIELD);
    }

    // ---- memory: the three frames that built the most objects per byte ----

    @Test
    void aFrameOfEmptyGhostEntriesIsRejectedOnTheSocket() throws Exception {
        sendAndAwaitClose(framed(VonWireDecoderTest.emptyEntries(9)), false);
        assertRejectedAndStillServing(VonWireException.Kind.LIST_LIMIT);
    }

    @Test
    void aFrameOfEmptyNeighborEntriesIsRejectedOnTheSocket() throws Exception {
        sendAndAwaitClose(framed(VonWireDecoderTest.emptyEntries(11)), false);
        assertRejectedAndStillServing(VonWireException.Kind.LIST_LIMIT);
    }

    @Test
    void aFrameOfRepeatedSingularStringsIsRejectedOnTheSocket() throws Exception {
        sendAndAwaitClose(framed(VonWireDecoderTest.repeatedTypeStrings()), false);
        assertRejectedAndStillServing(VonWireException.Kind.MALFORMED);
    }

    /** Fields the schema does not know are skipped, not refused: a newer peer is still served. */
    @Test
    void aFrameCarryingManyFieldsTheSchemaDoesNotKnowIsStillDelivered() throws Exception {
        try (var s = raw()) {
            s.getOutputStream().write(framed(VonWireDecoderTest.manyUnknownFieldsThenALeave()));
            s.getOutputStream().flush();
            var got = received.poll(10, TimeUnit.SECONDS);
            assertNotNull(got);
            assertEquals("Leave", got.type());
        }
        assertTrue(logs.containing(REJECTED).isEmpty());
    }

    @Test
    void aFrameNestedFarBeyondTheSchemaIsRejectedOnTheSocket() throws Exception {
        sendAndAwaitClose(framed(VonWireDecoderTest.deeplyNestedGroups(50_000)), false);
        assertRejectedAndStillServing(VonWireException.Kind.MALFORMED);
    }

    // ---- the connection and its neighbours ----

    /** A good frame is delivered; garbage after it ends the connection, and only the garbage is rejected. */
    @Test
    void garbageAfterAValidFrameKeepsTheValidFrame() throws Exception {
        var out = new ByteArrayOutputStream();
        out.writeBytes(validFrame(1L));
        out.writeBytes(javaSerialized(new Probe()));

        sendAndAwaitClose(out.toByteArray(), false);

        assertEquals(leave(1L), received.poll(10, TimeUnit.SECONDS), "the frame before the garbage is delivered");
        assertTrue(received.isEmpty());
        assertFalse(PROBE_DESERIALIZED.get());
        assertEquals(1, logs.await(REJECTED, 1, 10_000).size());
    }

    /** A hostile connection does not disturb another connection that is already open. */
    @Test
    void aBadConnectionDoesNotDisturbAnOpenGoodOne() throws Exception {
        var good = new SocketClient(ProcessAddress.localhost("server", server.getPort()), m -> {});
        good.connect();
        try {
            good.send(leave(1L));
            assertEquals(leave(1L), received.poll(10, TimeUnit.SECONDS));

            sendAndAwaitClose(javaSerialized(new Probe()), false);
            assertEquals(1, logs.await(REJECTED, 1, 10_000).size());

            good.send(leave(2L));
            assertEquals(leave(2L), received.poll(10, TimeUnit.SECONDS));
        } finally {
            good.close();
        }
        assertFalse(PROBE_DESERIALIZED.get());
    }

    // ---- a handler that fails ----

    @Test
    void aHandlerThatThrowsEndsOnlyThatConnectionAndLogsABoundedWarning() throws Exception {
        server.shutdown();
        var failNext = new AtomicBoolean(true);
        var delivered = new LinkedBlockingQueue<TransportVonMessage>();
        server = new SocketServer(ProcessAddress.localhost("server", 0), m -> {
            if (failNext.getAndSet(false)) {
                throw new IllegalStateException("bad\nforged log line " + "x".repeat(50_000));
            }
            delivered.add(m);
        });
        server.start();
        var serverLogger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(SocketServer.class);
        var savedLevel = serverLogger.getLevel();
        serverLogger.setLevel(Level.DEBUG);
        try {
            try (var s = raw()) {
                s.getOutputStream().write(validFrame(1L));
                s.getOutputStream().flush();
                s.getInputStream().read();   // -1: the server closed this connection after the handler threw
            } catch (SocketException reset) {
                // a reset is a close too
            }
            var warnings = logs.await("Message handler failed", 1, 10_000);
            assertEquals(1, warnings.size());
            var text = warnings.get(0).getFormattedMessage();
            assertTrue(text.length() < 400, "the logged text must be bounded; was " + text.length());
            assertFalse(text.contains("\n"), "a control character in a handler message must not reach the log");
            assertTrue(text.contains("IllegalStateException"));
            var detail = logs.await("Message handler failure detail", 1, 10_000);
            assertEquals(1, detail.size(), "the stack trace, with its messages bounded, goes to DEBUG");
            var proxy = detail.get(0).getThrowableProxy();
            assertTrue(proxy != null && proxy.getMessage().startsWith("java.lang.IllegalStateException: bad?forged log line"),
                       "the DEBUG line carries the exception, for a real handler bug");
            assertTrue(proxy.getMessage().length() < 200, "the stack trace prints a bounded message, not the "
                                                           + "peer-influenced one; was " + proxy.getMessage().length());
            assertFalse(proxy.getMessage().contains("\n"));
            assertTrue(proxy.getStackTraceElementProxyArray().length > 0, "the stack trace is kept");
        } finally {
            serverLogger.setLevel(savedLevel);
        }

        var client = new SocketClient(ProcessAddress.localhost("server", server.getPort()), m -> {});
        client.connect();
        try {
            client.send(leave(2L));
            assertEquals(leave(2L), delivered.poll(10, TimeUnit.SECONDS), "the server serves the next client");
        } finally {
            client.close();
        }
    }

    // ---- the frame deadline ----

    /** A clock that moves {@code step} ms every time it is read, so the deadline needs no real waiting. */
    private static Clock steppingClock(long step) {
        var now = new AtomicLong();
        return new Clock() {
            @Override
            public long currentTimeMillis() {
                return now.getAndAdd(step);
            }

            @Override
            public long nanoTime() {
                return now.getAndAdd(step) * 1_000_000L;   // the frame deadline is measured on nanoTime
            }
        };
    }

    @Test
    void aClockWithoutNanoTimeIsRefusedWhenTheServerIsBuilt() {
        // Clock.fixed() throws from nanoTime(); the frame deadline is measured on it, so every frame would fail.
        var ex = assertThrows(IllegalArgumentException.class,
                              () -> new SocketServer(ProcessAddress.localhost("server", 0), received::add, 64,
                                                     Clock.fixed(1L), 10_000));
        assertTrue(ex.getMessage().contains("nanoTime"), ex.getMessage());
    }

    @Test
    void aFrameThatDoesNotFinishInTimeIsDroppedWithTooSlow() throws Exception {
        server.shutdown();
        server = new SocketServer(ProcessAddress.localhost("server", 0), received::add, 64, steppingClock(6_000), 5_000);
        server.start();

        // Only the first byte of a frame. The constructor's nanoTime probe takes the clock's reading of 0 ms, the
        // frame starts at 6000 ms (deadline 5000) and the next read is 12000 ms, so 6 s have elapsed against 5 s
        // and the server gives up there without waiting on the socket.
        sendAndAwaitClose(new byte[] {0}, false);

        var rejections = logs.await(REJECTED, 1, 10_000);
        assertEquals(1, rejections.size());
        assertTrue(rejections.get(0).getFormattedMessage().contains("(TOO_SLOW)"), rejections.get(0).getFormattedMessage());
        assertTrue(received.isEmpty());
    }

    @Test
    void theSameFrameIsDeliveredWhenTheClockDoesNotMove() throws Exception {
        server.shutdown();
        server = new SocketServer(ProcessAddress.localhost("server", 0), received::add, 64, steppingClock(0), 10_000);
        server.start();

        try (var s = raw()) {
            s.getOutputStream().write(validFrame(7L));
            s.getOutputStream().flush();
            assertEquals(leave(7L), received.poll(10, TimeUnit.SECONDS));
        }
        assertTrue(logs.containing(REJECTED).isEmpty());
    }

    /**
     * The deadline narrows the socket's own read timeout. The clock here never moves, so only the narrowed
     * SO_TIMEOUT (1 s) can end the wait: without it the 30 s idle timeout would hold the connection until the
     * test's own wait gave up.
     */
    @Test
    void theSocketReadTimeoutShrinksToTheFrameDeadline() throws Exception {
        server.shutdown();
        server = new SocketServer(ProcessAddress.localhost("server", 0), received::add, 64, steppingClock(0), 1_000);
        server.start();

        try (var s = raw()) {
            s.getOutputStream().write(new byte[] {0});   // the first byte of a frame, then nothing
            s.getOutputStream().flush();
            var rejections = logs.await(REJECTED, 1, 15_000);
            assertEquals(1, rejections.size(), "the stalled frame must be dropped well before the 30 s idle timeout");
            assertTrue(rejections.get(0).getFormattedMessage().contains("(TOO_SLOW)"), rejections.get(0).getFormattedMessage());
        }
    }
}
