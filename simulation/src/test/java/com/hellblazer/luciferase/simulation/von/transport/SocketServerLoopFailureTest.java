// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.von.transport;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.common.concurrent.FailureLog;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** An unchecked throw in one of the server's own loops is logged, not left to the thread's default handler. */
@Timeout(60)
class SocketServerLoopFailureTest {

    private final Logger                      logger = (Logger) LoggerFactory.getLogger(SocketServer.class);
    private final ListAppender<ILoggingEvent> log    = new ListAppender<>();
    private final AtomicBoolean               broken = new AtomicBoolean();

    private final Clock clock = new Clock() {
        @Override
        public long currentTimeMillis() {
            return System.currentTimeMillis();
        }

        @Override
        public long nanoTime() {
            if (broken.get()) {
                throw new IllegalStateException("injected");
            }
            return System.nanoTime();
        }
    };

    private int          port;
    private SocketServer server;

    @BeforeEach
    void start() throws Exception {
        log.list = new CopyOnWriteArrayList<>();
        log.start();
        logger.addAppender(log);
        server = new SocketServer(ProcessAddress.localhost("server", 0), msg -> {}, 1, clock, 10_000);      // one slot
        server.start();
        port = ((ServerSocket) field("serverSocket").get(server)).getLocalPort();
    }

    @AfterEach
    void stop() throws Exception {
        broken.set(false);                          // shutdown reads the clock too
        server.shutdown();
        logger.detachAppender(log);
    }

    @Test
    void anUncheckedFailureReadingFromAClientIsLogged() throws Exception {
        broken.set(true);
        try (var client = new Socket("127.0.0.1", port)) {
            client.getOutputStream().write(0);      // the first byte of a frame starts its clock
            client.getOutputStream().flush();

            await().atMost(Duration.ofSeconds(10))
                   .until(() -> errors().stream().anyMatch(line -> line.startsWith("Reading from client")));
        }
    }

    @Test
    void anUncheckedFailureAcceptingIsLoggedAndAcceptingGoesOn() throws Exception {
        var field = field("executor");
        var real = (ExecutorService) field.get(server);
        var failing = mock(ExecutorService.class);
        doThrow(new IllegalStateException("injected")).when(failing).execute(any());
        field.set(server, failing);
        try (var first = new Socket("127.0.0.1", port)) {
            await().atMost(Duration.ofSeconds(10))
                   .until(() -> errors().stream().anyMatch(line -> line.startsWith("Accept loop failed")));
            first.setSoTimeout(10_000);
            assertEquals(-1, first.getInputStream().read(), "the connection nobody will serve is closed");
        } finally {
            field.set(server, real);
        }
        try (var second = new Socket("127.0.0.1", port)) {
            await().atMost(Duration.ofSeconds(10))
                   .until(() -> log.list.stream()
                                        .filter(e -> e.getFormattedMessage().startsWith("Accepted connection"))
                                        .count() == 2);
        }
    }

