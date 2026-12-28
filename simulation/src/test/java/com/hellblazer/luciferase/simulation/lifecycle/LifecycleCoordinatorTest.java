/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Test suite for LifecycleCoordinator with Kahn's topological sort.
 * <p>
 * Tests verify:
 * - Dependency-ordered startup (0→N layers)
 * - Reverse-order shutdown (N→0 layers)
 * - Timeout handling
 * - Failure propagation
 * - Idempotent operations
 * - Thread-safe concurrent access
 *
 * @author hal.hildebrand
 */
class LifecycleCoordinatorTest {

    private LifecycleCoordinator coordinator;

    @BeforeEach
    void setUp() {
        coordinator = new LifecycleCoordinator();
    }

    /**
     * Luciferase-yy3r4: a component stopped (rolled back) while still STARTING must not later resurrect itself
     * to RUNNING when its deferred doStart completes. Previously only a fixed Thread.sleep race window
     * exercised this; here the component's start body is gated on a CountDownLatch so the interleaving —
     * stop() lands mid-STARTING, THEN doStart completes — is fully deterministic. The guarded
     * STARTING→RUNNING transition (committed only if still STARTING, under the component's stateLock) is what
     * LifecycleCoordinator.rollback/stopLayer relies on.
     */
    @Test
    void lateDoStartTransitionSuppressedWhenStoppedDuringStarting() throws Exception {
        var gate = new CountDownLatch(1);
        var component = new GatedComponent("Gated", gate);

        // Begin start: the async body runs and blocks on the gate, before the STARTING→RUNNING transition.
        var startFuture = component.start();
        assertTrue(component.enteredStart().await(60, TimeUnit.SECONDS), "start body must begin");
        assertEquals(LifecycleState.STARTING, component.getState(), "component must be STARTING while gated");

        // Rollback: stop() the component while it is still STARTING — exactly what stopLayer does for a
        // previously-started layer when a later layer fails.
        component.stop().get(60, TimeUnit.SECONDS);

        // Release the gate: the late doStart completion must NOT move the component back to RUNNING.
        gate.countDown();
        startFuture.get(60, TimeUnit.SECONDS);

        assertEquals(LifecycleState.STOPPED, component.getState(),
                     "a component stopped during STARTING must end STOPPED — the late STARTING→RUNNING "
                     + "transition must be suppressed (no spurious RUNNING-after-STOPPED)");
    }

    /**
     * Test 1: Verify components start in dependency order.
     * <p>
     * Setup: C depends on B, B depends on A
     * Expected: A starts before B, B starts before C
     */
    @Test
    void testStartOrder() {
        // Arrange
        var startOrder = Collections.synchronizedList(new ArrayList<String>());
        var stopOrder = Collections.synchronizedList(new ArrayList<String>());

        var componentA = new MockComponent("A", startOrder, stopOrder);
        var componentB = new MockComponent("B", List.of("A"), startOrder, stopOrder);
        var componentC = new MockComponent("C", List.of("B"), startOrder, stopOrder);

        coordinator.register(componentA);
        coordinator.register(componentB);
        coordinator.register(componentC);

        // Act
        coordinator.start();

        // Assert
        assertEquals(3, startOrder.size(), "All components should start");
        assertEquals("A", startOrder.get(0), "A should start first");
        assertEquals("B", startOrder.get(1), "B should start second");
        assertEquals("C", startOrder.get(2), "C should start third");

        assertEquals(LifecycleState.RUNNING, coordinator.getState("A"));
        assertEquals(LifecycleState.RUNNING, coordinator.getState("B"));
        assertEquals(LifecycleState.RUNNING, coordinator.getState("C"));
    }

    /**
     * Test 2: Verify components stop in reverse dependency order.
     * <p>
     * Setup: C depends on B, B depends on A
     * Expected: C stops before B, B stops before A (reverse startup order)
     */
    @Test
    void testStopOrder() {
        // Arrange
        var startOrder = Collections.synchronizedList(new ArrayList<String>());
        var stopOrder = Collections.synchronizedList(new ArrayList<String>());

        var componentA = new MockComponent("A", startOrder, stopOrder);
        var componentB = new MockComponent("B", List.of("A"), startOrder, stopOrder);
        var componentC = new MockComponent("C", List.of("B"), startOrder, stopOrder);

        coordinator.register(componentA);
        coordinator.register(componentB);
        coordinator.register(componentC);

        coordinator.start();

        // Act
        coordinator.stop(5000);

        // Assert
        assertEquals(3, stopOrder.size(), "All components should stop");
        assertEquals("C", stopOrder.get(0), "C should stop first");
        assertEquals("B", stopOrder.get(1), "B should stop second");
        assertEquals("A", stopOrder.get(2), "A should stop third");

        assertEquals(LifecycleState.STOPPED, coordinator.getState("A"));
        assertEquals(LifecycleState.STOPPED, coordinator.getState("B"));
        assertEquals(LifecycleState.STOPPED, coordinator.getState("C"));
    }

    /**
     * Test 3: Verify timeout handling doesn't block entire shutdown.
     * <p>
     * Setup: Component with 10-second stop delay
     * Expected: Coordinator returns within timeout + overhead
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD) // hang guard: a coordinator that waited for the slow component would never return
    void testTimeoutOnStop() {
        // Arrange
        var slowComponent = new SlowComponent("Slow", 0, 600_000); // a stop that does not finish
        var normalComponent = new MockComponent("Normal", new ArrayList<>(), new ArrayList<>());

        coordinator.register(slowComponent);
        coordinator.register(normalComponent);

        coordinator.start();

        try {
            // Act
            coordinator.stop(100); // 100ms timeout total

            // Assert: the coordinator returned while the slow component was still stopping
            assertEquals(LifecycleState.STOPPING, slowComponent.getState(),
                         "Coordinator should not block on the slow component");
            // The fast component's stop completes shortly after; its state is reconciled when its stop future finishes
            // (the barrier timeout does not cancel it). Await rather than reading immediately — under CI load the async
            // completion can land just after stop() returns, so a direct read races the state-map write (Luciferase-h8gm8).
            await().atMost(java.time.Duration.ofSeconds(60))
                   .until(() -> coordinator.getState("Normal") == LifecycleState.STOPPED);
        } finally {
            slowComponent.close(); // free the abandoned stop thread
        }
    }

    /**
     * Wall-clock half of {@link #testTimeoutOnStop()}: a 100ms stop budget returns within two seconds.
     */
    @Test
    @Tag("performance")
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void testTimeoutOnStopReturnsPromptly() {
        var slowComponent = new SlowComponent("Slow", 0, 600_000);
        coordinator.register(slowComponent);
        coordinator.register(new MockComponent("Normal", new ArrayList<>(), new ArrayList<>()));
        coordinator.start();

        try {
            var startTime = System.nanoTime();
            coordinator.stop(100);
            var duration = (System.nanoTime() - startTime) / 1_000_000;

            assertTrue(duration < 2000, "Coordinator should not block on the slow component, took: " + duration + "ms");
        } finally {
            slowComponent.close();
        }
    }

