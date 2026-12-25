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
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.Status;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RunnableScheduledFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.net.ssl.SSLSession;
import java.lang.reflect.Proxy;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.LoggerFactory;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The server side's re-verification of a peer on the messages of an open call ({@link PeerAuthInterceptor}), and the
 * client trust manager's handling of a verifier that throws ({@link GrpcCredentialFactory}). A {@code TestClock}
 * stands in for time, so nothing sleeps.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class PeerAuthRecheckTest {

    private static final long INTERVAL_MILLIS = 1_000;
    private static final long HOUR_NANOS      = 3_600_000_000_000L;

    private final TestClock     clock    = new TestClock(5_000_000L);
    private final AtomicBoolean member   = new AtomicBoolean(true);
    private final AtomicBoolean throwing = new AtomicBoolean();
    private final AtomicBoolean erroring = new AtomicBoolean();
    private final AtomicInteger verified = new AtomicInteger();

    private final ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1, runnable -> {
        var thread = new Thread(runnable);
        thread.setDaemon(true);
        return thread;
    });
    private PeerAuthInterceptor interceptor;
    private Runnable            whileVerifying;

    @AfterEach
    void shutDown() {
        scheduler.shutdownNow();
    }

    private final PeerVerifier verifier = certificate -> {
        verified.incrementAndGet();
        var during = whileVerifying;
        if (during != null) {
            whileVerifying = null;
            during.run();
            throw new InternalError("injected");
        }
        if (erroring.get()) {
            throw new InternalError("injected");
        }
        if (throwing.get()) {
            throw new IllegalStateException("the view is unavailable");
        }
        return member.get() ? Optional.of("member") : Optional.empty();
    };

    @Test
    void aMemberThatLeftTheViewHasItsOpenStreamClosedAtItsNextMessageAfterTheInterval() {
        var open = open();

        open.listener.onMessage(new byte[] { 1 });
        assertEquals(1, open.received.size(), "a message at the start is delivered");

        member.set(false);
        clock.advance(INTERVAL_MILLIS - 1);
        open.listener.onMessage(new byte[] { 2 });
        assertEquals(2, open.received.size(), "inside the interval the peer is not asked again");
        assertNull(open.call.closed);

        clock.advance(1);
        open.listener.onMessage(new byte[] { 3 });
        assertEquals(Status.Code.UNAUTHENTICATED, open.call.closed.getCode(),
                     "exactly at the interval the verifier is asked, and it no longer vouches");
        assertEquals(2, open.received.size(), "the message that failed the check is not delivered");

        open.listener.onMessage(new byte[] { 4 });
        open.listener.onHalfClose();
        assertEquals(2, open.received.size(), "nothing more reaches the handler after the call is closed");
        assertEquals(0, open.halfCloses.get());
    }

    @Test
    void aPeerThatIsStillAMemberKeepsItsStreamAndIsAskedOncePerInterval() {
        var open = open();
        int atStart = verified.get();

        for (int i = 0; i < 5; i++) {
            open.listener.onMessage(new byte[] { 1 });
        }
        assertEquals(atStart, verified.get(), "five messages inside one interval cost no verification");

        clock.advance(INTERVAL_MILLIS);
        for (int i = 0; i < 5; i++) {
            open.listener.onMessage(new byte[] { 1 });
        }
        assertEquals(atStart + 1, verified.get(), "five more after the interval cost one");
        assertEquals(10, open.received.size());
        assertNull(open.call.closed);
    }

    @Test
    void aVerifierThatThrowsOnTheRecheckClosesTheStream() {
        var open = open();
        throwing.set(true);
        clock.advance(INTERVAL_MILLIS);

        open.listener.onMessage(new byte[] { 1 });

        assertEquals(Status.Code.UNAUTHENTICATED, open.call.closed.getCode());
        assertTrue(open.received.isEmpty());
    }

    @Test
    void anIdleStreamOfAMemberWhoLeftTheViewIsClosedByTheTimedRecheckWithNoMessage() {
        var open = open();
        member.set(false);

        interceptor.recheckOpenCalls();
        assertNull(open.call.closed, "inside the interval the peer is not asked");

        clock.advance(INTERVAL_MILLIS);
        interceptor.recheckOpenCalls();

        assertEquals(Status.Code.UNAUTHENTICATED, open.call.closed.getCode());
        assertTrue(open.received.isEmpty(), "no message moved on the stream");
        assertTrue(!interceptor.timerRunning(), "the closed call was the last open one");
    }

    @Test
    void anIdleStreamOfAMemberWhoStaysIsNotClosedByTheTimedRecheck() {
        var open = open();
        int atStart = verified.get();

        for (int i = 0; i < 5; i++) {
            clock.advance(INTERVAL_MILLIS);
            interceptor.recheckOpenCalls();
        }

        assertNull(open.call.closed);
        assertEquals(atStart + 5, verified.get(), "one verification per interval, none inside it");
        open.listener.onMessage(new byte[] { 1 });
        assertEquals(1, open.received.size(), "and the stream still serves");
    }

    @Test
    void oneTimedPassAsksTheVerifierOnceForEveryCallOfTheSameCertificate() {
        var one = open();
        var two = open();
        var three = open();
        int atStart = verified.get();
        member.set(false);
        clock.advance(INTERVAL_MILLIS);

        interceptor.recheckOpenCalls();

        assertEquals(atStart + 1, verified.get(), "three calls on one certificate cost one verifier answer");
        assertEquals(Status.Code.UNAUTHENTICATED, one.call.closed.getCode());
        assertEquals(Status.Code.UNAUTHENTICATED, two.call.closed.getCode());
        assertEquals(Status.Code.UNAUTHENTICATED, three.call.closed.getCode());
    }

    @Test
    void theTimerRunsOnlyWhileACallIsOpen() {
        var one = open();
        var two = open();
        assertTrue(interceptor.timerRunning(), "a call is open");

        one.listener.onComplete();
        assertTrue(interceptor.timerRunning(), "one call is still open");

        two.listener.onCancel();
        assertTrue(!interceptor.timerRunning(), "the last call ended, so the task is cancelled");

        open();
        assertTrue(interceptor.timerRunning(), "a new call starts it again");
    }

    @Test
    void aCloseThatRacesTheHandlersOwnCloseDoesNotThrow() {
        var open = open();
        open.call.close(Status.OK, new Metadata());      // the handler finished the call first
        member.set(false);
        clock.advance(INTERVAL_MILLIS);

        interceptor.recheckOpenCalls();
        open.listener.onMessage(new byte[] { 1 });

        assertEquals(Status.Code.OK, open.call.closed.getCode(), "the handler's status stands");
        assertTrue(open.received.isEmpty());
    }

    @Test
    void theScheduledTaskClosesAnIdleStreamOfADepartedMemberWithinAPolledDeadline() throws Exception {
        var real = new PeerAuthInterceptor(verifier, com.hellblazer.luciferase.common.time.Clock.system(),
                                           TimeUnit.MILLISECONDS.toNanos(100), scheduler);
        var call = new FakeServerCall();
        real.interceptCall(call, new Metadata(), (c, h) -> new ServerCall.Listener<>() { });
        member.set(false);
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (call.closed == null && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertEquals(Status.Code.UNAUTHENTICATED, call.closed.getCode(), "closed by the timer with no traffic");
        assertTrue(!real.timerRunning(), "and the task stopped with the last call");
    }

    @Test
    void theClientTrustManagerTurnsAVerifierThatThrowsIntoACertificateException() throws Exception {
        throwing.set(true);
        var credentials = (io.grpc.TlsChannelCredentials) GrpcCredentialFactory.mtlsChannel(
            java.security.KeyPairGenerator.getInstance("EC").generateKeyPair().getPrivate(),
            FixtureCertificates.a(), verifier);
        var trust = (javax.net.ssl.X509TrustManager) credentials.getTrustManagers().getFirst();
        var chain = new X509Certificate[] { FixtureCertificates.a() };

        var thrown = assertThrows(CertificateException.class, () -> trust.checkServerTrusted(chain, "EC"),
                                  "the JDK expects a CertificateException, not an unchecked one");
        assertTrue(thrown.getCause() instanceof IllegalStateException);

        assertThrows(CertificateException.class, () -> trust.checkServerTrusted(new X509Certificate[0], "EC"));
        assertThrows(CertificateException.class, () -> trust.checkServerTrusted(new X509Certificate[] { null }, "EC"));

        throwing.set(false);
        trust.checkServerTrusted(chain, "EC");   // a verifier that vouches is accepted
        member.set(false);
        assertThrows(CertificateException.class, () -> trust.checkServerTrusted(chain, "EC"));
    }

    @Test
    void aTimedPassThatThrowsIsLoggedOnceAndTheNextPassRuns() {
        var broken = new AtomicBoolean();
        interceptor = new PeerAuthInterceptor(verifier, new Clock() {
            @Override
            public long currentTimeMillis() {
                return clock.currentTimeMillis();
            }

            @Override
            public long nanoTime() {
                if (broken.get()) {
                    throw new IllegalStateException("injected");
                }
                return clock.nanoTime();
            }
        }, INTERVAL_MILLIS * 1_000_000L, scheduler);
        var open = open();
        var log = linesOf(PeerAuthInterceptor.class);
        member.set(false);
        broken.set(true);

        assertDoesNotThrow(interceptor::recheckOpenCalls);
        assertDoesNotThrow(interceptor::recheckOpenCalls);

        assertEquals(List.of("Peer re-check failed"), errors(log));
        broken.set(false);
        clock.advance(INTERVAL_MILLIS);
        interceptor.recheckOpenCalls();
        assertEquals(Status.Code.UNAUTHENTICATED, open.call.closed.getCode(), "the next pass does its work");
    }

    @Test
    void anErrorEndingTheTimedRecheckIsLoggedAndTheOpenCallsGetAnother() {
        // A recheck interval of an hour: the scheduler runs nothing by itself while the test does
        interceptor = new PeerAuthInterceptor(verifier, clock, HOUR_NANOS, scheduler);
        open();
        var log = linesOf(PeerAuthInterceptor.class);
        var timed = livePeriodicTasks().getFirst();
        erroring.set(true);
        clock.advance(HOUR_NANOS / 1_000_000);

        timed.run();

        assertTrue(timed.isDone(), "the Error ended that schedule");
        assertEquals(List.of("Peer re-check threw an Error, which ends its schedule"), errors(log));
        assertFalse(interceptor.timerRunning(), "a schedule that has ended is not counted as running");
        runQueuedOneShot();
        assertTrue(interceptor.timerRunning(), "the call still open is rechecked again, with no new call");
        assertEquals(1, livePeriodicTasks().size());
    }

    @Test
    void aCallOpenedDuringTheFailingPassKeepsOneTimer() {
        interceptor = new PeerAuthInterceptor(verifier, clock, HOUR_NANOS, scheduler);
        var first = open();
        var timed = livePeriodicTasks().getFirst();
        // The last call ends and another opens while the pass is failing
        whileVerifying = () -> {
            first.listener.onComplete();
            open();
        };
        clock.advance(HOUR_NANOS / 1_000_000);

        timed.run();
        runQueuedOneShot();
        open();

        assertEquals(1, livePeriodicTasks().size(), "no timer is left behind");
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
    void aVerifierThatKeepsThrowingIsLoggedOnce() {
        var one = open();
        var two = open();
        var log = linesOf(PeerAuthInterceptor.class);
        throwing.set(true);
        clock.advance(INTERVAL_MILLIS);

        one.listener.onMessage(new byte[] { 1 });
        two.listener.onMessage(new byte[] { 1 });

        assertEquals(List.of("Peer verification failed"), errors(log));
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

    // ---- stubs ------------------------------------------------------------------------------------------------

    private Open open() {
        var received = new ArrayList<byte[]>();
        var halfCloses = new AtomicInteger();
        var call = new FakeServerCall();
        ServerCallHandler<byte[], byte[]> handler = (serverCall, headers) -> new ServerCall.Listener<>() {
            @Override
            public void onMessage(byte[] message) {
                received.add(message);
            }

            @Override
            public void onHalfClose() {
                halfCloses.incrementAndGet();
            }
        };
        if (interceptor == null) {
            interceptor = new PeerAuthInterceptor(verifier, clock, INTERVAL_MILLIS * 1_000_000L, scheduler);
        }
        var listener = interceptor.interceptCall(call, new Metadata(), handler);
        return new Open(call, listener, received, halfCloses);
    }

    private record Open(FakeServerCall call, ServerCall.Listener<byte[]> listener, List<byte[]> received,
                        AtomicInteger halfCloses) {
    }

    private static final class FakeServerCall extends ServerCall<byte[], byte[]> {
        private final Attributes attributes = Attributes.newBuilder().set(Grpc.TRANSPORT_ATTR_SSL_SESSION,
                                                                          session(FixtureCertificates.a())).build();
        volatile Status closed;

        @Override
        public Attributes getAttributes() {
            return attributes;
        }

        @Override
        public void request(int numMessages) {
        }

        @Override
        public void sendHeaders(Metadata headers) {
        }

        @Override
        public void sendMessage(byte[] message) {
        }

        @Override
        public void close(Status status, Metadata trailers) {
            if (closed != null) {
                throw new IllegalStateException("call already closed");   // as ServerCallImpl does
            }
            closed = status;
        }

        @Override
        public boolean isCancelled() {
            return false;
        }

        @Override
        public MethodDescriptor<byte[], byte[]> getMethodDescriptor() {
            return null;
        }
    }

    private static SSLSession session(Certificate certificate) {
        return (SSLSession) Proxy.newProxyInstance(
            PeerAuthRecheckTest.class.getClassLoader(), new Class<?>[] { SSLSession.class },
            (proxy, method, args) -> switch (method.getName()) {
                case "getPeerCertificates" -> new Certificate[] { certificate };
                case "toString" -> "fake-ssl-session";
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> null;
            });
    }
}
