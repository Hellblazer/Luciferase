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

package com.hellblazer.luciferase.common.grpc;

import com.hellblazer.luciferase.common.time.Clock;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ForwardingClientCall;
import io.grpc.ForwardingClientCallListener;
import io.grpc.Grpc;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;

import javax.net.ssl.SSLPeerUnverifiedException;
import java.security.cert.X509Certificate;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Client-side re-verification of the server a channel is connected to (RDR-005, Luciferase-va5).
 *
 * <p>The client's trust manager verifies a server's certificate once, when a connection is made. Left there, a client
 * that holds a connection to a server that has since left the active view keeps trusting it for as long as the server
 * keeps the connection open, and an evicted or compromised server decides that, not the client. This interceptor
 * closes that gap on the client's side: it remembers the certificate of the server that last answered on the channel
 * and runs the {@link PeerVerifier} again over it <b>before each call is sent</b>. A server the verifier no longer
 * vouches for is refused with {@code UNAVAILABLE} and nothing is sent to it. The channel is then put to idle
 * ({@link ManagedChannel#enterIdle()}) and every call is refused for a hold period
 * ({@link #DEFAULT_REFUSAL_HOLD_NANOS}), which is longer than the client's TLS session timeout: a connection dialed
 * inside that timeout would resume the session and skip the trust manager, so the departed server would be sent the
 * first call it never should. After the hold the next call dials again, the session has expired, and the trust manager
 * verifies whatever answers with a full handshake. A call that is already open is rechecked on the messages it sends
 * and receives, at most once per {@link #DEFAULT_STREAM_RECHECK_NANOS} nanoseconds, and is cancelled with
 * {@code UNAVAILABLE} when the verifier no longer vouches.
 *
 * <p>What it does not do. The first call on a new connection has no remembered certificate yet; that connection was
 * verified at its handshake, and the certificate is remembered from the first response headers on. A server that
 * stops answering never gives a certificate to recheck, but then nothing is sent through it either. A channel to
 * several servers at once remembers only the last to answer, so use one channel per server (the ghost and balance
 * clients do).
 *
 * @author hal.hildebrand
 */
public final class ServerReverifyingInterceptor implements ClientInterceptor {

    /** How often an open call rechecks the server on its messages: one second. */
    public static final long DEFAULT_STREAM_RECHECK_NANOS = 1_000_000_000L;

    /** How long every call is refused after a server is refused: two seconds, past a one-second TLS session timeout. */
    public static final long DEFAULT_REFUSAL_HOLD_NANOS = 2_000_000_000L;

    private final PeerVerifier                      verifier;
    private final Clock                             clock;
    private final long                              streamRecheckNanos;
    private final long                              refusalHoldNanos;
    private final AtomicReference<X509Certificate> peer    = new AtomicReference<>();
    private volatile ManagedChannel                 channel;
    private volatile boolean                        holding;
    private volatile long                           holdUntil;

    public ServerReverifyingInterceptor(PeerVerifier verifier) {
        this(verifier, Clock.system(), DEFAULT_STREAM_RECHECK_NANOS, DEFAULT_REFUSAL_HOLD_NANOS);
    }

    /**
     * @param clock              the time source of the message recheck interval and the refusal hold
     * @param streamRecheckNanos the least time between rechecks of one open call, non-negative
     * @param refusalHoldNanos   how long every call is refused after a server is refused; it must exceed the TLS
     *                           session timeout of the channel's credentials, non-negative
     */
    public ServerReverifyingInterceptor(PeerVerifier verifier, Clock clock, long streamRecheckNanos,
                                        long refusalHoldNanos) {
        this.verifier = Objects.requireNonNull(verifier, "verifier");
        this.clock = Objects.requireNonNull(clock, "clock");
        if (streamRecheckNanos < 0) {
            throw new IllegalArgumentException("streamRecheckNanos must not be negative: " + streamRecheckNanos);
        }
        if (refusalHoldNanos < 0) {
            throw new IllegalArgumentException("refusalHoldNanos must not be negative: " + refusalHoldNanos);
        }
        this.streamRecheckNanos = streamRecheckNanos;
        this.refusalHoldNanos = refusalHoldNanos;
    }

    /**
     * Gives the interceptor the channel it is installed on, so a refused server's connection can be dropped. Without
     * it a refused server is still refused, but the connection stays up until the server or the transport ends it.
     */
    public void bind(ManagedChannel channel) {
        this.channel = Objects.requireNonNull(channel, "channel");
    }

    @Override
    public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(MethodDescriptor<ReqT, RespT> method,
                                                               CallOptions callOptions, Channel next) {
        if (holding && clock.nanoTime() - holdUntil < 0) {
            return new RefusedCall<>();
        }
        var known = peer.get();
        if (known != null && refuse(known)) {
            return new RefusedCall<>();
        }
        return new ReverifyingCall<>(next.newCall(method, callOptions));
    }

    /** True, and the server forgotten and the connection dropped, when the verifier no longer vouches for it. */
    private boolean refuse(X509Certificate server) {
        if (verifies(server)) {
            return false;
        }
        peer.compareAndSet(server, null);
        holdUntil = clock.nanoTime() + refusalHoldNanos;
        holding = true;
        var bound = channel;
        if (bound != null) {
            bound.enterIdle();
        }
        return true;
    }

    private boolean verifies(X509Certificate server) {
        try {
            return verifier.verifiedIdentity(server).isPresent();
        } catch (RuntimeException e) {
            return false;   // fail closed
        }
    }

    private static Status refusal() {
        return Status.UNAVAILABLE.withDescription("the server is no longer verified as an active member");
    }

    /** A call that sends nothing: it closes with {@code UNAVAILABLE} as soon as it is started. */
    private static final class RefusedCall<ReqT, RespT> extends ClientCall<ReqT, RespT> {
        @Override
        public void start(Listener<RespT> listener, Metadata headers) {
            listener.onClose(refusal(), new Metadata());
        }

        @Override
        public void request(int numMessages) {
        }

        @Override
        public void cancel(String message, Throwable cause) {
        }

        @Override
        public void halfClose() {
        }

        @Override
        public void sendMessage(ReqT message) {
        }
    }

    private final class ReverifyingCall<ReqT, RespT> extends ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT> {
        private volatile boolean refused;
        private volatile long    lastCheck = clock.nanoTime();

        ReverifyingCall(ClientCall<ReqT, RespT> delegate) {
            super(delegate);
        }

        @Override
        public void start(Listener<RespT> listener, Metadata headers) {
            super.start(new ForwardingClientCallListener.SimpleForwardingClientCallListener<>(listener) {
                @Override
                public void onHeaders(Metadata headers) {
                    remember();
                    super.onHeaders(headers);
                }

                @Override
                public void onMessage(RespT message) {
                    if (recheck()) {
                        return;
                    }
                    super.onMessage(message);
                }

                @Override
                public void onClose(Status status, Metadata trailers) {
                    super.onClose(refused ? refusal() : status, refused ? new Metadata() : trailers);
                }
            }, headers);
        }

        @Override
        public void sendMessage(ReqT message) {
            if (recheck()) {
                return;
            }
            super.sendMessage(message);
        }

        /** Rechecks the server when the interval has passed; true when the call has been cancelled because of it. */
        private boolean recheck() {
            if (refused) {
                return true;
            }
            var now = clock.nanoTime();
            if (now - lastCheck < streamRecheckNanos) {
                return false;
            }
            lastCheck = now;
            var known = peer.get();
            if (known != null && refuse(known)) {
                refused = true;
                super.cancel("the server is no longer verified as an active member", null);
                return true;
            }
            return false;
        }

        private void remember() {
            var session = getAttributes().get(Grpc.TRANSPORT_ATTR_SSL_SESSION);
            if (session == null) {
                return;
            }
            try {
                var chain = session.getPeerCertificates();
                if (chain.length > 0 && chain[0] instanceof X509Certificate certificate) {
                    peer.set(certificate);
                }
            } catch (SSLPeerUnverifiedException e) {
                // no peer certificate on this connection: nothing to remember
            }
        }
    }
}
