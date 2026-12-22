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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.Socket;

import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-004 bind hardening and read-timeout tests for the VoN socket transport.
 * <p>
 * The deserialization-filter tests that used to live here ({@code VonTransportFilter}, Direction A) were
 * replaced when the wire became protobuf (Direction B, Luciferase-irh): see {@link VonWireRoundTripTest},
 * {@link VonWireConverterContractTest}, {@link VonWireConverterValidationTest}, {@link VonWireHostileInputTest}
 * and {@link VonWireSourceGuardTest}. What stays here is the loopback bind guard, which is the
 * Luciferase-ah3 tripwire for the Inc 7+ work, and the accepted-socket read timeout.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class VonDeserializationHardeningTest {

    /**
     * {@link SocketServer#start()} must reject a non-loopback bind address (RDR-004 bind hardening).
     * {@code 8.8.8.8} is an IPv4 literal — {@code getByName} resolves it without a DNS lookup — so the
     * guard fires deterministically before {@code new ServerSocket(...)} is reached.
     * <p>
     * <b>Inc 7+ enforcement artifact (Luciferase-ah3).</b> This test is the CI tripwire that keeps the
     * loopback restriction from being silently deleted: removing the guard in {@code SocketServer.start()}
     * (or in {@code SocketConnectionManager.isLoopback()}) fails here. The wire format is already protobuf
     * (RDR-004 Direction B, wire half), which does not lift the restriction: do not relax or delete this test
     * until the VoN socket has peer authentication and transport security (RDR-005 model), which is what
     * {@code Luciferase-ah3} still gates.
     */
    @Test
    void socketServerRejectsNonLoopbackBind() {
        var server = new SocketServer(new ProcessAddress("p1", "8.8.8.8", 0), msg -> {});
        var ex = assertThrows(IllegalArgumentException.class, server::start,
                              "SocketServer must reject a non-loopback bind address");
        assertTrue(ex.getMessage().contains("loopback"),
                   "Error should mention the loopback requirement: " + ex.getMessage());
    }

    /**
     * {@link SocketServer#start()} must still accept a loopback bind address.
     */
    @Test
    void socketServerAcceptsLoopbackBind() throws IOException {
        var server = new SocketServer(ProcessAddress.localhost("p1", 0), msg -> {});
        try {
            assertDoesNotThrow(server::start, "SocketServer must accept a loopback bind address");
            assertTrue(server.isRunning(), "Server should be running after a successful loopback bind");
        } finally {
            server.shutdown();
        }
    }

    /** {@link SocketServer} sets {@code SO_TIMEOUT} to its read timeout on every socket it accepts. */
    @Test
    void socketServerSetsSoTimeoutOnAcceptedSocket() throws Exception {
        var server = new SocketServer(ProcessAddress.localhost("so-timeout-test", 0), msg -> {});
        server.start();
        try (var client = new Socket("127.0.0.1", server.getPort())) {
            var accepted = awaitAccepted(server);
            assertEquals(SocketServer.READ_TIMEOUT_MS, accepted.getSoTimeout(),
                         "the server's own setting on the socket it accepted from port " + client.getLocalPort());
            assertTrue(SocketServer.READ_TIMEOUT_MS > 0, "a zero timeout would never expire");
        } finally {
            server.shutdown();
        }
    }

    /** The server's end of the one connection made to it; the server configures a socket before listing it. */
    private static Socket awaitAccepted(SocketServer server) throws Exception {
        var field = SocketServer.class.getDeclaredField("clientSockets");
        field.setAccessible(true);
        var sockets = (java.util.Set<?>) field.get(server);
        var deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            synchronized (sockets) {
                if (!sockets.isEmpty()) {
                    return (Socket) sockets.iterator().next();
                }
            }
            Thread.onSpinWait();
        }
        return fail("the server did not accept the connection");
    }
}
