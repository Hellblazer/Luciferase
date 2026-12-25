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

import com.hellblazer.luciferase.common.concurrent.FailureLog;
import com.hellblazer.luciferase.common.concurrent.PeriodicTask;
import com.hellblazer.luciferase.common.time.Clock;
import io.grpc.Attributes;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ClientStreamTracer;
import io.grpc.ForwardingClientCall;
import io.grpc.ForwardingClientCallListener;
import io.grpc.Grpc;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;

import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import java.security.cert.X509Certificate;
import java.util.HashMap;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Client-side re-verification of the server a channel is connected to (RDR-005, Luciferase-va5).
 *
 * <p>The client's trust manager verifies a server's certificate once, when a connection is made. Left there, a client
 * that holds a connection to a server that has since left the active view keeps trusting it for as long as the server
 * keeps the connection open, and an evicted or compromised server decides that, not the client. This interceptor
 * closes that gap on the client's side.
 *
 * <ul>
 *   <li><b>Each call keeps its own certificate.</b> A call takes the server's certificate from the transport
 *       attributes of its stream the moment gRPC creates the stream ({@link ClientStreamTracer#streamCreated}), which
 *       is before any header is written or read, so a server that never answers, or answers Trailers-Only, is
 *       remembered as well. The certificate of the server the channel's last call went to is also what the next call is checked against.</li>
 *   <li><b>Before a call is sent</b> the verifier runs again over the remembered certificate. A server it no longer
 *       vouches for is refused with {@code UNAVAILABLE}. A call that races the refusal can still send its stream-creation
 *       frame before it is cancelled; nothing else is sent to the server.</li>
 *   <li><b>Calls that are open</b> are rechecked by one timer task per channel, every
 *       {@link #DEFAULT_STREAM_RECHECK_NANOS} (one second), whether or not any message moves on them. The task runs
 *       only while a call is open and is cancelled when the last one ends; there is no thread per call.</li>
 *   <li><b>A refusal</b> is for the whole channel. It starts a hold of {@link #DEFAULT_REFUSAL_HOLD_NANOS} (longer
 *       than the client's TLS session timeout) during which every call is refused, forgets the remembered
 *       certificate, cancels every open call with {@code UNAVAILABLE}, invalidates the client's cached TLS sessions
 *       and puts the channel to idle ({@link ManagedChannel#enterIdle()}). The hold is set before the certificate is
 *       forgotten, so no call slips between the two. The sessions are invalidated again at the first call after the
 *       hold: a server that kept a stream open during the hold could send a TLS 1.3 session ticket, and a resumed
 *       session skips the trust manager. After the hold the next call dials, the cache holds no session, and the
 *       trust manager verifies whatever answers with a full handshake.</li>
 *   <li><b>Refusal epoch.</b> Each refusal starts a new epoch. A call remembers the epoch it started in; a call from
 *       an older epoch never writes its certificate back (a late response from the connection that was dropped cannot
 *       re-arm a refusal against a valid replacement server) and is cancelled by the next recheck.</li>
 * </ul>
 *
 * <p><b>Missing certificate fails closed.</b> A call whose stream was created but whose transport attributes carry no
 * TLS session, or no X.509 peer certificate, cannot be verified; the recheck refuses it as it would a departed
 * server. A channel built by {@code TlsTransport} always has both, so that case is a defect, not a state to serve.
 * A call that is still waiting for a connection has no stream yet and is not checked.
 *
 * <p>What it does not do. Whatever the verifier decides is as fresh as the verifier's own source (in production the
 * Fireflies view); a call that has already completed is not undone. One certificate is remembered per channel for the
 * pre-call check, so use one channel per server (the ghost and balance clients and {@code GrpcBubbleNetworkChannel}
 * do); open calls keep their own, so a channel that reaches several servers still cancels each call that is on a
 * departed one, but the pre-call check follows the last. A server that has not answered, or has not accepted the
 * stream, is covered from the moment its stream exists; until then the handshake is the only check.
 *
 * @author hal.hildebrand
 */
public final class ServerReverifyingInterceptor implements ClientInterceptor {

    private static final Logger log = LoggerFactory.getLogger(ServerReverifyingInterceptor.class);

    /** How often open calls are rechecked: one second. */
    public static final long DEFAULT_STREAM_RECHECK_NANOS = 1_000_000_000L;

    /** How long every call is refused after a server is refused: two seconds, past a one-second TLS session timeout. */
    public static final long DEFAULT_REFUSAL_HOLD_NANOS = 2_000_000_000L;

    private final PeerVerifier                     verifier;
    private final Clock                            clock;
    private final PeriodicTask                     recheck       = new PeriodicTask("Server re-check", log,
                                                                   this::nowMillis,
                                                                   this::recheckPass);
    private final FailureLog                       verification  = FailureLog.oncePerInterval("Server verification",
                                                                   log, this::nowMillis);
    private final FailureLog                       sessionResets = FailureLog.oncePerInterval("TLS session reset",
                                                                   log, this::nowMillis);
    private final long                             streamRecheckNanos;
    private final long                             refusalHoldNanos;
    private final Runnable                         sessionReset;
    private final ScheduledThreadPoolExecutor      scheduler;
    private final Object                           lock       = new Object();
    private final AtomicReference<X509Certificate> peer       = new AtomicReference<>();
    private final AtomicLong                       epoch      = new AtomicLong();
    private final AtomicBoolean                    holding    = new AtomicBoolean();
    private final Set<ReverifyingCall<?, ?>>       open       = ConcurrentHashMap.newKeySet();
    private volatile Hold                          hold;
    private volatile ManagedChannel                channel;
    private ScheduledFuture<?>                     timer;     // guarded by lock

    public ServerReverifyingInterceptor(PeerVerifier verifier) {
        this(verifier, Clock.system(), DEFAULT_STREAM_RECHECK_NANOS, DEFAULT_REFUSAL_HOLD_NANOS, () -> {
        });
    }

    /**
     * @param clock              the time source of the refusal hold
     * @param streamRecheckNanos the time between rechecks of the open calls, non-negative
     * @param refusalHoldNanos   how long every call is refused after a server is refused; it must exceed the TLS
     *                           session timeout of the channel's credentials, non-negative
     * @param sessionReset       invalidates the client's cached TLS sessions; run on a refusal and at the first call
     *                           after the hold
     */
    public ServerReverifyingInterceptor(PeerVerifier verifier, Clock clock, long streamRecheckNanos,
                                        long refusalHoldNanos, Runnable sessionReset) {
        this(verifier, clock, streamRecheckNanos, refusalHoldNanos, sessionReset, RecheckTimer.SHARED);
    }

    /** @param scheduler runs the timed recheck; a test passes its own and drives {@link #recheckOpenCalls()} */
    ServerReverifyingInterceptor(PeerVerifier verifier, Clock clock, long streamRecheckNanos, long refusalHoldNanos,
                                 Runnable sessionReset, ScheduledThreadPoolExecutor scheduler) {
        this.verifier = Objects.requireNonNull(verifier, "verifier");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.sessionReset = Objects.requireNonNull(sessionReset, "sessionReset");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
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
        if (holding.get()) {
            if (holdRunning()) {
                return new RefusedCall<>();
            }
            endHold();
        }
        var known = peer.get();
        if (known != null && !verifies(known)) {
            refuse();
            return new RefusedCall<>();
        }
        var call = new ReverifyingCall<ReqT, RespT>(epoch.get());
        var tracked = callOptions.withStreamTracerFactory(call.tracerFactory());
        call.attach(next.newCall(method, tracked));
        return call;
    }

    /**
     * Whether the hold's time is still to run. A reading of {@link Clock#nanoTime()} means nothing on another clock, so
     * when the clock in force is no longer the one the hold was timed on, what was left of the hold on that one is
     * carried to the new one. It is carried rather than dropped because the hold keeps a refused server off, and it is
     * limited to one hold's length. The time left is read when the replacement is first noticed, so a hold can outlast
     * its length by the time from the swap to that call.
     */
    private boolean holdRunning() {
        var current = hold;
        if (current.on() != clock.underlying()) {
            synchronized (lock) {
                current = hold;
                var replacement = clock.underlying();
                if (current.on() != replacement) {
                    var left = Math.clamp(current.until() - current.on().nanoTime(), 0L, refusalHoldNanos);
                    current = new Hold(replacement, replacement.nanoTime() + left);
                    hold = current;
                }
            }
        }
        return current.on().nanoTime() - current.until() < 0;
    }

    /**
     * Ends the hold once its time has passed. The reset of the TLS sessions (tickets sent during the hold must not seed
     * a resumption) runs under the lock, and the hold is cleared only after it, so a call that arrives while another
     * thread is still resetting waits for the reset instead of dialling past it.
     */
    private void endHold() {
        synchronized (lock) {
            if (!holding.get()) {
                return;
            }
            try {
                sessionReset.run();
                sessionResets.succeeded();
            } catch (RuntimeException e) {
                sessionResets.failed(e);    // a failed reset must not keep the channel closed for good
            } finally {
                holding.set(false);
            }
        }
    }

    /**
     * Refuses the server: sets the hold, then forgets the certificate, starts a new epoch, resets the TLS sessions,
     * drops the connection and cancels every open call.
     */
    private void refuse() {
        Set<ReverifyingCall<?, ?>> victims;
        synchronized (lock) {
            var on = clock.underlying();
            hold = new Hold(on, on.nanoTime() + refusalHoldNanos);
            holding.set(true);                  // before the certificate is forgotten
            epoch.incrementAndGet();
            peer.set(null);
            victims = Set.copyOf(open);
        }
        try {
            sessionReset.run();
            sessionResets.succeeded();
        } catch (RuntimeException e) {
            sessionResets.failed(e);    // a failed reset must not leave open calls running on the refused server
        }
        var bound = channel;
        if (bound != null) {
            bound.enterIdle();
        }
        victims.forEach(ReverifyingCall::cancelRefused);
    }

    /**
     * One pass over the open calls: a call from an older epoch, a call whose stream exists but whose certificate is
     * unknown, and every call on a certificate the verifier no longer vouches for refuses the channel. The timer calls
     * this once per interval; a test calls it directly.
     */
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
            var current = epoch.get();
            if (call.epoch != current) {
                call.cancelRefused();
                continue;
            }
            var certificate = call.certificate;
            if (certificate == null) {
                if (call.established) {
                    refuse();
                    return;
                }
                continue;
            }
            if (!verdicts.computeIfAbsent(certificate, this::verifies)) {
                refuse();
                return;
            }
        }
    }

    private boolean verifies(X509Certificate server) {
        try {
            var vouched = verifier.verifiedIdentity(server).isPresent();
            verification.succeeded();
            return vouched;
        } catch (RuntimeException e) {
            verification.failed(e);
            return false;   // fail closed
        }
    }

    /** Registers a call that has been started; a call that already ended is not registered. */
    private void opened(ReverifyingCall<?, ?> call) {
        boolean stale;
        synchronized (lock) {
            if (call.ended) {
                return;
            }
            open.add(call);
            startTimerIfNeeded();
            stale = call.epoch != epoch.get() || holding.get() && holdRunning();
        }
        if (stale) {
            call.cancelRefused();       // created before a refusal, or started during its hold
        }
    }

    /** Schedule the timed recheck if a call is open and no schedule is live: none yet, or one an Error has ended. */
    private void startTimerIfNeeded() {
        synchronized (lock) {
            if (!open.isEmpty() && (timer == null || timer.isDone())) {
                var period = tickNanos();
                timer = scheduler.scheduleWithFixedDelay(this::recheckOpenCalls, period, period, TimeUnit.NANOSECONDS);
            }
        }
    }

    private long tickNanos() {
        return Math.max(1L, streamRecheckNanos);
    }

    private void closed(ReverifyingCall<?, ?> call) {
        synchronized (lock) {
            call.ended = true;
            open.remove(call);
            if (open.isEmpty() && timer != null) {
                timer.cancel(false);
                timer = null;
            }
        }
    }

    /** True while the timed recheck is scheduled, which is while a call is open. */
    boolean timerRunning() {
        synchronized (lock) {
            return timer != null && !timer.isDone();
        }
    }

    private void remember(ReverifyingCall<?, ?> call, X509Certificate certificate) {
        call.certificate = certificate;
        synchronized (lock) {
            if (call.epoch == epoch.get()) {
                peer.set(certificate);
            }
        }
    }

    private static Status refusal() {
        return Status.UNAVAILABLE.withDescription("the server is no longer verified as an active member");
    }

    private static X509Certificate certificateOf(Attributes attributes) {
        if (attributes == null) {
            return null;
        }
        SSLSession session = attributes.get(Grpc.TRANSPORT_ATTR_SSL_SESSION);
        if (session == null) {
            return null;
        }
        try {
            var chain = session.getPeerCertificates();
            return chain.length > 0 && chain[0] instanceof X509Certificate certificate ? certificate : null;
        } catch (SSLPeerUnverifiedException e) {
            return null;
        }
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

    private final class ReverifyingCall<ReqT, RespT> extends ForwardingClientCall<ReqT, RespT> {
        private volatile ClientCall<ReqT, RespT> delegate;
        volatile X509Certificate certificate;
        volatile boolean         established;   // the stream exists, so its certificate should be known
        final long               epoch;         // the refusal epoch the call was created in
        volatile boolean         ended;         // guarded by the interceptor's lock
        private volatile boolean refused;

        ReverifyingCall(long epoch) {
            this.epoch = epoch;
        }

        void attach(ClientCall<ReqT, RespT> delegate) {
            this.delegate = delegate;
        }

        @Override
        protected ClientCall<ReqT, RespT> delegate() {
            return delegate;
        }

        ClientStreamTracer.Factory tracerFactory() {
            return new ClientStreamTracer.Factory() {
                @Override
                public ClientStreamTracer newClientStreamTracer(ClientStreamTracer.StreamInfo info, Metadata headers) {
                    return new ClientStreamTracer() {
                        @Override
                        public void streamCreated(Attributes transportAttrs, Metadata headers) {
                            established = true;
                            capture(transportAttrs);
                        }
                    };
                }
            };
        }

        private void capture(Attributes attributes) {
            var found = certificateOf(attributes);
            if (found != null) {
                remember(this, found);
            }
        }

        @Override
        public void start(Listener<RespT> listener, Metadata headers) {
            super.start(new ForwardingClientCallListener.SimpleForwardingClientCallListener<>(listener) {
                @Override
                public void onHeaders(Metadata headers) {
                    if (certificate == null) {
                        established = true;
                        capture(getAttributes());
                    }
                    super.onHeaders(headers);
                }

                @Override
                public void onClose(Status status, Metadata trailers) {
                    closed(ReverifyingCall.this);
                    super.onClose(refused ? refusal() : status, refused ? new Metadata() : trailers);
                }
            }, headers);
            opened(this);
        }

        @Override
        public void sendMessage(ReqT message) {
            if (refused) {
                return;
            }
            try {
                super.sendMessage(message);
            } catch (IllegalStateException e) {
                if (!refused) {
                    throw e;
                }
            }
        }

        @Override
        public void halfClose() {
            if (refused) {
                return;
            }
            try {
                super.halfClose();
            } catch (IllegalStateException e) {
                if (!refused) {
                    throw e;
                }
            }
        }

        @Override
        public void request(int numMessages) {
            if (refused) {
                return;
            }
            try {
                super.request(numMessages);
            } catch (IllegalStateException e) {
                if (!refused) {
                    throw e;
                }
            }
        }

        void cancelRefused() {
            refused = true;
            delegate.cancel("the server is no longer verified as an active member", null);
        }
    }

    /** The end of a hold, as a {@link Clock#nanoTime()} reading of the clock it was timed on. */
    private record Hold(Clock on, long until) {
    }
}
