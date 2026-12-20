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

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.common.grpc.GrpcCredentialFactory;
import com.hellblazer.luciferase.common.grpc.PeerVerifier;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.forest.ghost.ContentSerializer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostLayer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.forest.ghost.ServiceDiscovery;
import com.hellblazer.luciferase.lucien.forest.ghost.grpc.GhostCommunicationManager;
import com.hellblazer.luciferase.lucien.forest.ghost.grpc.GhostServiceClient;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostExchangeGrpc;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostRequest;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.SpatialKey;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.StatsRequest;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.StatsResponse;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.SyncRequest;
import com.hellblazer.luciferase.lucien.forest.ghost.grpc.GhostExchangeServiceImpl;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import io.grpc.ChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The ghost gRPC server's security behaviour over real loopback mTLS and in-process transports (RDR-005, RDR-013,
 * Luciferase-va5, Luciferase-06ujn): secure by default, explicit and logged opt-out, peer verification through the
 * {@code PeerAuthInterceptor}, and request bounds. Certificates are generated at test time (see
 * {@link TestCertificates}); ports are OS-assigned.
 *
 * <p>The verifier here pins certificate fingerprints. The real cryptographic verifier ({@code FirefliesPeerVerifier})
 * lives in {@code simulation}, where Delos is, and is exercised against this same server by that module's
 * {@code FirefliesGrpcSecurityTest}.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class GhostServerSecurityTest {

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

    @TempDir
    static Path certDir;

    private static TestCertificates.Identity serverIdentity;
    private static TestCertificates.Identity trustedPeer;
    private static TestCertificates.Identity strangerPeer;

    private final List<GhostCommunicationManager<MortonKey, LongEntityID, String>> managers = new ArrayList<>();
    private final List<ManagedChannel>                                              channels = new ArrayList<>();
    private final List<Server>                                                      servers  = new ArrayList<>();
    private ListAppender<ILoggingEvent>                                             warnings;
    private Logger                                                                  securityLogger;

    @BeforeAll
    static void generateCertificates() throws Exception {
        serverIdentity = TestCertificates.generate("ghost-server", certDir);
        trustedPeer = TestCertificates.generate("trusted-peer", certDir);
        strangerPeer = TestCertificates.generate("stranger-peer", certDir);
    }

    @BeforeEach
    void captureSecurityLog() {
        securityLogger = (Logger) LoggerFactory.getLogger(TransportSecurity.class);
        warnings = new ListAppender<>();
        warnings.start();
        securityLogger.addAppender(warnings);
    }

    @AfterEach
    void tearDown() throws Exception {
        securityLogger.detachAppender(warnings);
        for (var channel : channels) {
            channel.shutdownNow();
            channel.awaitTermination(5, TimeUnit.SECONDS);
        }
        managers.forEach(GhostCommunicationManager::shutdown);
        for (var server : servers) {
            server.shutdownNow();
            server.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    // ---- mTLS: valid / untrusted / plaintext ------------------------------------------------------------------

    @Test
    void validPeerIsServed() throws Exception {
        var manager = startManager(pinnedTo(trustedPeer));
        var client = new GhostServiceClient<MortonKey, LongEntityID, String>(
            1, SERIALIZER, LongEntityID.class, discoveryFor(manager.getPort()),
            GrpcCredentialFactory.mtlsChannel(trustedPeer.key(), trustedPeer.certificate()));
        try {
            var batch = client.requestGhosts(0, 7L, GhostType.FACES, null);
            assertNotNull(batch, "a peer the verifier accepts must be served");
            assertEquals(0, batch.getSourceRank());
        } finally {
            client.shutdown();
        }
    }

    @Test
    void ed25519MemberCertificatesCompleteTheHandshake() throws Exception {
        // A Delos member certificate is Ed25519. grpc-netty-shaded's bundled BoringSSL cannot present one from a
        // KeyManager (TLSV1_ALERT_INTERNAL_ERROR on both sides), which is why TlsTransport runs the JDK provider.
        var edServer = TestCertificates.generate("ed-server", certDir, "Ed25519");
        var edPeer = TestCertificates.generate("ed-peer", certDir, "Ed25519");
        PeerVerifier pin = cert -> TestCertificates.fingerprint(cert).equals(edPeer.fingerprint())
                                   ? Optional.of(edPeer.fingerprint()) : Optional.empty();
        var manager = startManager(GrpcCredentialFactory.serverAuth(edServer.key(), edServer.certificate(), pin));
        var stub = GhostExchangeGrpc.newBlockingStub(
            channel(manager.getPort(), GrpcCredentialFactory.mtlsChannel(edPeer.key(), edPeer.certificate())));
        assertNotNull(stub.getGhostStats(statsRequest(1)), "an Ed25519 peer the verifier accepts must be served");

        var edStranger = TestCertificates.generate("ed-stranger", certDir, "Ed25519");
        var strangerStub = GhostExchangeGrpc.newBlockingStub(
            channel(manager.getPort(), GrpcCredentialFactory.mtlsChannel(edStranger.key(), edStranger.certificate())));
        var ex = assertThrows(StatusRuntimeException.class, () -> strangerStub.getGhostStats(statsRequest(1)));
        assertEquals(Status.Code.UNAUTHENTICATED, ex.getStatus().getCode());
    }

    @Test
    void untrustedCertificateIsRejectedWithUnauthenticated() throws Exception {
        var manager = startManager(pinnedTo(trustedPeer));
        var stub = GhostExchangeGrpc.newBlockingStub(
            channel(manager.getPort(), GrpcCredentialFactory.mtlsChannel(strangerPeer.key(),
                                                                         strangerPeer.certificate())));

        var ex = assertThrows(StatusRuntimeException.class, () -> stub.getGhostStats(statsRequest(1)),
                              "a certificate the verifier does not vouch for must not be served");
        assertEquals(Status.Code.UNAUTHENTICATED, ex.getStatus().getCode());
    }

    @Test
    void plaintextToSecureServerFails() throws Exception {
        var manager = startManager(pinnedTo(trustedPeer));
        var stub = GhostExchangeGrpc.newBlockingStub(channel(manager.getPort(),
                                                             GrpcCredentialFactory.insecureChannel()));

        var ex = assertThrows(StatusRuntimeException.class, () -> stub.getGhostStats(statsRequest(1)),
                              "a plaintext client must not reach a secure server");
        assertEquals(Status.Code.UNAVAILABLE, ex.getStatus().getCode());
    }

    @Test
    void secureServerLogsNoInsecureWarning() throws Exception {
        startManager(pinnedTo(trustedPeer));
        assertTrue(insecureWarnings().isEmpty(), "a secure manager must not log the plaintext warning");
    }

    // ---- the explicit, logged opt-out -------------------------------------------------------------------------

    @Test
    void insecureOptOutServesPlaintextAndWarns() throws Exception {
        var manager = startManager(GrpcCredentialFactory.ServerAuth.insecure(),
                                   GrpcCredentialFactory.insecureChannel());
        var stub = GhostExchangeGrpc.newBlockingStub(channel(manager.getPort(),
                                                             GrpcCredentialFactory.insecureChannel()));

        assertNotNull(stub.getGhostStats(statsRequest(1)), "the opt-out serves plaintext when it is asked for");
        var messages = insecureWarnings();
        assertTrue(messages.stream().anyMatch(m -> m.contains("GhostCommunicationManager") && m.contains("PLAINTEXT")),
                   "the server opt-out must be logged at WARN, got " + messages);
        assertTrue(messages.stream().anyMatch(m -> m.contains("GhostServiceClient")),
                   "the embedded client's opt-out must be logged at WARN, got " + messages);
    }

    @Test
    void missingCredentialsAreRefusedNotReadAsInsecure() {
        var discovery = discoveryFor(1);
        var nullAuth = assertThrows(NullPointerException.class, () -> new GhostCommunicationManager<MortonKey, LongEntityID, String>(
            0, "localhost", 0, SERIALIZER, LongEntityID.class, discovery, null,
            GrpcCredentialFactory.insecureChannel()));
        assertTrue(nullAuth.getMessage().contains("ServerAuth.insecure()"), nullAuth.getMessage());
        assertThrows(NullPointerException.class, () -> new GhostCommunicationManager<MortonKey, LongEntityID, String>(
            0, "localhost", 0, SERIALIZER, LongEntityID.class, discovery,
            GrpcCredentialFactory.ServerAuth.insecure(), null));
        assertThrows(NullPointerException.class, () -> new GhostServiceClient<MortonKey, LongEntityID, String>(
            0, SERIALIZER, LongEntityID.class, discovery, null));
    }

    // ---- request bounds ---------------------------------------------------------------------------------------

    @Test
    void requestGhostsRejectsRanksOutsideTheBound() throws Exception {
        var stub = inProcessStub(10);
        assertInvalidArgument(() -> stub.requestGhosts(ghostRequest(-1, 0)), "negative rank");
        assertInvalidArgument(() -> stub.requestGhosts(ghostRequest(11, 0)), "rank above the configured bound");
        assertInvalidArgument(() -> stub.requestGhosts(ghostRequest(Integer.MAX_VALUE, 0)), "huge rank");
        assertNotNull(stub.requestGhosts(ghostRequest(10, 0)), "the bound itself is accepted");
        assertNotNull(stub.requestGhosts(ghostRequest(0, 0)), "rank 0 is accepted");
    }

    @Test
    void syncGhostsRejectsRanksOutsideTheBound() throws Exception {
        var stub = inProcessStub(10);
        assertInvalidArgument(() -> stub.syncGhosts(SyncRequest.newBuilder().setRequesterRank(-1).build()),
                              "negative rank");
        assertInvalidArgument(() -> stub.syncGhosts(SyncRequest.newBuilder().setRequesterRank(11).build()),
                              "rank above the configured bound");
        assertNotNull(stub.syncGhosts(SyncRequest.newBuilder().setRequesterRank(10).build()));
    }

    @Test
    void getGhostStatsRejectsRanksOutsideTheBound() throws Exception {
        var stub = inProcessStub(10);
        assertInvalidArgument(() -> stub.getGhostStats(statsRequest(-1)), "negative rank");
        assertInvalidArgument(() -> stub.getGhostStats(statsRequest(11)), "rank above the configured bound");
        assertNotNull(stub.getGhostStats(statsRequest(10)));
    }

    @Test
    void defaultRankBoundRejectsNegativeAndAbsurdRanks() throws Exception {
        var stub = inProcessStub(RankBounds.DEFAULT_MAX_RANK);
        assertInvalidArgument(() -> stub.getGhostStats(statsRequest(-1)), "negative rank");
        assertInvalidArgument(() -> stub.getGhostStats(statsRequest(RankBounds.DEFAULT_MAX_RANK + 1)),
                              "rank above the default bound");
        assertNotNull(stub.getGhostStats(statsRequest(RankBounds.DEFAULT_MAX_RANK)));
    }

    @Test
    void negativeMaxRankIsRefused() {
        assertThrows(IllegalArgumentException.class,
                     () -> new GhostExchangeServiceImpl<>(new NoLayerProvider(), SERIALIZER, LongEntityID.class, -1));
    }

    @Test
    void requestGhostsRejectsMoreBoundaryKeysThanTheCap() throws Exception {
        var stub = inProcessStub(10);
        int cap = boundaryKeyCap();
        var atCap = ghostRequest(1, cap);
        assertNotNull(stub.requestGhosts(atCap), "a request at the cap is served");
        var oversized = ghostRequest(1, cap + 1);
        assertInvalidArgument(() -> stub.requestGhosts(oversized), "boundary keys above the cap");
    }

    // ---- helpers ----------------------------------------------------------------------------------------------

    private GhostCommunicationManager<MortonKey, LongEntityID, String> startManager(
            GrpcCredentialFactory.ServerAuth serverAuth) throws Exception {
        return startManager(serverAuth, GrpcCredentialFactory.mtlsChannel(serverIdentity.key(),
                                                                           serverIdentity.certificate()));
    }

    private GhostCommunicationManager<MortonKey, LongEntityID, String> startManager(
            GrpcCredentialFactory.ServerAuth serverAuth, ChannelCredentials channelCredentials) throws Exception {
        var manager = new GhostCommunicationManager<MortonKey, LongEntityID, String>(
            0, "localhost", 0, SERIALIZER, LongEntityID.class, new MapDiscovery(), serverAuth, channelCredentials);
        managers.add(manager);
        manager.start();
        return manager;
    }

    /** Server side of the mTLS pair: the server's own certificate, trusting only {@code allowed}'s fingerprint. */
    private static GrpcCredentialFactory.ServerAuth pinnedTo(TestCertificates.Identity allowed) {
        PeerVerifier verifier = cert -> TestCertificates.fingerprint(cert).equals(allowed.fingerprint())
                                        ? Optional.of(allowed.fingerprint()) : Optional.empty();
        return GrpcCredentialFactory.serverAuth(serverIdentity.key(), serverIdentity.certificate(), verifier);
    }

    private ManagedChannel channel(int port, ChannelCredentials credentials) {
        var channel = TlsTransport.channelBuilder("localhost:" + port, credentials).build();
        channels.add(channel);
        return channel;
    }

    private GhostExchangeGrpc.GhostExchangeBlockingStub inProcessStub(int maxRank) throws Exception {
        var service = new GhostExchangeServiceImpl<>(new NoLayerProvider(), SERIALIZER, LongEntityID.class, maxRank);
        var name = "ghost-security-" + System.nanoTime();
        servers.add(InProcessServerBuilder.forName(name).directExecutor().addService(service).build().start());
        var channel = InProcessChannelBuilder.forName(name).directExecutor().build();
        channels.add(channel);
        return GhostExchangeGrpc.newBlockingStub(channel);
    }

    private static ServiceDiscovery discoveryFor(int port) {
        var discovery = new MapDiscovery();
        discovery.registerEndpoint(0, "localhost:" + port);
        return discovery;
    }

    private List<String> insecureWarnings() {
        return warnings.list.stream()
                            .filter(e -> e.getLevel() == Level.WARN)
                            .map(ILoggingEvent::getFormattedMessage)
                            .toList();
    }

    private static StatsRequest statsRequest(int rank) {
        return StatsRequest.newBuilder().setRequesterRank(rank).build();
    }

    private static GhostRequest ghostRequest(int rank, int boundaryKeys) {
        var builder = GhostRequest.newBuilder().setRequesterRank(rank).setRequesterTreeId(1L);
        var key = SpatialKey.newBuilder().setTypeId("k").build();
        for (int i = 0; i < boundaryKeys; i++) {
            builder.addBoundaryKeys(key);
        }
        return builder.build();
    }

    private static void assertInvalidArgument(org.junit.jupiter.api.function.Executable call, String what) {
        var ex = assertThrows(StatusRuntimeException.class, call, what + " must be rejected");
        assertEquals(Status.Code.INVALID_ARGUMENT, ex.getStatus().getCode(), what);
        assertFalse(ex.getStatus().getDescription() == null || ex.getStatus().getDescription().isBlank(),
                    "the rejection says why");
    }

    private static int boundaryKeyCap() throws Exception {
        Field f = GhostExchangeServiceImpl.class.getDeclaredField("MAX_BOUNDARY_KEYS");
        f.setAccessible(true);
        return (int) f.get(null);
    }

    /** Serves no ghost layer: every request gets an empty, successful response. */
    private static final class NoLayerProvider
            implements GhostExchangeServiceImpl.GhostLayerProvider<MortonKey, LongEntityID, String> {
        @Override public GhostLayer<MortonKey, LongEntityID, String> getGhostLayer(long treeId) { return null; }
        @Override public int getCurrentRank() { return 0; }
        @Override public void addGhostElement(GhostElement<MortonKey, LongEntityID, String> e) { }
        @Override public void updateGhostElement(GhostElement<MortonKey, LongEntityID, String> e) { }
        @Override public boolean removeGhostElement(String entityId, long treeId) { return false; }
        @Override public StatsResponse getGlobalStats() { return StatsResponse.getDefaultInstance(); }
    }

    private static final class MapDiscovery implements ServiceDiscovery {
        private final Map<Integer, String> endpoints = new ConcurrentHashMap<>();

        @Override public String getEndpoint(int rank) { return endpoints.get(rank); }
        @Override public void registerEndpoint(int rank, String endpoint) { endpoints.put(rank, endpoint); }
        @Override public Map<Integer, String> getAllEndpoints() { return Map.copyOf(endpoints); }
    }
}
