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

import com.hellblazer.luciferase.common.concurrent.FailureLog;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.von.TransportVonMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Server-side socket listener for inter-process communication.
 * <p>
 * Accepts inbound TCP connections and decodes {@link TransportVonMessage}s from
 * connected clients. Each client connection is handled in a separate thread
 * from the executor.
 * <p>
 * Wire format (RDR-004 Direction B, Luciferase-irh): length-prefixed protobuf frames, see
 * {@link VonWire} and {@code lucien/von.proto}. No Java serialization is read from the socket. A frame
 * that is oversize, truncated, unparseable, of an unknown message kind or invalid is logged once at WARN,
 * the connection is closed, and the accept loop and the other connections carry on.
 * <p>
 * Thread Model:
 * <ul>
 *   <li>Accept loop runs in background executor thread</li>
 *   <li>Each client handled in separate executor thread</li>
 *   <li>Message handler invoked from client thread</li>
 * </ul>
 * <p>
 * Usage:
 * <pre>
 * var server = new SocketServer(bindAddress, msg -> handleIncoming(msg));
 * server.start();
 * // ... later ...
 * server.shutdown();
 * </pre>
 *
 * @author hal.hildebrand
 */
public class SocketServer {

    private static final Logger log = LoggerFactory.getLogger(SocketServer.class);

    /**
     * Per-client idle read timeout (Luciferase-7wzml.33). A peer that sends nothing for this long
     * before the first byte of a frame causes the read to throw {@link java.net.SocketTimeoutException},
     * releasing the thread and socket. Once a frame has started, it must finish within the frame deadline
     * or the read fails as {@code TOO_SLOW} (a {@code VonWireException}); inside a frame the socket timeout is
     * narrowed to the time the deadline has left. Sized at 30 s: generous enough for a legitimate slow-but-
     * alive peer, short enough to bound the slow-loris / stalled-connection attack surface.
     */
    static final int READ_TIMEOUT_MS = 30_000;

    /**
     * Default maximum concurrent accepted connections (Luciferase-7wzml.69).
     * Sized to match a typical VoN overlay peer neighbourhood (k ≈ 20) with headroom.
     * Excess connections are closed immediately in the accept loop without being tracked.
     */
    static final int DEFAULT_MAX_CONNECTIONS = 64;

    static final long ACCEPT_BACKOFF_MS = 100;

    private final ProcessAddress bindAddress;
    private final Consumer<TransportVonMessage> messageHandler;
    private final ExecutorService executor;
    private final int maxConnections;
    private final Clock clock;
    private final long frameDeadlineMs;
    private final Set<Socket> clientSockets = Collections.synchronizedSet(new java.util.HashSet<>());
    /** Connections closed because their read timeout could not be set: one WARN, then a sum once a minute. */
    private final FailureLog readTimeoutFailures;
    /** Connections turned away at the cap: one WARN, then a sum once a minute. */
    private final FailureLog capRejections;
    private volatile ServerSocket serverSocket;
    private volatile boolean running = false;
    /** An Error has ended the accept loop: the connections already open are still served. */
    private volatile boolean acceptEnded = false;
    private final CountDownLatch stopped = new CountDownLatch(1);

    /**
     * Create a SocketServer with the default connection cap ({@value #DEFAULT_MAX_CONNECTIONS}).
     *
     * @param bindAddress    Address to bind (hostname and port)
     * @param messageHandler Callback for received messages
     */
    public SocketServer(ProcessAddress bindAddress, Consumer<TransportVonMessage> messageHandler) {
        this(bindAddress, messageHandler, DEFAULT_MAX_CONNECTIONS);
    }

    /**
     * Create a SocketServer with an explicit connection cap (Luciferase-7wzml.69).
     * <p>
     * The thread pool is a fixed {@link ThreadPoolExecutor} sized to {@code maxConnections + 4} —
     * the accept thread plus one handler thread per live connection with a small burst margin.
     * The bounded queue holds up to {@code maxConnections} pending tasks; pool saturation
     * triggers the rejection handler, which logs and throws so the accept loop can close the socket.
     *
     * @param bindAddress    Address to bind (hostname and port)
     * @param messageHandler Callback for received messages
     * @param maxConnections Maximum concurrent accepted connections (&gt; 0); excess are closed on accept
     */
    public SocketServer(ProcessAddress bindAddress, Consumer<TransportVonMessage> messageHandler, int maxConnections) {
        this(bindAddress, messageHandler, maxConnections, Clock.system(), VonWire.DEFAULT_FRAME_DEADLINE_MS);
    }

