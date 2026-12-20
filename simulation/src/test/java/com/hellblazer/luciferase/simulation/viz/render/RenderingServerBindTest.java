/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz.render;

import com.hellblazer.luciferase.common.time.Clock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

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
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Where the rendering server listens (Luciferase-8znoq.67, Luciferase-8znoq.68).
 * <p>
 * The listener binds loopback unless {@code bindHost} is configured, and a TLS listener binds the port
 * and host of the configuration like a plain one. The bound address is read from the open server socket,
 * so these tests fail if the configuration and the socket disagree. A test that needs a second, non-loopback
 * address on this machine says so through an assumption; the tests that need none always run.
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
        var machine = nonLoopbackAddress();
        assumeTrue(machine != null, "this machine has no non-loopback IPv4 address to probe");
        server = start(RenderingServerConfig.testing());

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
        assertEquals(200, healthStatus("http://127.0.0.1:" + server.port() + "/api/health", null));

        var machine = nonLoopbackAddress();
        if (machine != null) {
            assertEquals(200, healthStatus("http://" + machine.getHostAddress() + ":" + server.port() + "/api/health", null),
                         "a wildcard listener answers on the machine address " + machine);
        }
    }

    // ----- TLS listener -----

    @Test
    void tlsServer_listensOnTheConfiguredPortAndHost() throws Exception {
        var keystore = TestTlsKeystore.generate(tempDir, Clock.system());
        var security = new SecurityConfig(null, false, true, keystore.path().toString(),
                                          keystore.password(), keystore.password(), false, 0);
        int chosenPort = -1;
        RuntimeException last = null;
        for (int attempt = 0; attempt < START_ATTEMPTS && server == null; attempt++) {
            chosenPort = freeLoopbackPort();
            var candidate = new RenderingServer(withSecurity(RenderingServerConfig.testing(), security, chosenPort));
            try {
                candidate.start();
                server = candidate;
            } catch (RuntimeException e) {
                last = e;   // another process took the port between the probe and the bind
            }
        }
        if (server == null) {
            throw last;
        }

        assertEquals(chosenPort, server.port(), "the TLS listener must use the configured port, not a random one");
        var bound = server.boundAddress();
        assertNotNull(bound);
        assertEquals(chosenPort, bound.getPort());
        assertTrue(bound.getAddress().isLoopbackAddress(), "a TLS listener binds loopback by default: " + bound);
        assertEquals(200, healthStatus("https://127.0.0.1:" + chosenPort + "/api/health", trustAll()));
    }

    // ----- helpers -----

    private static RenderingServerConfig withSecurity(RenderingServerConfig base, SecurityConfig security, int port) {
        return new RenderingServerConfig(port, base.upstreams(), base.regionLevel(), security, base.cache(),
                                         base.build(), base.maxEntitiesPerRegion(), base.streaming(),
                                         base.performance(), base.worldMin(), base.worldMax());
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
