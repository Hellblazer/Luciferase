/*
 * Copyright (c) 2026 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program.  If not,
 * see <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.lucien.distributed;

import io.grpc.ChannelCredentials;
import io.grpc.Grpc;
import io.grpc.ManagedChannelBuilder;
import io.grpc.ServerBuilder;
import io.grpc.ServerCredentials;
import io.grpc.TlsChannelCredentials;
import io.grpc.TlsServerCredentials;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslContextBuilder;
import io.grpc.netty.shaded.io.netty.handler.ssl.SslProvider;

import javax.net.ssl.SSLException;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/**
 * Builds gRPC servers and channels for the ghost and balance services, running TLS on the JDK's TLS provider.
 *
 * <p>Why not {@code Grpc.newServerBuilderForPort(port, credentials)}. That path runs TLS on grpc-netty-shaded's bundled
 * BoringSSL, which cannot present an Ed25519 certificate from a {@code javax.net.ssl.KeyManager}: it maps the
 * handshake to RSA or EC key types only, finds no key, and fails the handshake with {@code TLSV1_ALERT_INTERNAL_ERROR}
 * on both sides. A Delos member certificate is Ed25519: {@code FirefliesGrpcSecurity.forMember} requests
 * {@code SignatureAlgorithm.DEFAULT}, and Delos offers Ed25519, Ed448 and BLS12-381, no EC. The JDK's provider
 * supports Ed25519 in TLS 1.3. The credentials stay gRPC's portable {@link TlsServerCredentials} and
 * {@link TlsChannelCredentials} (from {@code GrpcCredentialFactory}); this class only reads their key and trust
 * managers (and, for a server, the client-auth mode) into a JDK-provider netty {@code SslContext}.
 *
 * <p><b>What is carried over.</b> {@link TlsServerCredentials} and {@link TlsChannelCredentials} hold either PEM
 * bytes or key managers, never both (setting one clears the other), plus trust managers or root certificates and, for a
 * server, the client-auth mode. This class reads exactly the key managers, trust managers and client-auth mode, so
 * nothing the credentials carry is dropped on this path. They carry no protocol or cipher settings, so this class sets
 * them: protocols are fixed at {@code TLSv1.3} and {@code TLSv1.2}, with gRPC's HTTP/2 cipher suites. Credentials that
 * hold PEM bytes, or no key manager and trust manager, take the standard gRPC path unchanged, without the protocol pin
 * and the connection age below; the credentials of {@code GrpcCredentialFactory} never take that path.
 *
 * <p><b>Re-handshake.</b> A client checks the server's certificate only when a connection is made. A server built
 * here therefore closes each connection after {@link #DEFAULT_MAX_CONNECTION_AGE}, with a grace period for calls in
 * flight, so the next call dials again and the client verifies the server again. The client keeps its TLS sessions for
 * one second only: JDK session resumption skips the trust manager, and a resumed connection would otherwise carry the
 * first verification for as long as the session cache keeps it (a day by default). A server whose member has left the
 * view or whose certificate has expired is dropped within about the connection age instead of staying pinned for as long as
 * keepalives hold the connection open. Server-side verification of the client is not affected: the interceptor runs
 * on every call.
 *
 * <p>Unmeasured: the throughput of the JDK's {@code SSLEngine} against BoringSSL on the larger sync messages (up to
 * the 4 MiB inbound bound).
 *
 * @author hal.hildebrand
 */
public final class TlsTransport {

    /** How long a server connection lives before it is closed so the client re-handshakes. */
    public static final Duration DEFAULT_MAX_CONNECTION_AGE = Duration.ofMinutes(5);

    /** How long a connection past its age may finish the calls already in flight. */
    public static final Duration DEFAULT_MAX_CONNECTION_AGE_GRACE = Duration.ofSeconds(30);

    /** The only protocol versions either side offers. */
    static final String[] PROTOCOLS = { "TLSv1.3", "TLSv1.2" };

