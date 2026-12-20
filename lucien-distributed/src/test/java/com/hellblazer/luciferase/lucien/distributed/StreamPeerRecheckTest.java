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
import com.hellblazer.luciferase.common.grpc.PeerAuthInterceptor;
import com.hellblazer.luciferase.common.grpc.PeerVerifier;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.balancing.grpc.BalanceCoordinatorServer;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinatorGrpc;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceStatistics;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.forest.ghost.ContentSerializer;
import com.hellblazer.luciferase.lucien.forest.ghost.ServiceDiscovery;
import com.hellblazer.luciferase.lucien.forest.ghost.grpc.GhostCommunicationManager;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostAck;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostExchangeGrpc;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostRemoval;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostUpdate;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An open stream of each service, over real mTLS, is closed {@code UNAUTHENTICATED} at the message that follows the
 * member's departure from the view, once the server's recheck interval has passed (Luciferase-va5). The interval is
 * driven by a {@code TestClock}: no sleep, and the stream is closed by the recheck, not by chance of timing.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class StreamPeerRecheckTest {

    private static final long INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1);

    private static final ContentSerializer<String> SERIALIZER = new ContentSerializer<>() {
        @Override public byte[] serialize(String content) { return content.getBytes(StandardCharsets.UTF_8); }
        @Override public String deserialize(byte[] bytes) { return new String(bytes, StandardCharsets.UTF_8); }
        @Override public String getContentType() { return "string"; }
    };

    @TempDir
    static Path certDir;

    private static TestCertificates.Identity serverIdentity;
    private static TestCertificates.Identity memberIdentity;

    private final TestClock    clock    = new TestClock(10_000_000L);
    private final Set<String>  members  = ConcurrentHashMap.newKeySet();
    private final PeerVerifier verifier = cert -> members.contains(TestCertificates.fingerprint(cert))
                                                  ? Optional.of("member") : Optional.empty();
    private ManagedChannel                                             channel;
    private Server                                                     server;
    private GhostCommunicationManager<MortonKey, LongEntityID, String> manager;
    private BalanceCoordinatorServer                                   balance;

    @BeforeAll
    static void generateCertificates() throws Exception {
        serverIdentity = TestCertificates.generate("recheck-server", certDir, "Ed25519");
        memberIdentity = TestCertificates.generate("recheck-member", certDir, "Ed25519");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (channel != null) {
            channel.shutdownNow();
            channel.awaitTermination(5, TimeUnit.SECONDS);
        }
        if (manager != null) {
            manager.shutdown();
        }
        if (server != null) {
            server.shutdownNow();
            server.awaitTermination(5, TimeUnit.SECONDS);
        }
        if (balance != null) {
            balance.shutdown();
        }
    }

    @Test
    void aGhostStreamOfAMemberWhoLeftTheViewIsClosedAtItsNextMessage() throws Exception {
        manager = new GhostCommunicationManager<>(0, "localhost", 0, SERIALIZER, LongEntityID.class,
                                                  new EmptyDiscovery(), serverAuth(),
                                                  GrpcCredentialFactory.insecureChannel());
        manager.start();
        connect(manager.getPort());

        var first = new CompletableFuture<Object>();
        var closed = new CompletableFuture<Throwable>();
        var requests = GhostExchangeGrpc.newStub(channel).streamGhostUpdates(new StreamObserver<GhostAck>() {
            @Override public void onNext(GhostAck ack) { first.complete(ack); }
            @Override public void onError(Throwable t) { closed.complete(t); }
            @Override public void onCompleted() { }
        });
        requests.onNext(removal());
        assertInstanceOf(GhostAck.class, first.get(30, TimeUnit.SECONDS), "a member's message is served");

        members.clear();
        clock.advance(TimeUnit.NANOSECONDS.toMillis(INTERVAL_NANOS));
        requests.onNext(removal());

        assertUnauthenticated(closed);
    }

    @Test
    void aBalanceStreamOfAMemberWhoLeftTheViewIsClosedAtItsNextMessage() throws Exception {
        balance = new BalanceCoordinatorServer(new BalanceServerSecurityTest.StubProvider());
        server = balance.buildServer(0, serverAuth(), 1 << 20).start();
        connect(server.getPort());

        var first = new CompletableFuture<Object>();
        var closed = new CompletableFuture<Throwable>();
        var requests = BalanceCoordinatorGrpc.newStub(channel).streamBalanceUpdates(new StreamObserver<BalanceStatistics>() {
            @Override public void onNext(BalanceStatistics stats) { first.complete(stats); }
            @Override public void onError(Throwable t) { closed.complete(t); }
            @Override public void onCompleted() { }
        });
        requests.onNext(BalanceStatistics.getDefaultInstance());
        assertInstanceOf(BalanceStatistics.class, first.get(30, TimeUnit.SECONDS), "a member's message is served");

        members.clear();
        clock.advance(TimeUnit.NANOSECONDS.toMillis(INTERVAL_NANOS));
        requests.onNext(BalanceStatistics.getDefaultInstance());

        assertUnauthenticated(closed);
    }

    @Test
    void aMessageInsideTheIntervalDoesNotAskAgain() throws Exception {
        balance = new BalanceCoordinatorServer(new BalanceServerSecurityTest.StubProvider());
        server = balance.buildServer(0, serverAuth(), 1 << 20).start();
        connect(server.getPort());

        var replies = new LinkedBlockingQueue<Object>();
        var closed = new CompletableFuture<Throwable>();
        var requests = BalanceCoordinatorGrpc.newStub(channel).streamBalanceUpdates(new StreamObserver<BalanceStatistics>() {
            @Override public void onNext(BalanceStatistics stats) { replies.add(stats); }
            @Override public void onError(Throwable t) { closed.complete(t); }
            @Override public void onCompleted() { }
        });
        requests.onNext(BalanceStatistics.getDefaultInstance());
        assertInstanceOf(BalanceStatistics.class, replies.poll(30, TimeUnit.SECONDS));

        members.clear();
        clock.advance(TimeUnit.NANOSECONDS.toMillis(INTERVAL_NANOS) - 1);
        requests.onNext(BalanceStatistics.getDefaultInstance());
        assertInstanceOf(BalanceStatistics.class, replies.poll(30, TimeUnit.SECONDS),
                         "one millisecond short of the interval the member is not asked about again");
        assertFalse(closed.isDone());
    }

    // ---- helpers ----------------------------------------------------------------------------------------------

    private GrpcCredentialFactory.ServerAuth serverAuth() {
        members.add(memberIdentity.fingerprint());
        return new GrpcCredentialFactory.ServerAuth(
            GrpcCredentialFactory.mtlsServer(serverIdentity.key(), serverIdentity.certificate()),
            new PeerAuthInterceptor(verifier, clock, INTERVAL_NANOS));
    }

    private void connect(int port) {
        channel = TlsTransport.channelBuilder("localhost:" + port, GrpcCredentialFactory.mtlsChannel(
            memberIdentity.key(), memberIdentity.certificate(), cert -> Optional.of("server"))).build();
    }

    private static GhostUpdate removal() {
        return GhostUpdate.newBuilder().setRemove(GhostRemoval.newBuilder().setEntityId("1").setSourceTreeId(1L))
                          .build();
    }

    private static void assertUnauthenticated(CompletableFuture<Throwable> closed) throws Exception {
        var error = assertInstanceOf(StatusRuntimeException.class, closed.get(30, TimeUnit.SECONDS),
                                     "the stream ends with an error");
        assertEquals(Status.Code.UNAUTHENTICATED, error.getStatus().getCode());
        assertTrue(error.getStatus().getDescription().contains("no longer verified"), error.getStatus().toString());
    }

    private static final class EmptyDiscovery implements ServiceDiscovery {
        @Override public String getEndpoint(int rank) { return null; }
        @Override public void registerEndpoint(int rank, String endpoint) { }
        @Override public Map<Integer, String> getAllEndpoints() { return Map.of(); }
    }
}
