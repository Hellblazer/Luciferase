/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.lifecycle;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.hellblazer.luciferase.common.time.TestClock;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The correctness half of the shutdown-budget tests in {@link LifecycleCoordinatorTest}, which assert the same
 * behavior against real stop delays and an elapsed-time bound, and so carry {@code @Tag("performance")}.
 * <p>
 * Here the budget the coordinator computes is read from its error log ("budget of Nms exhausted") instead of being
 * inferred from how long a stop took. The coordinator's clock is a {@link TestClock}, so the budget arithmetic is
 * exact. A component's stop never completes by itself: the test decides whether and when it does, so no result
 * depends on a stop delay. The barrier's own {@code orTimeout} still runs on the JVM scheduler, so a test that
 * reaches it waits that long in real time (at most 1 second); that wait changes no assertion.
 */
@Timeout(60)
class LifecycleCoordinatorShutdownBudgetTest {

    private ListAppender<ILoggingEvent> appender;
    private ch.qos.logback.classic.Logger logger;
    private final List<StopHookComponent> opened = new ArrayList<>();

    @BeforeEach
    void attachAppender() {
        logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(LifecycleCoordinator.class);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void releaseStops() {
        logger.detachAppender(appender);
        opened.forEach(StopHookComponent::completeStop);
    }

    private StopHookComponent component(String name, List<String> dependencies, Runnable onStop) {
        var c = new StopHookComponent(name, dependencies, onStop);
        opened.add(c);
        return c;
    }

    private List<String> errors() {
        return appender.list.stream()
                            .filter(e -> e.getLevel() == Level.ERROR)
                            .map(ILoggingEvent::getFormattedMessage)
                            .toList();
    }

    /**
     * The budget is per layer, not per component: k components in one layer share the whole budget, where the old
     * per-component split would have given {@code 400 / k} each.
     */
    @ParameterizedTest(name = "{0} components in one layer")
    @ValueSource(ints = {1, 20})
    void budgetIsLayerBoundNotComponentBound(int k) {
        var coordinator = new LifecycleCoordinator(1000L, null, new TestClock(1_000_000L));
        for (int i = 0; i < k; i++) {
            coordinator.register(component("S" + i, List.of(), () -> { }));
        }
        coordinator.start();

        coordinator.stop(400);

        var exhausted = errors().stream().filter(m -> m.contains("shutdown budget")).toList();
        assertEquals(1, exhausted.size(), "one layer, one exhausted-budget error: " + errors());
        assertTrue(exhausted.get(0).contains("budget of 400ms exhausted"),
                   "the layer gets the whole 400ms, not 400/" + k + ": " + exhausted.get(0));
        assertTrue(exhausted.get(0).contains(k + " component(s) still stopping"), exhausted.get(0));
    }

    /**
     * A layer that overruns its budget does not stop the layers below it: the coordinator gives up on the straggler,
     * names it, and the lower layer still stops.
     */
    @Test
    void lowerLayersRunAfterUpperLayerTimeout() {
        var coordinator = new LifecycleCoordinator(1000L, null, new TestClock(1_000_000L));
        var lower = new MockComponent("Lower", new ArrayList<>(), new ArrayList<>());   // layer 0, stops by itself
        var upper = component("Upper", List.of("Lower"), () -> { });                    // layer 1, never completes
        coordinator.register(lower);
        coordinator.register(upper);
        coordinator.start();

        coordinator.stop(2000);   // two layers: 1000 ms for Upper, and the frozen clock leaves 2000 ms for Lower

        assertEquals(LifecycleState.STOPPED, coordinator.getState("Lower"),
                     "the lower layer must still stop after the upper layer's budget is exhausted");
        assertEquals(LifecycleState.STOPPING, upper.getState(), "the straggler is abandoned, not stopped");
        assertTrue(errors().stream().anyMatch(m -> m.contains("budget of 1000ms exhausted") && m.contains("Upper")),
                   "the straggler is named with its layer's 1000ms budget: " + errors());
    }

    /**
     * Slack from a fast upper layer rolls down. With 300 ms over two layers an even split gives each 150 ms. The
     * upper component's stop takes 100 ms of clock time, so the lower layer's budget is the 200 ms that remain.
     */
    @Test
    void rollingSlackPassedToLowerLayer() {
        var clock = new TestClock(1_000_000L);
        var coordinator = new LifecycleCoordinator(1000L, null, clock);
        var lower = component("Lower", List.of(), () -> { });                            // layer 0, never completes
        var upper = component("Upper", List.of("Lower"), () -> clock.advance(100));      // layer 1, takes 100 ms
        upper.completeOnStop();
        coordinator.register(lower);
        coordinator.register(upper);
        coordinator.start();

        coordinator.stop(300);

        assertEquals(LifecycleState.STOPPED, upper.getState());
        var exhausted = errors().stream().filter(m -> m.contains("shutdown budget")).toList();
        assertEquals(1, exhausted.size(), "only the lower layer overruns: " + errors());
        assertTrue(exhausted.get(0).contains("budget of 200ms exhausted") && exhausted.get(0).contains("Lower"),
                   "the lower layer gets the 200 ms left, not an even 150 ms: " + exhausted.get(0));
    }

    /**
     * A component whose start never completes fails start() at the configured layer timeout (one component, so the
     * layer timeout is the 200 ms configured). Whether the configured value, and not the 5000 ms default, was used
     * is the wall-clock half and stays in {@code LifecycleCoordinatorTest.testConfigurableComponentTimeout}.
     */
    @Test
    void aStartThatNeverCompletesFailsAtTheConfiguredTimeout() {
        var gate = new CountDownLatch(1);
        var stuck = new GatedComponent("Stuck", gate);
        var coordinator = new LifecycleCoordinator(200L);
        coordinator.register(stuck);
        try {
            assertThrows(LifecycleException.class, coordinator::start);
        } finally {
            gate.countDown();
        }
    }

    /**
     * A component whose stop completes only when the test says so. {@code onStop} runs when the coordinator calls
     * {@link #stop()}.
     */
    private static final class StopHookComponent implements LifecycleComponent {
        private final String name;
        private final List<String> dependencies;
        private final Runnable onStop;
        private final AtomicReference<LifecycleState> state = new AtomicReference<>(LifecycleState.CREATED);
        private final CompletableFuture<Void> stopFuture = new CompletableFuture<>();
        private volatile boolean completeOnStop;

        StopHookComponent(String name, List<String> dependencies, Runnable onStop) {
            this.name = name;
            this.dependencies = List.copyOf(dependencies);
            this.onStop = onStop;
        }

        /** Complete the stop as soon as it is requested, after {@code onStop} has run. */
        void completeOnStop() {
            completeOnStop = true;
        }

        /** Let a pending stop finish. */
        void completeStop() {
            state.compareAndSet(LifecycleState.STOPPING, LifecycleState.STOPPED);
            stopFuture.complete(null);
        }

        @Override
        public CompletableFuture<Void> start() {
            state.set(LifecycleState.RUNNING);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> stop() {
            state.set(LifecycleState.STOPPING);
            onStop.run();
            if (completeOnStop) {
                state.set(LifecycleState.STOPPED);
                stopFuture.complete(null);
            }
            return stopFuture;
        }

        @Override
        public LifecycleState getState() {
            return state.get();
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public List<String> dependencies() {
            return dependencies;
        }
    }
}
