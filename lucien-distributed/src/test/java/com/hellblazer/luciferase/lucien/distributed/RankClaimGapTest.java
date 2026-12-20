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
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinationRequest;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinatorGrpc;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.forest.ghost.ContentSerializer;
import com.hellblazer.luciferase.lucien.forest.ghost.ServiceDiscovery;
import com.hellblazer.luciferase.lucien.forest.ghost.grpc.GhostCommunicationManager;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostExchangeGrpc;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.StatsRequest;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the scope of the rank check (Luciferase-06ujn) so it cannot be widened or closed unnoticed. A sender that is not
 * an active member cannot inject a rank; a claimed rank must be in range; a rank is not bound to the authenticated
 * member, so any active member may claim any rank in range. If rank is ever bound to identity (the identity and
 * certificate work in Luciferase-ah3), the first assertion of each test is the one that must change.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class RankClaimGapTest {

    private static final ContentSerializer<String> SERIALIZER = ContentSerializer.STRING_SERIALIZER;

    /** The rank the other active member is known by; a member claiming it is not stopped. */
    private static final int OTHER_MEMBERS_RANK = 7;

    @TempDir
    static Path certDir;

    private static TestCertificates.Identity serverIdentity;
    private static TestCertificates.Identity memberA;
    private static TestCertificates.Identity memberB;
    private static TestCertificates.Identity nonMember;

    private final List<ManagedChannel>                                              channels = new ArrayList<>();
    private final List<Server>                                                      servers  = new ArrayList<>();
    private final List<GhostCommunicationManager<MortonKey, LongEntityID, String>> managers = new ArrayList<>();
    private final List<BalanceCoordinatorServer>                                    services = new ArrayList<>();

    @BeforeAll
    static void generateCertificates() throws Exception {
        serverIdentity = TestCertificates.generate("gap-server", certDir, "Ed25519");
        memberA = TestCertificates.generate("gap-member-a", certDir, "Ed25519");
        memberB = TestCertificates.generate("gap-member-b", certDir, "Ed25519");
        nonMember = TestCertificates.generate("gap-non-member", certDir, "Ed25519");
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

    @Test
    void ghostServerAcceptsAnActiveMembersClaimToAnotherMembersRank() throws Exception {
        var discovery = new MapDiscovery();
        var manager = new GhostCommunicationManager<MortonKey, LongEntityID, String>(
            0, "localhost", 0, SERIALIZER, LongEntityID.class, discovery, activeMembers(),
            GrpcCredentialFactory.mtlsChannel(serverIdentity.key(), serverIdentity.certificate(), cert -> Optional.of("s")));
        managers.add(manager);
        manager.start();
        // member B is the one that holds OTHER_MEMBERS_RANK; member A is authenticated as itself and claims it anyway
        discovery.registerEndpoint(OTHER_MEMBERS_RANK, "localhost:1");
        var asA = ghost(manager.getPort(), memberA);

        assertNotNull(asA.getGhostStats(StatsRequest.newBuilder().setRequesterRank(OTHER_MEMBERS_RANK).build()),
                      "the gap: an authenticated active member may claim another member's in-range rank");

        var outsider = ghost(manager.getPort(), nonMember);
        var refused = assertThrows(StatusRuntimeException.class, () -> outsider.getGhostStats(
            StatsRequest.newBuilder().setRequesterRank(OTHER_MEMBERS_RANK).build()));
        assertEquals(Status.Code.UNAUTHENTICATED, refused.getStatus().getCode(),
                     "a sender that is not an active member cannot inject a rank");

        var outOfRange = assertThrows(StatusRuntimeException.class, () -> asA.getGhostStats(
            StatsRequest.newBuilder().setRequesterRank(RankBounds.DEFAULT_MAX_RANK + 1).build()));
        assertEquals(Status.Code.INVALID_ARGUMENT, outOfRange.getStatus().getCode(),
                     "a claimed rank must be in range");
    }

    @Test
    void balanceServerAcceptsAnActiveMembersClaimToAnotherMembersRank() throws Exception {
        var service = new BalanceCoordinatorServer(new BalanceServerSecurityTest.StubProvider());
        services.add(service);
        var server = service.buildServer(0, activeMembers(), 1 << 20).start();
        servers.add(server);
        var asA = balance(server.getPort(), memberA);

        assertTrue(asA.coordinateBalance(coordination(OTHER_MEMBERS_RANK)).getCoordinationAccepted(),
                   "the gap: an authenticated active member may claim another member's in-range rank");

        var outsider = balance(server.getPort(), nonMember);
        var refused = assertThrows(StatusRuntimeException.class,
                                   () -> outsider.coordinateBalance(coordination(OTHER_MEMBERS_RANK)));
        assertEquals(Status.Code.UNAUTHENTICATED, refused.getStatus().getCode(),
                     "a sender that is not an active member cannot inject a rank");

        var outOfRange = assertThrows(StatusRuntimeException.class,
                                      () -> asA.coordinateBalance(coordination(RankBounds.DEFAULT_MAX_RANK + 1)));
        assertEquals(Status.Code.INVALID_ARGUMENT, outOfRange.getStatus().getCode(),
                     "a claimed rank must be in range");
    }

    // ---- helpers ----------------------------------------------------------------------------------------------

    /** Server credentials whose verifier admits exactly members A and B, the active members. */
    private static GrpcCredentialFactory.ServerAuth activeMembers() {
        Set<String> active = Set.of(memberA.fingerprint(), memberB.fingerprint());
        PeerVerifier verifier = cert -> active.contains(TestCertificates.fingerprint(cert))
                                        ? Optional.of(TestCertificates.fingerprint(cert)) : Optional.empty();
        return GrpcCredentialFactory.serverAuth(serverIdentity.key(), serverIdentity.certificate(), verifier);
    }

    private GhostExchangeGrpc.GhostExchangeBlockingStub ghost(int port, TestCertificates.Identity caller) {
        return GhostExchangeGrpc.newBlockingStub(channel(port, caller));
    }

    private BalanceCoordinatorGrpc.BalanceCoordinatorBlockingStub balance(int port, TestCertificates.Identity caller) {
        return BalanceCoordinatorGrpc.newBlockingStub(channel(port, caller));
    }

    private ManagedChannel channel(int port, TestCertificates.Identity caller) {
        var channel = TlsTransport.channelBuilder("localhost:" + port,
                                                  GrpcCredentialFactory.mtlsChannel(caller.key(), caller.certificate(),
                                                                                    cert -> Optional.of("server")))
                                  .build();
        channels.add(channel);
        return channel;
    }

    private static BalanceCoordinationRequest coordination(int rank) {
        return BalanceCoordinationRequest.newBuilder().setInitiatorRank(rank).setInitiatorTreeId(1L)
                                         .setTotalPartitions(2).setMaxRounds(1).setRefinementThreshold(0.2f).build();
    }

    private static final class MapDiscovery implements ServiceDiscovery {
        private final Map<Integer, String> endpoints = new ConcurrentHashMap<>();

        @Override public String getEndpoint(int rank) { return endpoints.get(rank); }
        @Override public void registerEndpoint(int rank, String endpoint) { endpoints.put(rank, endpoint); }
        @Override public Map<Integer, String> getAllEndpoints() { return Map.copyOf(endpoints); }
    }
}
