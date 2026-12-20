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
import com.hellblazer.luciferase.common.grpc.PeerAuthInterceptor;
import com.hellblazer.luciferase.lucien.balancing.grpc.BalanceCoordinatorClient;
import com.hellblazer.luciferase.lucien.balancing.grpc.BalanceCoordinatorServer;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.forest.ghost.ContentSerializer;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.forest.ghost.ServiceDiscovery;
import com.hellblazer.luciferase.lucien.forest.ghost.grpc.GhostCommunicationManager;
import com.hellblazer.luciferase.lucien.forest.ghost.grpc.GhostServiceClient;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostExchangeGrpc;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.StatsRequest;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-005 per-client credential plumbing: the credentials a client, a communication manager or a balance host is
 * given are the ones its channel or server uses. Each case can fail: a client given TLS credentials must fail against
 * a plaintext server, a client given plaintext must succeed against it, and an interceptor that a manager is given
 * must deny a call that no verifier vouches for. The verification itself is covered by
 * {@code GhostServerSecurityTest} and {@code BalanceServerSecurityTest} here, and by {@code FirefliesGrpcSecurityTest}
 * in {@code simulation} with the real {@code FirefliesPeerVerifier}.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class CredentialPlumbingTest {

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

    @Test
    void ghostServiceClientUsesTheCredentialsItIsGiven() throws Exception {
        var manager = plaintextManager();
        try {
            var peer = TestCertificates.generate("plumbing-ghost-peer", certDir);
            var plaintext = new GhostServiceClient<MortonKey, LongEntityID, String>(
                1, SERIALIZER, LongEntityID.class, ghostDiscovery(manager.getPort()),
                GrpcCredentialFactory.insecureChannel());
            var tls = new GhostServiceClient<MortonKey, LongEntityID, String>(
                1, SERIALIZER, LongEntityID.class, ghostDiscovery(manager.getPort()),
                GrpcCredentialFactory.mtlsChannel(peer.key(), peer.certificate()));
            try {
                assertNotNull(plaintext.requestGhosts(0, 1L, GhostType.FACES, null),
                              "plaintext credentials reach a plaintext server");
                assertNull(tls.requestGhosts(0, 1L, GhostType.FACES, null),
                           "TLS credentials do not complete a handshake with a plaintext server");
            } finally {
                plaintext.shutdown();
                tls.shutdown();
            }
        } finally {
            manager.shutdown();
        }
    }

    @Test
    void balanceCoordinatorClientUsesTheCredentialsItIsGiven() throws Exception {
        var service = new BalanceCoordinatorServer(new BalanceServerSecurityTest.StubProvider());
        var server = service.buildServer(0, GrpcCredentialFactory.ServerAuth.insecure(), 1 << 20).start();
        try {
            var peer = TestCertificates.generate("plumbing-balance-peer", certDir);
            var discovery = balanceDiscovery(server.getPort());
            var plaintext = new BalanceCoordinatorClient(1, discovery, 10, 100L,
                                                         GrpcCredentialFactory.insecureChannel());
            var tls = new BalanceCoordinatorClient(1, discovery, 10, 100L,
                                                   GrpcCredentialFactory.mtlsChannel(peer.key(), peer.certificate()));
            try {
                assertNotNull(plaintext.getRemoteStatistics(0), "plaintext credentials reach a plaintext server");
                assertNull(tls.getRemoteStatistics(0),
                           "TLS credentials do not complete a handshake with a plaintext server");
            } finally {
                plaintext.shutdown();
                tls.shutdown();
            }
        } finally {
            server.shutdownNow();
            server.awaitTermination(5, TimeUnit.SECONDS);
            service.shutdown();
        }
    }

    @Test
    void ghostCommunicationManagerInsecureServerPathServesPlaintext() throws Exception {
        // the explicit plaintext opt-out builds a server with no interceptor, and it serves a plaintext call
        var manager = plaintextManager();
        ManagedChannel channel = null;
        try {
            assertTrue(manager.getPort() > 0, "the manager reports the port it bound");
            channel = TlsTransport.channelBuilder("localhost:" + manager.getPort(),
                                                  GrpcCredentialFactory.insecureChannel()).build();
            var stub = GhostExchangeGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS);
            assertNotNull(stub.getGhostStats(StatsRequest.newBuilder().setRequesterRank(1).build()));
        } finally {
            if (channel != null) {
                channel.shutdownNow();
                channel.awaitTermination(5, TimeUnit.SECONDS);
            }
            manager.shutdown();
        }
    }

    @Test
    void ghostCommunicationManagerServerAuthWiresInterceptor() throws Exception {
        // Plaintext credentials with an interceptor: a plaintext call has no TLS session, so the interceptor, when it
        // is installed, denies it. Without the .intercept(...) the same call would be served.
        var serverAuth = new GrpcCredentialFactory.ServerAuth(
            GrpcCredentialFactory.insecureServer(),
            new PeerAuthInterceptor(cert -> Optional.of("test-member")));
        var manager = new GhostCommunicationManager<MortonKey, LongEntityID, String>(
            0, "localhost", 0, SERIALIZER, LongEntityID.class, ghostDiscovery(1), serverAuth,
            GrpcCredentialFactory.insecureChannel());
        manager.start();
        ManagedChannel channel = null;
        try {
            channel = TlsTransport.channelBuilder("localhost:" + manager.getPort(),
                                                  GrpcCredentialFactory.insecureChannel()).build();
            var stub = GhostExchangeGrpc.newBlockingStub(channel).withDeadlineAfter(10, TimeUnit.SECONDS);
            var ex = assertThrows(StatusRuntimeException.class,
                                  () -> stub.getGhostStats(StatsRequest.newBuilder().setRequesterRank(1).build()));
            assertEquals(Status.Code.UNAUTHENTICATED, ex.getStatus().getCode(),
                         "the interceptor the manager was given must run on every call");
        } finally {
            if (channel != null) {
                channel.shutdownNow();
                channel.awaitTermination(5, TimeUnit.SECONDS);
            }
            manager.shutdown();
        }
    }

    private GhostCommunicationManager<MortonKey, LongEntityID, String> plaintextManager() throws Exception {
        var manager = new GhostCommunicationManager<MortonKey, LongEntityID, String>(
            0, "localhost", 0, SERIALIZER, LongEntityID.class, ghostDiscovery(1),
            GrpcCredentialFactory.ServerAuth.insecure(), GrpcCredentialFactory.insecureChannel());
        manager.start();
        return manager;
    }

    private static ServiceDiscovery ghostDiscovery(int port) {
        return new ServiceDiscovery() {
            @Override
            public String getEndpoint(int rank) {
                return "localhost:" + port;
            }

            @Override
            public void registerEndpoint(int rank, String endpoint) {
            }

            @Override
            public Map<Integer, String> getAllEndpoints() {
                return Map.of();
            }
        };
    }

    private static BalanceCoordinatorClient.ServiceDiscovery balanceDiscovery(int port) {
        return new BalanceCoordinatorClient.ServiceDiscovery() {
            @Override
            public String getEndpoint(int rank) {
                return "localhost:" + port;
            }

            @Override
            public void registerEndpoint(int rank, String endpoint) {
            }

            @Override
            public Map<Integer, String> getAllEndpoints() {
                return Map.of();
            }
        };
    }
}
