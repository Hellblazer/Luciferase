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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RunnableScheduledFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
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
import static org.mockito.Mockito.times;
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

    private static Field field(Object owner, String name) throws Exception {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field;
    }

    private static RunnableScheduledFuture<?> waitingTask(Object owner, String schedulerField) throws Exception {
        var scheduler = (ScheduledThreadPoolExecutor) field(owner, schedulerField).get(owner);
        return (RunnableScheduledFuture<?>) scheduler.getQueue().peek();
    }

    /**
     * The periodic task waiting on the owner's scheduler, run here as the scheduler would run it: a throw ends the
     * schedule, and is thrown to the caller.
     */
    private static Runnable waitingOn(Object owner, String schedulerField) throws Exception {
        var scheduled = waitingTask(owner, schedulerField);
        return () -> {
            scheduled.run();
            assertTrue(scheduled.isDone(), "the schedule has ended");
            try {
                scheduled.get();
            } catch (ExecutionException e) {
                if (e.getCause() instanceof Error error) {
                    throw error;
                }
                throw new AssertionError(e.getCause());
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        };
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
        switch (site) {
            case JOIN_SWEEP -> {
                var bubble = new Bubble(UUID.randomUUID(), (byte) 10, 16L, mock(Transport.class));
                try {
                    var clock = mock(Clock.class);
                    doThrow(new InjectedError()).when(clock).currentTimeMillis();
                    bubble.setClock(clock);
                    assertLoggedAndThrown(Bubble.class, waitingOn(bubble, "retryScheduler"));
                } finally {
                    bubble.setClock(Clock.system());      // close() reads it too
                    bubble.close();
                }
            }
            case MIGRATION_MAINTENANCE -> {
                var dedup = mock(IdempotencyStore.class);
                doThrow(new InjectedError()).when(dedup).cleanup();
                try (var migration = new CrossProcessMigration(dedup, new MigrationMetrics())) {
                    assertLoggedAndThrown(CrossProcessMigration.class, waitingOn(migration, "cleanupScheduler"));
                }
            }
            case VIEW_STABILITY_POLL -> {
                var monitor = mock(com.hellblazer.luciferase.simulation.causality.FirefliesViewMonitor.class);
                doThrow(new InjectedError()).when(monitor).isViewStable();
                var gate = new ViewStabilityGate(monitor, 60_000);
                var scheduler = mock(ScheduledExecutorService.class);
                doReturn(mock(ScheduledFuture.class)).when(scheduler)
                                                     .scheduleAtFixedRate(any(), anyLong(), anyLong(),
                                                                          any(TimeUnit.class));
                var executor = field(gate, "scheduler");
                ((ScheduledExecutorService) executor.get(gate)).shutdownNow();
                executor.set(gate, scheduler);
                CompletableFuture<Void> stable = gate.awaitStability();
                var task = ArgumentCaptor.forClass(Runnable.class);
                verify(scheduler).scheduleAtFixedRate(task.capture(), anyLong(), anyLong(), any(TimeUnit.class));
                assertLoggedAndThrown(ViewStabilityGate.class, task.getValue());
                assertTrue(stable.isCompletedExceptionally(), "no later poll will complete it");
                assertSame(InjectedError.class, stable.handle((v, t) -> t.getClass()).join());
            }
            case BACKFILL_RETRY -> {
                var server = new RenderingServer(RenderingServerConfig.testing());
                server.start();
                var manager = field(server, "regionManager");
                var real = manager.get(server);
                try {
                    var failing = mock(AdaptiveRegionManager.class);
                    doThrow(new InjectedError()).when(failing).backfillDirtyRegions();
                    var task = waitingOn(server, "backfillRetryExecutor");
                    manager.set(server, failing);
                    assertLoggedAndThrown(RenderingServer.class, task);
                } finally {
                    manager.set(server, real);
                    server.close();
                }
            }
        }
    }

    @Test
    void aBackfillRetryThatKeepsFailingIsLoggedOnce() throws Exception {
        var server = new RenderingServer(RenderingServerConfig.testing());
        server.start();
        var manager = field(server, "regionManager");
        var real = manager.get(server);
        var logger = (Logger) LoggerFactory.getLogger(RenderingServer.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        try {
            var failing = mock(AdaptiveRegionManager.class);
            doThrow(new IllegalStateException("injected")).when(failing).backfillDirtyRegions();
            var scheduled = waitingTask(server, "backfillRetryExecutor");
            manager.set(server, failing);
            logger.addAppender(appender);

            scheduled.run();
            scheduled.run();

            verify(failing, times(2)).backfillDirtyRegions();
            var errors = appender.list.stream().filter(e -> e.getLevel() == Level.ERROR).toList();
            assertEquals(1, errors.size(), appender.list.toString());
            assertEquals("Periodic backfill retry failed", errors.get(0).getFormattedMessage());
        } finally {
            logger.detachAppender(appender);
            manager.set(server, real);
            server.close();
        }
    }
}
