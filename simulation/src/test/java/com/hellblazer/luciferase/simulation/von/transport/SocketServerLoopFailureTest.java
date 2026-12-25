// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.von.transport;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.common.time.Clock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.net.ServerSocket;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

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
        server = new SocketServer(ProcessAddress.localhost("server", 0), msg -> {}, 8, clock, 10_000);
        server.start();
        var bound = SocketServer.class.getDeclaredField("serverSocket");
        bound.setAccessible(true);
        port = ((ServerSocket) bound.get(server)).getLocalPort();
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
        var field = SocketServer.class.getDeclaredField("executor");
        field.setAccessible(true);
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

    private List<String> errors() {
        return log.list.stream().filter(e -> e.getLevel() == Level.ERROR).map(ILoggingEvent::getFormattedMessage).toList();
    }
}
