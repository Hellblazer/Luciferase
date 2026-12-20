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

import com.hellblazer.luciferase.common.grpc.GrpcCredentialFactory;
import com.hellblazer.luciferase.common.grpc.ServerReverifyingInterceptor;
import com.hellblazer.luciferase.common.time.Clock;
import io.grpc.ChannelCredentials;
import io.grpc.ForwardingChannelBuilder2;
import io.grpc.Grpc;
import io.grpc.ManagedChannel;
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
 * them: protocols are fixed at {@code TLSv1.3} and {@code TLSv1.2}, with gRPC's HTTP/2 cipher suites. The pin
 * matters when a JVM is configured to enable older protocols; on a default JDK it names what the JDK already offers.
 *
 * <p><b>Revocation, and how long a departed server stays trusted.</b> There is no revocation except leaving the
 * active view, and a member's certificate stays valid until the {@code validFor} it was minted with ends, for as long as
 * the member is active. What a departed member can still do depends on the side.
 * <ul>
 *   <li><b>Server side, immediate.</b> The interceptor runs on every call, so a server rejects a departed client's
 *       next call at once.</li>
 *   <li><b>Client side, the next call.</b> A channel built here re-runs the client's verifier over the certificate of
 *       the server that last answered ({@link ServerReverifyingInterceptor}) before each call is sent. A server that
 *       left the view is refused with {@code UNAVAILABLE} and nothing is sent to it, whether or not that server closes
 *       the connection; the channel is then put to idle and every call is refused for two seconds, so the following
 *       dial is past the TLS session timeout and its handshake verifies whatever answers. An open stream is rechecked on its messages once per second. The bound does not
 *       rely on the server's cooperation. The first call on a new connection has no remembered certificate; that
 *       connection was verified at its handshake.</li>
 *   <li><b>Connection age, as well.</b> A server built here closes each connection after
 *       {@link #DEFAULT_MAX_CONNECTION_AGE} (five minutes, with about 10% jitter added by gRPC), then allows
 *       {@link #DEFAULT_MAX_CONNECTION_AGE_GRACE} (30 seconds) for calls in flight. A stream therefore ends with
 *       {@code UNAVAILABLE} after at most about 5.5 minutes plus jitter, and the caller must restart it; nothing in
 *       this module reconnects a stream.</li>
 *   <li><b>Cost of the one-second client session timeout.</b> JDK session resumption skips the trust manager, so a
 *       client keeps its TLS sessions for one second only (the shortest the JDK takes). Every reconnect more than a
 *       second after the last pays a full Ed25519 handshake and one verifier call.</li>
 * </ul>
 * Credentials that hold PEM bytes, or no key manager and trust manager, take the standard gRPC path, without the
 * protocol pin and the connection age; the credentials of {@code GrpcCredentialFactory} never take that path. A
 * channel gets the re-verifying interceptor whenever its credentials carry a server verifier, on either path.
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

    /** How long a client keeps a TLS session: the shortest the JDK takes (0 means unlimited). */
    static final int SESSION_TIMEOUT_SECONDS = 1;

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
                                       .sessionTimeout(SESSION_TIMEOUT_SECONDS);
            return reverifying(NettyChannelBuilder.forTarget(target)
                                                  .sslContext(build(GrpcSslContexts.configure(ssl, SslProvider.JDK)
                                                                                   .protocols(PROTOCOLS))),
                               credentials);
        }
        return reverifying(Grpc.newChannelBuilder(target, credentials), credentials);
    }

    /**
     * Installs the interceptor that re-verifies the server before each call when the credentials verify the server,
     * and hands it the channel when the builder builds one.
     */
    private static ManagedChannelBuilder<?> reverifying(ManagedChannelBuilder<?> builder, ChannelCredentials credentials) {
        var verifier = GrpcCredentialFactory.serverVerifier(credentials);
        if (verifier.isEmpty()) {
            return builder;
        }
        var interceptor = new ServerReverifyingInterceptor(verifier.get(), Clock.system(),
                                                           ServerReverifyingInterceptor.DEFAULT_STREAM_RECHECK_NANOS,
                                                           Duration.ofSeconds(SESSION_TIMEOUT_SECONDS + 1).toNanos());
        return new BindingBuilder(builder.intercept(interceptor), interceptor);
    }

    /** A channel builder that gives the channel it builds to the interceptor, so the interceptor can drop connections. */
    private static final class BindingBuilder extends ForwardingChannelBuilder2<BindingBuilder> {
        private final ManagedChannelBuilder<?>      delegate;
        private final ServerReverifyingInterceptor  interceptor;

        BindingBuilder(ManagedChannelBuilder<?> delegate, ServerReverifyingInterceptor interceptor) {
            this.delegate = delegate;
            this.interceptor = interceptor;
        }

        @Override
        protected ManagedChannelBuilder<?> delegate() {
            return delegate;
        }

        @Override
        public ManagedChannel build() {
            var channel = delegate.build();
            interceptor.bind(channel);
            return channel;
        }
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
