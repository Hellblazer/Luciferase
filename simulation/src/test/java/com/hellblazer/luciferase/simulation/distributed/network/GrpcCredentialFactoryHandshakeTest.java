/**
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.distributed.network;

import com.hellblazer.luciferase.common.grpc.GrpcCredentialFactory;
import com.hellblazer.luciferase.common.testing.TestCredentials;
import com.hellblazer.luciferase.common.grpc.PeerVerifier;
import com.hellblazer.luciferase.lucien.distributed.migration.proto.BubbleMigrationServiceGrpc;
import com.hellblazer.luciferase.lucien.distributed.migration.proto.HealthCheckRequest;
import com.hellblazer.luciferase.lucien.distributed.migration.proto.HealthCheckResponse;
import io.grpc.Grpc;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.StreamObserver;
import org.junit.jupiter.api.Test;

import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Real gRPC mTLS handshake over the production credential path (RDR-023, Luciferase-7m9kh).
 *
 * <p>This is the artifact RDR-023 mandates: a REAL TLS handshake (not a mocked SSL session) exercising
 * {@link GrpcCredentialFactory}'s mTLS credentials + {@link io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder
 * shaded-netty} transport, so the mTLS path can never silently regress. It lives in {@code simulation}
 * (not {@code common}) because {@code common} is grpc-api-only — it has no netty/service to stand up a real
 * server; {@code BubbleMigrationServiceGrpc} here provides one.
 *
 * <p><b>No {@code overrideAuthority}.</b> The client dials {@code localhost} while the cert CN is
 * {@code luciferase-test}. Before the RDR-023 fix this failed with
 * {@code CertificateException: No name matching localhost found} → {@code UNAVAILABLE}; the fix makes
 * {@code ACCEPT_ANY_CERT} an {@code X509ExtendedTrustManager} with no-op endpoint-identification overloads,
 * so the handshake completes. Authentication is then the SERVER verifying the CLIENT via the
 * {@link PeerVerifier} (the load-bearing client→server direction) — proven by the rejected-peer case.
 *
 * @author hal.hildebrand
 */
class GrpcCredentialFactoryHandshakeTest {

    // The EC key pair and self-signed certificate (CN=luciferase-test) are generated once per JVM by the common
    // test-jar's TestCredentials; none is checked in.
    private static X509Certificate cert() {
        return TestCredentials.certificate();
    }
    private static PrivateKey key() {
        return TestCredentials.privateKey();
    }

    private static final class HealthImpl extends BubbleMigrationServiceGrpc.BubbleMigrationServiceImplBase {
        static final java.util.concurrent.atomic.AtomicReference<String> CALLER = new java.util.concurrent.atomic.AtomicReference<>();

        @Override public void healthCheck(HealthCheckRequest req, StreamObserver<HealthCheckResponse> obs) {
            CALLER.set(com.hellblazer.luciferase.common.grpc.PeerAuthInterceptor.PEER_IDENTITY.get());
            obs.onNext(HealthCheckResponse.newBuilder().build());
            obs.onCompleted();
        }
    }

    private Server startServer(PeerVerifier verifier) throws Exception {
        var auth = GrpcCredentialFactory.serverAuth(key(), cert(), verifier);
        return Grpc.newServerBuilderForPort(0, auth.credentials())
            .addService(new HealthImpl()).intercept(auth.interceptor()).build().start();
    }

    private ManagedChannel mtlsChannel(int port) throws Exception {
        // NB: NO overrideAuthority — dials "localhost" though the cert CN is "luciferase-test".
        return Grpc.newChannelBuilderForAddress("localhost", port,
            GrpcCredentialFactory.mtlsChannel(key(), cert())).build();
    }

    @Test
    void authorizedPeerCompletesRealMtlsHandshake() throws Exception {
        var server = startServer(c -> Optional.of("authorized-member"));   // verifier accepts
        ManagedChannel ch = null;
        try {
            ch = mtlsChannel(server.getPort());
            var stub = BubbleMigrationServiceGrpc.newBlockingStub(ch).withDeadlineAfter(10, TimeUnit.SECONDS);
            HealthImpl.CALLER.set(null);
            stub.healthCheck(HealthCheckRequest.newBuilder().build());
            // Any handshake or authentication failure throws StatusRuntimeException above; the handler
            // then sees the identity the verifier gave this caller.
            assertEquals("authorized-member", HealthImpl.CALLER.get());
        } finally {
            if (ch != null) { ch.shutdownNow(); ch.awaitTermination(2, TimeUnit.SECONDS); }
            server.shutdownNow(); server.awaitTermination(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void peerRejectedByVerifierGetsUnauthenticated() throws Exception {
        var server = startServer(c -> Optional.empty());   // verifier rejects every peer
        ManagedChannel ch = null;
        try {
            ch = mtlsChannel(server.getPort());
            var stub = BubbleMigrationServiceGrpc.newBlockingStub(ch).withDeadlineAfter(10, TimeUnit.SECONDS);
            var ex = assertThrows(StatusRuntimeException.class,
                () -> stub.healthCheck(HealthCheckRequest.newBuilder().build()),
                "a peer the PeerVerifier rejects must be denied, not served");
            assertEquals(Status.Code.UNAUTHENTICATED, ex.getStatus().getCode(),
                "TLS handshake must complete (so the interceptor runs) and rejection surfaces as UNAUTHENTICATED");
        } finally {
            if (ch != null) { ch.shutdownNow(); ch.awaitTermination(2, TimeUnit.SECONDS); }
            server.shutdownNow(); server.awaitTermination(2, TimeUnit.SECONDS);
        }
    }
}
