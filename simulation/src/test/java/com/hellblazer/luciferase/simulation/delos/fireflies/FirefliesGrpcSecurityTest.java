/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.simulation.delos.fireflies;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.cryptography.JohnHancock;
import com.hellblazer.delos.cryptography.SignatureAlgorithm;
import com.hellblazer.delos.cryptography.Signer;
import com.hellblazer.delos.cryptography.cert.BcX500NameDnImpl;
import com.hellblazer.delos.cryptography.cert.CertExtension;
import com.hellblazer.delos.cryptography.cert.Certificates;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.Util;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.identifier.BasicIdentifier;
import com.hellblazer.delos.stereotomy.identifier.QualifiedBase64Identifier;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.luciferase.common.grpc.GrpcCredentialFactory;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.balancing.grpc.BalanceCoordinatorServer;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinationRequest;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinatorGrpc;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceStatistics;
import com.hellblazer.luciferase.lucien.balancing.proto.RefinementRequest;
import com.hellblazer.luciferase.lucien.balancing.proto.ViolationBatch;
import com.hellblazer.luciferase.lucien.distributed.TlsTransport;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.forest.ghost.ContentSerializer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.forest.ghost.ServiceDiscovery;
import com.hellblazer.luciferase.lucien.forest.ghost.grpc.GhostCommunicationManager;
import com.hellblazer.luciferase.lucien.forest.ghost.grpc.GhostServiceClient;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostExchangeGrpc;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.StatsRequest;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.simulation.delos.mock.MockFirefliesView;
import io.grpc.ChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.netty.shaded.io.netty.handler.codec.http2.Http2Exception;
import org.joou.ULong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-005 end to end (Luciferase-va5): real Delos member certificates and the real {@link FirefliesPeerVerifier},
 * wired through {@link FirefliesGrpcSecurity} into the real ghost and balance servers of {@code lucien-distributed}
 * over loopback mTLS. This is the case the verifier's unit test cannot show: that the server the cluster runs actually
 * rejects a forged certificate on the wire. Ports are OS-assigned; every certificate is minted at test time.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class FirefliesGrpcSecurityTest {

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

    private static final Duration VALID_FOR = Duration.ofHours(1);

    private MemKERL                                                                kerl;
    private StereotomyImpl                                                         stereotomy;
    private MockFirefliesView<Member>                                              view;
    private ControlledIdentifierMember                                             serverMember;
    private ControlledIdentifierMember                                             peerMember;
    private FirefliesGrpcSecurity.MemberTransport                                  serverTransport;
    private FirefliesGrpcSecurity.MemberTransport                                  peerTransport;
    private final List<GhostCommunicationManager<MortonKey, LongEntityID, String>> managers = new ArrayList<>();
    private final List<ManagedChannel>                                             channels = new ArrayList<>();
    private final List<Server>                                                     servers  = new ArrayList<>();
    private final List<BalanceCoordinatorServer>                                   services = new ArrayList<>();

    @BeforeEach
    void provisionCluster() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 0x5, 0x1, 0x5 });
        kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        serverMember = new ControlledIdentifierMember(stereotomy.newIdentifier());
        peerMember = new ControlledIdentifierMember(stereotomy.newIdentifier());
        view = new MockFirefliesView<>();
        view.addMember(serverMember);
        view.addMember(peerMember);
        serverTransport = FirefliesGrpcSecurity.forMember(serverMember, kerl, view, Clock.system(), VALID_FOR);
        peerTransport = FirefliesGrpcSecurity.forMember(peerMember, kerl, view, Clock.system(), VALID_FOR);
    }

    @AfterEach
    void tearDown() throws Exception {
        for (var channel : channels) {
            channel.shutdownNow();
            assertTrue(channel.awaitTermination(60, TimeUnit.SECONDS), "timed out");
        }
        managers.forEach(GhostCommunicationManager::shutdown);
        for (var server : servers) {
            server.shutdownNow();
            assertTrue(server.awaitTermination(60, TimeUnit.SECONDS), "timed out");
        }
        services.forEach(BalanceCoordinatorServer::shutdown);
    }

    // ---- ghost server -----------------------------------------------------------------------------------------

    @Test
    void ghostServerServesAMemberOfTheView() throws Exception {
        var manager = startGhostServer();
        var client = new GhostServiceClient<MortonKey, LongEntityID, String>(
            1, SERIALIZER, LongEntityID.class, discoveryFor(manager.getPort()), peerTransport.channelCredentials());
        try {
            var batch = client.requestGhosts(0, 7L, GhostType.FACES, null);
            assertNotNull(batch, "a member whose certificate verifies against the KERL and the active view is served");
            assertEquals(0, batch.getSourceRank());
        } finally {
            client.shutdown();
        }
    }

    @Test
    void ghostServerRejectsAForgedCertificateOnTheWire() throws Exception {
        var manager = startGhostServer();
        // the attacker lifts the peer member's public UID off its certificate and keys the cert with its own key
        var forged = forgeCertImpersonating(peerTransport.certificate());
        var stub = ghostStub(manager.getPort(), GrpcCredentialFactory.mtlsChannel(forged.getPrivate(), forged.cert()));

        var ex = assertThrows(StatusRuntimeException.class, () -> stub.getGhostStats(statsRequest()),
                              "a certificate carrying a member's UID under an attacker key must not be served");
        assertEquals(Status.Code.UNAUTHENTICATED, ex.getStatus().getCode());
    }

    @Test
    void ghostServerRejectsAMemberOutsideTheView() throws Exception {
        var manager = startGhostServer();
        // a genuine member of the KERL whose identifier is not in the view
        var outsider = new ControlledIdentifierMember(stereotomy.newIdentifier());
        var outsiderTransport = FirefliesGrpcSecurity.forMember(outsider, kerl, view, Clock.system(), VALID_FOR);
        var stub = ghostStub(manager.getPort(), outsiderTransport.channelCredentials());

        var ex = assertThrows(StatusRuntimeException.class, () -> stub.getGhostStats(statsRequest()));
        // the outsider verifies the SERVER's certificate fine (the server is in the view); the server refuses the outsider
        assertEquals(Status.Code.UNAUTHENTICATED, ex.getStatus().getCode());
    }

    @Test
    void ghostServerRejectsAnEvictedMemberWhoseCertificateIsStillValid() throws Exception {
        var manager = startGhostServer();
        var stub = ghostStub(manager.getPort(), peerTransport.channelCredentials());
        assertNotNull(stub.getGhostStats(statsRequest()), "precondition: the member is served while active");

        view.markInactive(peerMember);   // evicted but not yet garbage collected from allMembers()

        var again = ghostStub(manager.getPort(), peerTransport.channelCredentials());
        var ex = assertThrows(StatusRuntimeException.class, () -> again.getGhostStats(statsRequest()));
        assertEquals(Status.Code.UNAUTHENTICATED, ex.getStatus().getCode(),
                     "authorization reads the active view, not every tracked member");
    }

    @Test
    void ghostServerRefusesPlaintext() throws Exception {
        var manager = startGhostServer();
        var stub = ghostStub(manager.getPort(), GrpcCredentialFactory.insecureChannel());
        var ex = assertThrows(StatusRuntimeException.class, () -> stub.getGhostStats(statsRequest()));

        // The server speaks TLS only, so the call fails in the client's transport, and the status depends on which
        // reaches the client first. A closed connection is UNAVAILABLE. A TLS alert read before the close is not an
        // HTTP/2 frame, and gRPC reports that Http2Exception as INTERNAL. A status the server's service sent has no
        // cause on the client, so an INTERNAL from a request that got through does not pass.
        var status = ex.getStatus();
        assertTrue(status.getCode() == Status.Code.UNAVAILABLE
                   || status.getCode() == Status.Code.INTERNAL && status.getCause() instanceof Http2Exception,
                   () -> "not a refusal by the transport: " + status + ", cause " + status.getCause());
    }

    @Test
    void clientRefusesAServerThatIsNotAMember() throws Exception {
        // an impostor server presents a certificate forged from the real server member's UID
        var forged = forgeCertImpersonating(serverTransport.certificate());
        var impostor = TlsTransport.serverBuilder(0, GrpcCredentialFactory.mtlsServer(forged.getPrivate(),
                                                                                       forged.cert()))
                           .addService(new GhostExchangeGrpc.GhostExchangeImplBase() { })
                           .build().start();
        servers.add(impostor);

        var stub = ghostStub(impostor.getPort(), peerTransport.channelCredentials());
        var ex = assertThrows(StatusRuntimeException.class, () -> stub.getGhostStats(statsRequest()),
                              "the client must not complete a handshake with a server that is not a member");
        assertEquals(Status.Code.UNAVAILABLE, ex.getStatus().getCode(),
                     "a failed handshake, not an application answer (which would be UNIMPLEMENTED)");
    }

    /**
     * The verifier judges a certificate's window by the injected clock, not by the wall clock. Delos refuses to mint a
     * certificate that is not valid at the wall-clock time of minting (it calls {@code checkValidity()} when it signs),
     * so a test cannot move a clock a year ahead and mint there. The reverse is possible and discriminates: a peer's
     * certificate is minted at the wall-clock time, and the server's injected clock is then set behind it. Within the
     * skew allowance the certificate is accepted; further behind it is not yet valid and is refused, which a
     * wall-clock verifier would not do.
     */
    @Test
    void aServerWhoseClockIsBehindACertificateRejectsItBeyondTheSkewAllowance() throws Exception {
        var wall = System.currentTimeMillis();
        var serverClock = new TestClock(wall - Duration.ofSeconds(30).toMillis());   // inside the allowance
        var server = FirefliesGrpcSecurity.forMember(serverMember, kerl, view, serverClock, VALID_FOR);
        var peer = FirefliesGrpcSecurity.forMember(peerMember, kerl, view, Clock.system(), VALID_FOR);
        var manager = startGhostServer(server);
        var stub = ghostStub(manager.getPort(), peer.channelCredentials());
        assertNotNull(stub.getGhostStats(statsRequest()),
                      "30 seconds behind is inside the one-minute back-dating of the certificate's start");

        serverClock.setTime(wall - Duration.ofMinutes(5).toMillis());   // before the certificate's start

        var ex = assertThrows(StatusRuntimeException.class, () -> stub.getGhostStats(statsRequest()),
                              "the server's verifier reads its injected clock on every call");
        assertEquals(Status.Code.UNAUTHENTICATED, ex.getStatus().getCode());
    }

    @Test
    void aCertificateIsRejectedOnTheWireOnceTheServersClockPassesItsWindow() throws Exception {
        // two clocks over the same instant: the peer's own clock (used when it checks the server's certificate)
        // stays put, the server's clock moves, so the rejection is the server's, not the client's handshake
        var serverClock = new TestClock(System.currentTimeMillis());
        var peerClock = new TestClock(serverClock.currentTimeMillis());
        var server = FirefliesGrpcSecurity.forMember(serverMember, kerl, view, serverClock, VALID_FOR);
        var peer = FirefliesGrpcSecurity.forMember(peerMember, kerl, view, peerClock, VALID_FOR);
        var manager = startGhostServer(server);
        var stub = ghostStub(manager.getPort(), peer.channelCredentials());
        assertNotNull(stub.getGhostStats(statsRequest()), "precondition: served while the certificate is valid");

        serverClock.advance(VALID_FOR.plus(FirefliesGrpcSecurity.CLOCK_SKEW_ALLOWANCE).plusSeconds(1).toMillis());

        var ex = assertThrows(StatusRuntimeException.class, () -> stub.getGhostStats(statsRequest()),
                              "validity is rechecked on every call against the server's clock");
        assertEquals(Status.Code.UNAUTHENTICATED, ex.getStatus().getCode());
    }

    // ---- balance server -----------------------------------------------------------------------------------------

    @Test
    void balanceServerServesAMemberAndRejectsAForgery() throws Exception {
        var service = new BalanceCoordinatorServer(new AcceptingProvider());
        services.add(service);
        var server = service.buildServer(0, serverTransport.serverAuth(), 1 << 20).start();
        servers.add(server);

        var member = balanceStub(server.getPort(), peerTransport.channelCredentials());
        assertTrue(member.coordinateBalance(coordination()).getCoordinationAccepted(),
                   "a member of the view is served");

        var forged = forgeCertImpersonating(peerTransport.certificate());
        var attacker = balanceStub(server.getPort(),
                                   GrpcCredentialFactory.mtlsChannel(forged.getPrivate(), forged.cert()));
        var ex = assertThrows(StatusRuntimeException.class, () -> attacker.coordinateBalance(coordination()));
        assertEquals(Status.Code.UNAUTHENTICATED, ex.getStatus().getCode());
    }

    // ---- helpers ----------------------------------------------------------------------------------------------

    private GhostCommunicationManager<MortonKey, LongEntityID, String> startGhostServer() throws Exception {
        return startGhostServer(serverTransport);
    }

    private GhostCommunicationManager<MortonKey, LongEntityID, String> startGhostServer(
    FirefliesGrpcSecurity.MemberTransport serverTransport) throws Exception {
        var manager = new GhostCommunicationManager<MortonKey, LongEntityID, String>(
            0, "localhost", 0, SERIALIZER, LongEntityID.class, new MapDiscovery(), serverTransport.serverAuth(),
            serverTransport.channelCredentials());
        managers.add(manager);
        manager.start();
        return manager;
    }

    private GhostExchangeGrpc.GhostExchangeBlockingStub ghostStub(int port, ChannelCredentials credentials) {
        var channel = TlsTransport.channelBuilder("localhost:" + port, credentials).build();
        channels.add(channel);
        return GhostExchangeGrpc.newBlockingStub(channel);
    }

    private BalanceCoordinatorGrpc.BalanceCoordinatorBlockingStub balanceStub(int port,
                                                                              ChannelCredentials credentials) {
        var channel = TlsTransport.channelBuilder("localhost:" + port, credentials).build();
        channels.add(channel);
        return BalanceCoordinatorGrpc.newBlockingStub(channel);
    }

    private static ServiceDiscovery discoveryFor(int port) {
        var discovery = new MapDiscovery();
        discovery.registerEndpoint(0, "localhost:" + port);
        return discovery;
    }

    private static StatsRequest statsRequest() {
        return StatsRequest.newBuilder().setRequesterRank(1).build();
    }

    private static BalanceCoordinationRequest coordination() {
        return BalanceCoordinationRequest.newBuilder().setInitiatorRank(1).setInitiatorTreeId(1L)
                                         .setTotalPartitions(2).setMaxRounds(1).setRefinementThreshold(0.2f).build();
    }

    /** A forged certificate and the attacker's key that goes with it. */
    private record Forgery(X509Certificate cert, KeyPair keys) {
        java.security.PrivateKey getPrivate() {
            return keys.getPrivate();
        }
    }

    /**
     * The attacker: the victim's public UID, the attacker's own key, and a DC binding the attacker signed with that
     * key. Internally consistent, but the binding does not verify against the victim's KERL-committed key.
     */
    private static Forgery forgeCertImpersonating(X509Certificate victimCert) {
        Map<String, String> victimDn = Util.decodeDN(victimCert.getSubjectX500Principal().getName());
        var victimUid = victimDn.get("UID");
        var attacker = SignatureAlgorithm.DEFAULT.generateKeyPair();
        JohnHancock binding = new Signer.SignerImpl(attacker.getPrivate(), ULong.valueOf(0))
            .sign(QualifiedBase64Identifier.qb64(new BasicIdentifier(attacker.getPublic())));
        var dc = Base64.getUrlEncoder().withoutPadding().encodeToString(binding.toSig().toByteArray());
        var now = Instant.now();
        var cert = Certificates.selfSign(false, new BcX500NameDnImpl(String.format("UID=%s, DC=%s", victimUid, dc)),
                                         attacker, now.minus(Duration.ofMinutes(1)), now.plus(VALID_FOR),
                                         List.<CertExtension>of());
        return new Forgery(cert, attacker);
    }

    private static final class AcceptingProvider implements BalanceCoordinatorServer.BalanceProvider {
        @Override public int getCurrentRank() { return 0; }
        @Override public List<GhostElement> getGhostElementsForRefinement(RefinementRequest request) { return List.of(); }
        @Override public boolean acceptCoordination(BalanceCoordinationRequest request) { return true; }
        @Override public int assignRound(BalanceCoordinationRequest request) { return 1; }
        @Override public BalanceStatistics getStatistics() { return BalanceStatistics.getDefaultInstance(); }
        @Override public void recordRefinementRequest(RefinementRequest request) { }
        @Override public void recordRefinementApplied(int rank, int count) { }
        @Override public ViolationBatch processViolations(ViolationBatch batch) { return ViolationBatch.getDefaultInstance(); }
    }

    private static final class MapDiscovery implements ServiceDiscovery {
        private final Map<Integer, String> endpoints = new ConcurrentHashMap<>();

        @Override public String getEndpoint(int rank) { return endpoints.get(rank); }
        @Override public void registerEndpoint(int rank, String endpoint) { endpoints.put(rank, endpoint); }
        @Override public Map<Integer, String> getAllEndpoints() { return Map.copyOf(endpoints); }
    }
}
