/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.render;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.common.time.Clock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Where the rendering server listens (Luciferase-8znoq.67, Luciferase-8znoq.68).
 * <p>
 * The listener binds loopback unless {@code bindHost} is configured, and a TLS listener binds the port
 * and host of the configuration like a plain one. The bound address is read from the open server socket,
 * so these tests fail if the configuration and the socket disagree. A check that needs a second, non-loopback
 * address on this machine runs when the machine has one; every test runs, and asserts something, on every machine.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class RenderingServerBindTest {

    private static final int START_ATTEMPTS = 5;

    @TempDir
    Path tempDir;

    private RenderingServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop();
        }
    }

    // ----- configuration -----

    @Test
    void bindHostDefaultsToLoopback() {
        var config = RenderingServerConfig.testing();
        assertNull(config.bindHost());
        assertEquals(RenderingServerConfig.DEFAULT_BIND_HOST, config.effectiveBindHost());
        assertFalse(config.exposedBeyondLoopback());
        assertTrue(InetAddress.getLoopbackAddress().isLoopbackAddress());
    }

    @Test
    void blankBindHostIsTheDefault() {
        var config = RenderingServerConfig.testing().withBindHost("   ");
        assertNull(config.bindHost());
        assertEquals(RenderingServerConfig.DEFAULT_BIND_HOST, config.effectiveBindHost());
    }

    @Test
    void configuredBindHostIsUsedAndExposesTheServer() {
        var wildcard = RenderingServerConfig.testing().withBindHost(RenderingServerConfig.WILDCARD_BIND_HOST);
        assertEquals("0.0.0.0", wildcard.effectiveBindHost());
        assertTrue(wildcard.exposedBeyondLoopback(), "the wildcard address accepts other machines");

        var loopbackByName = RenderingServerConfig.testing().withBindHost("localhost");
        assertFalse(loopbackByName.exposedBeyondLoopback());
    }

    @Test
    void withBindHostKeepsEveryOtherField() {
        var base = RenderingServerConfig.testing();
        var copy = base.withBindHost("127.0.0.1");
        assertEquals(base.port(), copy.port());
        assertEquals(base.regionLevel(), copy.regionLevel());
        assertEquals(base.security(), copy.security());
        assertEquals(base.maxEntitiesPerRegion(), copy.maxEntitiesPerRegion());
        assertEquals(base.worldMax(), copy.worldMax());
        assertEquals("127.0.0.1", copy.bindHost());
    }

    // ----- plain listener -----

    @Test
    void defaultServer_listensOnLoopbackOnly() throws Exception {
        server = start(RenderingServerConfig.testing());

        var bound = server.boundAddress();
        assertNotNull(bound);
        assertTrue(bound.getAddress().isLoopbackAddress(), "bound to " + bound);
        assertFalse(bound.getAddress().isAnyLocalAddress(), "must not be the wildcard: " + bound);
        assertEquals(server.port(), bound.getPort());
        assertEquals(200, healthStatus("http://127.0.0.1:" + server.port() + "/api/health", null));
    }

    @Test
    void loopbackServer_refusesConnectionsOnAMachineAddress() throws Exception {
        server = start(RenderingServerConfig.testing());

        // What the socket is bound to decides this on every machine, so it is asserted unconditionally.
        var bound = server.boundAddress();
        assertTrue(bound.getAddress().isLoopbackAddress() && !bound.getAddress().isAnyLocalAddress(),
                   "a default listener is bound to one loopback address: " + bound);
        // A machine address to probe exists only where the host has a non-loopback IPv4 interface. Without one the
        // probe cannot run, and the report says skipped, not passed.
        var machine = nonLoopbackAddress();
        assumeTrue(machine != null, "this host has no non-loopback IPv4 address to probe; only the bound address was checked");
        assertThrows(IOException.class, () -> {
            try (var socket = new Socket()) {
                socket.connect(new InetSocketAddress(machine, server.port()), 2_000);
            }
        }, "a loopback listener must refuse a connection to " + machine + ":" + server.port());
    }

    @Test
    void configuredWildcard_listensOnEveryInterface() throws Exception {
        server = start(RenderingServerConfig.testing().withBindHost(RenderingServerConfig.WILDCARD_BIND_HOST));

        var bound = server.boundAddress();
        assertNotNull(bound);
        assertTrue(bound.getAddress().isAnyLocalAddress(), "bound to " + bound);
        // A TCP connect to loopback proves the listener takes it; it cannot be shadowed into a false answer.
        try (var socket = new Socket()) {
            socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), server.port()), 2_000);
        }
        // The HTTP answer must come from this server, not from another process that holds 127.0.0.1:port ahead of
        // the wildcard listener (macOS lets a more specific bind shadow it): /api/info names the port and version.
        var machine = nonLoopbackAddress();
        var host = machine != null ? machine.getHostAddress() : "127.0.0.1";
        var body = healthBody("http://" + host + ":" + server.port() + "/api/info");
        assertTrue(body.contains("\"port\":" + server.port()) && body.contains("\"version\""),
                   "a wildcard listener answers on " + host + ", and the answer is this server's: " + body);
    }

    // ----- TLS listener -----

    @Test
    void tlsServer_listensOnTheConfiguredPortAndHost() throws Exception {
        var keystore = TestTlsKeystore.generate(tempDir, Clock.system());
        var security = tlsSecurity(null, keystore);
        server = startOnAFreePort(port -> withSecurity(RenderingServerConfig.testing(), security, port));

        int chosenPort = server.port();
        var bound = server.boundAddress();
        assertNotNull(bound);
        assertEquals(chosenPort, bound.getPort(), "the TLS listener must use the configured port, not a random one");
        assertTrue(bound.getAddress().isLoopbackAddress(), "a TLS listener binds loopback by default: " + bound);
        assertEquals(200, healthStatus("https://127.0.0.1:" + chosenPort + "/api/health", trustAll()));
    }

    // ----- exposure warnings (a non-loopback bind) -----

    private static final String NO_KEY = "no API key";
    private static final String NO_TLS = "without TLS";

    /**
     * Start with a log capture on RenderingServer and return the WARN messages the successful start logged. An attempt
     * that fails at the bind has already logged its warnings, so the capture is emptied before each attempt.
     */
    private List<String> warningsWhileStarting(IntFunction<RenderingServerConfig> config) {
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(RenderingServer.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            server = startOnAFreePort(port -> {
                appender.list.clear();
                return config.apply(port);
            });
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
        return appender.list.stream()
                            .filter(e -> e.getLevel() == Level.WARN)
                            .map(ILoggingEvent::getFormattedMessage)
                            .toList();
    }

    @Test
    void wildcardBind_withNoKeyAndNoTls_warnsOfEachOnItsOwn() throws Exception {
        List<String> warnings;
        // The first start attempt gets a port this test holds, so it fails at the bind and is retried, as it does
        // when another process takes a probed port. A failed attempt has already logged its warnings.
        try (var held = new ServerSocket(0, 1, InetAddress.getByName(RenderingServerConfig.WILDCARD_BIND_HOST))) {
            var attempts = new AtomicInteger();
            warnings = warningsWhileStarting(port -> withPort(
                RenderingServerConfig.testing().withBindHost(RenderingServerConfig.WILDCARD_BIND_HOST),
                attempts.getAndIncrement() == 0 ? held.getLocalPort() : port));
            assertTrue(attempts.get() > 1, "the held port must have failed the first attempt");
        }

        assertEquals(1, warnings.stream().filter(w -> w.contains(NO_KEY)).count(), "one warning names the missing key: " + warnings);
        assertEquals(1, warnings.stream().filter(w -> w.contains(NO_TLS)).count(), "one warning names the missing TLS: " + warnings);
        assertEquals(2, warnings.stream().filter(w -> w.contains("0.0.0.0")).count(), "and each names the address: " + warnings);
        assertFalse(warnings.stream().anyMatch(w -> w.contains(NO_KEY) && w.contains(NO_TLS)), "they are two messages, not one");
    }

    @Test
    void wildcardBind_withAKeyAndNoTls_warnsOfTheMissingTlsAndNamesTheKey() {
        var security = new SecurityConfig("k", false, false, null, null, null, false, 0);
        var warnings = warningsWhileStarting(port -> withSecurity(
            RenderingServerConfig.testing().withBindHost(RenderingServerConfig.WILDCARD_BIND_HOST), security, port));

        assertFalse(warnings.stream().anyMatch(w -> w.contains(NO_KEY)), "a key is set, so no warning about one: " + warnings);
        var tls = warnings.stream().filter(w -> w.contains(NO_TLS)).toList();
        assertEquals(1, tls.size(), warnings.toString());
        assertTrue(tls.get(0).contains("API key"), "the warning says the key travels in clear text: " + tls.get(0));
    }

    @Test
    void wildcardBind_withTlsAndNoKey_warnsOfTheMissingKeyOnly() throws Exception {
        var keystore = TestTlsKeystore.generate(tempDir, Clock.system());
        var security = tlsSecurity(null, keystore);
        var warnings = warningsWhileStarting(port -> withSecurity(
            RenderingServerConfig.testing().withBindHost(RenderingServerConfig.WILDCARD_BIND_HOST), security, port));

        assertEquals(1, warnings.stream().filter(w -> w.contains(NO_KEY)).count(), warnings.toString());
        assertFalse(warnings.stream().anyMatch(w -> w.contains(NO_TLS)), "TLS is on: " + warnings);
    }

    @Test
    void loopbackBind_warnsOfNothing() {
        var warnings = warningsWhileStarting(port -> withPort(RenderingServerConfig.testing(), port));

        assertFalse(warnings.stream().anyMatch(w -> w.contains(NO_KEY) || w.contains(NO_TLS)),
                    "a listener only this machine can reach needs neither: " + warnings);
    }

    // ----- helpers -----

    private static RenderingServerConfig withSecurity(RenderingServerConfig base, SecurityConfig security, int port) {
        return new RenderingServerConfig(port, base.upstreams(), base.regionLevel(), security, base.cache(),
                                         base.build(), base.maxEntitiesPerRegion(), base.streaming(),
                                         base.performance(), base.worldMin(), base.worldMax(), base.bindHost(),
                                         base.allowedOrigins());
    }

    private static RenderingServerConfig withPort(RenderingServerConfig base, int port) {
        return new RenderingServerConfig(port, base.upstreams(), base.regionLevel(), base.security(), base.cache(),
                                         base.build(), base.maxEntitiesPerRegion(), base.streaming(),
                                         base.performance(), base.worldMin(), base.worldMax(), base.bindHost(),
                                         base.allowedOrigins());
    }

    private static SecurityConfig tlsSecurity(String apiKey, TestTlsKeystore keystore) {
        return new SecurityConfig(apiKey, false, true, keystore.path().toString(),
                                  keystore.password(), keystore.password(), false, 0);
    }

    /** Start on a port that was free a moment ago, trying again when another process takes it first. */
    private static RenderingServer startOnAFreePort(IntFunction<RenderingServerConfig> config) {
        RuntimeException last = null;
        for (int attempt = 0; attempt < START_ATTEMPTS; attempt++) {
            int chosen;
            try {
                chosen = freeLoopbackPort();
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            var candidate = new RenderingServer(config.apply(chosen));
            try {
                candidate.start();
                return candidate;
            } catch (RuntimeException e) {
                last = e;   // another process took the port between the probe and the bind
            }
        }
        throw last;
    }

    private static RenderingServer start(RenderingServerConfig config) {
        var started = new RenderingServer(config);
        started.start();
        return started;
    }

    /** A port that was free on loopback a moment ago; callers retry if the bind then fails. */
    private static int freeLoopbackPort() throws IOException {
        try (var probe = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return probe.getLocalPort();
        }
    }

    private static InetAddress nonLoopbackAddress() throws IOException {
        for (var nic : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!nic.isUp() || nic.isLoopback() || nic.isVirtual()) {
                continue;
            }
            for (var address : Collections.list(nic.getInetAddresses())) {
                if (address instanceof Inet4Address && !address.isLoopbackAddress() && !address.isLinkLocalAddress()) {
                    return address;
                }
            }
        }
        return null;
    }

    private static String healthBody(String url) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder().uri(URI.create(url)).timeout(java.time.Duration.ofSeconds(10)).GET().build();
            return client.send(request, HttpResponse.BodyHandlers.ofString()).body();
        }
    }

    private static int healthStatus(String url, Supplier<SSLContext> tls) throws Exception {
        var builder = HttpClient.newBuilder();
        if (tls != null) {
            builder.sslContext(tls.get());
        }
        try (var client = builder.build()) {
            var request = HttpRequest.newBuilder().uri(URI.create(url)).timeout(java.time.Duration.ofSeconds(10)).GET().build();
            return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
        }
    }

    private static Supplier<SSLContext> trustAll() {
        return () -> {
            try {
                var trustManagers = new TrustManager[]{new X509TrustManager() {
                    public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                    public void checkClientTrusted(X509Certificate[] certs, String authType) { }
                    public void checkServerTrusted(X509Certificate[] certs, String authType) { }
                }};
                var context = SSLContext.getInstance("TLS");
                context.init(null, trustManagers, new SecureRandom());
                return context;
            } catch (java.security.GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        };
    }
}
