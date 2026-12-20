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
                                  "http://127.1.2.3:9", "http://[::1]:8080", "http://[::ffff:127.0.0.1]:8080")) {
            assertAccepted(upgrade(port, origin, null), origin);
        }
    }

    @Test
    void keylessServer_refusesABrowserOriginThatIsNotLoopbackOrListed() throws Exception {
        var port = start(keyless()).port();

        for (var origin : List.of("http://evil.example", "https://evil.example:443", "null",
                                  "http://localhost.evil.example", "http://127.0.0.1.evil.example",
                                  "http://10.0.0.5:8080", "file://", "ftp://localhost", "not an origin",
                                  // forms a browser never sends, or that name another address
                                  "http://localhost/x", "http://anything@localhost", "http://localhost?q", "http://localhost#f",
                                  "HTTP://localhost", "http://localhost.", "http://[::1]x", "http://[::ffff:8.8.8.8]",
                                  "http://2130706433", "http://0x7f.1", "http://127.1", "http://[::1")) {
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

    /** A rebinding page's Origin and Host both carry its own name: the Host check refuses it as well as the Origin check. */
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
        assertAccepted(upgrade(port, "http://localhost:" + port, "localhost:" + port),
                       "same origin as the Host the request names");
        assertAccepted(upgrade(port, null, null), "no Origin");
    }

    /** A proxy that passes the public name in Host: the name is listed, so it is admitted and so is its own origin. */
    @Test
    void keyedServer_behindAProxyThatPassesThePublicHost_admitsTheListedPublicOrigin() throws Exception {
        var port = start(keyed().withAllowedOrigins(List.of("https://app.example"))).port();

        assertAccepted(upgrade(port, "https://app.example", "app.example"), "listed public origin, public Host");
        assertRefused(upgrade(port, "https://evil.example", "app.example"), "another origin through the same Host");
        assertRefused(upgrade(port, "https://evil.example", "evil.example"), "an unlisted name in Host");
    }

    /**
     * Pins that the refusal happens before the upgrade: the answer is a plain 403 with no Sec-WebSocket-Protocol
     * header, so nothing the client offered is echoed. It does not pin the explicit header reset in the handler,
     * which only matters if the refusal ever moves after Javalin has chosen a sub-protocol.
     */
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
        assertEquals("10.0.0.1", addresses.clientAddress("10.0.0.1", "203.0.113.7:5678"), "ip:port is not an address");
    }

    @Test
    void clientAddress_comparesIpv6ByValue() {
        var addresses = new ClientAddresses(List.of("::1"));

        assertEquals("2001:db8:0:0:0:0:0:5", addresses.clientAddress("0:0:0:0:0:0:0:1", "2001:db8::5"));
    }

    @Test
    void config_refusesATrustedProxyThatIsNotAnAddressLiteral() {
        for (var bad : List.of("proxy.example", "10.0.0.0/8", "*", "", "10.0.0", "127.1", "2130706433", "[::1]",
                               "fe80::1%eth0", "999.1.1.1", "1.2.3.4:5678", "ab:cd")) {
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

    // ─────────── Address literals: nothing is resolved ───────────

    @Test
    void normalize_acceptsOnlyLiterals_andNeverTreatsANameAsOne() {
        assertEquals("127.0.0.1", ClientAddresses.normalize("127.0.0.1"));
        assertEquals("0:0:0:0:0:0:0:1", ClientAddresses.normalize("::1"));
        assertEquals("127.0.0.1", ClientAddresses.normalize("::ffff:127.0.0.1"), "an IPv4-mapped address is its IPv4 address");
        assertEquals("203.0.113.7", ClientAddresses.normalize(" 203.0.113.7 "));
        // None of these is a literal, so none can reach a resolver: the answer is null, not a lookup result.
        for (var notLiteral : List.of("localhost", "proxy.example", "999.1.1.1", "1.2.3.4:5678", "ab:cd", "10.0.0", "127.1",
                                      "2130706433", "0x7f.1", "[::1]", "fe80::1%eth0", "fe80::1%1", "", " ", "1.2.3.4.5")) {
            assertNull(ClientAddresses.normalize(notLiteral), "'" + notLiteral + "'");
        }
        assertNull(ClientAddresses.normalize(null));
    }

    /** A peer that is not a plain literal is never a trusted proxy, and asking about it does not throw. */
    @Test
    void clientAddress_peerThatIsNotALiteral_isNeverTrusted_andDoesNotThrow() {
        var addresses = new ClientAddresses(List.of("10.0.0.1", "::1"));

        for (var peer : List.of("fe80::1%eth0", "not an address", "[::1]", "", "localhost", "10.0.0.1:443")) {
            assertEquals(peer, addresses.clientAddress(peer, "203.0.113.7"), "'" + peer + "'");
        }
        assertEquals("203.0.113.7", addresses.clientAddress("0:0:0:0:0:0:0:1", "203.0.113.7"), "control: a listed literal is trusted");
    }

    // ─────────── X-Forwarded-For on more than one line ───────────

    private HttpResponse<String> healthWithLines(int port, String... forwardedLines) throws Exception {
        var request = HttpRequest.newBuilder().uri(URI.create("http://127.0.0.1:" + port + "/api/health"))
                                 .header("Authorization", "Bearer " + API_KEY).GET();
        for (var line : forwardedLines) {
            request.header("X-Forwarded-For", line);   // header(), not setHeader(): each call adds a line
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /**
     * A proxy that adds its own line instead of appending to the client's (HAProxy's {@code option forwardfor})
     * leaves the client's forged line first. Every line is read and the right-most entry counts.
     */
    @Test
    void trustedProxy_aForgedFirstLineDoesNotChooseTheKey_whenTheProxyAddsItsOwnLine() throws Exception {
        var port = start(keyed().withTrustedProxies(List.of("127.0.0.1"))).port();
        lockOutClient(port, "203.0.113.7");

        assertEquals(429, healthWithLines(port, "198.51.100.1", "203.0.113.7").statusCode(),
                     "the proxy's own, later line names the client that is locked out");
        assertEquals(200, healthWithLines(port, "203.0.113.7", "203.0.113.8").statusCode(),
                     "and a different last line is a different client, whatever came first");
    }

    /** Close-frame text the server sent after a ticketless upgrade that carried the given forwarded lines. */
    private static String upgradeWithForwardedLines(int port, String... forwardedLines) throws IOException {
        try (var socket = new Socket(InetAddress.getLoopbackAddress(), port)) {
            socket.setSoTimeout(500);
            var request = new StringBuilder("GET /ws/render HTTP/1.1\r\nHost: localhost:").append(port).append("\r\n")
                .append("Upgrade: websocket\r\nConnection: Upgrade\r\n")
                .append("Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n");
            for (var line : forwardedLines) {
                request.append("X-Forwarded-For: ").append(line).append("\r\n");
            }
            request.append("\r\n");
            socket.getOutputStream().write(request.toString().getBytes(StandardCharsets.US_ASCII));
            var seen = new ByteArrayOutputStream();
            var buffer = new byte[4096];
            var deadline = System.nanoTime() + 10_000_000_000L;
            while (System.nanoTime() < deadline) {
                try {
                    int n = socket.getInputStream().read(buffer);
                    if (n < 0) {
                        break;
                    }
                    seen.write(buffer, 0, n);
                } catch (java.net.SocketTimeoutException idle) {
                    // nothing yet; the loop checks the deadline
                }
                var text = seen.toString(StandardCharsets.ISO_8859_1);
                if (text.contains("Too many failed") || text.contains("Unauthorized")) {
                    return text;
                }
            }
            return seen.toString(StandardCharsets.ISO_8859_1);
        }
    }

    @Test
    void trustedProxy_webSocketLockoutReadsEveryForwardedLine() throws Exception {
        var port = start(keyed().withTrustedProxies(List.of("127.0.0.1"))).port();
        lockOutClient(port, "203.0.113.7");

        assertTrue(upgradeWithForwardedLines(port, "198.51.100.1", "203.0.113.7").contains("Too many failed"),
                   "the locked-out client is recognised through a forged first line");
        assertTrue(upgradeWithForwardedLines(port, "203.0.113.8").contains("Unauthorized"),
                   "control: another client is merely unauthorized");
        assertTrue(upgradeWithForwardedLines(port).contains("Unauthorized"),
                   "control: no header, the peer address, which is not locked out");
    }

    // ─────────── Logging of values a client chose ───────────

    @Test
    void forLog_boundsTheLength_andReplacesControlCharacters() {
        assertEquals("-", ClientAddresses.forLog(null));
        assertEquals("http://x.example", ClientAddresses.forLog("http://x.example"));
        assertEquals("a?b?c?d", ClientAddresses.forLog("a\tb\nc\u0000d"));
        assertEquals("a?b", ClientAddresses.forLog("a\u2028b"), "a line separator is replaced too");
        var bounded = ClientAddresses.forLog("x".repeat(500));
        assertEquals(83, bounded.length());
        assertTrue(bounded.endsWith("..."));
    }

    /** The WARN for a refused origin is written for the first refusal and every 100th, with the value bounded. */
    @Test
    void originRefusals_areLoggedFirstAndEveryHundredth_withTheValueBounded() throws Exception {
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(RenderingServer.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var port = start(keyless()).port();
            var longOrigin = "http://evil.example/" + "x".repeat(300);
            for (int i = 0; i < 250; i++) {
                assertRefused(upgrade(port, i == 0 ? longOrigin : "http://evil.example", null), "refusal " + i);
            }
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }

        var warnings = appender.list.stream()
                               .filter(e -> e.getLevel() == ch.qos.logback.classic.Level.WARN)
                               .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                               .filter(m -> m.contains("origin not admitted")).toList();
        assertEquals(3, warnings.size(), "refusals 1, 100 and 200 of 250: " + warnings);
        assertTrue(warnings.get(0).length() < 200, "the 320-character origin is cut: " + warnings.get(0).length());
        assertTrue(warnings.get(0).contains("..."), warnings.get(0));
    }
}
