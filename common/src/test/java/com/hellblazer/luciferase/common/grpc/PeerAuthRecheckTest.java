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

import com.hellblazer.luciferase.common.time.TestClock;
import io.grpc.Attributes;
import io.grpc.Grpc;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.Status;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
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

    private final TestClock     clock    = new TestClock(5_000_000L);
    private final AtomicBoolean member   = new AtomicBoolean(true);
    private final AtomicBoolean throwing = new AtomicBoolean();
    private final AtomicInteger verified = new AtomicInteger();

    private final PeerVerifier verifier = certificate -> {
        verified.incrementAndGet();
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
        var listener = new PeerAuthInterceptor(verifier, clock, INTERVAL_MILLIS * 1_000_000L)
            .interceptCall(call, new Metadata(), handler);
        return new Open(call, listener, received, halfCloses);
    }

    private record Open(FakeServerCall call, ServerCall.Listener<byte[]> listener, List<byte[]> received,
                        AtomicInteger halfCloses) {
    }

    private static final class FakeServerCall extends ServerCall<byte[], byte[]> {
        private final Attributes attributes = Attributes.newBuilder().set(Grpc.TRANSPORT_ATTR_SSL_SESSION,
                                                                          session(FixtureCertificates.a())).build();
        Status closed;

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
