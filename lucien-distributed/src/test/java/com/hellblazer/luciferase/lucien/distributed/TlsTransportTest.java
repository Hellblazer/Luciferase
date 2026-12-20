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
import com.hellblazer.luciferase.common.grpc.PeerVerifier;
import com.hellblazer.luciferase.lucien.balancing.grpc.BalanceCoordinatorServer;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinatorGrpc;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.forest.ghost.ContentSerializer;
import com.hellblazer.luciferase.lucien.forest.ghost.ServiceDiscovery;
import com.hellblazer.luciferase.lucien.forest.ghost.grpc.GhostCommunicationManager;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostAck;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostExchangeGrpc;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostUpdate;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.StatsRequest;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.StatsResponse;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.Grpc;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.TlsChannelCredentials;
import io.grpc.TlsServerCredentials;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link TlsTransport} on Ed25519 member certificates, the algorithm Delos uses (RDR-005, Luciferase-va5): the canary
 * for the premise that justifies the class, the negotiated protocol, the client's refusal of a server that has
 * left the view and the server's connection age, every RPC of both services behind the verifier, and the shape of the credentials the
 * factory hands over. Certificates are generated at test time; ports are OS-assigned.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class TlsTransportTest {

    private static final ContentSerializer<String> SERIALIZER = new ContentSerializer<>() {
        @Override
        public byte[] serialize(String content) {
            return content.getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public String deserialize(byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }

        @Override
        public String getContentType() {
            return "string";
        }
    };

    private static final PeerVerifier ACCEPT_ANY_SERVER = cert -> Optional.of("server");

    @TempDir
    static Path certDir;

    private static TestCertificates.Identity serverIdentity;
    private static TestCertificates.Identity trustedPeer;
    private static TestCertificates.Identity strangerPeer;

    private final List<ManagedChannel>                                              channels = new ArrayList<>();
    private final List<Server>                                                      servers  = new ArrayList<>();
    private final List<GhostCommunicationManager<MortonKey, LongEntityID, String>> managers = new ArrayList<>();
    private final List<BalanceCoordinatorServer>                                    services = new ArrayList<>();

    @BeforeAll
    static void generateCertificates() throws Exception {
        serverIdentity = TestCertificates.generate("tls-server", certDir, "Ed25519");
        trustedPeer = TestCertificates.generate("tls-trusted", certDir, "Ed25519");
        strangerPeer = TestCertificates.generate("tls-stranger", certDir, "Ed25519");
    }

    @AfterEach
    void tearDown() throws Exception {
        for (var channel : channels) {
            channel.shutdownNow();
            channel.awaitTermination(5, TimeUnit.SECONDS);
        }
        managers.forEach(GhostCommunicationManager::shutdown);
        for (var server : servers) {
            server.shutdownNow();
            server.awaitTermination(5, TimeUnit.SECONDS);
        }
        services.forEach(BalanceCoordinatorServer::shutdown);
    }

    /**
     * Canary for the premise behind {@link TlsTransport}: grpc-netty-shaded's standard builders run TLS on a bundled
     * BoringSSL that cannot present an Ed25519 certificate from a {@code KeyManager} (the handshake fails with
     * {@code TLSV1_ALERT_INTERNAL_ERROR}). This test asserts that failure. If it turns red, a gRPC upgrade has fixed
     * the limitation, and {@code TlsTransport}, with the compile dependency on grpc-netty-shaded that exists for it,
     * can be retired in favour of {@code Grpc.newServerBuilderForPort} and {@code Grpc.newChannelBuilder}.
     */
    @Test
    void standardGrpcBuildersCannotHandshakeEd25519MemberCertificates() throws Exception {
        // a standard-builder SERVER with an Ed25519 certificate, dialed by the JDK-provider client
        var standardServer = Grpc.newServerBuilderForPort(0, GrpcCredentialFactory.mtlsServer(serverIdentity.key(),
                                                                                              serverIdentity.certificate()))
                                 .addService(new StatsService())
                                 .build().start();
        servers.add(standardServer);
        var jdkClient = GhostExchangeGrpc.newBlockingStub(channel(TlsTransport.channelBuilder(
            "localhost:" + standardServer.getPort(),
            GrpcCredentialFactory.mtlsChannel(trustedPeer.key(), trustedPeer.certificate(), ACCEPT_ANY_SERVER))));
        var serverSide = assertThrows(StatusRuntimeException.class, () -> jdkClient.getGhostStats(stats()),
                                      "the standard server builder presents no Ed25519 certificate");
        assertEquals(Status.Code.UNAVAILABLE, serverSide.getStatus().getCode());

        // a standard-builder CLIENT with an Ed25519 certificate, dialing the JDK-provider server
        var jdkServer = TlsTransport.serverBuilder(0, GrpcCredentialFactory.mtlsServer(serverIdentity.key(),
                                                                                       serverIdentity.certificate()))
                                    .addService(new StatsService())
                                    .build().start();
        servers.add(jdkServer);
        var standardClient = GhostExchangeGrpc.newBlockingStub(channel(Grpc.newChannelBuilder(
            "localhost:" + jdkServer.getPort(),
            GrpcCredentialFactory.mtlsChannel(trustedPeer.key(), trustedPeer.certificate(), ACCEPT_ANY_SERVER))));
        var clientSide = assertThrows(StatusRuntimeException.class, () -> standardClient.getGhostStats(stats()),
                                      "the standard channel builder presents no Ed25519 client certificate");
        assertEquals(Status.Code.UNAVAILABLE, clientSide.getStatus().getCode());

        // and the same two certificates complete the handshake through TlsTransport, so the failure above is the
        // provider and not the certificates
        var working = GhostExchangeGrpc.newBlockingStub(channel(TlsTransport.channelBuilder(
            "localhost:" + jdkServer.getPort(),
            GrpcCredentialFactory.mtlsChannel(trustedPeer.key(), trustedPeer.certificate(), ACCEPT_ANY_SERVER))));
        assertNotNull(working.getGhostStats(stats()));
    }

    /**
     * What it proves: on the JDK in use, a connection through {@code TlsTransport} negotiates TLS 1.3. What it does
     * not prove: that the protocol pin ({@code TlsTransport.PROTOCOLS}) is in place. On a default JDK the pin names
     * the protocols the JDK already offers, so removing it changes nothing a test can observe; it matters when a JVM
     * is configured to enable older protocols.
     */
    @Test
    void connectionsNegotiateTls13OnTheDefaultJdk() throws Exception {
        var protocol = new AtomicReference<String>();
        ServerInterceptor capture = new ServerInterceptor() {
            @Override
            public <Q, R> ServerCall.Listener<Q> interceptCall(ServerCall<Q, R> call, Metadata headers,
                                                               ServerCallHandler<Q, R> next) {
                protocol.set(call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION).getProtocol());
                return next.startCall(call, headers);
            }
        };
        var server = TlsTransport.serverBuilder(0, GrpcCredentialFactory.mtlsServer(serverIdentity.key(),
                                                                                   serverIdentity.certificate()))
                                 .addService(new StatsService())
                                 .intercept(capture)
                                 .build().start();
        servers.add(server);
        var stub = GhostExchangeGrpc.newBlockingStub(channel(TlsTransport.channelBuilder(
            "localhost:" + server.getPort(),
            GrpcCredentialFactory.mtlsChannel(trustedPeer.key(), trustedPeer.certificate(), ACCEPT_ANY_SERVER))));
        assertNotNull(stub.getGhostStats(stats()));
        assertEquals("TLSv1.3", protocol.get(), "both ends offer TLS 1.3 and 1.2, and negotiate the newer");
    }

    /**
     * The client's own check, with a server that does not cooperate: the server keeps its connection open (the
     * default five-minute age is far past this test) and leaves the view. The client refuses it on its next call
     * without sending anything, and dials again after that.
     */
    @Test
    void aClientRefusesAServerThatLeftTheViewOnItsNextCallWhileTheServerKeepsTheConnection() throws Exception {
        var serverIsMember = new AtomicBoolean(true);
        PeerVerifier serverVerifier = cert -> serverIsMember.get() ? Optional.of("server") : Optional.empty();
        var service = new StatsService();
        var remotes = new CopyOnWriteArrayList<Object>();
        ServerInterceptor capture = new ServerInterceptor() {
            @Override
            public <Q, R> ServerCall.Listener<Q> interceptCall(ServerCall<Q, R> call, Metadata headers,
                                                               ServerCallHandler<Q, R> next) {
                remotes.add(call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR));
                return next.startCall(call, headers);
            }
        };
        var server = TlsTransport.serverBuilder(0, GrpcCredentialFactory.mtlsServer(serverIdentity.key(),
                                                                                    serverIdentity.certificate()))
                                 .addService(service)
                                 .intercept(capture)
                                 .build().start();
        servers.add(server);
        var stub = GhostExchangeGrpc.newBlockingStub(channel(TlsTransport.channelBuilder(
            "localhost:" + server.getPort(),
            GrpcCredentialFactory.mtlsChannel(trustedPeer.key(), trustedPeer.certificate(), serverVerifier))));
        assertNotNull(stub.getGhostStats(stats()), "precondition: the server is served while it is a member");
        assertNotNull(stub.getGhostStats(stats()), "and again on the same connection");
        assertEquals(2, service.calls.get());
        assertEquals(remotes.get(0), remotes.get(1), "precondition: the two calls share one connection");

        serverIsMember.set(false);

        var refused = assertThrows(StatusRuntimeException.class, () -> stub.getGhostStats(stats()),
                                   "the very next call, not a later one, is refused");
        assertEquals(Status.Code.UNAVAILABLE, refused.getStatus().getCode());
        assertTrue(refused.getStatus().getDescription().contains("no longer verified"),
                   "it is the client's check that refused it: " + refused.getStatus());
        assertEquals(2, service.calls.get(), "nothing was sent to the server that left the view");

        // The client then holds every call off for longer than its one-second TLS session timeout, so the redial
        // cannot resume the session it had (resumption skips the verifier) and send the departed server a call. Poll
        // with a long deadline until a call fails for a different reason: the full handshake refusing the server.
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        String reason = refused.getStatus().getDescription();
        while (System.nanoTime() < deadline && reason.contains("no longer verified")) {
            Thread.sleep(100);
            var next = assertThrows(StatusRuntimeException.class, () -> stub.getGhostStats(stats()),
                                    "every call fails while the server is not a member");
            assertEquals(Status.Code.UNAVAILABLE, next.getStatus().getCode());
            reason = String.valueOf(next.getStatus().getDescription());
        }
        assertTrue(!reason.contains("no longer verified"),
                   "after the hold a new handshake, not the client's cached verdict, refused the server: " + reason);
        assertEquals(2, service.calls.get(), "nothing was ever sent to the server that left the view");

        serverIsMember.set(true);
        // the failed handshake left the channel in backoff; wait-for-ready rides it out instead of failing fast
        assertNotNull(stub.withWaitForReady().withDeadlineAfter(30, TimeUnit.SECONDS).getGhostStats(stats()),
                      "a server back in the view is served again");
        assertEquals(3, service.calls.get());
        assertNotEquals(remotes.get(0), remotes.get(2), "on a new connection, not the one the client dropped");
    }

    /**
     * A stream that is open and idle when its server leaves the view is cancelled by the client's own timed recheck:
     * no call is made, no message moves on it, and the server keeps its end open throughout.
     */
    @Test
    void anIdleOpenStreamIsCancelledWhenItsServerLeavesTheView() throws Exception {
        var serverIsMember = new AtomicBoolean(true);
        var service = new StatsService();
        var channel = channel(streamingChannel(service, serverIsMember));
        var stream = openStream(channel);
        assertNotNull(stream.opened.get(30, TimeUnit.SECONDS), "precondition: the server accepted the stream");
        assertNull(stream.closed.getNow(null), "precondition: the stream is open");

        serverIsMember.set(false);

        var error = assertInstanceOf(StatusRuntimeException.class, stream.closed.get(30, TimeUnit.SECONDS),
                                     "the stream is cancelled with nothing sent on it");
        assertEquals(Status.Code.UNAVAILABLE, error.getStatus().getCode());
        assertTrue(error.getStatus().getDescription().contains("no longer verified"), error.getStatus().toString());
        assertEquals(0, service.stats.get(), "no unary call was involved");
        assertEquals(1, service.streams.get(), "the server saw one stream, and never closed it itself");
    }

    /** One refusal reaches every open call on the channel, not only the call that noticed it. */
    @Test
    void everyOpenStreamOnTheChannelIsCancelledAndACallDuringTheRefusalIsRefused() throws Exception {
        var serverIsMember = new AtomicBoolean(true);
        var service = new StatsService();
        var channel = channel(streamingChannel(service, serverIsMember));
        var one = openStream(channel);
        var two = openStream(channel);
        assertNotNull(one.opened.get(30, TimeUnit.SECONDS));
        assertNotNull(two.opened.get(30, TimeUnit.SECONDS));

        serverIsMember.set(false);

        assertEquals(Status.Code.UNAVAILABLE, assertInstanceOf(StatusRuntimeException.class,
                         one.closed.get(30, TimeUnit.SECONDS)).getStatus().getCode());
        assertEquals(Status.Code.UNAVAILABLE, assertInstanceOf(StatusRuntimeException.class,
                         two.closed.get(30, TimeUnit.SECONDS)).getStatus().getCode(),
                     "the second open stream is cancelled by the first one's refusal");
        var during = assertThrows(StatusRuntimeException.class,
                                  () -> GhostExchangeGrpc.newBlockingStub(channel).getGhostStats(stats()),
                                  "a call made while the refusal holds is refused");
        assertTrue(during.getStatus().getDescription().contains("no longer verified"), during.getStatus().toString());
        assertEquals(0, service.stats.get(), "nothing was sent to the departed server");
    }

    /**
     * A server that answers every call Trailers-Only (here: a server with no service, so {@code UNIMPLEMENTED}) never
     * sends response headers. The client still took its certificate when the stream was created, so it refuses the
     * server once it leaves the view.
     */
    @Test
    void aServerThatOnlyAnswersTrailersOnlyIsRememberedAndRefusedWhenItLeavesTheView() throws Exception {
        var serverIsMember = new AtomicBoolean(true);
        PeerVerifier serverVerifier = cert -> serverIsMember.get() ? Optional.of("server") : Optional.empty();
        var server = TlsTransport.serverBuilder(0, GrpcCredentialFactory.mtlsServer(serverIdentity.key(),
                                                                                    serverIdentity.certificate()))
                                 .build().start();
        servers.add(server);
        var stub = GhostExchangeGrpc.newBlockingStub(channel(TlsTransport.channelBuilder(
            "localhost:" + server.getPort(),
            GrpcCredentialFactory.mtlsChannel(trustedPeer.key(), trustedPeer.certificate(), serverVerifier))));
        var unimplemented = assertThrows(StatusRuntimeException.class, () -> stub.getGhostStats(stats()));
        assertEquals(Status.Code.UNIMPLEMENTED, unimplemented.getStatus().getCode(),
                     "precondition: the server answers, with no headers and no message");

        serverIsMember.set(false);

        var refused = assertThrows(StatusRuntimeException.class, () -> stub.getGhostStats(stats()));
        assertEquals(Status.Code.UNAVAILABLE, refused.getStatus().getCode());
        assertTrue(refused.getStatus().getDescription().contains("no longer verified"),
                   "the client's check refused it, not the handshake or the server: " + refused.getStatus());
    }

    /**
     * Session resumption skips the trust manager, so a refusal empties the client's session cache: no session of the
     * departed server is left to resume.
     */
    @Test
    void aRefusalLeavesNoTlsSessionInTheClientCache() throws Exception {
        var serverIsMember = new AtomicBoolean(true);
        PeerVerifier serverVerifier = cert -> serverIsMember.get() ? Optional.of("server") : Optional.empty();
        var server = TlsTransport.serverBuilder(0, GrpcCredentialFactory.mtlsServer(serverIdentity.key(),
                                                                                    serverIdentity.certificate()))
                                 .addService(new StatsService())
                                 .build().start();
        servers.add(server);
        var builder = TlsTransport.channelBuilder("localhost:" + server.getPort(), GrpcCredentialFactory.mtlsChannel(
            trustedPeer.key(), trustedPeer.certificate(), serverVerifier));
        var stub = GhostExchangeGrpc.newBlockingStub(channel(builder));
        assertNotNull(stub.getGhostStats(stats()));
        // a session lives one second (the client's session timeout), so look for it at once, with a short deadline
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (TlsTransport.cachedSessions(builder) == 0 && System.nanoTime() < deadline) {
            Thread.sleep(2);
        }
        assertTrue(TlsTransport.cachedSessions(builder) > 0, "precondition: the client cached a session");

        serverIsMember.set(false);
        assertThrows(StatusRuntimeException.class, () -> stub.getGhostStats(stats()));

        assertEquals(0, TlsTransport.cachedSessions(builder), "the refusal invalidated every cached session");
    }

    /**
     * The server side of the connection age: a server built with a short age closes its connection, so the client's
     * next call arrives from a new connection (and so, in production, a new verifying handshake).
     */
    @Test
    void aServerClosesAConnectionWhenItReachesItsAge() throws Exception {
        var remotes = new CopyOnWriteArrayList<Object>();
        ServerInterceptor capture = new ServerInterceptor() {
            @Override
            public <Q, R> ServerCall.Listener<Q> interceptCall(ServerCall<Q, R> call, Metadata headers,
                                                               ServerCallHandler<Q, R> next) {
                remotes.add(call.getAttributes().get(Grpc.TRANSPORT_ATTR_REMOTE_ADDR));
                return next.startCall(call, headers);
            }
        };
        var server = TlsTransport.serverBuilder(0, GrpcCredentialFactory.mtlsServer(serverIdentity.key(),
                                                                                    serverIdentity.certificate()),
                                                Duration.ofMillis(300), Duration.ofMillis(100))
                                 .addService(new StatsService())
                                 .intercept(capture)
                                 .build().start();
        servers.add(server);
        var stub = GhostExchangeGrpc.newBlockingStub(channel(TlsTransport.channelBuilder(
            "localhost:" + server.getPort(),
            GrpcCredentialFactory.mtlsChannel(trustedPeer.key(), trustedPeer.certificate(), ACCEPT_ANY_SERVER))));
        assertNotNull(stub.getGhostStats(stats()));
        var first = remotes.get(0);

        // Poll with a long deadline, never a fixed sleep: the age is the server's, with jitter.
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline && remotes.get(remotes.size() - 1).equals(first)) {
            assertNotNull(stub.getGhostStats(stats()));
            Thread.sleep(25);
        }
        assertNotEquals(first, remotes.get(remotes.size() - 1),
                        "the server closed the connection at its age, so a later call came from a new one");
    }

    @Test
    void everyMethodOfBothServicesRejectsAStrangerAndNotATrustedPeer() throws Exception {
        var manager = new GhostCommunicationManager<MortonKey, LongEntityID, String>(
            0, "localhost", 0, SERIALIZER, LongEntityID.class, new MapDiscovery(), pinnedTo(trustedPeer),
            GrpcCredentialFactory.mtlsChannel(serverIdentity.key(), serverIdentity.certificate(), ACCEPT_ANY_SERVER));
        managers.add(manager);
        manager.start();
        var balanceService = new BalanceCoordinatorServer(new BalanceServerSecurityTest.StubProvider());
        services.add(balanceService);
        var balanceServer = balanceService.buildServer(0, pinnedTo(trustedPeer), 1 << 20).start();
        servers.add(balanceServer);

        int examined = 0;
        boolean streaming = false;
        var targets = Map.of(manager.getPort(), GhostExchangeGrpc.getServiceDescriptor().getMethods(),
                             balanceServer.getPort(), BalanceCoordinatorGrpc.getServiceDescriptor().getMethods());
        for (var target : targets.entrySet()) {
            var stranger = channel(TlsTransport.channelBuilder(
                "localhost:" + target.getKey(),
                GrpcCredentialFactory.mtlsChannel(strangerPeer.key(), strangerPeer.certificate(), ACCEPT_ANY_SERVER)));
            var trusted = channel(TlsTransport.channelBuilder(
                "localhost:" + target.getKey(),
                GrpcCredentialFactory.mtlsChannel(trustedPeer.key(), trustedPeer.certificate(), ACCEPT_ANY_SERVER)));
            for (var method : target.getValue()) {
                assertEquals(Status.Code.UNAUTHENTICATED, closeStatus(stranger, method).getCode(),
                             method.getFullMethodName() + " must not run for a peer the verifier rejects");
                assertNotEquals(Status.Code.UNAUTHENTICATED, closeStatus(trusted, method).getCode(),
                                method.getFullMethodName() + ": the trusted peer reaches the method, so the "
                                + "rejection above is the verifier's");
                examined++;
                streaming |= method.getType() != MethodDescriptor.MethodType.UNARY;
            }
        }
        assertEquals(GhostExchangeGrpc.getServiceDescriptor().getMethods().size()
                     + BalanceCoordinatorGrpc.getServiceDescriptor().getMethods().size(), examined);
        assertTrue(examined >= 9, "both services have at least four and five methods, got " + examined);
        assertTrue(streaming, "the streaming methods are among those examined");
    }

    @Test
    void factoryCredentialsCarryOnlyWhatTlsTransportReads() {
        var server = (TlsServerCredentials) GrpcCredentialFactory.mtlsServer(serverIdentity.key(),
                                                                             serverIdentity.certificate());
        assertEquals(1, server.getKeyManagers().size());
        assertEquals(1, server.getTrustManagers().size());
        assertEquals(TlsServerCredentials.ClientAuth.REQUIRE, server.getClientAuth());
        assertNull(server.getCertificateChain());
        assertNull(server.getPrivateKey());
        assertNull(server.getRootCertificates());

        var client = (TlsChannelCredentials) GrpcCredentialFactory.mtlsChannel(trustedPeer.key(),
                                                                               trustedPeer.certificate(),
                                                                               ACCEPT_ANY_SERVER);
        assertEquals(1, client.getKeyManagers().size());
        assertEquals(1, client.getTrustManagers().size());
        assertNull(client.getCertificateChain());
        assertNull(client.getPrivateKey());
        assertNull(client.getRootCertificates());
    }

    // ---- helpers ----------------------------------------------------------------------------------------------

    private ManagedChannel channel(io.grpc.ManagedChannelBuilder<?> builder) {
        var channel = builder.build();
        channels.add(channel);
        return channel;
    }

    private static GrpcCredentialFactory.ServerAuth pinnedTo(TestCertificates.Identity allowed) {
        PeerVerifier verifier = cert -> TestCertificates.fingerprint(cert).equals(allowed.fingerprint())
                                        ? Optional.of(allowed.fingerprint()) : Optional.empty();
        return GrpcCredentialFactory.serverAuth(serverIdentity.key(), serverIdentity.certificate(), verifier);
    }

    private static StatsRequest stats() {
        return StatsRequest.newBuilder().setRequesterRank(1).build();
    }

    /**
     * Starts the method, half-closes it without sending a message, and returns how the call ended. Behind the
     * interceptor a stranger is refused before the method sees anything; a trusted peer reaches the method, which
     * then ends the call for the missing request (or the stream just ends), with any status but UNAUTHENTICATED.
     */
    private static Status closeStatus(Channel channel, MethodDescriptor<?, ?> method) throws Exception {
        return closeStatusOf(channel, method);
    }

    private static <Q, R> Status closeStatusOf(Channel channel, MethodDescriptor<Q, R> method) throws Exception {
        var closed = new CompletableFuture<Status>();
        ClientCall<Q, R> call = channel.newCall(method, CallOptions.DEFAULT.withDeadlineAfter(20, TimeUnit.SECONDS));
        call.start(new ClientCall.Listener<>() {
            @Override
            public void onClose(Status status, Metadata trailers) {
                closed.complete(status);
            }
        }, new Metadata());
        call.request(1);
        call.halfClose();
        return closed.get(30, TimeUnit.SECONDS);
    }

    private static final class StatsService extends GhostExchangeGrpc.GhostExchangeImplBase {
        final AtomicInteger calls   = new AtomicInteger();
        final AtomicInteger stats   = new AtomicInteger();
        final AtomicInteger streams = new AtomicInteger();

        @Override
        public void getGhostStats(StatsRequest request, StreamObserver<StatsResponse> responseObserver) {
            calls.incrementAndGet();
            stats.incrementAndGet();
            responseObserver.onNext(StatsResponse.getDefaultInstance());
            responseObserver.onCompleted();
        }

        /** Accepts the stream, acknowledges it with a first message, and then keeps it open and silent. */
        @Override
        public StreamObserver<GhostUpdate> streamGhostUpdates(StreamObserver<GhostAck> responseObserver) {
            streams.incrementAndGet();
            responseObserver.onNext(GhostAck.getDefaultInstance());
            return new StreamObserver<>() {
                @Override public void onNext(GhostUpdate update) { }
                @Override public void onError(Throwable t) { }
                @Override public void onCompleted() { }
            };
        }
    }

    private static final class OpenStream {
        final CompletableFuture<GhostAck>  opened = new CompletableFuture<>();
        final CompletableFuture<Throwable> closed = new CompletableFuture<>();
    }

    private static OpenStream openStream(ManagedChannel channel) {
        var stream = new OpenStream();
        GhostExchangeGrpc.newStub(channel).streamGhostUpdates(new StreamObserver<GhostAck>() {
            @Override public void onNext(GhostAck ack) { stream.opened.complete(ack); }
            @Override public void onError(Throwable t) { stream.closed.complete(t); }
            @Override public void onCompleted() { stream.closed.complete(new IllegalStateException("completed")); }
        });
        return stream;
    }

    /** A server with the service, and a channel to it whose server verifier follows {@code serverIsMember}. */
    private io.grpc.ManagedChannelBuilder<?> streamingChannel(StatsService service, AtomicBoolean serverIsMember)
    throws Exception {
        PeerVerifier serverVerifier = cert -> serverIsMember.get() ? Optional.of("server") : Optional.empty();
        var server = TlsTransport.serverBuilder(0, GrpcCredentialFactory.mtlsServer(serverIdentity.key(),
                                                                                    serverIdentity.certificate()))
                                 .addService(service)
                                 .build().start();
        servers.add(server);
        return TlsTransport.channelBuilder("localhost:" + server.getPort(), GrpcCredentialFactory.mtlsChannel(
            trustedPeer.key(), trustedPeer.certificate(), serverVerifier));
    }

    private static final class MapDiscovery implements ServiceDiscovery {
        private final Map<Integer, String> endpoints = new ConcurrentHashMap<>();

        @Override public String getEndpoint(int rank) { return endpoints.get(rank); }
        @Override public void registerEndpoint(int rank, String endpoint) { endpoints.put(rank, endpoint); }
        @Override public Map<Integer, String> getAllEndpoints() { return Map.copyOf(endpoints); }
    }
}
