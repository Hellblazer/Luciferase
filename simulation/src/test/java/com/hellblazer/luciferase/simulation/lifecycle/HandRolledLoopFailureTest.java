// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.lifecycle;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.bubble.RealTimeController;
import com.hellblazer.luciferase.simulation.viz.render.AdaptiveRegionManager;
import com.hellblazer.luciferase.simulation.viz.render.RegionStreamer;
import com.hellblazer.luciferase.simulation.viz.render.RenderingServerConfig;
import com.hellblazer.luciferase.simulation.viz.render.StreamingConfig;
import com.hellblazer.luciferase.simulation.viz.render.ViewportTracker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.awaitility.Awaitility.await;

/**
 * The loops that run on a thread of their own, outside any executor: an unchecked throw that ends one is logged, and
 * the owner no longer reports itself as running.
 */
@Timeout(60)
class HandRolledLoopFailureTest {

    @Test
    void anExceptionThatEndsTheTickLoopIsLoggedAndStopsTheController() {
        var controller = new RealTimeController(UUID.randomUUID(), "failing");
        controller.setClock(new Clock() {
            @Override
            public long currentTimeMillis() {
                return 0;
            }

            @Override
            public long nanoTime() {
                throw new IllegalStateException("injected");
            }
        });
        var log = linesOf(RealTimeController.class);
        try {
            controller.start();

            await().dontCatchUncaughtExceptions().atMost(Duration.ofSeconds(10)).until(() -> !controller.isRunning() && errors(log).size() == 1);
        } finally {
            controller.stop();
            detach(RealTimeController.class, log);
        }
    }

    @Test
    void anErrorThatEndsTheStreamingLoopIsLoggedAndStopsTheStreamer() {
        var regions = new AdaptiveRegionManager(RenderingServerConfig.testing());
        var config = StreamingConfig.testing();
        var streamer = new RegionStreamer(new ViewportTracker(regions, config), null, regions, config);
        streamer.setClock(() -> {
            throw new InternalError("injected");
        });
        var log = linesOf(RegionStreamer.class);
        try {
            streamer.start();

            await().dontCatchUncaughtExceptions().atMost(Duration.ofSeconds(10)).until(() -> !streamer.isStreaming() && errors(log).size() == 1);
        } finally {
            streamer.stop();
            detach(RegionStreamer.class, log);
        }
    }

    private static ListAppender<ILoggingEvent> linesOf(Class<?> source) {
        var appender = new ListAppender<ILoggingEvent>();
        appender.list = new CopyOnWriteArrayList<>();
        appender.start();
        ((Logger) LoggerFactory.getLogger(source)).addAppender(appender);
        return appender;
    }

    private static void detach(Class<?> source, ListAppender<ILoggingEvent> appender) {
        ((Logger) LoggerFactory.getLogger(source)).detachAppender(appender);
    }

    private static List<ILoggingEvent> errors(ListAppender<ILoggingEvent> log) {
        return log.list.stream().filter(e -> e.getLevel() == Level.ERROR).toList();
    }
}
