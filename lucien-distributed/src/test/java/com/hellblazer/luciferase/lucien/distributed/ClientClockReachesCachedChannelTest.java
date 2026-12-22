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
package com.hellblazer.luciferase.lucien.distributed;

import com.hellblazer.luciferase.common.grpc.GrpcCredentialFactory;
import com.hellblazer.luciferase.common.grpc.PeerVerifier;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.balancing.grpc.BalanceCoordinatorClient;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinationRequest;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinatorGrpc;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceStatistics;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.forest.ghost.ContentSerializer;
import com.hellblazer.luciferase.lucien.forest.ghost.ServiceDiscovery;
import com.hellblazer.luciferase.lucien.forest.ghost.grpc.SimpleServiceDiscovery;
import com.hellblazer.luciferase.lucien.forest.ghost.grpc.GhostServiceClient;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostExchangeGrpc;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.StatsRequest;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.StatsResponse;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import io.grpc.BindableService;
import io.grpc.Server;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A clock given to a client reaches a channel the client had already built and cached: the hold the channel puts on a
 * server it refuses ends on the new clock (Luciferase-mt7hi).
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class ClientClockReachesCachedChannelTest {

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
    Path certDir;

    private final List<Server>  servers        = new ArrayList<>();
    private final AtomicBoolean serverIsMember = new AtomicBoolean(true);

    @AfterEach
    void stopServers() throws Exception {
        for (var server : servers) {
            server.shutdownNow();
            server.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    /** Starts a TLS server with {@code service} and returns its port. */
    private int serve(BindableService service) throws Exception {
        var identity = TestCertificates.generate("cached-server", certDir, "Ed25519");
        var server = TlsTransport.serverBuilder(0, GrpcCredentialFactory.mtlsServer(identity.key(),
                                                                                    identity.certificate()))
                                 .addService(service)
                                 .build()
                                 .start();
        servers.add(server);
        return server.getPort();
    }

    private io.grpc.ChannelCredentials credentials() throws Exception {
        var identity = TestCertificates.generate("cached-client", certDir, "Ed25519");
        PeerVerifier verifier = cert -> serverIsMember.get() ? Optional.of("server") : Optional.empty();
        return GrpcCredentialFactory.mtlsChannel(identity.key(), identity.certificate(), verifier);
    }

    /**
     * Call, so that the channel is built; replace the clock; have the server refused; then move only the new clock past
     * the hold. A channel still on the first clock would hold every call off for good. The clock is replaced once more
     * during a second refusal's hold, by one that reads far behind: the hold must end on that one too.
     */
    private void holdEndsOnTheReplacementClock(Consumer<Clock> setClock, Supplier<Object> call) {
        var first = new TestClock(1_000);
        var second = new TestClock(10_000_000);
        setClock.accept(first);
        assertNotNull(call.get(), "precondition: the channel is built and the server served");

        setClock.accept(second);
        serverIsMember.set(false);
        assertNull(call.get(), "the server left the view and is refused");
        serverIsMember.set(true);
        assertNull(call.get(), "and held off while no time passes");

        second.advance(TimeUnit.MINUTES.toMillis(1));

        assertNotNull(call.get(), "the hold has passed on the clock the client has now");

        serverIsMember.set(false);
        assertNull(call.get(), "refused again");
        serverIsMember.set(true);
        var third = new TestClock(1_000);
        setClock.accept(third);
        assertNull(call.get(), "replacing the clock ends no hold");

        third.advance(TimeUnit.MINUTES.toMillis(1));

        assertNotNull(call.get(), "a hold taken on the old clock runs out on the new one");
    }

    @Test
    void aChannelIsNotBuiltWithAClockThatCannotTimeIt() throws Exception {
        var credentials = credentials();

        assertThrows(IllegalArgumentException.class,
                     () -> TlsTransport.channelBuilder("localhost:1", credentials, Clock.fixed(5)));
    }

    @Test
    void theGhostClientsCachedChannelTakesAClockSetLater() throws Exception {
        var port = serve(new GhostExchangeGrpc.GhostExchangeImplBase() {
            @Override
            public void getGhostStats(StatsRequest request, StreamObserver<StatsResponse> responses) {
                responses.onNext(StatsResponse.getDefaultInstance());
                responses.onCompleted();
            }
        });
        var discovery = new SimpleServiceDiscovery("localhost", 0);
        discovery.registerEndpoint(0, "localhost:" + port);
        var client = new GhostServiceClient<MortonKey, LongEntityID, String>(1, SERIALIZER, LongEntityID.class,
                                                                             discovery, credentials());
        try {
            holdEndsOnTheReplacementClock(client::setClock, () -> client.getRemoteStats(0));
            assertThrows(IllegalArgumentException.class, () -> client.setClock(Clock.fixed(5)));
        } finally {
            client.shutdown();
        }
    }

    @Test
    void theBalanceClientsCachedChannelTakesAClockSetLater() throws Exception {
        var port = serve(new BalanceCoordinatorGrpc.BalanceCoordinatorImplBase() {
            @Override
            public void getBalanceStatistics(BalanceCoordinationRequest request,
                                             StreamObserver<BalanceStatistics> responses) {
                responses.onNext(BalanceStatistics.getDefaultInstance());
                responses.onCompleted();
            }
        });
        var discovery = new BalanceCoordinatorClient.ServiceDiscovery() {
            @Override
            public String getEndpoint(int rank) {
                return "localhost:" + port;
            }

            @Override
            public void registerEndpoint(int rank, String endpoint) {
            }

            @Override
            public Map<Integer, String> getAllEndpoints() {
                return Map.of(0, "localhost:" + port);
            }
        };
        var client = new BalanceCoordinatorClient(1, discovery, 10, 100L, credentials());
        try {
            holdEndsOnTheReplacementClock(client::setClock, () -> client.getRemoteStatistics(0));
            assertThrows(IllegalArgumentException.class, () -> client.setClock(Clock.fixed(5)));
        } finally {
            client.shutdown();
        }
    }
}
