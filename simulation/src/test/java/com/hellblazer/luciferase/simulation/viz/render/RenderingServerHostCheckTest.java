/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.render;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The Host check of a server bound to loopback (Luciferase-x1was): a web page that points its own DNS name at
 * 127.0.0.1 reaches the server with that name in {@code Host}, so every request, REST and WebSocket upgrade, must
 * name this machine or a listed origin's host. Requests go over a raw socket because the JDK HTTP client does not
 * let a program set {@code Host}.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class RenderingServerHostCheckTest {
    private static final String API_KEY = "host-test-key-12345";
    private static final String REBIND = "rebind.example";
    private static final List<String> REST_PATHS = List.of("/api/health", "/api/info", "/api/metrics");

    private RenderingServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop();
        }
    }

    private RenderingServer start(RenderingServerConfig config) {
        server = new RenderingServer(config);
        server.start();
        return server;
    }

    private static RenderingServerConfig keyed() {
        return new RenderingServerConfig(0, List.of(), 2, SecurityConfig.secure(API_KEY, false),
                                         CacheConfig.testing(), BuildConfig.testing(), 1_000,
                                         StreamingConfig.testing(), PerformanceConfig.testing(), 0.0f, 1024.0f);
    }

    /** The whole response (status line, headers and body) to one request; {@code host} null sends no Host header. */
    private static String send(int port, String method, String path, String version, String host, String... headers)
        throws IOException {
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(10_000);
            var request = new StringBuilder(method).append(' ').append(path).append(' ').append(version).append("\r\n");
            if (host != null) {
                request.append("Host: ").append(host).append("\r\n");
            }
            for (var header : headers) {
                request.append(header).append("\r\n");
            }
            request.append("Connection: close\r\n\r\n");
            socket.getOutputStream().write(request.toString().getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static String get(int port, String path, String host, String... headers) throws IOException {
        return send(port, "GET", path, "HTTP/1.1", host, headers);
    }

    private static String status(String response) {
        return response.substring(0, response.indexOf("\r\n"));
    }

    private static void assertStatus(int code, String response, String what) {
        assertTrue(status(response).matches("HTTP/1\\.[01] " + code + "( .*)?"), what + ": " + status(response));
    }

    /** A host the server refuses with 403, or that Jetty itself rejects as malformed with 400: either way no endpoint answers. */
    private static void assertRefusedOrMalformed(String response, String what) {
        assertTrue(status(response).matches("HTTP/1\\.[01] (403|400)( .*)?"), what + ": " + status(response));
        assertFalse(response.contains("uptime"), what + " answered: " + response);
    }

    // ─────────── Refused: a name that is not this machine ───────────

    @Test
    void rebindingHost_isRefusedOnEveryRestEndpoint_onAKeylessServer() throws Exception {
        var port = start(RenderingServerConfig.testing()).port();

        for (var path : REST_PATHS) {
            var response = get(port, path, REBIND + ":" + port);

            assertStatus(403, response, path);
            assertFalse(response.contains("uptime") || response.contains("regionLevel") || response.contains("builder"),
                        path + " must not answer a refused host: " + response);
            assertStatus(200, get(port, path, "localhost:" + port), "control " + path);
        }
    }

    @Test
    void rebindingHost_isRefusedOnEveryRestEndpoint_onAKeyedServer_whateverTheCredential() throws Exception {
        var port = start(keyed()).port();

        for (var path : REST_PATHS) {
            assertStatus(403, get(port, path, REBIND + ":" + port), path + " without a key");
            assertStatus(403, get(port, path, REBIND + ":" + port, "Authorization: Bearer " + API_KEY),
                         path + " with the key");
            assertStatus(200, get(port, path, "localhost:" + port, "Authorization: Bearer " + API_KEY), "control " + path);
        }
        var ticket = send(port, "POST", "/api/ws-ticket", "HTTP/1.1", REBIND + ":" + port,
                          "Authorization: Bearer " + API_KEY, "Content-Length: 0");
        assertStatus(403, ticket, "ticket endpoint");
        assertFalse(ticket.contains("\"ticket\""), ticket);
        assertEquals(0, server.outstandingTickets(), "no ticket was issued behind the refusal");
    }

    /** A refused host never reaches the limiters, so refused requests lock nobody out and use none of the rate. */
    @Test
    void refusedHosts_doNotCountTowardTheLockout() throws Exception {
        var port = start(keyed()).port();

        for (int i = 0; i < 30; i++) {
            assertStatus(403, get(port, "/api/health", REBIND + ":" + port, "Authorization: Bearer wrong-" + i), "refused " + i);
        }

        assertStatus(200, get(port, "/api/health", "localhost:" + port, "Authorization: Bearer " + API_KEY),
                     "the address is neither locked out nor rate limited");
    }

    @Test
    void namesThatOnlyContainALoopbackName_areRefused() throws Exception {
        var port = start(RenderingServerConfig.testing()).port();

        for (var host : List.of("localhost.evil.example", "127.0.0.1.evil.example", "evil.example", "localhost@evil.example",
                                "evil.example/localhost", "evil.example#localhost", "[::1", "locahost", "128.0.0.1",
                                "localhost:notaport")) {
            assertRefusedOrMalformed(get(port, "/api/health", host), "'" + host + "'");
        }
    }

    // ─────────── Admitted ───────────

    @Test
    void loopbackNamesAndLiterals_areAdmitted_withAndWithoutAPort() throws Exception {
        var port = start(RenderingServerConfig.testing()).port();

        for (var host : List.of("localhost:" + port, "LocalHost:" + port, "localhost", "127.0.0.1:" + port, "127.0.0.1",
                                "127.1.2.3:" + port, "[::1]:" + port, "[::1]")) {
            assertStatus(200, get(port, "/api/health", host), "'" + host + "'");
        }
    }

    @Test
    void hostOfAListedOrigin_isAdmitted_andNoOtherName() throws Exception {
        var port = start(RenderingServerConfig.testing().withAllowedOrigins(List.of("https://viz.example:8443"))).port();

        assertStatus(200, get(port, "/api/health", "viz.example"), "the listed host");
        assertStatus(200, get(port, "/api/health", "VIZ.example:" + port), "the listed host, any port, any case");
        assertStatus(403, get(port, "/api/health", "evil.viz.example"), "a name that ends in the listed host");
        assertStatus(403, get(port, "/api/health", "viz.example.evil.example"), "a name that starts with it");
    }

    /**
     * No Host header (HTTP/1.0) cannot come from a browser, which always sends one, so it passes: the check exists for
     * pages. A program that connects can already send any Host it likes.
     */
    @Test
    void aRequestWithNoHostHeader_isAdmitted() throws Exception {
        var port = start(RenderingServerConfig.testing()).port();

        assertStatus(200, send(port, "GET", "/api/health", "HTTP/1.0", null), "HTTP/1.0");
    }

    // ─────────── The upgrade ───────────

    /** The status line the server answers a WebSocket upgrade with; the socket is closed without waiting for more. */
    private static String upgrade(int port, String host, String origin) throws IOException {
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(10_000);
            var request = new StringBuilder("GET /ws/render HTTP/1.1\r\nHost: ").append(host).append("\r\n")
                .append("Upgrade: websocket\r\nConnection: Upgrade\r\n")
                .append("Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n");
            if (origin != null) {
                request.append("Origin: ").append(origin).append("\r\n");
            }
            request.append("\r\n");
            socket.getOutputStream().write(request.toString().getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            var reader = new java.io.BufferedReader(new java.io.InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            return reader.readLine() + "\r\n";
        }
    }

    @Test
    void rebindingHost_isRefusedOnTheUpgrade_forKeylessAndKeyedServers() throws Exception {
        for (var config : List.of(RenderingServerConfig.testing(), keyed())) {
            var port = start(config).port();

            assertStatus(403, upgrade(port, REBIND + ":" + port, "http://" + REBIND + ":" + port), "page: Host and Origin");
            assertStatus(403, upgrade(port, REBIND + ":" + port, null), "no Origin, rebinding Host");
            assertStatus(101, upgrade(port, "localhost:" + port, null), "control");
            server.stop();
        }
    }

    // ─────────── Not bound to loopback ───────────

    /** A server that listens beyond loopback does not know its own name, so it does not check Host. */
    @Test
    void aServerBoundBeyondLoopback_doesNotCheckHost() throws Exception {
        var port = start(RenderingServerConfig.testing().withBindHost(RenderingServerConfig.WILDCARD_BIND_HOST)).port();

        assertStatus(200, get(port, "/api/health", REBIND + ":" + port), "wildcard bind");
    }

    // ─────────── Parsing ───────────

    @Test
    void permitsHost_parsesTheAuthority() {
        var listed = Set.of("viz.example");

        assertTrue(ClientAddresses.permitsHost(null, listed));
        assertTrue(ClientAddresses.permitsHost("localhost:8080", listed));
        assertTrue(ClientAddresses.permitsHost("[::1]:8080", listed));
        assertTrue(ClientAddresses.permitsHost("viz.example", listed));
        assertFalse(ClientAddresses.permitsHost("viz.example.", listed));
        assertFalse(ClientAddresses.permitsHost("user@localhost", listed), "user info is not a host");
        assertFalse(ClientAddresses.permitsHost("localhost/x", listed));
        assertFalse(ClientAddresses.permitsHost("", listed));
        assertFalse(ClientAddresses.permitsHost("local host", listed));
    }
}
