/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import io.javalin.config.JavalinConfig;
import io.javalin.util.JavalinBindException;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.ServerConnector;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;

/**
 * Where a visualization server listens, so that a client connecting to {@code localhost:port} reaches this server and
 * not another process.
 * <p>
 * Javalin binds the wildcard address by default. On macOS a wildcard listener and a listener on {@code 127.0.0.1} can
 * hold the same port, and a connection to {@code 127.0.0.1:port} goes to the {@code 127.0.0.1} one. A server started
 * on port 0 can be given a port that another local process already listens on at {@code 127.0.0.1}; the client's
 * WebSocket upgrade then reaches that process and fails with whatever it answers (a 404, a 403 or a non-HTTP banner)
 * as a {@code WebSocketHandshakeException}. The same happens on a chosen port that another process holds on
 * {@code 127.0.0.1}. Linux refuses the second bind, so the sharing is a BSD-style property.
 * <p>
 * Two rules close it:
 * <ul>
 *   <li>Port 0: the server binds {@code 127.0.0.1} only ({@link #bindLoopbackWhenEphemeral}). A listener on that
 *       address conflicts with any other listener on it, so the system hands out a port nobody holds there. The server
 *       is then reachable from this machine only.</li>
 *   <li>A chosen port: the server keeps the wildcard bind, so it stays reachable from other machines, and
 *       {@link #requireLoopbackPortFree} refuses to start when another process holds the port on {@code 127.0.0.1},
 *       with the error Linux gives anyway.</li>
 * </ul>
 * A process that takes {@code 127.0.0.1:port} after the server has started is not detected.
 */
final class EphemeralPortBinding {

    private EphemeralPortBinding() {
    }

    /** Binds the server to {@code 127.0.0.1} when {@code port} is 0; does nothing for any other port. */
    static void bindLoopbackWhenEphemeral(JavalinConfig config, int port) {
        if (port != 0) {
            return;
        }
        config.jetty.addConnector((server, httpConfig) -> {
            var connector = new ServerConnector(server, new HttpConnectionFactory(httpConfig));
            connector.setHost("127.0.0.1");
            connector.setPort(0);
            return connector;
        });
    }

    /**
     * Throws when another process listens on {@code 127.0.0.1:port}, for a chosen (non-zero) port. The check binds and
     * listens on that address with SO_REUSEADDR, as Jetty does, and releases it at once: it fails when any other socket
     * listens there and succeeds when only closed connections wait out their TIME_WAIT, so a quick restart of the same
     * demo on the same port is not refused.
     *
     * @throws JavalinBindException when the port is held on {@code 127.0.0.1}
     */
    static void requireLoopbackPortFree(int port) {
        if (port == 0) {
            return;
        }
        try (var probe = new ServerSocket()) {
            probe.setReuseAddress(true);
            probe.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 1);
        } catch (IOException e) {
            throw new JavalinBindException(
            "port " + port + " is already in use on 127.0.0.1 by another process (" + e.getMessage() + ")", e);
        }
    }
}
