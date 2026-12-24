// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.simulation.lifecycle;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.distributed.migration.CrossProcessMigration;
import com.hellblazer.luciferase.simulation.distributed.migration.IdempotencyStore;
import com.hellblazer.luciferase.simulation.distributed.migration.MigrationMetrics;
import com.hellblazer.luciferase.simulation.von.Bubble;
import com.hellblazer.luciferase.simulation.von.Transport;
import com.hellblazer.luciferase.simulation.viz.render.AdaptiveRegionManager;
import com.hellblazer.luciferase.simulation.viz.render.RenderingServer;
import com.hellblazer.luciferase.simulation.viz.render.RenderingServerConfig;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.slf4j.LoggerFactory;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;

/**
 * An Error thrown by a periodic task is logged on its owner's logger and thrown on. An executor cancels a periodic task
 * that throws and logs nothing. Each case takes the task the owner hands to its scheduler and runs it.
 */
class ScheduledTaskErrorTest {

    private static final class InjectedError extends Error {
        private InjectedError() {
            super("injected");
        }
    }

    private enum Site {
        JOIN_SWEEP, MIGRATION_MAINTENANCE, VIEW_STABILITY_POLL, BACKFILL_RETRY
    }

    /** A scheduler that only records what it is given. */
    private static ScheduledExecutorService recordingScheduler() {
        var scheduler = mock(ScheduledExecutorService.class);
        doReturn(mock(ScheduledFuture.class)).when(scheduler)
                                             .scheduleAtFixedRate(any(), anyLong(), anyLong(), any(TimeUnit.class));
        return scheduler;
    }

    /** While open, every scheduled executor built on this thread is {@code scheduler}. */
    private static MockedStatic<Executors> handOut(ScheduledExecutorService scheduler) {
        return mockStatic(Executors.class, invocation -> invocation.getMethod().getName().contains("Scheduled")
                                                         ? scheduler : invocation.callRealMethod());
    }

    private static Runnable taskGivenTo(ScheduledExecutorService scheduler) {
        var task = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).scheduleAtFixedRate(task.capture(), anyLong(), anyLong(), any(TimeUnit.class));
        return task.getValue();
    }

    private static void assertLoggedAndThrown(Class<?> owner, Runnable task) {
        var logger = (Logger) LoggerFactory.getLogger(owner);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var thrown = assertThrows(InjectedError.class, task::run);
            var errors = appender.list.stream().filter(e -> e.getLevel() == Level.ERROR).toList();
            assertEquals(1, errors.size(), appender.list.toString());
            assertEquals(thrown.getClass().getName(), errors.get(0).getThrowableProxy().getClassName());
        } finally {
            logger.detachAppender(appender);
        }
    }

    @ParameterizedTest
    @EnumSource(Site.class)
    void anErrorInAPeriodicTaskIsLoggedAndThrownOn(Site site) throws Exception {
        var scheduler = recordingScheduler();
        switch (site) {
            case JOIN_SWEEP -> {
                Bubble bubble;
                try (var executors = handOut(scheduler)) {
                    bubble = new Bubble(UUID.randomUUID(), (byte) 10, 16L, mock(Transport.class));
                }
                var clock = mock(Clock.class);
                doThrow(new InjectedError()).when(clock).currentTimeMillis();
                bubble.setClock(clock);
                assertLoggedAndThrown(Bubble.class, taskGivenTo(scheduler));
            }
            case MIGRATION_MAINTENANCE -> {
                var dedup = mock(IdempotencyStore.class);
                doThrow(new InjectedError()).when(dedup).cleanup();
                try (var executors = handOut(scheduler)) {
                    new CrossProcessMigration(dedup, new MigrationMetrics());
                }
                assertLoggedAndThrown(CrossProcessMigration.class, taskGivenTo(scheduler));
            }
            case VIEW_STABILITY_POLL -> {
                var monitor = mock(com.hellblazer.luciferase.simulation.causality.FirefliesViewMonitor.class);
                doThrow(new InjectedError()).when(monitor).isViewStable();
                ViewStabilityGate gate;
                try (var executors = handOut(scheduler)) {
                    gate = new ViewStabilityGate(monitor, 60_000);
                }
                CompletableFuture<Void> stable = gate.awaitStability();
                assertLoggedAndThrown(ViewStabilityGate.class, taskGivenTo(scheduler));
                assertTrue(stable.isCompletedExceptionally(), "no later poll will complete it");
                assertSame(InjectedError.class, stable.handle((v, t) -> t.getClass()).join());
            }
            case BACKFILL_RETRY -> {
                try (var regions = mockConstruction(AdaptiveRegionManager.class);
                     var executors = handOut(scheduler)) {
                    var server = new RenderingServer(RenderingServerConfig.testing());
                    server.start();
                    try {
                        var task = taskGivenTo(scheduler);
                        doThrow(new InjectedError()).when(regions.constructed().get(0)).backfillDirtyRegions();
                        assertLoggedAndThrown(RenderingServer.class, task);
                    } finally {
                        server.close();
                    }
                }
            }
        }
    }
}