    /**
     * Create a SocketServer with an explicit connection cap, clock and per-frame deadline.
     * <p>
     * The deadline bounds the time from the first byte of a frame to its last, on {@code clock}; the
     * per-read {@link #READ_TIMEOUT_MS} alone would let a peer that sends one byte every 29 s hold a
     * connection and a frame buffer for days.
     *
     * @param bindAddress     Address to bind (hostname and port)
     * @param messageHandler  Callback for received messages
     * @param maxConnections  Maximum concurrent accepted connections (&gt; 0); excess are closed on accept
     * @param clock           Clock the frame deadline is measured on
     * @param frameDeadlineMs Time allowed to read one frame once its first byte has arrived (&gt; 0)
     * @throws IllegalArgumentException if a limit is not positive, or if {@code clock.nanoTime()} throws
     *                                  {@code UnsupportedOperationException} (as {@code Clock.fixed()} does). Any other
     *                                  exception from {@code nanoTime()} is not caught
     */
    public SocketServer(ProcessAddress bindAddress, Consumer<TransportVonMessage> messageHandler, int maxConnections,
                        Clock clock, long frameDeadlineMs) {
        if (maxConnections <= 0) {
            throw new IllegalArgumentException("maxConnections must be positive; got " + maxConnections);
        }
        if (frameDeadlineMs <= 0) {
            throw new IllegalArgumentException("frameDeadlineMs must be positive; got " + frameDeadlineMs);
        }
        this.clock = java.util.Objects.requireNonNull(clock, "clock");
        try {
            clock.nanoTime();   // the frame deadline is measured on nanoTime; fail now, not on the first frame
        } catch (UnsupportedOperationException e) {
            throw new IllegalArgumentException("clock must support nanoTime(): the frame deadline is measured on it "
                                               + "(Clock.fixed() does not)", e);
        }
        this.frameDeadlineMs = frameDeadlineMs;
        this.readTimeoutFailures = FailureLog.oncePerIntervalAtWarn("Setting a connection's read timeout", log,
                                                                    clock::currentTimeMillis);
        this.capRejections = FailureLog.oncePerIntervalAtWarn("Admitting a connection under the cap", log,
                                                              clock::currentTimeMillis);
        this.bindAddress = bindAddress;
        this.messageHandler = messageHandler;
        this.maxConnections = maxConnections;
        int poolSize = maxConnections + 4;
        this.executor = new ThreadPoolExecutor(
            poolSize, poolSize,
            60L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(maxConnections),
            r -> {
                var t = new Thread(r, "socket-server-" + bindAddress.processId());
                t.setDaemon(true);
                return t;
            },
            // Rejection handler: log and throw — accept loop catches RejectedExecutionException
            // and closes the socket so no FD leaks. The cap check is the primary guard; this
            // fires only if pool + queue are both full (e.g. during shutdown or misconfiguration).
            (runnable, pool) -> {
                log.warn("Thread pool saturated (max={}, queueSize={}); rejecting client handler",
                         pool.getMaximumPoolSize(), pool.getQueue().size());
                throw new RejectedExecutionException("Thread pool saturated at " + pool.getMaximumPoolSize());
            }
        );
    }

