/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase Simulation Framework.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program.  If not, see
 * <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.simulation.distributed.network;

import com.hellblazer.luciferase.common.grpc.GrpcCredentialFactory;
import com.hellblazer.luciferase.common.testing.TestCredentials;
import com.hellblazer.luciferase.common.grpc.PeerVerifier;
import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.distributed.migration.proto.BubbleMigrationServiceGrpc;
import com.hellblazer.luciferase.lucien.distributed.migration.proto.HealthCheckRequest;
import com.hellblazer.luciferase.simulation.causality.EntityMigrationState;
import com.hellblazer.luciferase.simulation.events.EntityDepartureEvent;
import io.grpc.Grpc;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * mTLS with peer verification for GrpcBubbleNetworkChannel migration RPCs (Luciferase-l9dny, RDR-023).
 *
 * <p>Verifies the wiring added by l9dny on the now-proven mTLS transport (RDR-023): when credentials are
 * configured via {@link GrpcBubbleNetworkChannel#setCredentials}, the server installs the {@code ServerAuth}
 * mTLS credentials + the {@code PeerAuthInterceptor}, and outbound channels use mutual-TLS — so (a) an
 * authorized peer's migration RPC round-trips end-to-end and (b) a peer whose certificate identity the
 * {@link PeerVerifier} rejects is denied with {@code UNAUTHENTICATED}.
 *
 * <p>No {@code overrideAuthority} workaround is needed: the RDR-023 trust-manager fix disables client TLS
 * hostname verification (the cert CN is not a trust principal in the KERI model), so the handshake completes
 * even though the dialed address (e.g. {@code localhost}) ≠ the cert CN. The {@link PeerVerifier} double here
 * exercises the transport+interceptor wiring; the real KERI verifier's correctness is covered by
 * {@code FirefliesPeerVerifierTest}.
 *
 * @author hal.hildebrand
 */
class GrpcBubbleNetworkChannelMtlsTest {

    // The EC key pair and self-signed certificate (CN=luciferase-test) are generated once per JVM by the common
    // test-jar's TestCredentials; none is checked in.
    private static X509Certificate cert() {
        return TestCredentials.certificate();
    }
    private static PrivateKey key() {
        return TestCredentials.privateKey();
    }

    @Test
    void authorizedPeerCompletesMtlsMigrationRpc() throws Exception {
        var key = key();
        var cert = cert();
        PeerVerifier accept = peerCert -> Optional.of("authorized-peer");

        var sourceId = UUID.randomUUID();
        var targetId = UUID.randomUUID();
        var source = new GrpcBubbleNetworkChannel();
        var target = new GrpcBubbleNetworkChannel();
        // Both sides on mTLS (no plaintext opt-in): server installs creds + PeerAuthInterceptor, client uses
        // mutual-TLS channel credentials. No overrideAuthority — the RDR-023 fix makes the handshake work.
        source.setCredentials(GrpcCredentialFactory.serverAuth(key, cert, accept),
                              GrpcCredentialFactory.mtlsChannel(key, cert));
        target.setCredentials(GrpcCredentialFactory.serverAuth(key, cert, accept),
                              GrpcCredentialFactory.mtlsChannel(key, cert));
        try {
            source.initialize(sourceId, "localhost:0");
            target.initialize(targetId, "localhost:0");
            source.registerNode(targetId, target.getLocalAddress());
            target.registerNode(sourceId, source.getLocalAddress());

            var received = new CountDownLatch(1);
            var receivedSourceId = new AtomicReference<UUID>();
            target.setEntityDepartureListener((sid, ev) -> {
                receivedSourceId.set(sid);
                received.countDown();
            });

            var event = new EntityDepartureEvent(UUID.randomUUID(), sourceId, targetId,
                                                 EntityMigrationState.MIGRATING_OUT, 1_000L);
            assertTrue(source.sendEntityDeparture(targetId, event), "send must dispatch over mTLS");
            assertTrue(received.await(60, TimeUnit.SECONDS),
                       "an authorized mTLS peer's migration RPC must be delivered to the target listener");
            assertEquals(sourceId, receivedSourceId.get(), "delivered event must carry the source node id");
        } finally {
            source.close();
            target.close();
        }
    }

    /**
     * The hold a channel puts on a server it refuses is timed by the clock the bubble channel has now, not the one it
     * had when the channel to that peer was built (Luciferase-mt7hi).
     */
    @Test
    @Timeout(60)
    void aClockSetAfterAPeerIsCachedTimesThatPeersChannel() throws Exception {
        var key = key();
        var cert = cert();
        var targetIsMember = new AtomicBoolean(true);
        PeerVerifier accept = peerCert -> Optional.of("authorized-peer");
        PeerVerifier targetVerifier = peerCert -> targetIsMember.get() ? Optional.of("target") : Optional.empty();

        var sourceId = UUID.randomUUID();
        var targetId = UUID.randomUUID();
        var source = new GrpcBubbleNetworkChannel();
        var server = new GrpcBubbleNetworkChannel();
        source.setCredentials(GrpcCredentialFactory.serverAuth(key, cert, accept),
                              GrpcCredentialFactory.mtlsChannel(key, cert, targetVerifier));
        server.setCredentials(GrpcCredentialFactory.serverAuth(key, cert, accept),
                              GrpcCredentialFactory.mtlsChannel(key, cert));
        source.setClock(new TestClock(1_000));
        try {
            source.initialize(sourceId, "localhost:0");
            server.initialize(targetId, "localhost:0");
            source.registerNode(targetId, server.getLocalAddress());
            server.registerNode(sourceId, source.getLocalAddress());
            var received = new CountDownLatch(1);
            server.setEntityDepartureListener((sid, ev) -> received.countDown());
            assertTrue(source.sendEntityDeparture(targetId, new EntityDepartureEvent(
            UUID.randomUUID(), sourceId, targetId, EntityMigrationState.MIGRATING_OUT, 1_000L)));
            assertTrue(received.await(30, TimeUnit.SECONDS), "precondition: the channel to the peer is built");
            var stub = BubbleMigrationServiceGrpc.newBlockingStub(source.remoteChannels.get(targetId));

            var replacement = new TestClock(10_000_000);
            source.setClock(replacement);
            targetIsMember.set(false);
            assertEquals(Status.Code.UNAVAILABLE, healthCheck(stub), "the server left the view and is refused");
            targetIsMember.set(true);
            assertEquals(Status.Code.UNAVAILABLE, healthCheck(stub), "and held off while no time passes");

            replacement.advance(TimeUnit.MINUTES.toMillis(1));

            assertEquals(Status.Code.OK, healthCheck(stub), "the hold has passed on the clock the channel has now");
        } finally {
            source.close();
            server.close();
        }
    }

    private static Status.Code healthCheck(BubbleMigrationServiceGrpc.BubbleMigrationServiceBlockingStub stub) {
        try {
            stub.withDeadlineAfter(30, TimeUnit.SECONDS)
                .healthCheck(HealthCheckRequest.newBuilder().setVersion(1).build());
            return Status.Code.OK;
        } catch (StatusRuntimeException e) {
            return e.getStatus().getCode();
        }
    }

    @Test
    void unauthorizedPeerIsRejectedWithUnauthenticated() throws Exception {
        var key = key();
        var cert = cert();
        // Verifier rejects every peer — the PeerAuthInterceptor must deny the call before the service runs.
        PeerVerifier reject = peerCert -> Optional.empty();

        var target = new GrpcBubbleNetworkChannel();
        target.setCredentials(GrpcCredentialFactory.serverAuth(key, cert, reject), null);
        ManagedChannel clientChannel = null;
        try {
            target.initialize(UUID.randomUUID(), "localhost:0");
            var parts = target.getLocalAddress().split(":");
            var host = parts[0];
            var port = Integer.parseInt(parts[1]);

            // Direct mTLS blocking stub: deterministic — the interceptor rejects pre-handler for ANY method,
            // and we observe the status synchronously (the channel's async send would swallow it into a log).
            clientChannel = Grpc.newChannelBuilderForAddress(host, port,
                                                             GrpcCredentialFactory.mtlsChannel(key, cert)).build();
            var stub = BubbleMigrationServiceGrpc.newBlockingStub(clientChannel)
                .withDeadlineAfter(10, TimeUnit.SECONDS);
            var ex = assertThrows(StatusRuntimeException.class,
                                  () -> stub.healthCheck(HealthCheckRequest.newBuilder().build()),
                                  "a peer rejected by the PeerVerifier must be denied, not served");
            assertEquals(Status.Code.UNAUTHENTICATED, ex.getStatus().getCode(),
                         "the handshake completes and rejection surfaces as UNAUTHENTICATED from the interceptor");
        } finally {
            if (clientChannel != null) {
                clientChannel.shutdownNow();
                assertTrue(clientChannel.awaitTermination(60, TimeUnit.SECONDS), "timed out");
            }
            target.close();
        }
    }
}