    private TlsTransport() {
    }

    /**
     * @param port        the port to bind; 0 picks a free port
     * @param credentials server credentials from {@code GrpcCredentialFactory}
     */
    public static ServerBuilder<?> serverBuilder(int port, ServerCredentials credentials) {
        return serverBuilder(port, credentials, DEFAULT_MAX_CONNECTION_AGE, DEFAULT_MAX_CONNECTION_AGE_GRACE);
    }

    /**
     * @param maxConnectionAge      how long a connection lives before the server closes it so the client verifies
     *                              the server again; applied only on the key-manager path
     * @param maxConnectionAgeGrace how long calls in flight may finish after that
     * @see #serverBuilder(int, ServerCredentials)
     */
    public static ServerBuilder<?> serverBuilder(int port, ServerCredentials credentials, Duration maxConnectionAge,
                                                 Duration maxConnectionAgeGrace) {
        Objects.requireNonNull(credentials, "credentials");
        Objects.requireNonNull(maxConnectionAge, "maxConnectionAge");
        Objects.requireNonNull(maxConnectionAgeGrace, "maxConnectionAgeGrace");
        if (credentials instanceof TlsServerCredentials tls && tls.getKeyManagers().size() == 1
            && tls.getTrustManagers().size() == 1) {
            var ssl = SslContextBuilder.forServer(tls.getKeyManagers().getFirst())
                                       .trustManager(tls.getTrustManagers().getFirst())
                                       .clientAuth(clientAuth(tls.getClientAuth()));
            return NettyServerBuilder.forPort(port)
                                     .sslContext(build(GrpcSslContexts.configure(ssl, SslProvider.JDK)
                                                                      .protocols(PROTOCOLS)))
                                     .maxConnectionAge(maxConnectionAge.toNanos(), TimeUnit.NANOSECONDS)
                                     .maxConnectionAgeGrace(maxConnectionAgeGrace.toNanos(), TimeUnit.NANOSECONDS);
        }
        return Grpc.newServerBuilderForPort(port, credentials);
    }

    /**
     * @param target      the endpoint, {@code host:port}
     * @param credentials channel credentials from {@code GrpcCredentialFactory}
     */
    public static ManagedChannelBuilder<?> channelBuilder(String target, ChannelCredentials credentials) {
        Objects.requireNonNull(credentials, "credentials");
        if (credentials instanceof TlsChannelCredentials tls && tls.getKeyManagers().size() == 1
            && tls.getTrustManagers().size() == 1) {
            // No endpoint-identification algorithm: the dialed host is not a trust principal (a member certificate
            // names a cryptographic identity, not an address); the trust manager decides (RDR-023).
            var ssl = SslContextBuilder.forClient()
                                       .keyManager(tls.getKeyManagers().getFirst())
                                       .trustManager(tls.getTrustManagers().getFirst())
                                       .endpointIdentificationAlgorithm(null)
                                       // A resumed session skips the trust manager, so a client that redials a server
                                       // would not verify it again. One second is the shortest lifetime the JDK takes.
                                       .sessionTimeout(1);
            return NettyChannelBuilder.forTarget(target)
                                      .sslContext(build(GrpcSslContexts.configure(ssl, SslProvider.JDK)
                                                                       .protocols(PROTOCOLS)));
        }
        return Grpc.newChannelBuilder(target, credentials);
    }

    private static ClientAuth clientAuth(TlsServerCredentials.ClientAuth clientAuth) {
        return switch (clientAuth) {
            case NONE -> ClientAuth.NONE;
            case OPTIONAL -> ClientAuth.OPTIONAL;
            case REQUIRE -> ClientAuth.REQUIRE;
        };
    }

    private static io.grpc.netty.shaded.io.netty.handler.ssl.SslContext build(SslContextBuilder builder) {
        try {
            return builder.build();
        } catch (SSLException e) {
            throw new IllegalStateException("Unable to build the TLS context from the supplied credentials", e);
        }
    }
}