    /**
     * Start the server socket and begin accepting connections.
     * <p>
     * Non-blocking: returns immediately after starting accept loop.
     *
     * @throws IOException if bind fails
     */
    public void start() throws IOException {
        var addr = InetAddress.getByName(bindAddress.hostname());
        // RDR-004: enforce loopback-only binding on the resolved address. SocketServer otherwise
        // performs zero loopback check, so direct instantiation is ungated. The wire format is no longer
        // Java serialization (RDR-004 Direction B, wire half), but that does not lift this restriction:
        // the VoN socket still has no peer authentication and no transport security (RDR-005 model), and
        // remote hosts (Inc 7+) stay blocked until it has both (bead Luciferase-ah3) — see ProcessAddress javadoc.
        if (!addr.isLoopbackAddress()) {
            throw new IllegalArgumentException(
                "SocketServer may bind only to a loopback address (Inc 6 scope; Inc 7+ gated on Luciferase-ah3). Got: "
                + bindAddress.hostname() + " -> " + addr.getHostAddress());
        }
        this.serverSocket = new ServerSocket(bindAddress.port(), 50, addr);
        this.running = true;

        log.info("SocketServer started on {}", bindAddress.toUrl());

        // Accept connections in background
        executor.execute(() -> {
            while (running) {
                try {
                    var clientSocket = serverSocket.accept();
                    // Luciferase-7wzml.33: set read timeout so a stalled / slow-loris peer
                    // cannot pin a thread + socket indefinitely. Idle for this long before the first
                    // byte of a frame, the read throws SocketTimeoutException (an IOException, caught below);
                    // inside a frame the frame deadline applies and the failure is a VonWireException (TOO_SLOW).
                    try {
                        clientSocket.setSoTimeout(READ_TIMEOUT_MS);
                        readTimeoutFailures.succeeded();
                    } catch (SocketException e) {
                        // setSoTimeout can fail if the peer closed immediately after accept;
                        // close the orphan so it is not leaked (it was not yet tracked). It is this
                        // connection's failure, not the listener's, so the next one is accepted at once.
                        readTimeoutFailures.failedWithout("read timeout", "Closing a connection from "
                        + clientSocket.getRemoteSocketAddress() + " whose read timeout could not be set: "
                        + bounded(e.getMessage()));
                        clientSocket.close();
                        continue;
                    }
                    // Luciferase-7wzml.69: enforce connection cap — reject excess immediately
                    // so neither a handler thread nor a tracked FD is consumed by the excess socket.
                    if (clientSockets.size() >= maxConnections) {
                        capRejections.failedWithout("cap", "Connection cap reached (" + clientSockets.size() + "/"
                        + maxConnections + "), closing excess connection from "
                        + clientSocket.getRemoteSocketAddress());
                        try {
                            clientSocket.close();
                        } catch (IOException closeEx) {
                            log.debug("Error closing excess socket", closeEx);
                        }
                        continue;
                    }
                    clientSockets.add(clientSocket);
                    capRejections.succeeded();
                    log.info("Accepted connection from {}", clientSocket.getRemoteSocketAddress());
                    try {
                        executor.execute(() -> handleClient(clientSocket));
                    } catch (RejectedExecutionException e) {
                        // Pool saturated (should not occur under cap enforcement, but be defensive).
                        // Remove from tracking and close so neither slot nor FD leaks.
                        clientSockets.remove(clientSocket);
                        log.warn("Executor rejected handler for {}, closing socket",
                                 clientSocket.getRemoteSocketAddress());
                        try {
                            clientSocket.close();
                        } catch (IOException closeEx) {
                            log.debug("Error closing rejected socket", closeEx);
                        }
                    } catch (RuntimeException | Error e) {
                        // No handler will run for this socket, so neither its slot nor its FD may stay held.
                        clientSockets.remove(clientSocket);
                        try {
                            clientSocket.close();
                        } catch (IOException closeEx) {
                            log.debug("Error closing unhandled socket", closeEx);
                        }
                        throw e;
                    }
                } catch (SocketException e) {
                    if (running) {
                        log.error("Socket error in accept loop", e);
                        backOff();
                    }
                    // Normal during shutdown
                } catch (IOException e) {
                    if (running) {
                        log.error("IO error accepting connection", e);
                        backOff();
                    }
                } catch (RuntimeException e) {
                    log.error("Accept loop failed, accepting goes on: {}", e.getClass().getName(), LogText.loggable(e));
                    backOff();
                } catch (Error e) {
                    acceptEnded = true;
                    log.error("Accept loop ended by an Error, no more connections are accepted: {}",
                              e.getClass().getName(), LogText.loggable(e));
                    throw e;
                }
            }
        });
    }

