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

package com.hellblazer.luciferase.common.grpc;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.common.time.TestClock;
import io.grpc.Attributes;
import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.ClientStreamTracer;
import io.grpc.Grpc;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.Status;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RunnableScheduledFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.net.ssl.SSLSession;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.LoggerFactory;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ServerReverifyingInterceptor} against a stub channel: no port, no sleep. The clock is a {@code TestClock},
 * the timed recheck is driven by calling {@code recheckOpenCalls()} (the timer's period is an hour, so it never fires
 * inside a test), and the TLS session is a hand-written {@code SSLSession} that returns a chosen certificate.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class ServerReverifyingInterceptorTest {

    private static final long HOLD_MILLIS = 2_000;

    private static final MethodDescriptor<byte[], byte[]> METHOD = MethodDescriptor.<byte[], byte[]>newBuilder()
        .setType(MethodDescriptor.MethodType.BIDI_STREAMING)
        .setFullMethodName("test.Service/Method")
        .setRequestMarshaller(new BytesMarshaller())
        .setResponseMarshaller(new BytesMarshaller())
        .build();

    private final X509Certificate a = FixtureCertificates.a();
    private final X509Certificate b = FixtureCertificates.b();

    private final Set<X509Certificate> vouched   = ConcurrentHashMap.newKeySet();
    private final TestClock            clock     = new TestClock(1_000_000L);
    private final AtomicInteger        resets    = new AtomicInteger();
    private final FakeChannel          channel   = new FakeChannel();
    private ScheduledThreadPoolExecutor scheduler;
    private ServerReverifyingInterceptor interceptor;
    private boolean                     verifierThrows;
    private boolean                     verifierErrs;
    private boolean                     resetThrows;
    private Runnable                    whileVerifying;

    @BeforeEach
    void setUp() {
        scheduler = new ScheduledThreadPoolExecutor(1, runnable -> {
            var thread = new Thread(runnable);
            thread.setDaemon(true);
            return thread;
        });
        vouched.add(a);
        vouched.add(b);
        PeerVerifier verifier = certificate -> {
            var during = whileVerifying;
            if (during != null) {
                whileVerifying = null;
                during.run();
                throw new InternalError("injected");
            }
            if (verifierErrs) {
                throw new InternalError("injected");
            }
            if (verifierThrows) {
                throw new IllegalStateException("the view is unavailable");
            }
            return vouched.contains(certificate) ? Optional.of("member") : Optional.empty();
        };
        interceptor = new ServerReverifyingInterceptor(verifier, clock, 3_600_000_000_000L, HOLD_MILLIS * 1_000_000L,
                                                       () -> {
                                                           resets.incrementAndGet();
                                                           if (resetThrows) {
                                                               throw new IllegalStateException("injected");
                                                           }
                                                       }, scheduler);
        interceptor.bind(channel);
    }

    @AfterEach
    void tearDown() {
        scheduler.shutdownNow();
    }

    @Test
    void aServerThatLeftTheViewIsRefusedBeforeTheNextCallIsSent() {
        var first = start();
        first.stream(a);
        first.fake.finish(Status.OK);
        assertEquals(1, channel.calls.size());

        vouched.remove(a);
        var second = start();

        assertEquals(1, channel.calls.size(), "nothing was sent to the server that left the view");
        assertEquals(Status.Code.UNAVAILABLE, second.listener.closed.getCode());
        assertTrue(second.listener.closed.getDescription().contains("no longer verified"));
    }

    @Test
    void anOpenStreamWithNoTrafficIsCancelledByTheTimedRecheck() {
        var stream = start();
        stream.stream(a);
        assertTrue(interceptor.timerRunning(), "the timer runs while a call is open");

        interceptor.recheckOpenCalls();
        assertFalse(stream.fake.cancelled, "the server is still vouched for");

        vouched.remove(a);
        interceptor.recheckOpenCalls();

        assertTrue(stream.fake.cancelled, "the verifier no longer vouches, and no message moved on the stream");
        assertEquals(Status.Code.UNAVAILABLE, stream.listener.closed.getCode(), "the caller sees UNAVAILABLE");
        assertTrue(stream.listener.closed.getDescription().contains("no longer verified"));
        assertFalse(interceptor.timerRunning(), "the timer stops with the last open call");
    }

    @Test
    void everyOpenCallOnTheChannelIsCancelledNotOnlyTheFirstToFail() {
        var one = start();
        var two = start();
        var three = start();
        one.stream(a);
        two.stream(a);
        three.stream(a);

        vouched.remove(a);
        interceptor.recheckOpenCalls();

        assertTrue(one.fake.cancelled);
        assertTrue(two.fake.cancelled, "the second open call is cancelled by the first one's refusal");
        assertTrue(three.fake.cancelled);
        assertEquals(1, channel.enterIdle.get(), "the connection is dropped once, however many calls were open");
        assertEquals(1, resets.get());
    }

    @Test
    void aCallDuringARefusalIsRefusedAndOneStartedAfterItIsCancelled() {
        var open = start();
        open.stream(a);
        // created, not yet started: the refusal below happens between the two
        var late = interceptor.interceptCall(METHOD, CallOptions.DEFAULT, channel);

        vouched.remove(a);
        interceptor.recheckOpenCalls();
        assertTrue(open.fake.cancelled);

        var duringHold = start();
        assertEquals(Status.Code.UNAVAILABLE, duringHold.listener.closed.getCode(), "a call during the hold is refused");

        var lateListener = new Recorder();
        late.start(lateListener, new Metadata());
        var lateFake = channel.calls.getLast();
        assertTrue(lateFake.cancelled, "a call created before the refusal and started after it is cancelled");
        assertEquals(Status.Code.UNAVAILABLE, lateListener.closed.getCode());
    }

    @Test
    void theHoldEndsExactlyAtItsBoundaryAndTheSessionsAreResetAtBothEnds() {
        var first = start();
        first.stream(a);
        vouched.remove(a);
        interceptor.recheckOpenCalls();
        assertEquals(1, resets.get(), "the sessions are invalidated on the refusal");

        clock.advance(HOLD_MILLIS - 1);
        assertEquals(Status.Code.UNAVAILABLE, start().listener.closed.getCode(), "one millisecond early: refused");
        assertEquals(1, resets.get());

        clock.advance(1);
        vouched.add(a);
        var after = start();
        assertNull(after.listener.closed, "exactly at the boundary the hold is over and the call is sent");
        assertEquals(2, resets.get(), "the sessions are invalidated again at the first call after the hold");
        start();
        assertEquals(2, resets.get(), "and only at the first");
    }

    @Test
    void aCallThatArrivesWhileTheResetAfterTheHoldRunsWaitsForItAndDoesNotDialPast() throws Exception {
        var resetEntered = new java.util.concurrent.CountDownLatch(2);   // the refusal's reset, then the post-hold one
        var releaseReset = new java.util.concurrent.CountDownLatch(1);
        var blocking = new java.util.concurrent.atomic.AtomicBoolean();
        var guarded = new ServerReverifyingInterceptor(c -> vouched.contains(c) ? Optional.of("member") : Optional.empty(),
                                                       clock, 3_600_000_000_000L, HOLD_MILLIS * 1_000_000L, () -> {
            resetEntered.countDown();
            if (blocking.get()) {
                try {
                    releaseReset.await(30, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }, scheduler);
        guarded.bind(channel);
        var first = guarded.interceptCall(METHOD, CallOptions.DEFAULT, channel);
        first.start(new Recorder(), new Metadata());
        channel.calls.getLast().createStream(attributes(a));
        vouched.remove(a);
        guarded.recheckOpenCalls();                    // refusal: hold, reset (not blocking yet)
        clock.advance(HOLD_MILLIS);
        vouched.add(a);
        blocking.set(true);
        int dialedBefore = channel.calls.size();

        var winner = new Thread(() -> guarded.interceptCall(METHOD, CallOptions.DEFAULT, channel));
        winner.start();
        // wait until the winner is inside the post-hold reset
        var deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
        while (resetEntered.getCount() > 0 && System.nanoTime() < deadline) {
            Thread.sleep(2);
        }
        assertEquals(0, resetEntered.getCount(), "the winner is resetting");
        var loser = new Thread(() -> guarded.interceptCall(METHOD, CallOptions.DEFAULT, channel));
        loser.start();
        loser.join(200);
        assertTrue(loser.isAlive(), "the second caller waits for the reset instead of dialling past it");
        assertEquals(dialedBefore, channel.calls.size(), "nothing was dialled while the reset runs");

        releaseReset.countDown();
        assertTrue(winner.join(java.time.Duration.ofSeconds(30)), "the resetting call returns");
        assertTrue(loser.join(java.time.Duration.ofSeconds(30)), "the waiting call returns");
        assertEquals(dialedBefore + 2, channel.calls.size(), "both calls go out once the reset is done");
    }

    @Test
    void aVerifierThatThrowsIsARefusal() {
        var first = start();
        first.stream(a);
        verifierThrows = true;

        var second = start();
        assertEquals(Status.Code.UNAVAILABLE, second.listener.closed.getCode(),
                     "a verifier that cannot answer does not vouch for the server");
        assertTrue(first.fake.cancelled, "and the call that was open is cancelled with it");

        verifierThrows = false;
        clock.advance(HOLD_MILLIS);
        var third = start();
        third.stream(a);
        verifierThrows = true;
        interceptor.recheckOpenCalls();
        assertTrue(third.fake.cancelled, "the timed recheck treats a throwing verifier the same way");
    }

    @Test
    void aServerThatAnswersTrailersOnlyIsRemembered() {
        var call = start();
        call.stream(a);                         // the stream exists; the server then sends no headers at all
        call.fake.finish(Status.NOT_FOUND);     // Trailers-Only
        assertNull(call.listener.headers, "no headers were ever delivered");

        vouched.remove(a);
        var next = start();
        assertEquals(Status.Code.UNAVAILABLE, next.listener.closed.getCode(),
                     "the certificate was taken from the transport attributes when the stream was created");
        assertEquals(1, channel.calls.size());
    }

    @Test
    void aCertificateThatArrivesOnlyWithTheHeadersIsRememberedToo() {
        var call = start();
        call.fake.attributes = attributes(a);   // the tracer never sees the session; the call's attributes have it
        call.fake.deliverHeaders();
        call.fake.finish(Status.OK);

        vouched.remove(a);
        assertEquals(Status.Code.UNAVAILABLE, start().listener.closed.getCode());
    }

    @Test
    void aStreamWithNoSessionAttributeFailsClosed() {
        var withoutSession = start();
        withoutSession.fake.createStream(Attributes.EMPTY);
        var waiting = start();                  // no stream yet: still waiting for a connection

        interceptor.recheckOpenCalls();

        assertTrue(withoutSession.fake.cancelled,
                   "a created stream whose certificate cannot be read is not served: TlsTransport always has one");
        assertTrue(waiting.fake.cancelled,
                   "a refusal is for the channel, so the call waiting for a connection goes with it");
        assertEquals(Status.Code.UNAVAILABLE, withoutSession.listener.closed.getCode());
    }

    @Test
    void aCallStillWaitingForAConnectionAloneIsNotRefused() {
        var waiting = start();
        interceptor.recheckOpenCalls();
        assertFalse(waiting.fake.cancelled, "no stream, so no certificate is expected yet");
    }

    @Test
    void aPeerChainThatIsNotX509FailsClosed() {
        var call = start();
        var notX509 = new Certificate("OTHER") {
            @Override public byte[] getEncoded() { return new byte[0]; }
            @Override public void verify(java.security.PublicKey key) { }
            @Override public void verify(java.security.PublicKey key, String sigProvider) { }
            @Override public String toString() { return "not x509"; }
            @Override public java.security.PublicKey getPublicKey() { return null; }
        };
        call.fake.createStream(Attributes.newBuilder()
                                         .set(Grpc.TRANSPORT_ATTR_SSL_SESSION, session(notX509)).build());

        interceptor.recheckOpenCalls();

        assertTrue(call.fake.cancelled);
    }

    @Test
    void aLateResponseFromTheDroppedConnectionCannotRearmARefusal() {
        var old = start();                       // on the connection that is about to be refused
        var current = start();
        current.stream(a);
        vouched.remove(a);
        interceptor.recheckOpenCalls();          // refuses: epoch 1
        assertTrue(old.fake.cancelled);
        clock.advance(HOLD_MILLIS);

        // a valid replacement server answers a new call
        var replacement = start();
        replacement.stream(b);

        // the departed server's late headers reach the old call: it must not write A back as the remembered server
        old.fake.attributes = attributes(a);
        old.fake.deliverHeaders();

        vouched.add(b);
        var next = start();
        assertNull(next.listener.closed, "the replacement server is served; the old call re-armed nothing");
        assertEquals(4, channel.calls.size());
    }

    @Test
    void halfCloseRequestAndSendAreNoOpsOnceTheCallIsRefused() {
        var stream = start();
        stream.stream(a);
        vouched.remove(a);
        interceptor.recheckOpenCalls();
        assertTrue(stream.fake.cancelled);
        stream.fake.throwAfterCancel = true;     // ClientCallImpl throws IllegalStateException here

        assertDoesNotThrow(() -> stream.call.halfClose());
        assertDoesNotThrow(() -> stream.call.request(1));
        assertDoesNotThrow(() -> stream.call.sendMessage(new byte[0]));
        assertEquals(0, stream.fake.halfCloses, "nothing reaches the cancelled call");
    }

    @Test
    void aStatusOfACallThatWasNotRefusedPassesThroughUnchanged() {
        var call = start();
        call.stream(a);
        call.fake.finish(Status.ABORTED.withDescription("the server's own reason"));
        assertEquals(Status.Code.ABORTED, call.listener.closed.getCode());
        assertEquals("the server's own reason", call.listener.closed.getDescription());
    }

    /** The hold was taken on a clock reading far ahead of the one that replaces it. */
    @Test
    void aHoldIsNotStretchedByAReplacementClockThatReadsFarBehind() {
        var channelClock = new Swapped(new TestClock(1_000_000_000L));
        refuseOn(channelClock);
        ((TestClock) channelClock.now).advance(500);

        var behind = new TestClock(1_000);
        channelClock.now = behind;

        assertEquals(Status.Code.UNAVAILABLE, start().listener.closed.getCode(), "the hold is still running");
        behind.advance(HOLD_MILLIS - 500 - 1);
        assertEquals(Status.Code.UNAVAILABLE, start().listener.closed.getCode(), "one millisecond early: refused");
        behind.advance(1);
        assertNull(start().listener.closed, "what was left of the hold has passed on the clock in force");
    }

    /** The hold was taken on a clock reading far behind the one that replaces it. */
    @Test
    void aHoldIsNotEndedByAReplacementClockThatReadsFarAhead() {
        var channelClock = new Swapped(new TestClock(1_000));
        refuseOn(channelClock);

        var ahead = new TestClock(1_000_000_000L);
        channelClock.now = ahead;

        assertEquals(Status.Code.UNAVAILABLE, start().listener.closed.getCode(), "swapping clocks ends no hold");
        ahead.advance(HOLD_MILLIS - 1);
        assertEquals(Status.Code.UNAVAILABLE, start().listener.closed.getCode(), "one millisecond early: refused");
        ahead.advance(1);
        assertNull(start().listener.closed, "the whole hold has passed on the clock in force");
    }

    /** The clock the hold was timed on has gone back, so more than a whole hold seems to be left on it. */
    @Test
    void noMoreThanOneHoldIsCarriedToAReplacementClock() {
        var timedOn = new TestClock(1_000_000);
        var channelClock = new Swapped(timedOn);
        refuseOn(channelClock);
        timedOn.setTime(500_000);

        var replacement = new TestClock(1_000);
        channelClock.now = replacement;

        assertEquals(Status.Code.UNAVAILABLE, start().listener.closed.getCode(), "the hold is still running");
        replacement.advance(HOLD_MILLIS - 1);
        assertEquals(Status.Code.UNAVAILABLE, start().listener.closed.getCode(), "one millisecond early: refused");
        replacement.advance(1);
        assertNull(start().listener.closed, "one hold's length is the most that is carried");
    }

    // ---- stubs ------------------------------------------------------------------------------------------------

    /** A clock that stands for whichever clock its owner has now, as a client's channel clock does. */
    private static final class Swapped implements Clock {
        private volatile Clock now;

        private Swapped(Clock now) {
            this.now = now;
        }

        @Override
        public long currentTimeMillis() {
            return now.currentTimeMillis();
        }

        @Override
        public long nanoTime() {
            return now.nanoTime();
        }

        @Override
        public Clock underlying() {
            return now;
        }
    }

    /** Puts the interceptor on {@code on} and has it refuse the server, which is vouched for again afterwards. */
    private void refuseOn(Clock on) {
        PeerVerifier verifier = certificate -> vouched.contains(certificate) ? Optional.of("member")
                                                                             : Optional.empty();
        interceptor = new ServerReverifyingInterceptor(verifier, on, 3_600_000_000_000L, HOLD_MILLIS * 1_000_000L,
                                                       resets::incrementAndGet, scheduler);
        interceptor.bind(channel);
        var first = start();
        first.stream(a);
        vouched.remove(a);
        interceptor.recheckOpenCalls();
        assertTrue(first.fake.cancelled, "precondition: the server was refused");
        vouched.add(a);
    }

    @Test
    void aTimedPassThatThrowsIsLogged() {
        start().stream(a);
        var log = linesOf(ServerReverifyingInterceptor.class);
        vouched.remove(a);
        channel.enterIdleThrows = true;

        assertDoesNotThrow(interceptor::recheckOpenCalls);

        assertEquals(List.of("Server re-check failed"), errors(log));
    }

    @Test
    void anErrorEndingTheTimedRecheckIsLoggedAndTheOpenCallsGetAnother() {
        start().stream(a);
        var log = linesOf(ServerReverifyingInterceptor.class);
        var timed = livePeriodicTasks().getFirst();
        verifierErrs = true;

        timed.run();

        assertTrue(timed.isDone(), "the Error ended that schedule");
        assertEquals(List.of("Server re-check threw an Error, which ends its schedule"), errors(log));
        assertFalse(interceptor.timerRunning(), "a schedule that has ended is not counted as running");
        verifierErrs = false;
        runQueuedOneShot();
        assertTrue(interceptor.timerRunning(), "the call still open is rechecked again, with no new call");
        assertEquals(1, livePeriodicTasks().size());
    }

    @Test
    void aCallOpenedDuringTheFailingPassKeepsOneTimer() {
        var first = start();
        first.stream(a);
        var timed = livePeriodicTasks().getFirst();
        // The last call ends and another opens while the pass is failing
        whileVerifying = () -> {
            first.fake.finish(Status.OK);
            start().stream(a);
        };

        timed.run();
        runQueuedOneShot();
        start().stream(a);

        assertEquals(1, livePeriodicTasks().size(), "no timer is left behind");
    }

    @Test
    void aVerifierAndASessionResetThatKeepFailingAreLoggedOnce() {
        var log = linesOf(ServerReverifyingInterceptor.class);
        start().stream(a);
        verifierThrows = true;
        resetThrows = true;

        for (var round = 0; round < 3; round++) {
            interceptor.recheckOpenCalls();
            clock.advance(HOLD_MILLIS + 1);
            var next = start();
            if (next.fake != null) {
                next.stream(a);
            }
        }

        assertTrue(resets.get() >= 2, "the reset failed more than once: " + resets.get());
        assertEquals(List.of("Server verification failed", "TLS session reset failed"), errors(log));
    }

    private List<RunnableScheduledFuture<?>> livePeriodicTasks() {
        return scheduler.getQueue()
                        .stream()
                        .<RunnableScheduledFuture<?>>map(task -> (RunnableScheduledFuture<?>) task)
                        .filter(task -> task.isPeriodic() && !task.isDone())
                        .toList();
    }

    private void runQueuedOneShot() {
        scheduler.getQueue()
                 .stream()
                 .<RunnableScheduledFuture<?>>map(task -> (RunnableScheduledFuture<?>) task)
                 .filter(task -> !task.isPeriodic() && !task.isDone())
                 .toList()
                 .forEach(Runnable::run);
    }

    @Test
    void aVerifierAndASessionResetThatThrowAreLogged() {
        start().stream(a);
        var log = linesOf(ServerReverifyingInterceptor.class);
        verifierThrows = true;
        resetThrows = true;

        interceptor.recheckOpenCalls();

        assertEquals(List.of("Server verification failed", "TLS session reset failed"), errors(log));
    }

    /** The lines {@code source} logs from here on. */
    private static ListAppender<ILoggingEvent> linesOf(Class<?> source) {
        var appender = new ListAppender<ILoggingEvent>();
        appender.list = new CopyOnWriteArrayList<>();
        appender.start();
        ((Logger) LoggerFactory.getLogger(source)).addAppender(appender);
        return appender;
    }

    private static List<String> errors(ListAppender<ILoggingEvent> log) {
        return log.list.stream().filter(e -> e.getLevel() == Level.ERROR).map(ILoggingEvent::getFormattedMessage).toList();
    }

    private Started start() {
        var before = channel.calls.size();
        var call = interceptor.interceptCall(METHOD, CallOptions.DEFAULT, channel);
        var listener = new Recorder();
        call.start(listener, new Metadata());
        var fake = channel.calls.size() > before ? channel.calls.getLast() : null;
        return new Started(call, listener, fake);
    }

    private record Started(ClientCall<byte[], byte[]> call, Recorder listener, FakeCall fake) {
        void stream(X509Certificate certificate) {
            fake.createStream(attributes(certificate));
        }
    }

    private static Attributes attributes(X509Certificate certificate) {
        return Attributes.newBuilder().set(Grpc.TRANSPORT_ATTR_SSL_SESSION, session(certificate)).build();
    }

    private static SSLSession session(Certificate certificate) {
        return (SSLSession) Proxy.newProxyInstance(
            ServerReverifyingInterceptorTest.class.getClassLoader(), new Class<?>[] { SSLSession.class },
            (proxy, method, args) -> switch (method.getName()) {
                case "getPeerCertificates" -> new Certificate[] { certificate };
                case "toString" -> "fake-ssl-session";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> null;
            });
    }

    private static final class Recorder extends ClientCall.Listener<byte[]> {
        Metadata headers;
        Status   closed;

        @Override
        public void onHeaders(Metadata headers) {
            this.headers = headers;
        }

        @Override
        public void onClose(Status status, Metadata trailers) {
            this.closed = status;
        }
    }

    private static final class FakeChannel extends ManagedChannel {
        final List<FakeCall> calls     = new java.util.concurrent.CopyOnWriteArrayList<>();
        final AtomicInteger  enterIdle = new AtomicInteger();

        volatile boolean enterIdleThrows;

        @Override
        public void enterIdle() {
            enterIdle.incrementAndGet();
            if (enterIdleThrows) {
                throw new IllegalStateException("injected");
            }
        }

        @Override
        public ManagedChannel shutdown() {
            return this;
        }

        @Override
        public boolean isShutdown() {
            return false;
        }

        @Override
        public boolean isTerminated() {
            return false;
        }

        @Override
        public ManagedChannel shutdownNow() {
            return this;
        }

        @Override
        public boolean awaitTermination(long timeout, java.util.concurrent.TimeUnit unit) {
            return true;
        }

        @Override
        public <Q, R> ClientCall<Q, R> newCall(MethodDescriptor<Q, R> method, CallOptions options) {
            var call = new FakeCall(options);
            calls.add(call);
            @SuppressWarnings("unchecked") var typed = (ClientCall<Q, R>) (ClientCall<?, ?>) call;
            return typed;
        }

        @Override
        public String authority() {
            return "fake";
        }
    }

    private static final class FakeCall extends ClientCall<byte[], byte[]> {
        private final CallOptions options;
        Listener   listener;
        Attributes attributes = Attributes.EMPTY;
        boolean    cancelled;
        boolean    throwAfterCancel;
        int        halfCloses;

        FakeCall(CallOptions options) {
            this.options = options;
        }

        @Override
        public void start(ClientCall.Listener<byte[]> responseListener, Metadata headers) {
            this.responseListener = responseListener;
        }

        private ClientCall.Listener<byte[]> responseListener;

        @Override
        public void request(int numMessages) {
            checkLive();
        }

        @Override
        public void cancel(String message, Throwable cause) {
            if (cancelled) {
                return;
            }
            cancelled = true;
            responseListener.onClose(Status.CANCELLED.withDescription(message), new Metadata());
        }

        @Override
        public void halfClose() {
            checkLive();
            halfCloses++;
        }

        @Override
        public void sendMessage(byte[] message) {
            checkLive();
        }

        @Override
        public Attributes getAttributes() {
            return attributes;
        }

        private void checkLive() {
            if (cancelled && throwAfterCancel) {
                throw new IllegalStateException("call was cancelled");
            }
        }

        /** What gRPC does when the stream is created: every stream tracer factory sees the transport attributes. */
        void createStream(Attributes transportAttributes) {
            for (var factory : options.getStreamTracerFactories()) {
                factory.newClientStreamTracer(ClientStreamTracer.StreamInfo.newBuilder().build(), new Metadata())
                       .streamCreated(transportAttributes, new Metadata());
            }
        }

        void deliverHeaders() {
            responseListener.onHeaders(new Metadata());
        }

        void finish(Status status) {
            responseListener.onClose(status, new Metadata());
        }
    }

    private static final class BytesMarshaller implements MethodDescriptor.Marshaller<byte[]> {
        @Override
        public InputStream stream(byte[] value) {
            return new ByteArrayInputStream(value);
        }

        @Override
        public byte[] parse(InputStream stream) {
            return new byte[0];
        }
    }
}