    @Test
    void aFailureThatPersistsInAcceptIsTriedOnceForEachBackOff() throws Exception {
        var time = new TestClock(1_000L);
        server.shutdown();
        server = new SocketServer(ProcessAddress.localhost("server", 0), msg -> {}, 8, time, 10_000);
        server.start();
        var field = field("serverSocket");
        var real = (ServerSocket) field.get(server);
        var attempts = new AtomicInteger();
        var failing = mock(ServerSocket.class);
        when(failing.accept()).thenAnswer(invocation -> {
            attempts.incrementAndGet();
            throw new SocketException("injected");
        });
        field.set(server, failing);
        try (var client = new Socket("127.0.0.1", real.getLocalPort())) {  // ends the accept under way
            await().atMost(Duration.ofSeconds(10)).until(() -> attempts.get() == 1);
            await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(10)).until(() -> attempts.get() == 1);

            time.advance(SocketServer.ACCEPT_BACKOFF_MS);

            await().atMost(Duration.ofSeconds(10)).until(() -> attempts.get() == 2);
            await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(10)).until(() -> attempts.get() == 2);
        } finally {
            field.set(server, real);
            time.advance(SocketServer.ACCEPT_BACKOFF_MS);
        }
    }

    /** A peer that is gone before its read timeout is set is that connection's failure, with nothing to wait out. */
    @Test
    void aConnectionWhoseReadTimeoutCannotBeSetDoesNotHoldUpTheNext() throws Exception {
        var time = new TestClock(1_000L);                                   // never advanced: a back-off would not end
        server.shutdown();
        server = new SocketServer(ProcessAddress.localhost("server", 0), msg -> {}, 8, time, 10_000);
        server.start();
        var field = field("serverSocket");
        var real = (ServerSocket) field.get(server);
        var gone = mock(Socket.class);
        doThrow(new SocketException("injected")).when(gone).setSoTimeout(anyInt());
        var accepts = new AtomicInteger();
        var release = new CountDownLatch(1);
        var failing = mock(ServerSocket.class);
        when(failing.accept()).thenAnswer(invocation -> {
            if (accepts.incrementAndGet() <= 3) {
                return gone;
            }
            release.await();
            throw new SocketException("released");
        });
        field.set(server, failing);
        try (var client = new Socket("127.0.0.1", real.getLocalPort())) {  // ends the accept under way
            await().atMost(Duration.ofSeconds(10)).until(() -> accepts.get() == 4);
            verify(gone, times(3)).close();
            assertEquals(List.of(), errors());
        } finally {
            field.set(server, real);
            release.countDown();
        }
    }

    /** A listener that keeps handing out such connections gets one line, then one a minute, not one for each. */
    @Test
    void connectionsWhoseReadTimeoutCannotBeSetAreNotLoggedOneByOne() throws Exception {
        var time = new TestClock(1_000L);
        server.shutdown();
        server = new SocketServer(ProcessAddress.localhost("server", 0), msg -> {}, 8, time, 10_000);
        server.start();
        var field = field("serverSocket");
        var real = (ServerSocket) field.get(server);
        var gone = mock(Socket.class);
        doThrow(new SocketException("injected")).when(gone).setSoTimeout(anyInt());
        var accepts = new AtomicInteger();
        var later = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var failing = mock(ServerSocket.class);
        when(failing.accept()).thenAnswer(invocation -> {
            var accept = accepts.incrementAndGet();
            if (accept == 4) {
                later.await();
            }
            if (accept <= 4) {
                return gone;
            }
            release.await();
            throw new SocketException("released");
        });
        field.set(server, failing);
        try (var client = new Socket("127.0.0.1", real.getLocalPort())) {  // ends the accept under way
            await().atMost(Duration.ofSeconds(10)).until(() -> accepts.get() == 4);
            assertEquals(1, warnings().size(), warnings().toString());

            time.advance(FailureLog.REPORT_INTERVAL_MS);
            later.countDown();
            await().atMost(Duration.ofSeconds(10)).until(() -> accepts.get() == 5);

            var lines = warnings();
            assertEquals(2, lines.size(), lines.toString());
            assertTrue(lines.get(1).contains("3 more failures since the last report"), lines.get(1));
            assertEquals(List.of(), errors());
        } finally {
            field.set(server, real);
            later.countDown();
            release.countDown();
        }
    }

    /** A listener at its cap says so once, then once a minute, not for each connection it turns away. */
    @Test
    void connectionsTurnedAwayAtTheCapAreNotLoggedOneByOne() throws Exception {
        var time = new TestClock(1_000L);
        server.shutdown();
        server = new SocketServer(ProcessAddress.localhost("server", 0), msg -> {}, 1, time, 10_000);
        server.start();
        var field = field("serverSocket");
        var real = (ServerSocket) field.get(server);
        var release = new CountDownLatch(1);
        var held = mock(Socket.class);          // takes the one slot and says nothing until released
        when(held.getInputStream()).thenReturn(new InputStream() {
            @Override
            public int read() {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return -1;
            }
        });
        var excess = mock(Socket.class);
        var tracked = (Set<?>) field("clientSockets").get(server);
        var accepts = new AtomicInteger();
        var later = new CountDownLatch(1);
        var failing = mock(ServerSocket.class);
        when(failing.accept()).thenAnswer(invocation -> {
            var accept = accepts.incrementAndGet();
            if (accept == 1) {
                // the connection that ended the accept under way has to have left the slot first
                await().atMost(Duration.ofSeconds(10)).until(tracked::isEmpty);
                return held;
            }
            if (accept == 5) {
                later.await();
            }
            if (accept <= 5) {
                return excess;
            }
            release.await();
            throw new SocketException("released");
        });
        field.set(server, failing);
        // the accept under way ends on the real socket: close that connection, so that it does not hold the slot
        try (var client = new Socket("127.0.0.1", real.getLocalPort())) {
            client.close();
            await().atMost(Duration.ofSeconds(10)).until(() -> accepts.get() == 5);
            assertEquals(1, capLines().size(), capLines().toString());

            time.advance(FailureLog.REPORT_INTERVAL_MS);
            later.countDown();
            await().atMost(Duration.ofSeconds(10)).until(() -> accepts.get() == 6);

            var lines = capLines();
            assertEquals(2, lines.size(), lines.toString());
            assertTrue(lines.get(1).contains("3 more failures since the last report"), lines.get(1));
            verify(excess, times(4)).close();
            assertEquals(List.of(), errors());
        } finally {
            field.set(server, real);
            later.countDown();
            release.countDown();
        }
    }

    private List<String> capLines() {
        return warnings().stream().filter(line -> line.contains("Connection cap reached")).toList();
    }

    @Test
    void anErrorThatEndsTheAcceptLoopIsLoggedAndTheServerNoLongerRuns() throws Exception {
        var field = field("serverSocket");
        var real = (ServerSocket) field.get(server);
        var failing = mock(ServerSocket.class);
        when(failing.accept()).thenThrow(new InternalError("injected"));
        assertTrue(server.isRunning());
        field.set(server, failing);
        try (var client = new Socket("127.0.0.1", port)) {
            await().dontCatchUncaughtExceptions()               // the loop throws the Error on, on its own thread
                   .atMost(Duration.ofSeconds(10))
                   .until(() -> !server.isRunning()
                   && errors().stream().anyMatch(line -> line.startsWith("Accept loop ended by an Error")));
        } finally {
            field.set(server, real);
        }
    }

    private static Field field(String name) throws NoSuchFieldException {
        var field = SocketServer.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private List<String> warnings() {
        return log.list.stream().filter(e -> e.getLevel() == Level.WARN).map(ILoggingEvent::getFormattedMessage).toList();
    }

    private List<String> errors() {
        return log.list.stream().filter(e -> e.getLevel() == Level.ERROR).map(ILoggingEvent::getFormattedMessage).toList();
    }
}
