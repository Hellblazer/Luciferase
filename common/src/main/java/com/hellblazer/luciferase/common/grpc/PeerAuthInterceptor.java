/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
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

package com.hellblazer.luciferase.common.grpc;

import com.hellblazer.luciferase.common.time.Clock;
import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ForwardingServerCallListener;
import io.grpc.ServerInterceptor;
import io.grpc.Status;

import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Objects;
import java.util.Optional;

/**
 * gRPC server interceptor that admits a call only when the peer's mTLS certificate is verified by an
 * injected {@link PeerVerifier} (RDR-005). This is the auth <em>mechanism</em>; the cryptographic
 * <em>policy</em> (KERL signature check + Fireflies view membership) lives in the injected verifier.
 * <p>
 * On a verified call the resolved member identity is placed in {@link #PEER_IDENTITY} for downstream
 * handlers (none in {@code src/main} reads it yet). A call with no TLS session, no peer certificate, or a certificate the verifier rejects is
 * closed with {@link Status#UNAUTHENTICATED}.
 * <p>
 * The verifier runs when a call starts, and again on the messages a call receives, at most once per
 * {@link #DEFAULT_RECHECK_NANOS} (one second) per call: a member that has left the active view has its open stream
 * closed with {@code UNAUTHENTICATED} within a second of its next message. A stream on which the client sends nothing
 * is not rechecked; it ends when the connection does (for a server built by {@code TlsTransport}, at connection age).
 *
 * @author hal.hildebrand
 */
public final class PeerAuthInterceptor implements ServerInterceptor {

    /**
     * Context key carrying the verified peer member identity to downstream handlers. It is set on every verified call
     * and read by no code in {@code src/main}: the ghost and balance servers do not consult it, so a rank in a request
     * is not compared with the caller's identity. The key is kept, and tested in {@code GrpcAuthTest}, for the identity
     * and certificate work in Luciferase-ah3, which is where a rank would be bound to the authenticated member.
     */
    public static final Context.Key<String> PEER_IDENTITY = Context.key("luciferase-peer-identity");

    /** The least time between two verifications of one call on its inbound messages: one second. */
    public static final long DEFAULT_RECHECK_NANOS = 1_000_000_000L;

    private final PeerVerifier verifier;
    private final Clock        clock;
    private final long         recheckNanos;

    public PeerAuthInterceptor(PeerVerifier verifier) {
        this(verifier, Clock.system(), DEFAULT_RECHECK_NANOS);
    }

    /**
     * @param clock        the time source of the recheck interval
     * @param recheckNanos the least time between two verifications of one call on its inbound messages, non-negative
     */
    public PeerAuthInterceptor(PeerVerifier verifier, Clock clock, long recheckNanos) {
        this.verifier = Objects.requireNonNull(verifier, "verifier");
        this.clock = Objects.requireNonNull(clock, "clock");
        if (recheckNanos < 0) {
            throw new IllegalArgumentException("recheckNanos must not be negative: " + recheckNanos);
        }
        this.recheckNanos = recheckNanos;
    }

    @Override
    public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers,
                                                                 ServerCallHandler<ReqT, RespT> next) {
        var peerCertificate = peerCertificate(call);
        if (peerCertificate.isEmpty()) {
            return deny(call, "no peer certificate presented");
        }
        var identity = verifier.verifiedIdentity(peerCertificate.get());
        if (identity.isEmpty()) {
            return deny(call, "peer certificate failed verification");
        }
        var context = Context.current().withValue(PEER_IDENTITY, identity.get());
        return new Rechecking<>(Contexts.interceptCall(context, call, headers, next), call, peerCertificate.get());
    }

    /** Verifies the peer again on inbound messages, and ends the call when the verifier no longer vouches. */
    private final class Rechecking<ReqT, RespT> extends ForwardingServerCallListener.SimpleForwardingServerCallListener<ReqT> {
        private final ServerCall<ReqT, RespT> call;
        private final X509Certificate         certificate;
        private long                          lastCheck = clock.nanoTime();
        private boolean                       closed;

        Rechecking(ServerCall.Listener<ReqT> delegate, ServerCall<ReqT, RespT> call, X509Certificate certificate) {
            super(delegate);
            this.call = call;
            this.certificate = certificate;
        }

        @Override
        public void onMessage(ReqT message) {
            if (!stillMember()) {
                return;
            }
            super.onMessage(message);
        }

        @Override
        public void onHalfClose() {
            if (closed) {
                return;
            }
            super.onHalfClose();
        }

        // listener callbacks of one call run one at a time, so no field here is shared between threads
        private boolean stillMember() {
            if (closed) {
                return false;
            }
            var now = clock.nanoTime();
            if (now - lastCheck < recheckNanos) {
                return true;
            }
            lastCheck = now;
            boolean vouched;
            try {
                vouched = verifier.verifiedIdentity(certificate).isPresent();
            } catch (RuntimeException e) {
                vouched = false;    // fail closed
            }
            if (!vouched) {
                closed = true;
                call.close(Status.UNAUTHENTICATED.withDescription("peer is no longer verified as an active member"),
                           new Metadata());
            }
            return vouched;
        }
    }

    private static <ReqT, RespT> ServerCall.Listener<ReqT> deny(ServerCall<ReqT, RespT> call, String reason) {
        call.close(Status.UNAUTHENTICATED.withDescription(reason), new Metadata());
        return new ServerCall.Listener<>() {
        };
    }

    private static Optional<X509Certificate> peerCertificate(ServerCall<?, ?> call) {
        SSLSession session = call.getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION);
        if (session == null) {
            return Optional.empty();
        }
        try {
            Certificate[] chain = session.getPeerCertificates();
            if (chain.length > 0 && chain[0] instanceof X509Certificate x509) {
                return Optional.of(x509);
            }
            return Optional.empty();
        } catch (SSLPeerUnverifiedException e) {
            return Optional.empty();
        }
    }
}
