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

import com.hellblazer.luciferase.common.concurrent.FailureLog;
import com.hellblazer.luciferase.common.concurrent.PeriodicTask;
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
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * gRPC server interceptor that admits a call only when the peer's mTLS certificate is verified by an
 * injected {@link PeerVerifier} (RDR-005). This is the auth <em>mechanism</em>; the cryptographic
 * <em>policy</em> (KERL signature check + Fireflies view membership) lives in the injected verifier.
 * <p>
 * On a verified call the resolved member identity is placed in {@link #PEER_IDENTITY} for downstream
 * handlers (none in {@code src/main} reads it yet). A call with no TLS session, no peer certificate, or a certificate the verifier rejects is
 * closed with {@link Status#UNAUTHENTICATED}.
 * <p>
 * The verifier runs when a call starts, and again on every open call, at most once per {@link #DEFAULT_RECHECK_NANOS}
 * (one second) per call on the injected clock: on the messages the call receives, and on a timer, so that a stream on
 * which the client sends nothing is rechecked too. A call whose peer the verifier no longer vouches for is closed with
 * {@code UNAUTHENTICATED}. The timer ticks four times per recheck interval and runs only while a call is open (one
 * scheduled task per interceptor, cancelled when the last call ends), so an open stream of a member that has left the
 * active view is closed within 1.25 seconds of the departure, with or without traffic; a message that arrives inside
 * that window can still be served. On a call that is mid-flight the close can race the handler's own completion, and the
 * handler then sees an {@code IllegalStateException} on its response observer.
 *
 * @author hal.hildebrand
 */
public final class PeerAuthInterceptor implements ServerInterceptor {

    private static final Logger log = LoggerFactory.getLogger(PeerAuthInterceptor.class);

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
    private final PeriodicTask recheck      = new PeriodicTask("Peer re-check", log,
                                                               this::nowMillis, this::recheckPass);
    private final FailureLog   verification = FailureLog.oncePerInterval("Peer verification", log,
                                                                         this::nowMillis);
    private final long         recheckNanos;
    private final ScheduledThreadPoolExecutor scheduler;
    private final Object                      lock = new Object();
    private final Set<Rechecking<?, ?>>       open = ConcurrentHashMap.newKeySet();
    private ScheduledFuture<?>                timer;      // guarded by lock

    public PeerAuthInterceptor(PeerVerifier verifier) {
        this(verifier, Clock.system(), DEFAULT_RECHECK_NANOS);
    }

    /**
     * @param clock        the time source of the recheck interval
     * @param recheckNanos the least time between two verifications of one call on its inbound messages, non-negative
     */
    public PeerAuthInterceptor(PeerVerifier verifier, Clock clock, long recheckNanos) {
        this(verifier, clock, recheckNanos, RecheckTimer.SHARED);
    }

    /** @param scheduler runs the timed recheck; a test passes its own and drives {@link #recheckOpenCalls()} */
    PeerAuthInterceptor(PeerVerifier verifier, Clock clock, long recheckNanos, ScheduledThreadPoolExecutor scheduler) {
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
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
        var rechecking = new Rechecking<>(Contexts.interceptCall(context, call, headers, next), call,
                                          peerCertificate.get());
        register(rechecking);
        return rechecking;
    }

    /** True while the timer task is scheduled, which is while at least one call is open. */
    boolean timerRunning() {
        synchronized (lock) {
            return timer != null && !timer.isDone();
        }
    }

    private void register(Rechecking<?, ?> call) {
        synchronized (lock) {
            open.add(call);
            startTimerIfNeeded();
        }
    }

    /** Schedule the timed recheck if a call is open and no schedule is live: none yet, or one an Error has ended. */
    private void startTimerIfNeeded() {
        synchronized (lock) {
            if (!open.isEmpty() && (timer == null || timer.isDone())) {
                var tick = tickNanos();
                timer = scheduler.scheduleWithFixedDelay(this::recheckOpenCalls, tick, tick, TimeUnit.NANOSECONDS);
            }
        }
    }

    private long tickNanos() {
        return Math.max(recheckNanos / 4, TimeUnit.MILLISECONDS.toNanos(10));
    }

    private void deregister(Rechecking<?, ?> call) {
        synchronized (lock) {
            open.remove(call);
            if (open.isEmpty() && timer != null) {
                timer.cancel(false);
                timer = null;
            }
        }
    }

    /** The timed recheck: every open call whose interval has passed, one verifier answer per certificate. */
    void recheckOpenCalls() {
        try {
            recheck.run();      // reports what a pass throws; the next tick tries again
        } catch (Error e) {
            // The Error ends this schedule. The calls still open get another, once this run is over.
            scheduler.schedule(this::startTimerIfNeeded, tickNanos(), TimeUnit.NANOSECONDS);
            throw e;
        }
    }

    private long nowMillis() {
        return clock.currentTimeMillis();
    }

    private void recheckPass() {
        var verdicts = new HashMap<X509Certificate, Boolean>();
        for (var call : open) {
            call.check(verdicts);
        }
    }

    /** Verifies the peer again on inbound messages and on the timer, and ends the call when the verifier no longer vouches. */
    private final class Rechecking<ReqT, RespT> extends ForwardingServerCallListener.SimpleForwardingServerCallListener<ReqT> {
        private final ServerCall<ReqT, RespT> call;
        private final X509Certificate         certificate;
        private final AtomicLong              lastCheck = new AtomicLong(clock.nanoTime());
        private final AtomicBoolean           closed    = new AtomicBoolean();

        Rechecking(ServerCall.Listener<ReqT> delegate, ServerCall<ReqT, RespT> call, X509Certificate certificate) {
            super(delegate);
            this.call = call;
            this.certificate = certificate;
        }

        @Override
        public void onMessage(ReqT message) {
            if (!check(null)) {
                return;
            }
            super.onMessage(message);
        }

        @Override
        public void onHalfClose() {
            if (closed.get()) {
                return;
            }
            super.onHalfClose();
        }

        @Override
        public void onComplete() {
            deregister(this);
            super.onComplete();
        }

        @Override
        public void onCancel() {
            deregister(this);
            super.onCancel();
        }

        /** False when the call is closed; asks the verifier when the interval has passed since the last check. */
        boolean check(Map<X509Certificate, Boolean> verdicts) {
            if (closed.get()) {
                return false;
            }
            var now = clock.nanoTime();
            var last = lastCheck.get();
            if (now - last < recheckNanos || !lastCheck.compareAndSet(last, now)) {
                return !closed.get();
            }
            boolean vouched;
            try {
                vouched = verdicts == null ? vouches() : verdicts.computeIfAbsent(certificate, c -> vouches());
            } catch (RuntimeException e) {
                vouched = false;    // fail closed
            }
            if (!vouched && closed.compareAndSet(false, true)) {
                deregister(this);
                try {
                    call.close(Status.UNAUTHENTICATED.withDescription("peer is no longer verified as an active member"),
                               new Metadata());
                } catch (RuntimeException e) {
                    log.debug("A call that is no longer vouched for had ended already", e);
                }
            }
            return vouched;
        }

        private boolean vouches() {
            try {
                var vouched = verifier.verifiedIdentity(certificate).isPresent();
                verification.succeeded();
                return vouched;
            } catch (RuntimeException e) {
                verification.failed(e);
                return false;       // fail closed
            }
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
