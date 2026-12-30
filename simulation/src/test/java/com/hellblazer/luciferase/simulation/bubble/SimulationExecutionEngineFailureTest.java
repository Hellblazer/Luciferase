// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.bubble;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SimulationExecutionEngineFailureTest {

    @Test
    void theTickScheduleSurvivesATickThatThrows() throws Exception {
        var logger = (Logger) LoggerFactory.getLogger(SimulationExecutionEngine.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        var ticks = new AtomicInteger();
        var later = new CountDownLatch(5);
        try (var engine = new SimulationExecutionEngine()) {
            engine.start(() -> {
                later.countDown();
                throw new IllegalStateException("injected at tick " + ticks.incrementAndGet());
            });

            assertTrue(later.await(10, TimeUnit.SECONDS), "ticks after the one that threw");
            engine.stop();
            // A tick that fails for good is now repeated, and reported once, whatever its message says each time
            assertEquals(1, appender.list.stream().filter(e -> e.getLevel() == Level.ERROR).count(),
                         appender.list.toString());
        } finally {
            logger.detachAppender(appender);
        }
    }
}
