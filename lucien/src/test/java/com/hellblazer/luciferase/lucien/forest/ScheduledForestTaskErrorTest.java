// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.balancing.fault.FaultHandler;
import com.hellblazer.luciferase.lucien.balancing.fault.ForestMonitor;
import com.hellblazer.luciferase.lucien.balancing.fault.PartitionTopology;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.RunnableScheduledFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * An Error thrown by a periodic task of the forest is logged on its owner's logger and thrown on. An executor cancels a
 * periodic task that throws and logs nothing. Each case takes the task the owner hands to its scheduler and runs it.
 */
class ScheduledForestTaskErrorTest {

    private static final class InjectedError extends Error {
        private InjectedError() {
            super("injected");
        }
    }

    private enum Site {
        AUTO_MANAGEMENT, DENSITY_ANALYSIS, HEALTH_POLL
    }

    /** Runs the task, which must throw the injected error to its caller, and returns once that is checked. */
    private interface Run {
        void run() throws Throwable;
    }

    private static void assertLoggedAndThrown(Class<?> owner, Run task) {
        var logger = (Logger) LoggerFactory.getLogger(owner);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            assertThrows(InjectedError.class, task::run);
            var errors = appender.list.stream().filter(e -> e.getLevel() == Level.ERROR).toList();
            assertEquals(1, errors.size(), appender.list.toString());
            assertEquals(InjectedError.class.getName(), errors.get(0).getThrowableProxy().getClassName());
        } finally {
            logger.detachAppender(appender);
        }
    }

    private static Object field(Object owner, String name) throws Exception {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    @ParameterizedTest
    @EnumSource(Site.class)
    @SuppressWarnings({ "unchecked", "rawtypes" })
    void anErrorInAPeriodicTaskIsLoggedAndThrownOn(Site site) throws Exception {
        switch (site) {
            case AUTO_MANAGEMENT -> {
                var forest = mock(Forest.class);
                doThrow(new InjectedError()).when(forest).refreshAllStatistics();
                var manager = new DynamicForestManager(forest, mock(ForestEntityManager.class), mock(Supplier.class),
                                                       Clock.fixed(0));
                manager.enableAutoManagement(TimeUnit.HOURS.toMillis(1));
                var scheduler = (ScheduledThreadPoolExecutor) field(manager, "scheduler");
                try {
                    var scheduled = (RunnableScheduledFuture<?>) scheduler.getQueue().peek();
                    assertLoggedAndThrown(DynamicForestManager.class, () -> {
                        scheduled.run();                      // a throw ends the schedule: the future holds it
                        assertTrue(scheduled.isDone(), "the schedule has ended");
                        try {
                            scheduled.get();
                        } catch (ExecutionException e) {
                            throw e.getCause();
                        }
                    });
                } finally {
                    scheduler.shutdownNow();
                }
            }
            case DENSITY_ANALYSIS -> {
                var scheduler = mock(ScheduledExecutorService.class);
                AdaptiveForest forest;
                try (var executors = mockStatic(Executors.class, invocation -> invocation.getMethod()
                                                                                        .getName()
                                                                                        .contains("Scheduled")
                                                                               ? scheduler
                                                                               : invocation.callRealMethod())) {
                    forest = new AdaptiveForest(new SequentialLongIDGenerator());
                }
                var regions = mock(java.util.concurrent.ConcurrentHashMap.class);
                doThrow(new InjectedError()).when(regions).entrySet();
                var field = AdaptiveForest.class.getDeclaredField("densityRegions");
                field.setAccessible(true);
                field.set(forest, regions);
                var task = ArgumentCaptor.forClass(Runnable.class);
                verify(scheduler).scheduleWithFixedDelay(task.capture(), anyLong(), anyLong(), any(TimeUnit.class));
                assertLoggedAndThrown(AdaptiveForest.class, task.getValue()::run);
            }
            case HEALTH_POLL -> {
                var handler = mock(FaultHandler.class);
                var topology = mock(PartitionTopology.class);
                when(topology.activeRanks()).thenReturn(Set.of(0));
                when(topology.partitionFor(0)).thenReturn(Optional.of(UUID.randomUUID()));
                doThrow(new InjectedError()).when(handler).checkHealth(any());
                var monitor = new ForestMonitor.Builder().withFaultHandler(handler)
                                                         .withTopology(topology)
                                                         .withForest(mock(Forest.class))
                                                         .build();
                var scheduler = mock(ScheduledExecutorService.class);
                monitor.start(scheduler, 1, TimeUnit.SECONDS);
                var task = ArgumentCaptor.forClass(Runnable.class);
                verify(scheduler).scheduleAtFixedRate(task.capture(), anyLong(), anyLong(), any(TimeUnit.class));
                assertLoggedAndThrown(ForestMonitor.class, task.getValue()::run);
            }
        }
    }
}
