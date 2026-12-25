// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.portal.web;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.common.time.Clock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.concurrent.RunnableScheduledFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A session reap that throws is logged, and the reaper goes on. */
@Timeout(60)
class SpatialInspectorServerReaperTest {

    @Test
    void aReapThatThrowsIsLoggedAndTheReaperGoesOn() throws Exception {
        var throwing = new AtomicBoolean();
        var now = new AtomicLong(1_700_000_000_000L);
        Clock clock = () -> {
            if (throwing.getAndSet(false)) {
                throw new IllegalStateException("injected");
            }
            return now.get();
        };
        var server = new SpatialInspectorServer(0, clock);
        // One whose queue can be read, in place of the server's own
        var executorField = field("reaperExecutor");
        ((ScheduledExecutorService) executorField.get(server)).shutdownNow();
        var executor = new ScheduledThreadPoolExecutor(1);
        executorField.set(server, executor);
        @SuppressWarnings("unchecked")
        var sessions = (Map<String, SpatialSession>) field("sessions").get(server);
        sessions.put("idle", SpatialSession.create(clock));
        var logger = (Logger) LoggerFactory.getLogger(SpatialInspectorServer.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        server.start();
        try {
            logger.addAppender(appender);
            var reap = (RunnableScheduledFuture<?>) executor.getQueue().peek();
            throwing.set(true);

            reap.run();

            assertFalse(reap.isDone(), "the schedule goes on");
            assertEquals(List.of("Session reaper failed"),
                         appender.list.stream()
                                      .filter(e -> e.getLevel() == Level.ERROR)
                                      .map(ILoggingEvent::getFormattedMessage)
                                      .toList());
            now.addAndGet(TimeUnit.DAYS.toMillis(1));
            reap.run();
            assertTrue(sessions.isEmpty(), "the next reap does its work");
        } finally {
            logger.detachAppender(appender);
            server.stop();
        }
    }

    private static Field field(String name) throws NoSuchFieldException {
        var field = SpatialInspectorServer.class.getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }
}
