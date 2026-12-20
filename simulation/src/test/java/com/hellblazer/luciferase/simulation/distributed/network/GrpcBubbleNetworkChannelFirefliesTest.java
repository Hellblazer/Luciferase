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
package com.hellblazer.luciferase.simulation.distributed.network;

import com.hellblazer.delos.cryptography.DigestAlgorithm;
import com.hellblazer.delos.membership.Member;
import com.hellblazer.delos.membership.stereotomy.ControlledIdentifierMember;
import com.hellblazer.delos.stereotomy.StereotomyImpl;
import com.hellblazer.delos.stereotomy.mem.MemKERL;
import com.hellblazer.delos.stereotomy.mem.MemKeyStore;
import com.hellblazer.luciferase.common.grpc.GrpcCredentialFactory;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.causality.EntityMigrationState;
import com.hellblazer.luciferase.simulation.delos.fireflies.FirefliesGrpcSecurity;
import com.hellblazer.luciferase.simulation.delos.mock.MockFirefliesView;
import com.hellblazer.luciferase.simulation.events.EntityDepartureEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The migration channel on real Delos member credentials (RDR-005, Luciferase-va5): Ed25519 certificates, the real
 * Fireflies verifier on both sides, over loopback. The standard gRPC builders cannot present these certificates, so
 * this is the case that fails if {@code GrpcBubbleNetworkChannel} goes back to {@code Grpc.new*Builder}.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class GrpcBubbleNetworkChannelFirefliesTest {

    @Test
    void migrationMessageCrossesBetweenTwoFirefliesMembers() throws Exception {
        var entropy = SecureRandom.getInstance("SHA1PRNG");
        entropy.setSeed(new byte[] { 0x7, 0x2, 0x1 });
        var kerl = new MemKERL(DigestAlgorithm.DEFAULT);
        var stereotomy = new StereotomyImpl(new MemKeyStore(), kerl, entropy);
        var memberA = new ControlledIdentifierMember(stereotomy.newIdentifier());
        var memberB = new ControlledIdentifierMember(stereotomy.newIdentifier());
        var view = new MockFirefliesView<Member>();
        view.addMember(memberA);
        view.addMember(memberB);
        var transportA = FirefliesGrpcSecurity.forMember(memberA, kerl, view, Clock.system(), Duration.ofHours(1));
        var transportB = FirefliesGrpcSecurity.forMember(memberB, kerl, view, Clock.system(), Duration.ofHours(1));

        var sourceId = UUID.randomUUID();
        var targetId = UUID.randomUUID();
        var source = new GrpcBubbleNetworkChannel();
        var target = new GrpcBubbleNetworkChannel();
        source.setCredentials(transportA.serverAuth(), transportA.channelCredentials());
        target.setCredentials(transportB.serverAuth(), transportB.channelCredentials());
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
            assertTrue(received.await(10, TimeUnit.SECONDS),
                       "a migration message between two members with Ed25519 certificates must be delivered");
            assertEquals(sourceId, receivedSourceId.get());
        } finally {
            source.close();
            target.close();
        }
    }

    @Test
    void insecureServerAuthStartsAPlaintextServerInsteadOfFailingOnTheMissingInterceptor() throws Exception {
        var sourceId = UUID.randomUUID();
        var targetId = UUID.randomUUID();
        var source = new GrpcBubbleNetworkChannel();
        var target = new GrpcBubbleNetworkChannel();
        source.setCredentials(GrpcCredentialFactory.ServerAuth.insecure(), GrpcCredentialFactory.insecureChannel());
        target.setCredentials(GrpcCredentialFactory.ServerAuth.insecure(), GrpcCredentialFactory.insecureChannel());
        try {
            source.initialize(sourceId, "localhost:0");
            target.initialize(targetId, "localhost:0");
            source.registerNode(targetId, target.getLocalAddress());

            var received = new CountDownLatch(1);
            target.setEntityDepartureListener((sid, ev) -> received.countDown());
            var event = new EntityDepartureEvent(UUID.randomUUID(), sourceId, targetId,
                                                 EntityMigrationState.MIGRATING_OUT, 1_000L);
            assertTrue(source.sendEntityDeparture(targetId, event));
            assertTrue(received.await(10, TimeUnit.SECONDS), "the explicit plaintext opt-out serves plaintext");
        } finally {
            source.close();
            target.close();
        }
    }
}
