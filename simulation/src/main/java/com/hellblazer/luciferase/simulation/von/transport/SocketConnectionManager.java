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

import com.hellblazer.luciferase.simulation.von.TransportVonMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Thread-safe implementation of ConnectionManager using SocketClient and SocketServer.
 * <p>
 * Responsibilities:
 * <ul>
 *   <li>Manage client connections (SocketClient instances)</li>
 *   <li>Manage server socket (SocketServer instance)</li>
 *   <li>Handle message sending without leaking SocketClient</li>
 *   <li>Track lifecycle state (isRunning)</li>
 * </ul>
 * <p>
 * <strong>BUG FIX:</strong> isRunning() is false on construction, becomes true after
 * first listenOn() or connectTo(). This fixes the bug in SocketTransport line 84 where
 * connected = true on construction.
 *
 * @author hal.hildebrand
 */
public class SocketConnectionManager implements ConnectionManager {

    private static final Logger log = LoggerFactory.getLogger(SocketConnectionManager.class);

    private final ProcessAddress myAddress;
    private final Consumer<TransportVonMessage> incomingMessageHandler;
    private final Map<String, SocketClient> clients = new ConcurrentHashMap<>();
    private volatile SocketServer server;
    private volatile boolean running = false;  // BUG FIX: start as false (not true like SocketTransport line 84)
    private volatile ProcessAddress currentBindAddress;

    /**
     * Create a SocketConnectionManager.
     *
     * @param myAddress               This process's address
     * @param incomingMessageHandler Callback for handling incoming messages
     */
    public SocketConnectionManager(ProcessAddress myAddress,
                                  Consumer<TransportVonMessage> incomingMessageHandler) {
        this.myAddress = Objects.requireNonNull(myAddress, "myAddress must not be null");
        this.incomingMessageHandler = Objects.requireNonNull(incomingMessageHandler,
                                                             "incomingMessageHandler must not be null");
    }

    @Override
    public void connectTo(ProcessAddress remote) throws IOException {
        if (!isLoopback(remote.hostname())) {
            throw new IllegalArgumentException(
                "Inc 6 supports localhost only. Got: " + remote.hostname()
            );
        }

        // Idempotent + race-free: computeIfAbsent atomically creates and connects at
        // most one client per processId. Concurrent callers with the same processId
        // serialize on the map bin, so no duplicate TCP connection is leaked.
        var created = new boolean[1];
        try {
            clients.computeIfAbsent(remote.processId(), id -> {
                var c = new SocketClient(remote, incomingMessageHandler);
                try {
                    c.connect();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                created[0] = true;
                return c;
            });
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }

        if (created[0]) {
            running = true;  // BUG FIX: set true after first connection
            log.info("Connected to {}", remote.toUrl());
        } else {
            log.debug("Already connected to {}, reusing connection", remote.processId());
        }
    }

    @Override
    public void listenOn(ProcessAddress bind) throws IOException {
        if (!isLoopback(bind.hostname())) {
            throw new IllegalArgumentException(
                "Inc 6 supports localhost only; use Inc 7+ for distributed hosts. Got: " + bind.hostname()
            );
        }

        // If already listening, check if same address (idempotent) or different (error)
        if (server != null) {
            if (currentBindAddress != null && currentBindAddress.equals(bind)) {
                log.debug("Already listening on {}, idempotent", bind.toUrl());
                return;
            } else {
                throw new IllegalStateException(
                    "Already listening on " + (currentBindAddress != null ? currentBindAddress.toUrl() : "unknown") +
                    ", cannot listen on different address " + bind.toUrl()
                );
            }
        }

        this.server = new SocketServer(bind, incomingMessageHandler);
        this.server.start();
        // Resolve actual port (when bind.port()==0, OS assigns an ephemeral port)
        var actualPort = this.server.getPort();
        this.currentBindAddress = actualPort != bind.port()
            ? new ProcessAddress(bind.processId(), bind.hostname(), actualPort)
            : bind;
        running = true;  // BUG FIX: set true after server starts
        log.info("Listening on {}", currentBindAddress.toUrl());
    }

    @Override
    public void sendToProcess(String processId, TransportVonMessage message) throws IOException {
        var client = clients.get(processId);
        if (client == null) {
            throw new IOException("Not connected to process: " + processId);
        }

        client.send(message);
    }

    @Override
    public List<ProcessAddress> getConnectedProcesses() {
        // Return defensive copy (thread-safe snapshot)
        return new ArrayList<>(
            clients.values().stream().map(SocketClient::getRemoteAddress).toList()
        );
    }

    @Override
    public void closeAll() throws IOException {
        log.info("Closing SocketConnectionManager");
        running = false;

        if (server != null) {
            server.shutdown();
            server = null;
        }

        for (var client : clients.values()) {
            client.close();
        }
        clients.clear();
        currentBindAddress = null;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    /**
     * Get the actual bound address after listenOn(). When listenOn() was called
     * with port 0, this returns the OS-assigned ephemeral port address.
     *
     * @return Actual bound ProcessAddress, or null if not yet listening
     */
    public ProcessAddress getBoundAddress() {
        return currentBindAddress;
    }

    /**
     * Check if a hostname resolves to a loopback address.
     * <p>
     * RDR-004: enforces Inc 6 loopback-only scope on the <em>resolved</em> address rather than a
     * string match, so a name that resolves off-loopback no longer passes. The wire format is no longer
     * Java serialization (RDR-004 Direction B, wire half), but that does not lift the restriction: the VoN
     * socket still has no peer authentication and no transport security (RDR-005 model), and Inc 7+
     * remote-host support stays blocked until it has both (bead Luciferase-ah3). An unresolvable host is
     * treated as non-loopback (rejected).
     *
     * @param hostname Hostname to check
     * @return true if {@code hostname} resolves to a loopback address
     */
    private boolean isLoopback(String hostname) {
        try {
            return InetAddress.getByName(hostname).isLoopbackAddress();
        } catch (UnknownHostException e) {
            log.warn("Cannot resolve host '{}' for loopback check; treating as non-loopback", hostname);
            return false;
        }
    }
}
