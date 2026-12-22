/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A visualization server started on an ephemeral port listens on {@code 127.0.0.1}, so no other process can hold the
 * same port there. A wildcard-bound server shares its port with a {@code 127.0.0.1} listener on macOS, and a client
 * that connects to {@code localhost:port} then reaches that other process and fails the WebSocket handshake with a
 * 404, a 403 or an SSH banner (see {@link EphemeralPortBinding}).
 * <p>
 * The check binds a second socket, with {@code SO_REUSEADDR} as the Claude CLI and IntelliJ listeners have it, to the
 * server's port on {@code 127.0.0.1}. That bind must be refused. On macOS a wildcard-bound server lets it succeed.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class EphemeralPortBindingTest {

    /** Binds {@code 127.0.0.1:port} the way another local listener would; the bind must fail. */
    private static void assertLoopbackPortIsTaken(int port) throws Exception {
        assertTrue(port > 0, "the server reports its bound port, got " + port);
        try (var other = new ServerSocket()) {
            other.setReuseAddress(true);
            assertThrows(BindException.class,
                         () -> other.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 5),
                         "another listener could take 127.0.0.1:" + port + " beside the server");
        }
    }

    @Test
    void multiBubbleServerOnAnEphemeralPortHoldsItOnLoopback() throws Exception {
        var server = new MultiBubbleVisualizationServer(0);
        server.start();
        try {
            assertLoopbackPortIsTaken(server.port());
            var health = HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/api/health")).GET().build(),
            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, health.statusCode(), "the server answers on 127.0.0.1");
            var viaLocalhost = HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI.create("http://localhost:" + server.port() + "/api/health")).GET().build(),
            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, viaLocalhost.statusCode(), "the server answers on localhost");
        } finally {
            server.stop();
        }
    }

    @Test
    void entityServerOnAnEphemeralPortHoldsItOnLoopback() throws Exception {
        var server = new EntityVisualizationServer(0);
        server.start();
        try {
            assertLoopbackPortIsTaken(server.port());
        } finally {
            server.stop();
        }
    }

    @Test
    void bubbleBoundsServerOnAnEphemeralPortHoldsItOnLoopback() throws Exception {
        var server = new BubbleBoundsServer(0);
        server.start();
        try {
            assertLoopbackPortIsTaken(server.port());
        } finally {
            server.stop();
        }
    }
}
