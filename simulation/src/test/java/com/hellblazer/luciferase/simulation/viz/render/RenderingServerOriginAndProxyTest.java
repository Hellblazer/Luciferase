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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Origin check on the WebSocket upgrade, and the trusted-proxy option for the per-client limiters
 * (Luciferase-x1was). Real servers on dynamic loopback ports; the upgrade is a raw handshake so the test controls
 * the {@code Origin} header, which the JDK WebSocket client does not send.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class RenderingServerOriginAndProxyTest {
    private static final String API_KEY = "origin-test-key-12345";
    private static final String VIEWER = "http://viewer.example:18080";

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

    private static RenderingServerConfig keyless() {
        return RenderingServerConfig.testing();
    }

    private static RenderingServerConfig keyed() {
        return new RenderingServerConfig(0, List.of(), 2, SecurityConfig.secure(API_KEY, false),
                                         CacheConfig.testing(), BuildConfig.testing(), 1_000,
                                         StreamingConfig.testing(), PerformanceConfig.testing(), 0.0f, 1024.0f);
    }

    /** Status line of the server's answer to a WebSocket upgrade with the given Origin (null: no header). */
    private static String upgrade(int port, String origin, String host) throws IOException {
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(10_000);
            var request = new StringBuilder("GET /ws/render HTTP/1.1\r\n")
                .append("Host: ").append(host != null ? host : "localhost:" + port).append("\r\n")
                .append("Upgrade: websocket\r\nConnection: Upgrade\r\n")
                .append("Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n");
            if (origin != null) {
                request.append("Origin: ").append(origin).append("\r\n");
            }
            request.append("\r\n");
            socket.getOutputStream().write(request.toString().getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            var headers = readHeaders(socket.getInputStream());
            return headers.substring(0, headers.indexOf("\r\n"));
        }
    }

    private static String readHeaders(InputStream in) throws IOException {
        var out = new ByteArrayOutputStream();
        int matched = 0;
        while (matched < 4) {
            int b = in.read();
            if (b < 0) {
                throw new IOException("connection closed during the handshake: " + out.toString(StandardCharsets.US_ASCII));
            }
            out.write(b);
            matched = (b == (matched % 2 == 0 ? '\r' : '\n')) ? matched + 1 : (b == '\r' ? 1 : 0);
        }
        return out.toString(StandardCharsets.US_ASCII);
    }

    private static void assertAccepted(String statusLine, String what) {
        assertTrue(statusLine.startsWith("HTTP/1.1 101"), what + ": " + statusLine);
    }

    private static void assertRefused(String statusLine, String what) {
        assertTrue(statusLine.startsWith("HTTP/1.1 403"), what + ": " + statusLine);
    }

    // ─────────── Origin on the upgrade: a server with no key ───────────

    @Test
    void keylessServer_admitsAClientWithNoOrigin() throws Exception {
        assertAccepted(upgrade(start(keyless()).port(), null, null), "a non-browser client sends no Origin");
    }

    @Test
    void keylessServer_admitsLoopbackOrigins() throws Exception {
        var port = start(keyless()).port();

        for (var origin : List.of("http://localhost:3000", "https://localhost", "http://127.0.0.1:8080",
                                  "http://127.1.2.3:9", "http://[::1]:8080")) {
            assertAccepted(upgrade(port, origin, null), origin);
        }
    }

    @Test
    void keylessServer_refusesABrowserOriginThatIsNotLoopbackOrListed() throws Exception {
        var port = start(keyless()).port();

        for (var origin : List.of("http://evil.example", "https://evil.example:443", "null",
                                  "http://localhost.evil.example", "http://127.0.0.1.evil.example",
                                  "http://10.0.0.5:8080", "file://", "ftp://localhost", "not an origin")) {
            assertRefused(upgrade(port, origin, null), origin);
        }
    }

    /** A page the operator lists can connect to a keyless server; the list is the way to admit a viewer. */
    @Test
    void keylessServer_admitsAListedOrigin_andStillRefusesTheRest() throws Exception {
        var port = start(keyless().withAllowedOrigins(List.of(VIEWER))).port();

        assertAccepted(upgrade(port, VIEWER, null), "listed");
        assertRefused(upgrade(port, "http://other.example:18080", null), "unlisted");
        assertAccepted(upgrade(port, "http://localhost:1", null), "loopback stays admitted");
    }

    /** A rebinding page names this machine in Host but its own site in Origin: Host cannot admit it. */
    @Test
    void keylessServer_doesNotAdmitAnOriginBecauseItMatchesTheHostHeader() throws Exception {
        var port = start(keyless()).port();

        assertRefused(upgrade(port, "http://rebind.example:" + port, "rebind.example:" + port), "DNS rebinding");
    }

    // ─────────── Origin on the upgrade: a server with a key ───────────

    @Test
    void keyedServer_withNoList_leavesTheTicketAsTheOnlyGate() throws Exception {
        var port = start(keyed()).port();

        assertAccepted(upgrade(port, "http://anything.example", null), "the ticket decides, after the upgrade");
        assertAccepted(upgrade(port, null, null), "no Origin");
    }

    @Test
    void keyedServer_withAList_refusesUnlistedOrigins_andAdmitsListedAndSameHostOnes() throws Exception {
        var port = start(keyed().withAllowedOrigins(List.of(VIEWER))).port();

        assertAccepted(upgrade(port, VIEWER, null), "listed");
        assertRefused(upgrade(port, "http://evil.example", null), "unlisted");
        assertRefused(upgrade(port, "http://localhost:1", null), "a loopback origin is not special on a keyed server");
        assertAccepted(upgrade(port, "http://app.example:" + port, "app.example:" + port),
                       "same origin as the Host the request names (a page behind a reverse proxy)");
        assertAccepted(upgrade(port, null, null), "no Origin");
    }

    @Test
    void refusedOrigins_getNoSubprotocolEcho() throws Exception {
        var port = start(keyed().withAllowedOrigins(List.of(VIEWER))).port();
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(10_000);
            var request = "GET /ws/render HTTP/1.1\r\nHost: localhost:" + port + "\r\n"
                          + "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                          + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n"
                          + "Origin: http://evil.example\r\nSec-WebSocket-Protocol: luciferase.ticket, secret\r\n\r\n";
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            var headers = readHeaders(socket.getInputStream());

            assertTrue(headers.startsWith("HTTP/1.1 403"), headers);
            assertFalse(headers.toLowerCase().contains("sec-websocket-protocol"), headers);
        }
    }

    // ─────────── ClientAddresses ───────────

    @Test
    void clientAddress_withNoTrustedProxy_isAlwaysThePeer() {
        var none = new ClientAddresses(List.of());

        assertEquals("10.0.0.1", none.clientAddress("10.0.0.1", "203.0.113.7"));
    }

    @Test
    void clientAddress_readsTheForwardedHeaderOnlyFromATrustedPeer() {
        var addresses = new ClientAddresses(List.of("10.0.0.1"));

        assertEquals("203.0.113.7", addresses.clientAddress("10.0.0.1", "203.0.113.7"));
        assertEquals("10.0.0.9", addresses.clientAddress("10.0.0.9", "203.0.113.7"), "an untrusted peer cannot name a client");
        assertEquals("10.0.0.1", addresses.clientAddress("10.0.0.1", null));
        assertEquals("10.0.0.1", addresses.clientAddress("10.0.0.1", " "));
    }

    /** A client that sends its own X-Forwarded-For gets the proxy's append to the right of it; only the right counts. */
    @Test
    void clientAddress_takesTheRightMostEntryThatIsNotATrustedProxy() {
        var addresses = new ClientAddresses(List.of("10.0.0.1", "10.0.0.2"));

        assertEquals("203.0.113.7", addresses.clientAddress("10.0.0.1", "198.51.100.99, 203.0.113.7"),
                     "the forged left entry is ignored");
        assertEquals("203.0.113.7", addresses.clientAddress("10.0.0.1", "203.0.113.7, 10.0.0.2"),
                     "a chain of trusted proxies is walked through");
        assertEquals("10.0.0.1", addresses.clientAddress("10.0.0.1", "10.0.0.2"), "only proxies named: the peer");
    }

    @Test
    void clientAddress_ignoresAHeaderThatDoesNotParse() {
        var addresses = new ClientAddresses(List.of("10.0.0.1"));

        assertEquals("10.0.0.1", addresses.clientAddress("10.0.0.1", "unknown"));
        assertEquals("10.0.0.1", addresses.clientAddress("10.0.0.1", "203.0.113.7, not-an-address"));
        assertEquals("10.0.0.1", addresses.clientAddress("10.0.0.1", "999.1.1.1"));
    }

    @Test
    void clientAddress_comparesIpv6ByValue() {
        var addresses = new ClientAddresses(List.of("::1"));

        assertEquals("2001:db8:0:0:0:0:0:5", addresses.clientAddress("0:0:0:0:0:0:0:1", "2001:db8::5"));
    }

    @Test
    void config_refusesATrustedProxyThatIsNotAnAddressLiteral() {
        for (var bad : List.of("proxy.example", "10.0.0.0/8", "*", "", "10.0.0")) {
            var e = assertThrows(IllegalArgumentException.class,
                                 () -> RenderingServerConfig.testing().withTrustedProxies(List.of(bad)), "'" + bad + "'");
            assertTrue(e.getMessage().contains("trustedProxies"), e.getMessage());
        }
        assertEquals(List.of(), RenderingServerConfig.testing().trustedProxies(), "off by default");
    }

    // ─────────── Trusted proxy, end to end: one client's lockout does not lock out the others ───────────

    private HttpResponse<String> health(int port, String authorization, String forwardedFor) throws Exception {
        var request = HttpRequest.newBuilder().uri(URI.create("http://127.0.0.1:" + port + "/api/health"))
                                 .header("Authorization", authorization).header("X-Forwarded-For", forwardedFor).GET().build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }

    /** Eleven bad keys from one forwarded client lock that client out; returns the status of the last one. */
    private int lockOutClient(int port, String forwardedFor) throws Exception {
        var last = 0;
        for (int i = 0; i < 11; i++) {
            last = health(port, "Bearer wrong-" + i, forwardedFor).statusCode();
        }
        return last;
    }

    @Test
    void trustedProxy_lockoutIsPerForwardedClient() throws Exception {
        var port = start(keyed().withTrustedProxies(List.of("127.0.0.1"))).port();

        assertEquals(429, lockOutClient(port, "203.0.113.7"));

        assertEquals(429, health(port, "Bearer " + API_KEY, "203.0.113.7").statusCode(), "the locked-out client stays locked out");
        assertEquals(200, health(port, "Bearer " + API_KEY, "203.0.113.8").statusCode(),
                     "another client behind the same proxy is not");
    }

    /** A client that forges the header to the left of what the proxy appended cannot shed its lockout. */
    @Test
    void trustedProxy_aForgedLeftEntryDoesNotEscapeTheLockout() throws Exception {
        var port = start(keyed().withTrustedProxies(List.of("127.0.0.1"))).port();
        lockOutClient(port, "203.0.113.7");

        assertEquals(429, health(port, "Bearer " + API_KEY, "198.51.100.1, 203.0.113.7").statusCode());
    }

    /** Default: the header is ignored, so a proxy's clients share one lockout, and a client cannot dodge by forging it. */
    @Test
    void noTrustedProxy_theForwardedHeaderIsIgnored() throws Exception {
        var port = start(keyed()).port();

        assertEquals(429, lockOutClient(port, "203.0.113.7"));

        assertEquals(429, health(port, "Bearer " + API_KEY, "203.0.113.8").statusCode(),
                     "same peer address, same lockout, whatever the header says");
    }

    @Test
    void trustedProxyListedForAnotherAddress_theForwardedHeaderIsIgnored() throws Exception {
        var port = start(keyed().withTrustedProxies(List.of("10.0.0.9"))).port();

        lockOutClient(port, "203.0.113.7");

        assertEquals(429, health(port, "Bearer " + API_KEY, "203.0.113.8").statusCode(),
                     "the peer is 127.0.0.1, which is not the trusted proxy");
    }

    /** The general rate limiter is keyed the same way. */
    @Test
    void trustedProxy_rateLimitIsPerForwardedClient() throws Exception {
        var security = new SecurityConfig(API_KEY, true, false, null, null, null, true, 5);
        var config = keyed().withSecurity(security).withTrustedProxies(List.of("127.0.0.1"));
        var port = start(config).port();

        for (int i = 0; i < 5; i++) {
            assertEquals(200, health(port, "Bearer " + API_KEY, "203.0.113.7").statusCode());
        }
        assertEquals(429, health(port, "Bearer " + API_KEY, "203.0.113.7").statusCode(), "client .7 is over its limit");
        assertEquals(200, health(port, "Bearer " + API_KEY, "203.0.113.8").statusCode(), "client .8 is not");
    }
}
