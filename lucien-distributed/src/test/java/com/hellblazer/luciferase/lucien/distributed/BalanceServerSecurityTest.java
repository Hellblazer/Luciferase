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
import com.hellblazer.luciferase.lucien.balancing.grpc.BalanceCoordinatorServer;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinationRequest;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinatorGrpc;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceStatistics;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceViolation;
import com.hellblazer.luciferase.lucien.balancing.proto.RefinementRequest;
import com.hellblazer.luciferase.lucien.balancing.proto.ViolationBatch;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.SpatialKey;
import io.grpc.ChannelCredentials;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The balance gRPC server's security behaviour (RDR-005, RDR-013, Luciferase-va5, Luciferase-06ujn): the wire-facing
 * host from {@link BalanceCoordinatorServer#buildServer} over real loopback mTLS, the explicit logged opt-out, the
 * inbound size bound, and the rank and key-count bounds. Certificates are generated at test time and ports are
 * OS-assigned.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class BalanceServerSecurityTest {

    @TempDir
    static Path certDir;

    private static TestCertificates.Identity serverIdentity;
    private static TestCertificates.Identity trustedPeer;
    private static TestCertificates.Identity strangerPeer;

    private final List<ManagedChannel>            channels = new ArrayList<>();
    private final List<Server>                    servers  = new ArrayList<>();
    private final List<BalanceCoordinatorServer>  services = new ArrayList<>();
    private ListAppender<ILoggingEvent>           warnings;
    private Logger                                securityLogger;

    @BeforeAll
    static void generateCertificates() throws Exception {
        serverIdentity = TestCertificates.generate("balance-server", certDir);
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
        for (var server : servers) {
            server.shutdownNow();
            server.awaitTermination(5, TimeUnit.SECONDS);
        }
        services.forEach(BalanceCoordinatorServer::shutdown);
    }

    // ---- mTLS: valid / untrusted / plaintext ------------------------------------------------------------------

    @Test
    void validPeerIsServed() throws Exception {
        var server = startSecure(pinnedTo(trustedPeer), 1 << 20);
        var stub = stub(server.getPort(), GrpcCredentialFactory.mtlsChannel(trustedPeer.key(),
                                                                            trustedPeer.certificate()));
        var response = stub.coordinateBalance(coordination(1));
        assertTrue(response.getCoordinationAccepted(), "a peer the verifier accepts must be served");
    }

    @Test
    void untrustedCertificateIsRejectedWithUnauthenticated() throws Exception {
        var server = startSecure(pinnedTo(trustedPeer), 1 << 20);
        var stub = stub(server.getPort(), GrpcCredentialFactory.mtlsChannel(strangerPeer.key(),
                                                                            strangerPeer.certificate()));
        var ex = assertThrows(StatusRuntimeException.class, () -> stub.coordinateBalance(coordination(1)));
        assertEquals(Status.Code.UNAUTHENTICATED, ex.getStatus().getCode());
    }

    @Test
    void plaintextToSecureServerFails() throws Exception {
        var server = startSecure(pinnedTo(trustedPeer), 1 << 20);
        var stub = stub(server.getPort(), GrpcCredentialFactory.insecureChannel());
        var ex = assertThrows(StatusRuntimeException.class, () -> stub.coordinateBalance(coordination(1)));
        assertEquals(Status.Code.UNAVAILABLE, ex.getStatus().getCode());
        assertTrue(insecureWarnings().isEmpty(), "a secure server must not log the plaintext warning");
    }

    // ---- the explicit, logged opt-out -------------------------------------------------------------------------

    @Test
    void insecureOptOutServesPlaintextAndWarns() throws Exception {
        var server = startServer(GrpcCredentialFactory.ServerAuth.insecure(), 1 << 20);
        var stub = stub(server.getPort(), GrpcCredentialFactory.insecureChannel());
        assertTrue(stub.coordinateBalance(coordination(1)).getCoordinationAccepted(),
                   "the opt-out serves plaintext when it is asked for");
        var messages = insecureWarnings();
        assertTrue(messages.stream().anyMatch(m -> m.contains("BalanceCoordinatorServer") && m.contains("PLAINTEXT")),
                   "the opt-out must be logged at WARN, got " + messages);
    }

    @Test
    void missingServerAuthIsRefusedNotReadAsInsecure() {
        var service = service(10);
        assertThrows(NullPointerException.class, () -> service.buildServer(0, null, 1 << 20));
    }

    // ---- request bounds ---------------------------------------------------------------------------------------

    @Test
    void oversizedMessageIsRejectedAtTheInboundBound() throws Exception {
        var server = startServer(GrpcCredentialFactory.ServerAuth.insecure(), 256);
        var stub = stub(server.getPort(), GrpcCredentialFactory.insecureChannel());
        var oversized = refinement(1, 200);   // 200 keys serialize to far more than 256 bytes
        var ex = assertThrows(StatusRuntimeException.class, () -> stub.requestRefinement(oversized));
        assertEquals(Status.Code.RESOURCE_EXHAUSTED, ex.getStatus().getCode());
        assertNotNull(stub.coordinateBalance(coordination(1)), "a small request still passes under the same bound");
    }

    @Test
    void everyRpcRejectsRanksOutsideTheBound() throws Exception {
        var stub = inProcessStub(10);
        assertInvalidArgument(() -> stub.requestRefinement(refinement(-1, 0)), "refinement, negative rank");
        assertInvalidArgument(() -> stub.requestRefinement(refinement(11, 0)), "refinement, rank above the bound");
        assertInvalidArgument(() -> stub.coordinateBalance(coordination(-1)), "coordination, negative rank");
        assertInvalidArgument(() -> stub.coordinateBalance(coordination(11)), "coordination, rank above the bound");
        assertInvalidArgument(() -> stub.getBalanceStatistics(coordination(-1)), "statistics, negative rank");
        assertInvalidArgument(() -> stub.getBalanceStatistics(coordination(11)), "statistics, rank above the bound");
        assertInvalidArgument(() -> stub.exchangeViolations(violations(-1)), "violations, negative rank");
        assertInvalidArgument(() -> stub.exchangeViolations(violations(11)), "violations, rank above the bound");

        assertNotNull(stub.requestRefinement(refinement(10, 0)), "the bound itself is accepted");
        assertNotNull(stub.coordinateBalance(coordination(10)));
        assertNotNull(stub.getBalanceStatistics(coordination(10)));
        assertNotNull(stub.exchangeViolations(violations(10)));
    }

    @Test
    void refinementRejectsMoreBoundaryKeysThanTheCap() throws Exception {
        var stub = inProcessStub(10);
        int cap = boundaryKeyCap();
        assertNotNull(stub.requestRefinement(refinement(1, cap)), "a request at the cap is served");
        assertInvalidArgument(() -> stub.requestRefinement(refinement(1, cap + 1)), "boundary keys above the cap");
    }

    @Test
    void violationExchangeRejectsMoreViolationsThanTheCap() throws Exception {
        var stub = inProcessStub(10);
        int cap = violationCap();
        assertNotNull(stub.exchangeViolations(violationBatch(1, cap)), "a batch at the cap is served");
        assertInvalidArgument(() -> stub.exchangeViolations(violationBatch(1, cap + 1)), "violations above the cap");
    }

    @Test
    void violationExchangeRejectsEmbeddedRanksOutsideTheBoundBeforeTouchingState() throws Exception {
        var provider = new CountingProvider();
        var stub = inProcessStub(10, provider);
        assertInvalidArgument(() -> stub.exchangeViolations(violations(1).toBuilder().setResponderRank(-1).build()),
                              "responder_rank, negative");
        assertInvalidArgument(() -> stub.exchangeViolations(violations(1).toBuilder().setResponderRank(11).build()),
                              "responder_rank, above the bound");
        assertInvalidArgument(() -> stub.exchangeViolations(withSourceRank(2, 11)), "source_rank, above the bound");
        assertInvalidArgument(() -> stub.exchangeViolations(withSourceRank(2, -1)), "source_rank, negative");
        assertInvalidArgument(() -> stub.exchangeViolations(violations(1).toBuilder().addMissingRanks(11).build()),
                              "missing_ranks, above the bound");
        assertInvalidArgument(() -> stub.exchangeViolations(violations(1).toBuilder().addMissingRanks(-1).build()),
                              "missing_ranks, negative");
        var tooMany = violations(1).toBuilder().addAllMissingRanks(Collections.nCopies(violationCap() + 1, 1)).build();
        assertInvalidArgument(() -> stub.exchangeViolations(tooMany), "missing_ranks, more than the cap");
        assertEquals(0, provider.violationCalls.get(), "no violation reaches the provider when a rank is out of range");

        assertNotNull(stub.exchangeViolations(withSourceRank(2, 10)), "the bound itself is accepted");
        assertEquals(1, provider.violationCalls.get());
    }

    @Test
    void aBalanceUpdateWithARankKeyOutsideTheBoundEndsTheStreamBeforeTouchingState() throws Exception {
        var provider = new CountingProvider();
        var stub = BalanceCoordinatorGrpc.newStub(inProcessChannel(10, provider));

        var accepted = streamOnce(stub, BalanceStatistics.newBuilder().putRefinementsPerRank(10, 1).build());
        assertTrue(accepted instanceof BalanceStatistics, "a rank key in the bound is echoed the local statistics");
        int before = provider.statisticsCalls.get();

        for (int rank : new int[] { 11, -1 }) {
            var rejected = streamOnce(stub, BalanceStatistics.newBuilder().putRefinementsPerRank(rank, 1).build());
            var error = assertInstanceOf(StatusRuntimeException.class, rejected, "rank key " + rank);
            assertEquals(Status.Code.INVALID_ARGUMENT, error.getStatus().getCode());
        }
        assertEquals(before, provider.statisticsCalls.get(), "no statistics are read for an out-of-range rank key");
    }

    @Test
    void negativeMaxRankIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> new BalanceCoordinatorServer(new StubProvider(), -1));
    }

    // ---- helpers ----------------------------------------------------------------------------------------------

    private BalanceCoordinatorServer service(int maxRank) {
        var service = new BalanceCoordinatorServer(new StubProvider(), maxRank);
        services.add(service);
        return service;
    }

    private Server startSecure(GrpcCredentialFactory.ServerAuth auth, int maxInboundBytes) throws Exception {
        return startServer(auth, maxInboundBytes);
    }

    private Server startServer(GrpcCredentialFactory.ServerAuth auth, int maxInboundBytes) throws Exception {
        var server = service(RankBounds.DEFAULT_MAX_RANK).buildServer(0, auth, maxInboundBytes).start();
        servers.add(server);
        return server;
    }

    private static GrpcCredentialFactory.ServerAuth pinnedTo(TestCertificates.Identity allowed) {
        PeerVerifier verifier = cert -> TestCertificates.fingerprint(cert).equals(allowed.fingerprint())
                                        ? Optional.of(allowed.fingerprint()) : Optional.empty();
        return GrpcCredentialFactory.serverAuth(serverIdentity.key(), serverIdentity.certificate(), verifier);
    }

    private BalanceCoordinatorGrpc.BalanceCoordinatorBlockingStub stub(int port, ChannelCredentials credentials) {
        var channel = TlsTransport.channelBuilder("localhost:" + port, credentials).build();
        channels.add(channel);
        return BalanceCoordinatorGrpc.newBlockingStub(channel);
    }

    private BalanceCoordinatorGrpc.BalanceCoordinatorBlockingStub inProcessStub(int maxRank) throws Exception {
        return inProcessStub(maxRank, new StubProvider());
    }

    private BalanceCoordinatorGrpc.BalanceCoordinatorBlockingStub inProcessStub(int maxRank,
                                                                                BalanceCoordinatorServer.BalanceProvider provider)
    throws Exception {
        return BalanceCoordinatorGrpc.newBlockingStub(inProcessChannel(maxRank, provider));
    }

    private ManagedChannel inProcessChannel(int maxRank, BalanceCoordinatorServer.BalanceProvider provider)
    throws Exception {
        var service = new BalanceCoordinatorServer(provider, maxRank);
        services.add(service);
        var name = "balance-security-" + System.nanoTime();
        servers.add(InProcessServerBuilder.forName(name).directExecutor().addService(service).build().start());
        var channel = InProcessChannelBuilder.forName(name).directExecutor().build();
        channels.add(channel);
        return channel;
    }

    /** Opens a stream, sends one message, and returns the first echo or the error that ended the stream. */
    private static Object streamOnce(BalanceCoordinatorGrpc.BalanceCoordinatorStub stub, BalanceStatistics message)
    throws Exception {
        var outcome = new CompletableFuture<Object>();
        var requests = stub.streamBalanceUpdates(new StreamObserver<BalanceStatistics>() {
            @Override public void onNext(BalanceStatistics echo) { outcome.complete(echo); }
            @Override public void onError(Throwable t) { outcome.complete(t); }
            @Override public void onCompleted() { outcome.complete("completed"); }
        });
        requests.onNext(message);
        var result = outcome.get(20, TimeUnit.SECONDS);
        if (!(result instanceof Throwable)) {
            requests.onCompleted();
        }
        return result;
    }

    /** A batch from rank 1 whose violation number {@code at} (of three) names {@code sourceRank}. */
    private static ViolationBatch withSourceRank(int at, int sourceRank) {
        var builder = ViolationBatch.newBuilder().setRequesterRank(1).setResponderRank(1).setRoundNumber(1);
        for (int i = 0; i < 3; i++) {
            builder.addViolations(BalanceViolation.newBuilder().setSourceRank(i == at ? sourceRank : 1));
        }
        return builder.build();
    }

    private List<String> insecureWarnings() {
        return warnings.list.stream()
                            .filter(e -> e.getLevel() == Level.WARN)
                            .map(ILoggingEvent::getFormattedMessage)
                            .toList();
    }

    private static BalanceCoordinationRequest coordination(int rank) {
        return BalanceCoordinationRequest.newBuilder().setInitiatorRank(rank).setInitiatorTreeId(1L)
                                         .setTotalPartitions(2).setMaxRounds(1).setRefinementThreshold(0.2f).build();
    }

    private static RefinementRequest refinement(int rank, int boundaryKeys) {
        var builder = RefinementRequest.newBuilder().setRequesterRank(rank).setRequesterTreeId(1L).setRoundNumber(1);
        var key = SpatialKey.newBuilder().setTypeId("k").build();
        for (int i = 0; i < boundaryKeys; i++) {
            builder.addBoundaryKeys(key);
        }
        return builder.build();
    }

    private static ViolationBatch violations(int rank) {
        return ViolationBatch.newBuilder().setRequesterRank(rank).setRoundNumber(1).build();
    }

    private static void assertInvalidArgument(Executable call, String what) {
        var ex = assertThrows(StatusRuntimeException.class, call, what + " must be rejected");
        assertEquals(Status.Code.INVALID_ARGUMENT, ex.getStatus().getCode(), what);
    }

    private static ViolationBatch violationBatch(int rank, int violations) {
        var builder = ViolationBatch.newBuilder().setRequesterRank(rank).setRoundNumber(1);
        var violation = BalanceViolation.getDefaultInstance();
        for (int i = 0; i < violations; i++) {
            builder.addViolations(violation);
        }
        return builder.build();
    }

    private static int violationCap() throws Exception {
        Field f = BalanceCoordinatorServer.class.getDeclaredField("MAX_VIOLATIONS");
        f.setAccessible(true);
        return (int) f.get(null);
    }

    private static int boundaryKeyCap() throws Exception {
        Field f = BalanceCoordinatorServer.class.getDeclaredField("MAX_BOUNDARY_KEYS");
        f.setAccessible(true);
        return (int) f.get(null);
    }

    /** As {@link StubProvider}, counting the calls that reach it. */
    static final class CountingProvider implements BalanceCoordinatorServer.BalanceProvider {
        final AtomicInteger violationCalls  = new AtomicInteger();
        final AtomicInteger statisticsCalls = new AtomicInteger();

        @Override public int getCurrentRank() { return 0; }
        @Override public List<GhostElement> getGhostElementsForRefinement(RefinementRequest request) { return List.of(); }
        @Override public boolean acceptCoordination(BalanceCoordinationRequest request) { return true; }
        @Override public int assignRound(BalanceCoordinationRequest request) { return 1; }
        @Override public BalanceStatistics getStatistics() {
            statisticsCalls.incrementAndGet();
            return BalanceStatistics.getDefaultInstance();
        }
        @Override public void recordRefinementRequest(RefinementRequest request) { }
        @Override public void recordRefinementApplied(int rank, int count) { }
        @Override public ViolationBatch processViolations(ViolationBatch batch) {
            violationCalls.incrementAndGet();
            return ViolationBatch.getDefaultInstance();
        }
    }

    /** Accepts every coordination, serves no ghost elements, echoes empty violation batches. */
    static class StubProvider implements BalanceCoordinatorServer.BalanceProvider {
        @Override public int getCurrentRank() { return 0; }
        @Override public List<GhostElement> getGhostElementsForRefinement(RefinementRequest request) { return List.of(); }
        @Override public boolean acceptCoordination(BalanceCoordinationRequest request) { return true; }
        @Override public int assignRound(BalanceCoordinationRequest request) { return 1; }
        @Override public BalanceStatistics getStatistics() { return BalanceStatistics.getDefaultInstance(); }
        @Override public void recordRefinementRequest(RefinementRequest request) { }
        @Override public void recordRefinementApplied(int rank, int count) { }
        @Override public ViolationBatch processViolations(ViolationBatch batch) { return ViolationBatch.getDefaultInstance(); }
    }
}