    /**
     * Wait out {@value #ACCEPT_BACKOFF_MS} ms of the clock, or until shutdown, after a failed accept: a failure that
     * persists must not spin the loop.
     */
    private void backOff() {
        var until = clock.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ACCEPT_BACKOFF_MS);
        try {
            while (running && clock.nanoTime() - until < 0) {
                if (stopped.await(10, TimeUnit.MILLISECONDS)) {
                    return;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Handle a connected client socket.
     * <p>
     * Reads length-prefixed protobuf frames until EOF or error, invoking messageHandler for each decoded
     * message. A rejected frame, a frame that is too slow, or a handler that throws ends this connection
     * only. The WARN for a rejection is written before the socket is closed, so a peer that sees the close
     * knows the log line exists.
     *
     * @param clientSocket Connected client socket
     */
    private void handleClient(Socket clientSocket) {
        try {
            var in = new BufferedInputStream(clientSocket.getInputStream());
            while (running) {
                var message = VonWire.readFrame(in, clock, frameDeadlineMs, clientSocket::setSoTimeout);
                clientSocket.setSoTimeout(READ_TIMEOUT_MS);   // back to the idle timeout between frames
                if (message == null) {
                    // Clean EOF between frames
                    log.info("Client disconnected: {}", clientSocket.getRemoteSocketAddress());
                    break;
                }
                log.debug("Received message type={} from {}", bounded(message.type()),
                          clientSocket.getRemoteSocketAddress());
                try {
                    messageHandler.accept(message);
                } catch (RuntimeException e) {
                    // The handler failed on a frame the wire accepted. Drop this connection; log the class and
                    // a bounded message, never a string a peer could make arbitrarily long.
                    log.warn("Message handler failed on a message from {}, closing connection: {}: {}",
                             clientSocket.getRemoteSocketAddress(), e.getClass().getName(), bounded(e.getMessage()));
                    // The WARN is bounded; the stack trace goes to DEBUG with its messages bounded (LogText.loggable),
                    // so a real handler bug stays diagnosable without printing a peer-influenced message in full.
                    log.debug("Message handler failure detail", LogText.loggable(e));
                    break;
                }
            }
        } catch (VonWireException e) {
            // RDR-004: a frame that breaks the wire format. Logged once here, before the socket closes in finally.
            log.warn("Rejected malformed frame from {} ({}), closing connection: {}",
                     clientSocket.getRemoteSocketAddress(), e.kind(), bounded(e.getMessage()));
        } catch (EOFException | SocketException e) {
            // Normal client disconnect
            log.info("Client disconnected: {}", clientSocket.getRemoteSocketAddress());
        } catch (SocketTimeoutException e) {
            // Luciferase-7wzml.33: slow-loris / stalled peer — read timeout fired.
            // Log at WARN (not ERROR): the peer is dropped intentionally, no action needed.
            log.warn("Client timed out (no data within {}ms), dropping: {}",
                     READ_TIMEOUT_MS, clientSocket.getRemoteSocketAddress());
        } catch (IOException e) {
            if (running) {
                log.error("IO error reading from client {}", clientSocket.getRemoteSocketAddress(), e);
            }
        } catch (RuntimeException e) {
            log.error("Reading from client {} failed, closing connection: {}", clientSocket.getRemoteSocketAddress(),
                      e.getClass().getName(), LogText.loggable(e));
        } catch (Error e) {
            log.error("Reading from client {} ended by an Error: {}", clientSocket.getRemoteSocketAddress(),
                      e.getClass().getName(), LogText.loggable(e));
            throw e;
        } finally {
            clientSockets.remove(clientSocket);
            try {
                clientSocket.close();
            } catch (IOException e) {
                log.debug("Error closing client socket", e);
            }
        }
    }

    /** @see LogText#bounded(String) */
    static String bounded(String text) {
        return LogText.bounded(text);
    }

    /**
     * Shut down the server and close all connections.
     * <p>
     * Stops accepting new connections, closes server socket, and waits
     * for executor to terminate.
     *
     * @throws IOException if socket close fails
     */
    public void shutdown() throws IOException {
        log.info("Shutting down SocketServer on {}", bindAddress.toUrl());
        running = false;
        stopped.countDown();

        if (serverSocket != null && !serverSocket.isClosed()) {
            serverSocket.close();
        }

        // Close all connected client sockets to unblock frame reads
        // Synchronized because clientSockets is Collections.synchronizedSet(HashSet)
        // which requires external synchronization for iteration
        synchronized (clientSockets) {
            for (var clientSocket : clientSockets) {
                try {
                    clientSocket.close();
                } catch (IOException e) {
                    log.debug("Error closing client socket during shutdown", e);
                }
            }
            clientSockets.clear();
        }

        executor.shutdown();
        try {
            if (!executor.awaitTermination(3, TimeUnit.SECONDS)) {
                log.warn("Executor did not terminate within 3 seconds, forcing shutdown");
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
        }
    }

    /**
     * Get the bound address.
     *
     * @return ProcessAddress this server is bound to
     */
    public ProcessAddress getBindAddress() {
        return bindAddress;
    }

    /**
     * Check if server is running.
     *
     * @return true if accepting connections
     */
    public boolean isRunning() {
        return running && !acceptEnded;
    }

    /**
     * Get the actual bound port. When the server was started with port 0,
     * returns the OS-assigned ephemeral port. Returns 0 if not yet started.
     *
     * @return Actual bound port, or 0 if not started
     */
    public int getPort() {
        return serverSocket != null ? serverSocket.getLocalPort() : 0;
    }
}
