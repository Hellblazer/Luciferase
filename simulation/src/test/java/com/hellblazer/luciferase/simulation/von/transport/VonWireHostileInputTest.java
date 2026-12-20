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
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.google.protobuf.UnknownFieldSet;
import com.hellblazer.luciferase.lucien.von.proto.VonEnvelope;
import com.hellblazer.luciferase.lucien.von.proto.VonMessage;
import com.hellblazer.luciferase.simulation.von.TransportVonMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.net.Socket;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Hostile input on the real {@link SocketServer} socket (RDR-004 Direction B, Luciferase-irh). For each
 * kind of bad input the server must close that connection, hand nothing to the message handler, log the
 * rejection once, deserialize no Java object, and still serve a valid client afterwards.
 * <p>
 * "Deserialize no Java object" is checked with {@link Probe}, a serializable class whose {@code readObject}
 * flips a flag: if any Java deserialization ran on the bytes, the flag would be set.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class VonWireHostileInputTest {

    private static final AtomicBoolean PROBE_DESERIALIZED = new AtomicBoolean(false);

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
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();
    private Logger serverLogger;
    private SocketServer server;

    @BeforeEach
    void start() throws IOException {
        PROBE_DESERIALIZED.set(false);
        serverLogger = (Logger) LoggerFactory.getLogger(SocketServer.class);
        logs.start();
        serverLogger.addAppender(logs);
        server = new SocketServer(ProcessAddress.localhost("server", 0), received::add);
        server.start();
    }

    @AfterEach
    void stop() throws IOException {
        server.shutdown();
        serverLogger.detachAppender(logs);
        logs.stop();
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

    private List<ILoggingEvent> rejections() {
        synchronized (logs.list) {
            return new ArrayList<>(logs.list.stream().filter(e -> e.getFormattedMessage().contains("Rejected malformed frame")).toList());
        }
    }

    /** The connection is gone, nothing was delivered or deserialized, and a fresh client still gets through. */
    private void assertRejectedAndStillServing() throws Exception {
        assertTrue(received.isEmpty(), "nothing from a bad frame may reach the handler: " + received);
        assertFalse(PROBE_DESERIALIZED.get(), "no Java object may be deserialized");
        assertEquals(1, rejections().size(), "the rejection is logged once");
        assertEquals(Level.WARN, rejections().get(0).getLevel());

        var client = new SocketClient(ProcessAddress.localhost("server", server.getPort()), m -> {});
        client.connect();
        try {
            var valid = new TransportVonMessage("Leave", VonWireTestData.A.toString(), VonWireTestData.A.toString(),
                                                0, 0, 0, "", 4242L);
            client.send(valid);
            var got = received.poll(10, TimeUnit.SECONDS);
            assertNotNull(got, "the server must still serve a valid client");
            assertEquals(valid, got);
        } finally {
            client.close();
        }
        assertTrue(server.isRunning());
    }

    @Test
    void aJavaSerializedPriorityQueueIsRejected() throws Exception {
        sendAndAwaitClose(javaSerialized(new PriorityQueue<>(List.of("a", "b", "c"))), false);
        assertRejectedAndStillServing();
    }

    @Test
    void aJavaSerializedProbeIsNeverDeserialized() throws Exception {
        sendAndAwaitClose(javaSerialized(new Probe()), false);
        assertRejectedAndStillServing();
    }

    @Test
    void aJavaSerializedOldTransportRecordIsRejected() throws Exception {
        var legacy = new LegacyTransportVonMessage("Leave", VonWireTestData.A.toString(), VonWireTestData.A.toString(),
                                                   1, 2, 3, "e", 99L, new Probe());
        sendAndAwaitClose(javaSerialized(legacy), false);
        assertRejectedAndStillServing();
    }

    @Test
    void randomBytesAreRejected() throws Exception {
        var bytes = new byte[2048];
        new Random(20261220L).nextBytes(bytes);
        bytes[0] |= (byte) 0x80;   // a negative length: the outcome does not depend on the seed
        sendAndAwaitClose(bytes, false);
        assertRejectedAndStillServing();
    }

    @Test
    void randomBytesBehindAValidLengthAreRejected() throws Exception {
        var body = new byte[512];
        new Random(77L).nextBytes(body);
        body[0] = (byte) 0xFF;   // a tag that continues into random bytes: it fails to parse or names no known kind
        sendAndAwaitClose(framed(body), false);
        assertRejectedAndStillServing();
    }

    @Test
    void aFrameDeclaringMoreThanTheBoundIsRejectedWithoutReadingItsBody() throws Exception {
        sendAndAwaitClose(header(VonWire.MAX_FRAME_BYTES + 1), false);
        assertRejectedAndStillServing();
    }

    @Test
    void aFrameDeclaringTwoGigabytesIsRejectedBeforeAnyAllocation() throws Exception {
        sendAndAwaitClose(header(Integer.MAX_VALUE), false);
        assertRejectedAndStillServing();
    }

    @Test
    void aFrameWithZeroLengthIsRejected() throws Exception {
        sendAndAwaitClose(header(0), false);
        assertRejectedAndStillServing();
    }

    @Test
    void aTruncatedFrameIsRejected() throws Exception {
        var truncated = new byte[4 + 10];
        System.arraycopy(header(100), 0, truncated, 0, 4);
        sendAndAwaitClose(truncated, true);
        assertRejectedAndStillServing();
    }

    @Test
    void aTruncatedLengthPrefixIsRejected() throws Exception {
        sendAndAwaitClose(new byte[] {0, 0}, true);
        assertRejectedAndStillServing();
    }

    @Test
    void aValidFrameWithAnUnknownMessageKindIsRejected() throws Exception {
        var unknownKind = VonEnvelope.newBuilder().setUnknownFields(
            UnknownFieldSet.newBuilder().addField(42, UnknownFieldSet.Field.newBuilder().addVarint(7).build()).build())
                                     .build();
        sendAndAwaitClose(framed(unknownKind.toByteArray()), false);
        assertRejectedAndStillServing();
    }

    @Test
    void aValidFrameWithAFieldThatFailsValidationIsRejected() throws Exception {
        var badId = VonEnvelope.newBuilder().setVonMessage(
            VonMessage.newBuilder().setType("Leave").setSourceBubbleId("not-a-uuid")
                      .setTargetBubbleId(VonWireTestData.A.toString())).build();
        sendAndAwaitClose(framed(badId.toByteArray()), false);
        assertRejectedAndStillServing();
    }

    /** A good frame is delivered; garbage after it ends the connection, and only the garbage is rejected. */
    @Test
    void garbageAfterAValidFrameKeepsTheValidFrame() throws Exception {
        var valid = new TransportVonMessage("Leave", VonWireTestData.A.toString(), VonWireTestData.A.toString(),
                                            0, 0, 0, "", 1L);
        var out = new ByteArrayOutputStream();
        VonWire.writeFrame(out, valid);
        out.writeBytes(javaSerialized(new Probe()));

        sendAndAwaitClose(out.toByteArray(), false);

        assertEquals(valid, received.poll(10, TimeUnit.SECONDS), "the frame before the garbage is delivered");
        assertTrue(received.isEmpty());
        assertFalse(PROBE_DESERIALIZED.get());
        assertEquals(1, rejections().size());
    }

    /** A hostile connection does not disturb another connection that is already open. */
    @Test
    void aBadConnectionDoesNotDisturbAnOpenGoodOne() throws Exception {
        var good = new SocketClient(ProcessAddress.localhost("server", server.getPort()), m -> {});
        good.connect();
        try {
            var first = new TransportVonMessage("Leave", VonWireTestData.A.toString(), VonWireTestData.A.toString(),
                                                0, 0, 0, "", 1L);
            good.send(first);
            assertEquals(first, received.poll(10, TimeUnit.SECONDS));

            sendAndAwaitClose(javaSerialized(new Probe()), false);

            var second = new TransportVonMessage("Leave", VonWireTestData.A.toString(), VonWireTestData.A.toString(),
                                                 0, 0, 0, "", 2L);
            good.send(second);
            assertEquals(second, received.poll(10, TimeUnit.SECONDS));
        } finally {
            good.close();
        }
        assertFalse(PROBE_DESERIALIZED.get());
        assertEquals(1, rejections().size());
    }
}