    /**
     * Test 4: Verify timeout handling on start prevents indefinite blocking.
     * <p>
     * Setup: Component whose start does not finish (timeout is 2 components × 5s = 10s)
     * Expected: Coordinator gives up and throws; the time it takes is {@link #testTimeoutOnStartIsBounded()}
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD) // hang guard: a coordinator that waited for the slow component would never return
    void testTimeoutOnStart() {
        // Arrange
        var slowComponent = new SlowComponent("Slow", 600_000, 0); // a start that does not finish
        var normalComponent = new MockComponent("Normal", new ArrayList<>(), new ArrayList<>());

        coordinator.register(slowComponent);
        coordinator.register(normalComponent);

        try {
            // Act
            var exception = assertThrows(LifecycleException.class, () -> coordinator.start());

            // Assert
            assertTrue(exception.getMessage().contains("Failed to start layer"),
                       "Exception should indicate layer failure");
            assertEquals(LifecycleState.STARTING, slowComponent.getState(), "the slow start was still running");
            // The normal component may or may not complete depending on timing
        } finally {
            slowComponent.close();
        }
    }

    /**
     * Wall-clock half of {@link #testTimeoutOnStart()}: the 10s layer timeout is over within 15s.
     */
    @Test
    @Tag("performance")
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void testTimeoutOnStartIsBounded() {
        var slowComponent = new SlowComponent("Slow", 600_000, 0);
        coordinator.register(slowComponent);
        coordinator.register(new MockComponent("Normal", new ArrayList<>(), new ArrayList<>()));

        try {
            var startTime = System.nanoTime();
            assertThrows(LifecycleException.class, () -> coordinator.start());
            var duration = (System.nanoTime() - startTime) / 1_000_000;

            assertTrue(duration < 15_000,
                       "Coordinator should timeout within 15s (2 components × 5s + overhead), took: " + duration + "ms");
        } finally {
            slowComponent.close();
        }
    }

    /**
     * Test 5: Verify failed component blocks dependents from starting.
     * <p>
     * Setup: A starts successfully, B depends on A and fails, C depends on B
     * Expected: A starts, B fails, C never starts
     */
    @Test
    void testStartFailure() {
        // Arrange
        var startOrder = Collections.synchronizedList(new ArrayList<String>());
        var stopOrder = Collections.synchronizedList(new ArrayList<String>());

        var componentA = new MockComponent("A", startOrder, stopOrder);
        var componentB = new FailingComponent("B", List.of("A"), true, false);
        var componentC = new MockComponent("C", List.of("B"), startOrder, stopOrder);

        coordinator.register(componentA);
        coordinator.register(componentB);
        coordinator.register(componentC);

        // Act & Assert
        var exception = assertThrows(LifecycleException.class, () -> coordinator.start());
        assertTrue(exception.getMessage().contains("B") || exception.getMessage().contains("Failed"),
                   "Exception should reference failed component");

        // Verify states (A rolled back after B failure)
        assertEquals(LifecycleState.STOPPED, coordinator.getState("A"), "A should be rolled back after B failure");
        assertEquals(LifecycleState.FAILED, coordinator.getState("B"), "B should be in FAILED state");
        assertEquals(LifecycleState.CREATED, coordinator.getState("C"), "C should never start (blocked by B failure)");

        // Verify start order (A started, then rolled back)
        assertEquals(1, startOrder.size(), "Only A should have started");
        assertEquals("A", startOrder.get(0));
        assertEquals(1, stopOrder.size(), "A should be stopped during rollback");
        assertEquals("A", stopOrder.get(0));
    }

    /**
     * Test 6: Verify components can restart from FAILED state.
     * <p>
     * Setup: Component fails during first start, then successfully starts on retry
     * Expected: First start fails, second start succeeds from FAILED state
     */
    @Test
    void testRestartFromFailed() {
        // Arrange
        // Component that fails on first start, succeeds on second
        var failingComponent = new FailingComponent("FailOnce", List.of(), true, false);

        coordinator.register(failingComponent);

        // Act - First start attempt fails
        var firstException = assertThrows(LifecycleException.class, () -> coordinator.start());
        assertTrue(firstException.getMessage().contains("Failed to start"),
                   "First start should fail");
        assertEquals(LifecycleState.FAILED, coordinator.getState("FailOnce"),
                     "Component should be in FAILED state");

        // Act - Second start attempt succeeds (FailingComponent succeeds on second start)
        coordinator.start(); // Should succeed after first failure

        // Assert
        assertEquals(LifecycleState.RUNNING, coordinator.getState("FailOnce"),
                     "Component should recover and reach RUNNING state");
    }

    /**
     * Test 7: Verify startup failure triggers rollback of already-started layers.
     * <p>
     * Setup: Layer 0 (A) starts successfully, Layer 1 (B) fails
     * Expected: A is stopped during rollback, exception thrown
     */
    @Test
    void testStartFailureRollback() {
        // Arrange
        var startOrder = Collections.synchronizedList(new ArrayList<String>());
        var stopOrder = Collections.synchronizedList(new ArrayList<String>());

        var componentA = new MockComponent("A", startOrder, stopOrder);
        var componentB = new FailingComponent("B", List.of("A"), true, false);

        coordinator.register(componentA);
        coordinator.register(componentB);

        // Act & Assert
        var exception = assertThrows(LifecycleException.class, () -> coordinator.start());
        assertTrue(exception.getMessage().contains("Failed to start layer"),
                   "Exception should indicate layer failure");

        // Verify rollback occurred
        assertEquals(1, startOrder.size(), "A should have started");
        assertEquals("A", startOrder.get(0));
        assertEquals(1, stopOrder.size(), "A should be stopped during rollback");
        assertEquals("A", stopOrder.get(0));

        // Verify final states
        assertEquals(LifecycleState.STOPPED, coordinator.getState("A"), "A should be STOPPED after rollback");
        assertEquals(LifecycleState.FAILED, coordinator.getState("B"), "B should be FAILED");
    }

    /**
     * Test 8: Verify multiple start() calls are idempotent.
     * <p>
     * Setup: Start coordinator twice
     * Expected: Components start only once, no errors
     */
    @Test
    void testIdempotentStart() {
        // Arrange
        var startOrder = Collections.synchronizedList(new ArrayList<String>());
        var stopOrder = Collections.synchronizedList(new ArrayList<String>());

        var componentA = new MockComponent("A", startOrder, stopOrder);

        coordinator.register(componentA);

        // Act
        coordinator.start();
        coordinator.start(); // Second call should be no-op

        // Assert
        assertEquals(1, startOrder.size(), "Component should start only once");
        assertEquals(LifecycleState.RUNNING, coordinator.getState("A"));
    }

    /**
     * Test 9: Verify thread-safe concurrent access.
     * <p>
     * Setup: 10 threads calling start()/stop() concurrently
     * Expected: No ConcurrentModificationException, consistent final state
     */
    @Test
    void testConcurrentAccess() throws InterruptedException {
        // Arrange
        var startOrder = Collections.synchronizedList(new ArrayList<String>());
        var stopOrder = Collections.synchronizedList(new ArrayList<String>());

        var componentA = new MockComponent("A", startOrder, stopOrder);
        coordinator.register(componentA);

        var threadCount = 10;
        var latch = new CountDownLatch(threadCount);
        var startsCalled = new CountDownLatch(threadCount / 2);
        var failures = new java.util.concurrent.ConcurrentLinkedQueue<Throwable>();
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);

        // Act
        for (int i = 0; i < threadCount; i++) {
            var isStartThread = i % 2 == 0;
            executor.submit(() -> {
                try {
                    if (isStartThread) {
                        startsCalled.countDown();
                        coordinator.start();
                    } else {
                        // Give start threads a head start: every one of them is at its start() call
                        assertTrue(startsCalled.await(60, TimeUnit.SECONDS));
                        coordinator.stop(1000);
                    }
                } catch (Throwable t) {
                    // start() and stop() are CAS-idempotent: a lost race is a no-op, not an exception, so any
                    // throwable here (ConcurrentModificationException included) is a defect.
                    failures.add(t);
                } finally {
                    latch.countDown();
                }
            });
        }

        assertTrue(latch.await(60, TimeUnit.SECONDS), "All threads should complete");
        executor.shutdown();
        assertTrue(executor.awaitTermination(60, TimeUnit.SECONDS), "Executor should terminate");

