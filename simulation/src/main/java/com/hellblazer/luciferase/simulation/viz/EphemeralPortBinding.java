/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import io.javalin.config.JavalinConfig;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.ServerConnector;

/**
 * Where a visualization server listens when it is asked for an ephemeral port (port 0).
 * <p>
 * Javalin binds the wildcard address by default. On macOS a wildcard bind succeeds on a port that another process
 * already listens on at {@code 127.0.0.1} (the Claude CLI, IntelliJ and any other local helper do), and a client that
 * connects to {@code localhost:port} reaches that other process, not this server: the WebSocket upgrade then gets
 * whatever the other process answers (404, 403, an SSH banner) and fails with a {@code WebSocketHandshakeException}.
 * Measured on 2026-12-22 with four CPU spinners running: 18 of 12037 cycles of start, connect and stop failed this way
 * in 120 seconds, and none of 9078 in 200 seconds once the server was bound to {@code 127.0.0.1}. A server bound there
 * conflicts with another listener on that address, so the system picks a port nobody else holds there.
 * <p>
 * Only an ephemeral port is bound to loopback; an explicit port keeps the wildcard bind, so a demo started on a chosen
 * port stays reachable from another machine.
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
}
