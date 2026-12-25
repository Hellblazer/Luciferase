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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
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
import static org.mockito.Mockito.times;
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
                // The analysis catches what it does itself; this Error comes from the bookkeeping around it
                var scheduler = mock(ScheduledExecutorService.class);
                var forest = densityForest(scheduler);
                var waiter = mock(CompletableFuture.class);
                doThrow(new InjectedError()).when(waiter).complete(any());
                set(forest, "quiescence", waiter);
                assertLoggedAndThrown(AdaptiveForest.class, analysisScheduledOn(scheduler)::run);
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

    /** The analysis catches an Error of its own, so that the periodic analysis goes on, and counts a repeat. */
    @Test
    void anErrorInsideTheDensityAnalysisIsLoggedAndTheScheduleGoesOn() throws Exception {
        var scheduler = mock(ScheduledExecutorService.class);
        var forest = densityForest(scheduler);
        var regions = mock(ConcurrentHashMap.class);
        doThrow(new InjectedError()).when(regions).entrySet();
        set(forest, "densityRegions", regions);
        var task = analysisScheduledOn(scheduler);
        var logger = (Logger) LoggerFactory.getLogger(AdaptiveForest.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            task.run();
            task.run();
            verify(regions, times(2)).entrySet();
            var errors = appender.list.stream().filter(e -> e.getLevel() == Level.ERROR).toList();
            assertEquals(1, errors.size(), appender.list.toString());
            assertEquals(InjectedError.class.getName(), errors.get(0).getThrowableProxy().getClassName());
        } finally {
            logger.detachAppender(appender);
        }
    }

    @Test
    @SuppressWarnings({ "unchecked", "rawtypes" })
    void anAutoManagementPassThatKeepsFailingIsLoggedOnce() throws Exception {
        var forest = mock(Forest.class);
        doThrow(new IllegalStateException("injected")).when(forest).refreshAllStatistics();
        var manager = new DynamicForestManager(forest, mock(ForestEntityManager.class), mock(Supplier.class),
                                               Clock.fixed(0));
        manager.enableAutoManagement(TimeUnit.HOURS.toMillis(1));
        var scheduler = (ScheduledThreadPoolExecutor) field(manager, "scheduler");
        var logger = (Logger) LoggerFactory.getLogger(DynamicForestManager.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var scheduled = (RunnableScheduledFuture<?>) scheduler.getQueue().peek();
            scheduled.run();
            scheduled.run();

            verify(forest, times(2)).refreshAllStatistics();
            var errors = appender.list.stream().filter(e -> e.getLevel() == Level.ERROR).toList();
            assertEquals(1, errors.size(), appender.list.toString());
            assertEquals("Auto-management failed", errors.get(0).getFormattedMessage());
        } finally {
            logger.detachAppender(appender);
            scheduler.shutdownNow();
        }
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    private static AdaptiveForest<?, ?, ?> densityForest(ScheduledExecutorService scheduler) {
        return new AdaptiveForest(ForestConfig.defaultConfig(), AdaptiveForest.AdaptationConfig.builder().build(),
                                  new SequentialLongIDGenerator(), "density", scheduler);
    }

    private static Runnable analysisScheduledOn(ScheduledExecutorService scheduler) {
        var task = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).scheduleWithFixedDelay(task.capture(), anyLong(), anyLong(), any(TimeUnit.class));
        return task.getValue();
    }

    private static void set(AdaptiveForest<?, ?, ?> forest, String name, Object value) throws Exception {
        var field = AdaptiveForest.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(forest, value);
    }
}
