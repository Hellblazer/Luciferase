/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import io.javalin.Javalin;
import io.javalin.util.JavalinBindException;
import org.eclipse.jetty.server.ServerConnector;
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
import java.nio.channels.ServerSocketChannel;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Where the three visualization servers listen ({@link EphemeralPortBinding}): a server started on port 0 listens on
 * {@code 127.0.0.1} only, a server started on a chosen port keeps the wildcard bind, and a chosen port that another
 * process holds on {@code 127.0.0.1} is refused at {@code start()}.
 * <p>
 * The assertions on the connector and on its channel's local address fail on every OS when the binding is wrong. The
 * extra bind probe in the port-0 tests (a second socket binds {@code 127.0.0.1:port} beside the server) only bites on
 * BSD-style stacks such as macOS, where a wildcard listener lets a {@code 127.0.0.1} bind through; on Linux that bind
 * is refused whichever way the server is bound. The held-port tests pass on both: macOS gets the error from
 * {@code requireLoopbackPortFree}, Linux would get it from the bind itself.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class EphemeralPortBindingTest {

    /** One of the servers under test, behind the calls the tests need. */
    private interface Subject {
        void start();

        void stop();

        int port();

        Javalin app();

        /** A path that answers 200 on a started server. */
        String healthPath();
    }

    private static Subject multiBubble(int port) {
        var server = new MultiBubbleVisualizationServer(port);
        return new Subject() {
            public void start() { server.start(); }
            public void stop() { server.stop(); }
            public int port() { return server.port(); }
            public Javalin app() { return server.app(); }
            public String healthPath() { return "/api/health"; }
        };
    }

    private static Subject entity(int port) {
        var server = new EntityVisualizationServer(port);
        return new Subject() {
            public void start() { server.start(); }
            public void stop() { server.stop(); }
            public int port() { return server.port(); }
            public Javalin app() { return server.app(); }
            public String healthPath() { return "/api/health"; }
        };
    }

    private static Subject bubbleBounds(int port) {
        var server = new BubbleBoundsServer(port);
        return new Subject() {
            public void start() { server.start(); }
            public void stop() { server.stop(); }
            public int port() { return server.port(); }
            public Javalin app() { return server.app(); }
            public String healthPath() { return "/api/bubbles"; }
        };
    }

    private static final InetAddress LOOPBACK;

    static {
        try {
            LOOPBACK = InetAddress.getByName("127.0.0.1");
        } catch (Exception e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** The one connector of a started server. */
    private static ServerConnector theConnector(Subject subject) {
        var connectors = subject.app().jettyServer().server().getConnectors();
        assertEquals(1, connectors.length, "one connector");
        return assertInstanceOf(ServerConnector.class, connectors[0]);
    }

    /** The address the connector's open channel is bound to, read from the socket and not from the configuration. */
    private static InetSocketAddress boundAddress(ServerConnector connector) throws Exception {
        var channel = assertInstanceOf(ServerSocketChannel.class, connector.getTransport(), "an open server channel");
        return (InetSocketAddress) channel.getLocalAddress();
    }

    private static void assertAnswers(Subject subject, String host) throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            var response = http.send(
            HttpRequest.newBuilder(URI.create("http://" + host + ":" + subject.port() + subject.healthPath())).GET().build(),
            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), "the server answers on " + host);
        }
    }

    /** A free port on loopback: bound by the system, then released. */
    private static int freePort() throws Exception {
        try (var socket = new ServerSocket(0, 1, LOOPBACK)) {
            return socket.getLocalPort();
        }
    }

    // ---- port 0: loopback only ----

    private static void assertEphemeralPortIsLoopbackOnly(Subject subject) throws Exception {
        try {
            subject.start();
            var connector = theConnector(subject);
            assertEquals("127.0.0.1", connector.getHost(), "bound to 127.0.0.1");
            var address = boundAddress(connector);
            assertTrue(address.getAddress().isLoopbackAddress(), "the channel is bound to " + address);
            assertEquals(subject.port(), address.getPort());
            assertTrue(subject.port() > 0, "the system picked a port");

            // BSD-style stacks only: another listener could otherwise take 127.0.0.1:port beside a wildcard server
            try (var other = new ServerSocket()) {
                other.setReuseAddress(true);
                assertThrows(BindException.class, () -> other.bind(new InetSocketAddress(LOOPBACK, subject.port()), 1),
                             "another listener could take 127.0.0.1:" + subject.port() + " beside the server");
            }
            assertAnswers(subject, "127.0.0.1");
        } finally {
            subject.stop();
        }
    }

    @Test
    void multiBubbleServerOnAnEphemeralPortListensOnLoopbackOnly() throws Exception {
        assertEphemeralPortIsLoopbackOnly(multiBubble(0));
    }

    @Test
    void multiBubbleServerOnAnEphemeralPortAnswersOnLocalhost() throws Exception {
        var subject = multiBubble(0);
        try {
            subject.start();
            assertAnswers(subject, "localhost");
        } finally {
            subject.stop();
        }
    }

    @Test
    void entityServerOnAnEphemeralPortListensOnLoopbackOnly() throws Exception {
        assertEphemeralPortIsLoopbackOnly(entity(0));
    }

    @Test
    void bubbleBoundsServerOnAnEphemeralPortListensOnLoopbackOnly() throws Exception {
        assertEphemeralPortIsLoopbackOnly(bubbleBounds(0));
    }

    // ---- a chosen port: wildcard bind kept ----

    private static void assertChosenPortKeepsTheWildcardBind(Subject subject, int port) throws Exception {
        try {
            subject.start();
            var connector = theConnector(subject);
            assertTrue(connector.getHost() == null || InetAddress.getByName(connector.getHost()).isAnyLocalAddress(),
                       "no host or a wildcard host, got " + connector.getHost());
            var address = boundAddress(connector);
            assertTrue(address.getAddress().isAnyLocalAddress(), "the channel is bound to the wildcard, got " + address);
            assertEquals(port, address.getPort());
            assertAnswers(subject, "127.0.0.1");
        } finally {
            subject.stop();
        }
    }

    @Test
    void multiBubbleServerOnAChosenPortKeepsTheWildcardBind() throws Exception {
        int port = freePort();
        assertChosenPortKeepsTheWildcardBind(multiBubble(port), port);
    }

    @Test
    void entityServerOnAChosenPortKeepsTheWildcardBind() throws Exception {
        int port = freePort();
        assertChosenPortKeepsTheWildcardBind(entity(port), port);
    }

    @Test
    void bubbleBoundsServerOnAChosenPortKeepsTheWildcardBind() throws Exception {
        int port = freePort();
        assertChosenPortKeepsTheWildcardBind(bubbleBounds(port), port);
    }

    // ---- a chosen port that another process holds on 127.0.0.1 ----

    private static void assertHeldPortIsRefused(java.util.function.IntFunction<Subject> create) throws Exception {
        try (var holder = new ServerSocket()) {
            holder.setReuseAddress(true);  // as a local helper process that restarts quickly would
            holder.bind(new InetSocketAddress(LOOPBACK, 0), 1);
            var subject = create.apply(holder.getLocalPort());
            try {
                var refused = assertThrows(JavalinBindException.class, subject::start);
                assertTrue(refused.getMessage().contains("already in use"), refused.getMessage());
                assertTrue(refused.getMessage().contains("port " + holder.getLocalPort()), refused.getMessage());
            } finally {
                subject.stop();
            }
        }
    }

    @Test
    void multiBubbleServerRefusesAPortAnotherProcessHoldsOnLoopback() throws Exception {
        assertHeldPortIsRefused(EphemeralPortBindingTest::multiBubble);
    }

    @Test
    void entityServerRefusesAPortAnotherProcessHoldsOnLoopback() throws Exception {
        assertHeldPortIsRefused(EphemeralPortBindingTest::entity);
    }

    @Test
    void bubbleBoundsServerRefusesAPortAnotherProcessHoldsOnLoopback() throws Exception {
        assertHeldPortIsRefused(EphemeralPortBindingTest::bubbleBounds);
    }
}