        // Assert
        assertTrue(failures.isEmpty(), "concurrent start()/stop() must not throw, got: " + failures);
        var finalState = coordinator.getState("A");
        assertTrue(finalState == LifecycleState.RUNNING || finalState == LifecycleState.STOPPED,
                   "Component should be in consistent state: " + finalState);
    }

    /**
     * Test 10: Verify circular dependency detection.
     * <p>
     * Setup: A depends on B, B depends on A (cycle)
     * Expected: LifecycleException thrown during start()
     */
    @Test
    void testCircularDependencyDetection() {
        // Arrange
        var startOrder = Collections.synchronizedList(new ArrayList<String>());
        var stopOrder = Collections.synchronizedList(new ArrayList<String>());

        // Create circular dependency: A→B→A
        var componentA = new MockComponent("A", List.of("B"), startOrder, stopOrder);
        var componentB = new MockComponent("B", List.of("A"), startOrder, stopOrder);

        coordinator.register(componentA);
        coordinator.register(componentB);

        // Act & Assert
        var exception = assertThrows(LifecycleException.class, () -> coordinator.start());
        assertTrue(exception.getMessage().toLowerCase().contains("circular") ||
                   exception.getMessage().toLowerCase().contains("cycle"),
                   "Exception should mention circular dependency");
    }

    /**
     * Test 11: Verify multiple independent components start in parallel within same layer.
     * <p>
     * Setup: 3 components with no dependencies (all Layer 0)
     * Expected: All start in parallel, all reach RUNNING
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void testParallelStartWithinLayer() throws Exception {
        // Arrange: no start can finish until the gate opens
        var gate = new CountDownLatch(1);
        var components = List.of(new GatedComponent("A", gate), new GatedComponent("B", gate),
                                 new GatedComponent("C", gate));
        var coordinator = new LifecycleCoordinator(60_000L); // a layer timeout the gate cannot run into
        components.forEach(coordinator::register);
        var executor = Executors.newSingleThreadExecutor();

        try {
            // Act
            var started = executor.submit(coordinator::start);

            // Assert: all three are starting at once. A coordinator that waited for one before the next would
            // leave the other two in CREATED
            await().atMost(java.time.Duration.ofSeconds(20))
                   .until(() -> components.stream().allMatch(c -> c.getState() == LifecycleState.STARTING));
            gate.countDown();
            started.get(60, TimeUnit.SECONDS);

            assertEquals(LifecycleState.RUNNING, coordinator.getState("A"));
            assertEquals(LifecycleState.RUNNING, coordinator.getState("B"));
            assertEquals(LifecycleState.RUNNING, coordinator.getState("C"));
        } finally {
            gate.countDown();
            executor.shutdownNow();
        }
    }

    /**
     * Wall-clock half of {@link #testParallelStartWithinLayer()}: three 10ms starts run side by side finish well
     * within 100ms.
     */
    @Test
    @Tag("performance")
    void testParallelStartWithinLayerIsQuick() {
        var startOrder = Collections.synchronizedList(new ArrayList<String>());
        var stopOrder = Collections.synchronizedList(new ArrayList<String>());
        coordinator.register(new MockComponent("A", startOrder, stopOrder));
        coordinator.register(new MockComponent("B", startOrder, stopOrder));
        coordinator.register(new MockComponent("C", startOrder, stopOrder));

        var startTime = System.nanoTime();
        coordinator.start();
        var duration = (System.nanoTime() - startTime) / 1_000_000;

        assertTrue(duration < 100, "Parallel start should complete quickly, took: " + duration + "ms");
    }

    // ========== Phase 1: registerAndStart() Tests ==========

    /**
     * Test 12: Verify registerAndStart() starts component when coordinator already running.
     */
    @Test
    void testRegisterAndStart_whenCoordinatorRunning_startsComponent() {
        // Arrange
        var startOrder = Collections.synchronizedList(new ArrayList<String>());
        var stopOrder = Collections.synchronizedList(new ArrayList<String>());
        var componentA = new MockComponent("A", startOrder, stopOrder);

        coordinator.register(componentA);
        coordinator.start();

        // Act - Add new component after coordinator started
        var componentB = new MockComponent("B", startOrder, stopOrder);
        coordinator.registerAndStart(componentB);

        // Assert
        assertEquals(LifecycleState.RUNNING, coordinator.getState("B"),
                     "Component B should be RUNNING after registerAndStart");
        assertEquals(2, startOrder.size(), "Both components should have started");
        assertTrue(startOrder.contains("B"), "Component B should be in start order");
    }

    /**
     * Test 13: Verify registerAndStart() only registers when coordinator not started.
     */
    @Test
    void testRegisterAndStart_whenCoordinatorNotStarted_registersOnly() {
        // Arrange
        var startOrder = Collections.synchronizedList(new ArrayList<String>());
        var stopOrder = Collections.synchronizedList(new ArrayList<String>());
        var componentA = new MockComponent("A", startOrder, stopOrder);

        // Act - Register component before coordinator starts
        coordinator.registerAndStart(componentA);

        // Assert
        assertEquals(LifecycleState.CREATED, coordinator.getState("A"),
                     "Component should be CREATED, not started yet");
        assertEquals(0, startOrder.size(), "Component should not have started");

        // Now start coordinator and verify component starts
        coordinator.start();
        assertEquals(LifecycleState.RUNNING, coordinator.getState("A"),
                     "Component should be RUNNING after coordinator.start()");
        assertEquals(1, startOrder.size(), "Component should have started");
    }

    /**
     * Test 14: Verify registerAndStart() succeeds with satisfied dependencies.
     */
    @Test
    void testRegisterAndStart_withSatisfiedDependencies_succeeds() {
        // Arrange
        var startOrder = Collections.synchronizedList(new ArrayList<String>());
        var stopOrder = Collections.synchronizedList(new ArrayList<String>());
        var componentA = new MockComponent("A", startOrder, stopOrder);

        coordinator.register(componentA);
        coordinator.start();

        // Act - Add component B that depends on already-running A
        var componentB = new MockComponent("B", List.of("A"), startOrder, stopOrder);
        coordinator.registerAndStart(componentB);

        // Assert
        assertEquals(LifecycleState.RUNNING, coordinator.getState("B"),
                     "Component B should start successfully");
        assertEquals(2, startOrder.size(), "Both components should have started");
        assertEquals("A", startOrder.get(0), "A should start first");
        assertEquals("B", startOrder.get(1), "B should start second");
    }

    /**
     * Test 15: Verify registerAndStart() throws when dependencies not satisfied.
     */
    @Test
    void testRegisterAndStart_withUnsatisfiedDependencies_throws() {
        // Arrange
        var startOrder = Collections.synchronizedList(new ArrayList<String>());
        var stopOrder = Collections.synchronizedList(new ArrayList<String>());

        coordinator.start(); // Start empty coordinator

        // Act & Assert - Try to add component with missing dependency
        var componentB = new MockComponent("B", List.of("NonExistent"), startOrder, stopOrder);
        var exception = assertThrows(LifecycleException.class,
                                     () -> coordinator.registerAndStart(componentB));
        assertTrue(exception.getMessage().contains("depends on non-existent") ||
                   exception.getMessage().contains("NonExistent"),
                   "Exception should mention missing dependency");
    }

    /**
     * Test 16: Verify registerAndStart() throws when component already registered.
     */
    @Test
    void testRegisterAndStart_duplicateComponent_throws() {
        // Arrange
        var startOrder = Collections.synchronizedList(new ArrayList<String>());
        var stopOrder = Collections.synchronizedList(new ArrayList<String>());
        var componentA = new MockComponent("A", startOrder, stopOrder);

        coordinator.registerAndStart(componentA);

        // Act & Assert - Try to register same component again
        var componentA2 = new MockComponent("A", startOrder, stopOrder);
        var exception = assertThrows(LifecycleException.class,
                                     () -> coordinator.registerAndStart(componentA2));
        assertTrue(exception.getMessage().contains("already registered"),
                   "Exception should mention duplicate registration");
    }

    // ========== Phase 1: stopAndUnregister() Tests ==========

    /**
     * Test 17: Verify stopAndUnregister() stops and removes running component.
     */
    @Test
    void testStopAndUnregister_runningComponent_stopsAndRemoves() {
        // Arrange
        var startOrder = Collections.synchronizedList(new ArrayList<String>());
        var stopOrder = Collections.synchronizedList(new ArrayList<String>());
        var componentA = new MockComponent("A", startOrder, stopOrder);

        coordinator.register(componentA);
        coordinator.start();

        assertEquals(LifecycleState.RUNNING, coordinator.getState("A"));

        // Act
        coordinator.stopAndUnregister("A");

        // Assert
        assertNull(coordinator.getState("A"), "Component A should be unregistered");
        assertEquals(1, stopOrder.size(), "Component should have been stopped");
        assertEquals("A", stopOrder.get(0));
    }

    /**
     * Test 18: Verify stopAndUnregister() just removes stopped component.
     */
    @Test
    void testStopAndUnregister_stoppedComponent_justRemoves() {
        // Arrange
        var startOrder = Collections.synchronizedList(new ArrayList<String>());
        var stopOrder = Collections.synchronizedList(new ArrayList<String>());
        var componentA = new MockComponent("A", startOrder, stopOrder);

        coordinator.register(componentA);
        coordinator.start();
        coordinator.stop(5000);

        assertEquals(LifecycleState.STOPPED, coordinator.getState("A"));
        var initialStopCount = stopOrder.size();

        // Act
        coordinator.stopAndUnregister("A");

        // Assert
        assertNull(coordinator.getState("A"), "Component A should be unregistered");
        assertEquals(initialStopCount, stopOrder.size(),
                     "Stop should not be called again for already-stopped component");
    }

    /**
     * Test 19: Verify stopAndUnregister() is no-op for non-existent component.
     */
    @Test
    void testStopAndUnregister_nonExistentComponent_noOp() {
        // Arrange
        var componentA = new MockComponent("A", Collections.synchronizedList(new ArrayList<>()),
                                           Collections.synchronizedList(new ArrayList<>()));
        coordinator.register(componentA);
        coordinator.start();

        // Act & Assert - Should not throw
        assertDoesNotThrow(() -> coordinator.stopAndUnregister("NonExistent"),
                          "stopAndUnregister should be no-op for non-existent component");
        assertEquals(LifecycleState.RUNNING, coordinator.getState("A"), "no other component is touched");
    }

    /**
     * Test 20: Verify stopAndUnregister() removes created component without stopping.
     */
    @Test
    void testStopAndUnregister_createdComponent_justRemoves() {
        // Arrange
        var startOrder = Collections.synchronizedList(new ArrayList<String>());
        var stopOrder = Collections.synchronizedList(new ArrayList<String>());
        var componentA = new MockComponent("A", startOrder, stopOrder);

        coordinator.register(componentA);
        // Don't start coordinator - component stays in CREATED

        assertEquals(LifecycleState.CREATED, coordinator.getState("A"));

        // Act
        coordinator.stopAndUnregister("A");

        // Assert
        assertNull(coordinator.getState("A"), "Component A should be unregistered");
        assertEquals(0, stopOrder.size(), "Stop should not be called for CREATED component");
    }

    /**
     * Test 21: Verify stopAndUnregister() throws when other components depend on it.
     */
    @Test
    void testStopAndUnregister_withDependents_throws() {
        // Arrange
        var startOrder = Collections.synchronizedList(new ArrayList<String>());
        var stopOrder = Collections.synchronizedList(new ArrayList<String>());
        var componentA = new MockComponent("A", startOrder, stopOrder);
        var componentB = new MockComponent("B", List.of("A"), startOrder, stopOrder);

        coordinator.register(componentA);
        coordinator.register(componentB);
        coordinator.start();

        // Act & Assert - Try to remove A while B depends on it
        var exception = assertThrows(LifecycleException.class,
                                     () -> coordinator.stopAndUnregister("A"));
        assertTrue(exception.getMessage().contains("depends on") || exception.getMessage().contains("B"),
                   "Exception should mention dependent component");
    }

    /**
     * Test 22: Verify stopAndUnregister() handles gracefully during coordinator stop.
     */
    @Test
    void testStopAndUnregister_duringCoordinatorStop_handlesGracefully() throws InterruptedException {
        // Arrange: A does not finish stopping until the test says so
        var startOrder = Collections.synchronizedList(new ArrayList<String>());
        var stopOrder = Collections.synchronizedList(new ArrayList<String>());
        var stopEntered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var componentA = new MockComponent("A", startOrder, stopOrder) {
            @Override
            public java.util.concurrent.CompletableFuture<Void> stop() {
                var stopped = super.stop();
                stopEntered.countDown();
                return stopped.thenRunAsync(() -> {
                    try {
                        release.await(60, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
        };
        var componentB = new MockComponent("B", startOrder, stopOrder);

        coordinator.register(componentA);
        coordinator.register(componentB);
        coordinator.start();

        // Act - Try to remove component during coordinator shutdown
        var stopThread = new Thread(() -> coordinator.stop(60_000));
        stopThread.start();
        assertTrue(stopEntered.await(60, TimeUnit.SECONDS), "the coordinator stop reached A");

        try {
            // Attempt stopAndUnregister during stop - should handle gracefully
            assertDoesNotThrow(() -> coordinator.stopAndUnregister("A"),
                              "stopAndUnregister should handle gracefully during coordinator stop");
            assertTrue(stopThread.isAlive(), "the coordinator stop was still in progress");
        } finally {
            release.countDown();
        }

        stopThread.join(60_000);
        assertFalse(stopThread.isAlive(), "coordinator stop must finish");
        assertNull(coordinator.getState("A"), "A is gone");
        assertEquals(LifecycleState.STOPPED, coordinator.getState("B"));
        assertEquals(1, stopOrder.stream().filter("A"::equals).count(), "A is stopped once");
    }

    // ========== Phase 1: Additional Tests from Plan Audit ==========

    /**
     * Test 23: Document race condition between registerAndStart() and start().
     * <p>
     * This test documents expected behavior when registerAndStart() is called
     * concurrently with coordinator.start(). The outcome is non-deterministic:
     * - If registerAndStart() wins: component starts immediately
     * - If start() wins: component registers but doesn't start until next start()
     */
    @Test
    void testRegisterAndStart_concurrentWithStart_handlesRace() throws InterruptedException {
        // Arrange
        var startOrder = Collections.synchronizedList(new ArrayList<String>());
        var stopOrder = Collections.synchronizedList(new ArrayList<String>());
        var componentA = new MockComponent("A", startOrder, stopOrder);

        coordinator.register(componentA);

        var latch = new CountDownLatch(2);
        var exception = new AtomicReference<Exception>();

        // Act - Race: start() vs registerAndStart()
        var startThread = new Thread(() -> {
            try {
                coordinator.start();
            } catch (Exception e) {
                exception.set(e);
            } finally {
                latch.countDown();
            }
        });

        var registerThread = new Thread(() -> {
            try {
                var componentB = new MockComponent("B", startOrder, stopOrder);
                coordinator.registerAndStart(componentB);
            } catch (Exception e) {
                // Expected - may fail due to race
            } finally {
                latch.countDown();
            }
        });

        startThread.start();
        registerThread.start();

        assertTrue(latch.await(60, TimeUnit.SECONDS), "Threads should complete");

        // Assert - Document non-deterministic outcome
        // start() must not fail: it used to throw "circular dependency" when registerAndStart() added B while the
        // layers were being computed, which left A CREATED (the recorded CI failure)
        assertNull(exception.get(), "start() must not fail when a component registers during it: " + exception.get());
        // Component A should always reach RUNNING (registered before race)
        assertEquals(LifecycleState.RUNNING, coordinator.getState("A"));

        // Component B outcome is non-deterministic - either RUNNING or CREATED
        var stateB = coordinator.getState("B");
        assertTrue(stateB == LifecycleState.RUNNING || stateB == LifecycleState.CREATED,
                   "Component B in race should be RUNNING or CREATED, was: " + stateB);
    }

    /**
     * The layers are computed from the components the computation saw. A component registered while it runs (by
     * registerAndStart() on another thread) is not an unprocessed one, and must not read as a circular dependency.
     * The late component is registered from inside the computation, while it reads the only component's
     * dependencies. A ConcurrentHashMap iterator has already advanced past the last entry by then, so the late one
     * is never seen by the computation, whatever its hash.
     */
    @Test
    void computeLayersIgnoresAComponentRegisteredWhileItRuns() {
        var order = Collections.synchronizedList(new ArrayList<String>());
        var late = new MockComponent("P", order, order);
        var registering = new MockComponent("A", order, order) {
            private boolean done;

            @Override
            public List<String> dependencies() {
                if (!done) {
                    done = true;
                    coordinator.register(late);
                }
                return super.dependencies();
            }
        };
        coordinator.register(registering);

        var layers = coordinator.computeLayers();

        assertEquals(List.of(List.of("A")), layers, "the layers are those of the components computeLayers saw");
        assertEquals(LifecycleState.CREATED, coordinator.getState("P"), "the late component is registered");
    }

    /**
     * Test 24: Verify an empty coordinator is started by start(). Its speed is {@link #testEmptyCoordinatorStartsQuickly()}.
     */
    @Test
    void testEmptyCoordinatorStartTime_isInstant() {
        // Arrange
        var emptyCoordinator = new LifecycleCoordinator();
        var late = new MockComponent("late", new ArrayList<>(), new ArrayList<>());

        // Act
        emptyCoordinator.start();
        emptyCoordinator.registerAndStart(late);

        // Assert: registerAndStart() only starts the component when the coordinator is started
        assertEquals(LifecycleState.RUNNING, emptyCoordinator.getState("late"));
        emptyCoordinator.stop(60_000); // Cleanup
    }

    /**
     * Wall-clock half of Test 24: an empty coordinator starts in under 50ms.
     */
    @Test
    @Tag("performance")
    void testEmptyCoordinatorStartsQuickly() {
        var emptyCoordinator = new LifecycleCoordinator();

        var startTime = System.nanoTime();
        emptyCoordinator.start();
        var duration = (System.nanoTime() - startTime) / 1_000_000;

        assertTrue(duration < 50, "Empty coordinator should start in <50ms, took: " + duration + "ms");
        emptyCoordinator.stop(1000); // Cleanup
    }

    /**
     * Test 25: Verify stopAndUnregister() dependent detection prevents removal.
     * <p>
     * This test validates the critical dependent detection logic in stopAndUnregister().
     * It ensures components cannot be removed while others depend on them.
     */
    @Test
    void testStopAndUnregister_dependentDetection_preventsRemoval() {
        // Arrange
        var startOrder = Collections.synchronizedList(new ArrayList<String>());
        var stopOrder = Collections.synchronizedList(new ArrayList<String>());

        // Create dependency chain: C depends on B, B depends on A
        var componentA = new MockComponent("A", startOrder, stopOrder);
        var componentB = new MockComponent("B", List.of("A"), startOrder, stopOrder);
        var componentC = new MockComponent("C", List.of("B"), startOrder, stopOrder);

        coordinator.register(componentA);
        coordinator.register(componentB);
        coordinator.register(componentC);
        coordinator.start();

        // Act & Assert - Try to remove A (B depends on it)
        var exceptionA = assertThrows(LifecycleException.class,
                                      () -> coordinator.stopAndUnregister("A"));
        assertTrue(exceptionA.getMessage().contains("depends on") || exceptionA.getMessage().contains("B"),
                   "Exception should mention that B depends on A");

        // Act & Assert - Try to remove B (C depends on it)
        var exceptionB = assertThrows(LifecycleException.class,
                                      () -> coordinator.stopAndUnregister("B"));
        assertTrue(exceptionB.getMessage().contains("depends on") || exceptionB.getMessage().contains("C"),
                   "Exception should mention that C depends on B");

        // Act & Assert - Remove C (no dependents) should succeed
        assertDoesNotThrow(() -> coordinator.stopAndUnregister("C"),
                          "Removing C should succeed (no dependents)");
        assertNull(coordinator.getState("C"), "C should be removed");

        // Now B can be removed (no dependents after C removed)
        assertDoesNotThrow(() -> coordinator.stopAndUnregister("B"),
                          "Removing B should succeed after C removed");
        assertNull(coordinator.getState("B"), "B should be removed");

        // Finally A can be removed
        assertDoesNotThrow(() -> coordinator.stopAndUnregister("A"),
                          "Removing A should succeed after B removed");
        assertNull(coordinator.getState("A"), "A should be removed");
    }

    // ========== Thread-Safety Fix Tests (Bead Luciferase-7q6q) ==========

    /**
     * Test 26: Validate Issue #1 fix - concurrent unregister race handled atomically.
     * <p>
     * Issue: unregister() had check-then-act race between get() and remove()
     * Fix: Use computeIfPresent for atomic check-and-remove
     */
    @Test
    void testUnregister_concurrentRace_handlesCorrectly() throws InterruptedException {
        // Arrange
        var startOrder = Collections.synchronizedList(new ArrayList<String>());
        var stopOrder = Collections.synchronizedList(new ArrayList<String>());
        var componentA = new MockComponent("A", startOrder, stopOrder);

        coordinator.register(componentA);

        var threadCount = 10;
        var latch = new CountDownLatch(threadCount);
        var exceptions = Collections.synchronizedList(new ArrayList<Exception>());
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);

        // Act - Multiple threads try to unregister the same component
        for (int i = 0; i < threadCount; i++) {
            executor.submit(() -> {
                try {
                    coordinator.unregister("A");
                } catch (Exception e) {
                    exceptions.add(e);
                } finally {
                    latch.countDown();
                }
            });
        }

        assertTrue(latch.await(60, TimeUnit.SECONDS), "All threads should complete");
        executor.shutdown();
        assertTrue(executor.awaitTermination(60, TimeUnit.SECONDS), "Executor should terminate");

        // Assert - Component should be unregistered exactly once, no race conditions
        assertNull(coordinator.getState("A"), "Component should be unregistered");

        // All threads should complete without ConcurrentModificationException
        for (var ex : exceptions) {
            assertFalse(ex instanceof java.util.ConcurrentModificationException,
                       "Should not have ConcurrentModificationException: " + ex);
        }
    }

    /**
     * Test 27: Validate Issue #2 fix - concurrent registerAndStart + getState has no inconsistency.
     * <p>
     * Issue: Component registered in components map but state not yet in states map
     * Fix: Use atomic operation to ensure both maps updated together
     */
    @Test
    void testRegisterAndStart_concurrentGetState_noInconsistency() throws InterruptedException {
        // Arrange
        var threadCount = 100;  // Increased from 20 to stress test
        var startLatch = new CountDownLatch(threadCount);
        var readyLatch = new CountDownLatch(1);
        var inconsistencies = Collections.synchronizedList(new ArrayList<String>());
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);

        // Act - Half threads register components, half threads query state
        var futures = new ArrayList<java.util.concurrent.Future<?>>();
        for (int i = 0; i < threadCount; i++) {
            var index = i;
            futures.add(executor.submit(() -> {
                try {
                    startLatch.countDown();
                    readyLatch.await();  // All threads start together

                    if (index % 2 == 0) {
                        // Register thread
                        var name = "Component" + index;
                        var comp = new MockComponent(name, new ArrayList<>(), new ArrayList<>());
                        coordinator.registerAndStart(comp);
                    } else {
                        // Query thread - check if registered components have consistent state
                        for (int j = 0; j < index; j += 2) {
                            var name = "Component" + j;
                            // FIX Issue #2 (Luciferase-gotz): Check for dual-map inconsistency
                            // Previous: unreachable code checking state == null twice
                            // Access components map directly to detect race condition
                            if (coordinator.components.containsKey(name)) {
                                var state = coordinator.getState(name);
                                if (state == null) {
                                    inconsistencies.add(name + " in components but missing from states");
                                }
                            }
                        }
                    }
                } catch (Exception e) {
                    inconsistencies.add("Exception: " + e.getMessage());
                }
            }));
        }

        startLatch.await();  // Wait for all threads to be ready
        readyLatch.countDown();  // Release all threads simultaneously

        try {
            for (var future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        } catch (Exception e) {
            inconsistencies.add("Future completion error: " + e.getMessage());
        }
        executor.shutdown();
        assertTrue(executor.awaitTermination(60, TimeUnit.SECONDS), "Executor should terminate");

        // Assert - No inconsistencies detected
        assertTrue(inconsistencies.isEmpty(),
                  "Should have no state inconsistencies, found: " + inconsistencies);
    }

    /**
     * Test 28: Validate Issue #3 fix - stopAndUnregister only removes on successful stop.
     * <p>
     * Issue: Component unregistered even when stop() fails
     * Fix: Only unregister if stop succeeds, throw exception if stop fails
     */
    @Test
    void testStopAndUnregister_stopFails_throwsAndKeepsInCoordinator() {
        // Arrange
        var failingComponent = new FailingComponent("FailOnStop", List.of(), false, true);

        coordinator.register(failingComponent);
        coordinator.start();

        assertEquals(LifecycleState.RUNNING, coordinator.getState("FailOnStop"));

        // Act & Assert - stopAndUnregister should throw when stop fails
        var exception = assertThrows(LifecycleException.class,
                                    () -> coordinator.stopAndUnregister("FailOnStop"));
        assertTrue(exception.getMessage().contains("failed to stop") ||
                  exception.getMessage().contains("Cannot unregister"),
                  "Exception should indicate stop failure: " + exception.getMessage());

        // Assert - Component should still be in coordinator (not removed)
        assertNotNull(coordinator.getState("FailOnStop"),
                     "Component should remain registered after stop failure");

        // State should be FAILED to indicate the failure
        var finalState = coordinator.getState("FailOnStop");
        assertEquals(LifecycleState.FAILED, finalState,
                    "Component should be in FAILED state after stop failure, was: " + finalState);
    }

    // ========== Race Condition Regression Tests (Bead Luciferase-1k4s, Luciferase-gjet) ==========

    /**
     * Test 29: Validate Luciferase-1k4s fix - registerAndStart + unregister race produces no resource leaks.
     * <p>
     * Race scenario:
     * T0: Thread A calls registerAndStart('Comp')
     * T1: Thread A registers component with state=STARTING (not CREATED)
     * T2: Thread A checks isStarted.get() == true, begins component.start()
     * T3: Thread B calls unregister('Comp'), sees state=STARTING, rejects
     * T4: Thread A's component.start() completes → state=RUNNING
     * T5: Thread B's unregister fails (state check prevented removal)
     * Result: Component RUNNING and coordinator still tracking it
     * <p>
     * Fix: Mark component as STARTING in atomic computeIfAbsent block to prevent
     * unregister() from removing component during start operation.
     */
    @Test
    void testConcurrentUnregisterAndRegisterAndStart_noResourceLeak() throws Exception {
        coordinator.start();

        var executor = Executors.newFixedThreadPool(2);
        var iterations = 100;  // Stress test to catch race condition
        var failures = Collections.synchronizedList(new ArrayList<String>());

        try {
            for (int i = 0; i < iterations; i++) {
                var startOrder = Collections.synchronizedList(new ArrayList<String>());
                var stopOrder = Collections.synchronizedList(new ArrayList<String>());
                var component = new MockComponent("test-" + i, startOrder, stopOrder);

                // Thread A: registerAndStart
                var registerFuture = executor.submit(() -> {
                    try {
                        coordinator.registerAndStart(component);
                    } catch (Exception e) {
                        // May fail if unregister won race - OK
                    }
                });

                // Thread B: unregister (races with registerAndStart)
                var unregisterFuture = executor.submit(() -> {
                    try {
                        Thread.sleep(1);  // Small delay to hit race window
                        coordinator.unregister(component.name());
                    } catch (Exception e) {
                        // May fail if component already started - OK
                    }
                });

                registerFuture.get(60, TimeUnit.SECONDS);
                unregisterFuture.get(60, TimeUnit.SECONDS);

                // CRITICAL: Component must NEVER be RUNNING without coordinator tracking
                if (component.getState() == LifecycleState.RUNNING &&
                    coordinator.getState(component.name()) == null) {
                    failures.add("Iteration " + i + ": Component RUNNING but not tracked by coordinator");
                }
            }

            // Assert - No resource leaks detected
            assertTrue(failures.isEmpty(),
                      "Found " + failures.size() + " resource leaks: " + failures);
        } finally {
            executor.shutdown();
            assertTrue(executor.awaitTermination(60, TimeUnit.SECONDS));

            // Cleanup any leaked components
            for (int i = 0; i < iterations; i++) {
                var componentName = "test-" + i;
                try {
                    if (coordinator.getState(componentName) != null) {
                        coordinator.stopAndUnregister(componentName);
                    }
                } catch (Exception e) {
                    // Ignore cleanup errors
                }
            }
        }
    }

    /**
     * Test 30: Luciferase-bo26 - unregister's check-and-remove is atomic with the coordinator's own view.
     * <p>
     * The component is started directly, not through the coordinator, so the coordinator cannot order that
     * start against {@code unregister}: a start that lands after a successful unregister legitimately leaves
     * a RUNNING component the coordinator no longer holds. What the coordinator does guarantee, in every
     * interleaving, is that its answer to the caller matches its books: an {@code unregister} that threw
     * (it saw the component running) left the component registered, and one that returned removed it
     * (Luciferase-uxsji: the earlier assertion, "RUNNING implies registered", asked for more than that).
     */
    @Test
    void testUnregisterRaceWithStart_answerMatchesBooks() throws Exception {
        for (int round = 0; round < 50; round++) {
            var startOrder = Collections.synchronizedList(new ArrayList<String>());
            var stopOrder = Collections.synchronizedList(new ArrayList<String>());
            var component = new MockComponent("test", startOrder, stopOrder);
            var roundCoordinator = new LifecycleCoordinator();

            // Register but DO NOT START - component is in CREATED state
            roundCoordinator.register(component);

            var executor = Executors.newFixedThreadPool(2);
            try {
                var ready = new CountDownLatch(2);
                var go = new CountDownLatch(1);
                var unregisterThrew = new java.util.concurrent.atomic.AtomicBoolean();

                // Thread A: unregister, reporting whether it refused
                var unregisterFuture = executor.submit(() -> {
                    ready.countDown();
                    go.await();
                    try {
                        roundCoordinator.unregister("test");
                    } catch (LifecycleException e) {
                        unregisterThrew.set(true);
                    }
                    return null;
                });

                // Thread B: start the component behind the coordinator's back
                var startFuture = executor.submit(() -> {
                    ready.countDown();
                    go.await();
                    component.start().join();
                    return null;
                });

                assertTrue(ready.await(60, TimeUnit.SECONDS), "both threads must be ready");
                go.countDown();
                unregisterFuture.get(30, TimeUnit.SECONDS);
                startFuture.get(30, TimeUnit.SECONDS);

                if (unregisterThrew.get()) {
                    assertNotNull(roundCoordinator.getState("test"),
                        "unregister refused the component but dropped it from the coordinator");
                } else {
                    assertNull(roundCoordinator.getState("test"),
                        "unregister returned but the component is still registered");
                }
            } finally {
                executor.shutdownNow();
                assertTrue(executor.awaitTermination(60, TimeUnit.SECONDS));
            }
        }
    }

    /**
     * A component unregistered after {@code computeLayers()} and before its layer starts is skipped; it does not
     * fail {@code start()} with a NullPointerException, and the components beside it still start.
     * <p>
     * Component {@code a} unregisters {@code b} from another thread while layer 0 starts; {@code b} and {@code c}
     * are layer 1.
     */
    @Test
    void testStartSkipsAComponentUnregisteredAfterTheLayersWereComputed() throws Exception {
        var startOrder = Collections.synchronizedList(new ArrayList<String>());
        var stopOrder = Collections.synchronizedList(new ArrayList<String>());
        var roundCoordinator = new LifecycleCoordinator();
        var a = new MockComponent("a", startOrder, stopOrder) {
            @Override
            public CompletableFuture<Void> start() {
                var started = super.start();
                var remover = new Thread(() -> roundCoordinator.unregister("b"), "unregister-b");
                remover.start();
                try {
                    remover.join(10_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                assertFalse(remover.isAlive(), "unregister(b) must not wait on the running start");
                return started;
            }
        };
        roundCoordinator.register(a);
        roundCoordinator.register(new MockComponent("b", List.of("a"), startOrder, stopOrder));
        roundCoordinator.register(new MockComponent("c", List.of("a"), startOrder, stopOrder));

        roundCoordinator.start();

        assertNull(roundCoordinator.getState("b"), "b was unregistered while the layers were running");
        assertEquals(LifecycleState.RUNNING, roundCoordinator.getState("c"), "c still started");
        assertFalse(startOrder.contains("b"), "b never started");
        roundCoordinator.stop(5000);
    }

    /**
     * Test 31: Verify configurable component timeout functionality.
     * <p>
     * Setup: Create coordinator with custom 1000ms timeout per component
     * Expected: Timeout calculation uses configured value instead of default 5000ms
     */
    @Tag("performance")  // asserts a wall-clock bound on real component start times
    @Test
    void testConfigurableComponentTimeout() {
        // Arrange - Create coordinator with 1000ms per component (instead of default 5000ms)
        var customCoordinator = new LifecycleCoordinator(1000L);

        var startOrder = Collections.synchronizedList(new ArrayList<String>());
        var stopOrder = Collections.synchronizedList(new ArrayList<String>());

        // Create 3 slow components that take 900ms each to start
        var componentA = new SlowComponent("A", 900, 0);
        var componentB = new SlowComponent("B", 900, 0);
        var componentC = new SlowComponent("C", 900, 0);

        customCoordinator.register(componentA);
        customCoordinator.register(componentB);
        customCoordinator.register(componentC);

        // Act - Start should succeed because each component takes 900ms < 1000ms timeout
        var startTime = System.currentTimeMillis();
        customCoordinator.start();
        var duration = System.currentTimeMillis() - startTime;

        // Assert
        assertEquals(LifecycleState.RUNNING, customCoordinator.getState("A"));
        assertEquals(LifecycleState.RUNNING, customCoordinator.getState("B"));
        assertEquals(LifecycleState.RUNNING, customCoordinator.getState("C"));

        // With 1000ms timeout: 3 components × 1000ms = 3000ms max timeout
        // Components take 900ms each in parallel = ~900ms actual time
        assertTrue(duration < 2000, "Start should complete in < 2s with 1000ms timeout, took: " + duration + "ms");

        customCoordinator.stop(5000);
    }

    /**
     * Test 32: Verify default timeout behavior is unchanged (5000ms).
     * <p>
     * Ensures backward compatibility when using default constructor.
     */
    @Tag("performance")  // a 4500ms start against the 5000ms budget: a wall-clock margin (Luciferase-h8gm8)
    @Test
    void testDefaultComponentTimeout() {
        // Arrange - Use default constructor (should use 5000ms per component)
        var defaultCoordinator = new LifecycleCoordinator();

        // Create component that takes 4500ms to start (under default 5000ms)
        var slowComponent = new SlowComponent("Slow", 4500, 0);
        defaultCoordinator.register(slowComponent);

        // Act - Should succeed with default 5000ms timeout
        var startTime = System.currentTimeMillis();
        defaultCoordinator.start();
        var duration = System.currentTimeMillis() - startTime;

        // Assert
        assertEquals(LifecycleState.RUNNING, defaultCoordinator.getState("Slow"));
        assertTrue(duration >= 4500 && duration < 8000,
                   "Start should complete in 4.5-8s with default timeout, took: " + duration + "ms");

        defaultCoordinator.stop(5000);
    }

    // ========================================================================
    // Luciferase-43bat: bounded, observable shutdown budget
    // ========================================================================

    /**
     * Phase 1 (Luciferase-451hn): the new 3-arg constructor plumbs a {@link com.hellblazer.luciferase.common.time.Clock};
     * all delegating constructors still work and a null clock falls back to system without NPE.
     */
    @Test
    void clockInjectionExposedViaNewCtor() {
        var clock = new TestClock(1_000_000L);
        var c = new LifecycleCoordinator(1000L, null, clock);
        var comp = new MockComponent("A", new ArrayList<>(), new ArrayList<>());
        c.register(comp);
        c.start();
        assertEquals(LifecycleState.RUNNING, c.getState("A"));
        c.stop(5000);
        assertEquals(LifecycleState.STOPPED, c.getState("A"), "stop with an injected clock must still work");
        assertDoesNotThrow(() -> new LifecycleCoordinator(1000L, null, null),
                           "null clock must fall back to system without NPE");
    }

    /**
     * Phase 1 (Luciferase-451hn): stop() must consult the INJECTED clock for budget arithmetic, not
     * {@code System.nanoTime()} directly — otherwise injection is inert and the budget can't be reasoned about.
     */
    @Test
    void stopConsultsInjectedClockForBudget() {
        var nanoCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        var countingClock = new com.hellblazer.luciferase.common.time.Clock() {
            @Override public long currentTimeMillis() { return System.currentTimeMillis(); }
            @Override public long nanoTime() { nanoCalls.incrementAndGet(); return System.nanoTime(); }
        };
        var c = new LifecycleCoordinator(1000L, null, countingClock);
        c.register(new MockComponent("A", new ArrayList<>(), new ArrayList<>()));
        c.start();
        c.stop(5000);
        assertTrue(nanoCalls.get() > 0, "stop() must call the injected clock's nanoTime() for budget arithmetic");
    }

    /**
     * Phase 2 (Luciferase-q7g4z): the per-layer budget is pure arithmetic that divides the remaining time by
     * the number of remaining layers — NOT by component count — clamps to zero, and rolls unused slack down to
     * lower layers (scenario e).
     */
    @Test
    void computeLayerBudgetMsDividesByRemainingLayers() {
        assertEquals(1666L, LifecycleCoordinator.computeLayerBudgetMs(5000L, 3));
        assertEquals(1000L, LifecycleCoordinator.computeLayerBudgetMs(1000L, 1));
        assertEquals(0L, LifecycleCoordinator.computeLayerBudgetMs(0L, 3), "exhausted budget yields zero");
        assertEquals(0L, LifecycleCoordinator.computeLayerBudgetMs(-5L, 2), "negative remaining clamps to zero");
        assertEquals(0L, LifecycleCoordinator.computeLayerBudgetMs(1000L, 0), "no layers remaining yields zero");

        // Rolling slack: after a fast upper layer consumes only 100ms of a 3000ms/3-layer budget, the next layer
        // gets MORE than the up-front even split of 1000ms.
        long evenSplit = 3000L / 3;
        long afterFastLayer = LifecycleCoordinator.computeLayerBudgetMs(2900L, 2);
        assertTrue(afterFastLayer > evenSplit, "rolling budget hands unused slack down, was " + afterFastLayer);

        // An empty/skipped layer donates its slot: with 3 total layers but only 2 remaining, the full remaining
        // time is split across the 2 — not still divided by the original 3.
        assertEquals(1500L, LifecycleCoordinator.computeLayerBudgetMs(3000L, 2),
                     "a donated (empty-layer) slot widens the remaining layers' budget");
    }

    /**
     * Phase 2 (Luciferase-q7g4z) scenario (a): the budget is layer-bound, not 5000/N. Many parallel components in
     * one layer each get the whole layer's wall-clock budget rather than {@code timeoutMs / componentCount}, which
     * collapses at scale (at k=20, the old per-component budget was 250ms).
     */
    @Tag("performance")  // the barrier's orTimeout runs on the JVM scheduler, not the injected clock, so real stop delays matter
    @Test
    void budgetIsLayerBoundNotComponentBound() {
        int k = 20;
        for (int i = 0; i < k; i++) {
            coordinator.register(new SlowComponent("S" + i, 0, 300)); // 300ms stop; old budget 5000/20 = 250ms
        }
        coordinator.start();
        coordinator.stop(5000);
        for (int i = 0; i < k; i++) {
            assertEquals(LifecycleState.STOPPED, coordinator.getState("S" + i),
                         "S" + i + " must reach STOPPED — the layer budget is not divided by component count");
        }
    }

    /**
     * Phase 3 (Luciferase-bqrdk) scenarios (b)+(d): a layer that overruns its budget does not block the lower
     * layers — the coordinator stops waiting near the layer budget and the lower layer still stops.
     */
    @Tag("performance")  // real-time barrier timeout and an elapsed-time bound
    @Test
    void lowerLayersRunAfterUpperLayerTimeout() {
        var stopOrder = Collections.synchronizedList(new ArrayList<String>());
        var lower = new MockComponent("Lower", new ArrayList<>(), stopOrder);           // layer 0
        var upper = new SlowComponent("Upper", 0, 30_000, List.of("Lower"));            // layer 1, depends on Lower
        coordinator.register(lower);
        coordinator.register(upper);
        coordinator.start();

        try {
            long t0 = System.currentTimeMillis();
            coordinator.stop(2000);   // 2 layers -> ~1000ms each; Upper (30s) straggles, must not block Lower
            long elapsed = System.currentTimeMillis() - t0;

            assertTrue(elapsed < 10_000, "coordinator must not block on the 30s straggler, took " + elapsed + "ms");
            assertEquals(LifecycleState.STOPPED, coordinator.getState("Lower"),
                         "the lower layer must still stop after the upper layer's budget is exhausted");
        } finally {
            upper.close(); // free the abandoned 30s stop thread
        }
    }

    /**
     * Phase 3 (Luciferase-bqrdk) scenario (b): the barrier fires at approximately the LAYER budget, not at a
     * per-component slice and not after the component's full 30s stop. A single-layer stop(1000) must return near
     * 1000ms, bounding the regression-escape window that a loose multi-second assertion would leave open.
     */
    @Tag("performance")  // asserts a tight wall-clock window
    @Test
    void layerBarrierTimesOutAtLayerBudget() {
        var slow = new SlowComponent("Slow", 0, 30_000); // one layer -> budget == full timeout
        coordinator.register(slow);
        try {
            coordinator.start();
            long t0 = System.currentTimeMillis();
            coordinator.stop(1000);
            long elapsed = System.currentTimeMillis() - t0;
            assertTrue(elapsed >= 500 && elapsed < 3000,
                       "barrier must fire near the 1000ms layer budget, not at a per-component slice or the 30s stop; "
                       + "took " + elapsed + "ms");
        } finally {
            slow.close(); // free the abandoned 30s stop thread promptly (off the common pool either way)
        }
    }

    /**
     * Phase 3 (Luciferase-bqrdk) scenario (e), wall-clock half: slack from a fast upper layer rolls down to a
     * slower lower layer. With a 2000ms total over 2 layers an even up-front split is 1000ms each; the lower
     * component's 1500ms stop completes ONLY because the near-instant upper layer donates its unused budget. If the
     * budget were a fixed even split, the lower component would time out instead of reaching STOPPED.
     */
    @Tag("performance")  // slack transfer measured against real component stop times
    @Test
    void rollingSlackPassedToLowerLayer() {
        var stopOrder = Collections.synchronizedList(new ArrayList<String>());
        var lower = new SlowComponent("Lower", 0, 1500);                       // layer 0, stopped LAST, slow
        var upper = new MockComponent("Upper", List.of("Lower"), new ArrayList<>(), stopOrder); // layer 1, instant
        coordinator.register(lower);
        coordinator.register(upper);
        coordinator.start();

        coordinator.stop(2000); // even split would give the lower layer only 1000ms < 1500ms; rolling gives ~2000ms

        assertEquals(LifecycleState.STOPPED, coordinator.getState("Lower"),
                     "lower layer completed its 1500ms stop only because the fast upper layer rolled its slack down");
    }

    /**
     * Phase 3 (Luciferase-bqrdk) scenario (c): when a layer's budget is exhausted with a component still stopping,
     * the coordinator ERROR-logs the straggler by name (observability — the whole point of the bead).
     */
    @Test
    void stragglerIsErrorLoggedByName() {
        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(LifecycleCoordinator.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        var straggler = new SlowComponent("Straggler", 0, 30_000);
        coordinator.register(straggler);
        try {
            coordinator.start();
            coordinator.stop(100); // 1 layer -> 100ms budget; the 30s stop is still running at the barrier timeout
            boolean named = appender.list.stream()
                                         .filter(e -> e.getLevel() == Level.ERROR)
                                         .anyMatch(e -> e.getFormattedMessage().contains("Straggler"));
            assertTrue(named, "an ERROR log must name the straggling component on budget exhaustion");
        } finally {
            logger.detachAppender(appender);
            straggler.close(); // free the abandoned 30s stop thread
        }
    }

    /**
     * Phase 3 (Luciferase-bqrdk): a zero / exhausted layer budget proceeds immediately without hanging or throwing.
     */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD) // hang guard: a coordinator that waited for the straggler would never return
    void zeroLayerBudgetProceedsSafely() {
        var slow = new SlowComponent("Slow", 0, 600_000);
        coordinator.register(slow);
        try {
            coordinator.start();
            assertDoesNotThrow(() -> coordinator.stop(0));
            assertEquals(LifecycleState.STOPPING, slow.getState(), "stop(0) returned without the straggler");
        } finally {
            slow.close(); // free the abandoned stop thread
        }
    }

    /**
     * Wall-clock half of {@link #zeroLayerBudgetProceedsSafely()}.
     */
    @Test
    @Tag("performance")
    void zeroLayerBudgetReturnsPromptly() {
        var slow = new SlowComponent("Slow", 0, 600_000);
        coordinator.register(slow);
        try {
            coordinator.start();
            long t0 = System.nanoTime();
            coordinator.stop(0);
            long elapsed = (System.nanoTime() - t0) / 1_000_000;
            assertTrue(elapsed < 5000, "zero budget must return promptly, took " + elapsed + "ms");
        } finally {
            slow.close();
        }
    }
}
