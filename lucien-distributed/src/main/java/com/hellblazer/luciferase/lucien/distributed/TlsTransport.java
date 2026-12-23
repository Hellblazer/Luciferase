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

import com.hellblazer.luciferase.lucien.internal.TimingClocks;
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
 * <p><b>Revocation, and how long a departed member stays trusted.</b> There is no revocation except leaving the
 * active view, and a member's certificate stays valid until the {@code validFor} it was minted with ends, for as long
 * as the member is active. Every figure below is counted from the moment the member leaves the active view, which
 * Fireflies decides and this module does not bound.
 * <ul>
 *   <li><b>Server side, a new call:</b> rejected at once; the interceptor runs on every call.</li>
 *   <li><b>Server side, an open stream:</b> {@code PeerAuthInterceptor} verifies each open call's peer again at most
 *       once a second, on the call's messages and on a timer (one task per server, ticking four times a second, running
 *       only while a call is open), and closes the call with {@code UNAUTHENTICATED} when the verifier no longer
 *       vouches. A departed member's open stream is closed within 1.25 seconds, with or without traffic; a message that
 *       arrives inside that window can still be served. The interceptor does this on every server, so it holds on a
 *       server not built here too. A close that races a handler's own completion shows the handler an
 *       {@code IllegalStateException} on its response observer.</li>
 *   <li><b>Server side, connection age (a connection limit, not part of the window).</b> A server built here closes
 *       each connection after {@link #DEFAULT_MAX_CONNECTION_AGE} (five minutes) and allows
 *       {@link #DEFAULT_MAX_CONNECTION_AGE_GRACE} (30 seconds) for calls in flight. grpc-netty-shaded 1.77.0 draws each
 *       connection's age uniformly between 90% and 110% of the configured age (0.9 plus a random 0 to 0.2, read from
 *       {@code NettyServer}), so a connection closes 4.5 to 5.5 minutes after it opened and a stream still open ends
 *       {@code UNAVAILABLE} between 5 and 6 minutes after the connection opened. Nothing in this module reconnects a
 *       stream.</li>
 *   <li><b>Client side, a new call:</b> a channel built here re-runs the client's verifier over the certificate of the
 *       server the channel's last call went to ({@link ServerReverifyingInterceptor}) before the call is sent. A
 *       server that left the view is refused with {@code UNAVAILABLE}, whether or not that server closes the
 *       connection; a call that races a refusal can still send its stream-creation frame before it is cancelled, and
 *       nothing else is sent. The channel is then put to idle and every call is refused for two seconds, so the
 *       following dial is past the TLS session timeout; the client's cached TLS sessions are invalidated at the
 *       refusal and again at the first call after the hold, so the new connection is a full handshake that verifies
 *       whatever answers.</li>
 *   <li><b>Client side, an open call or stream:</b> one timer task per channel rechecks every open call once a second,
 *       with or without traffic, and cancels it {@code UNAVAILABLE}; the task runs only while a call is open. A
 *       departed server's open streams are therefore cancelled within about a second.</li>
 *   <li><b>Cost of the one-second client session timeout.</b> JDK session resumption skips the trust manager, so a
 *       client keeps its TLS sessions for one second only (the shortest the JDK takes). Every reconnect more than a
 *       second after the last pays a full Ed25519 handshake and one verifier call.</li>
 * </ul>
 *
 * <p><b>Limits of the client check.</b> Each call keeps its own certificate, taken from the transport attributes when
 * gRPC creates its stream (before any header, so a server that answers Trailers-Only or not at all is covered once its
 * stream exists); the pre-call check uses the certificate of the server the channel's last call went to, so use one channel per
 * server (the ghost and balance clients and {@code GrpcBubbleNetworkChannel} do). A call still waiting for a
 * connection, and a connection still in its handshake, are covered by the handshake's verification only. A call that
 * finished before the member left is not undone, and a message already sent is not recalled. A stream whose
 * certificate cannot be read fails closed (see {@link ServerReverifyingInterceptor}).
 *
 * <p>Credentials that hold PEM bytes, or no key manager and trust manager, take the standard gRPC path, without the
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
        return channelBuilder(target, credentials, Clock.system());
    }

    /**
     * @param clock the time source of the client's refusal hold after it refuses a server (a test passes a
     *              {@code TestClock}); the timed recheck of open calls runs on real time
     * @see #channelBuilder(String, ChannelCredentials)
     */
    public static ManagedChannelBuilder<?> channelBuilder(String target, ChannelCredentials credentials, Clock clock) {
        Objects.requireNonNull(credentials, "credentials");
        TimingClocks.requireTiming(clock);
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
            var context = build(GrpcSslContexts.configure(ssl, SslProvider.JDK).protocols(PROTOCOLS));
            return reverifying(NettyChannelBuilder.forTarget(target).sslContext(context), credentials, clock, context);
        }
        return reverifying(Grpc.newChannelBuilder(target, credentials), credentials, clock, null);
    }

    /**
     * Installs the interceptor that re-verifies the server when the credentials verify the server, and hands it the
     * channel when the builder builds one.
     *
     * @param context the client TLS context whose cached sessions a refusal invalidates; null on the standard gRPC path
     */
    private static ManagedChannelBuilder<?> reverifying(ManagedChannelBuilder<?> builder, ChannelCredentials credentials,
                                                        Clock clock,
                                                        io.grpc.netty.shaded.io.netty.handler.ssl.SslContext context) {
        var verifier = GrpcCredentialFactory.serverVerifier(credentials);
        if (verifier.isEmpty()) {
            return builder;
        }
        var interceptor = new ServerReverifyingInterceptor(verifier.get(), clock,
                                                           ServerReverifyingInterceptor.DEFAULT_STREAM_RECHECK_NANOS,
                                                           Duration.ofSeconds(SESSION_TIMEOUT_SECONDS + 1).toNanos(),
                                                           () -> invalidateSessions(context));
        return new BindingBuilder(builder.intercept(interceptor), interceptor, context);
    }

    /** Invalidates every TLS session the client context has cached, so none can be resumed past the trust manager. */
    private static void invalidateSessions(io.grpc.netty.shaded.io.netty.handler.ssl.SslContext context) {
        if (context == null) {
            return;
        }
        var sessions = context.sessionContext();
        if (sessions == null) {
            return;
        }
        var ids = sessions.getIds();
        while (ids.hasMoreElements()) {
            var session = sessions.getSession(ids.nextElement());
            if (session != null) {
                session.invalidate();
            }
        }
    }

    /**
     * The number of TLS sessions a channel builder's client context has cached; zero for a builder that has no
     * context of its own. For tests.
     */
    static int cachedSessions(ManagedChannelBuilder<?> builder) {
        if (!(builder instanceof BindingBuilder binding) || binding.context == null) {
            return 0;
        }
        int count = 0;
        var ids = binding.context.sessionContext().getIds();
        while (ids.hasMoreElements()) {
            ids.nextElement();
            count++;
        }
        return count;
    }

    /** A channel builder that gives the channel it builds to the interceptor, so the interceptor can drop connections. */
    private static final class BindingBuilder extends ForwardingChannelBuilder2<BindingBuilder> {
        private final ManagedChannelBuilder<?>      delegate;
        private final ServerReverifyingInterceptor  interceptor;
        private final io.grpc.netty.shaded.io.netty.handler.ssl.SslContext context;

        BindingBuilder(ManagedChannelBuilder<?> delegate, ServerReverifyingInterceptor interceptor,
                       io.grpc.netty.shaded.io.netty.handler.ssl.SslContext context) {
            this.delegate = delegate;
            this.interceptor = interceptor;
            this.context = context;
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
