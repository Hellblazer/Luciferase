/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.lifecycle;

import com.hellblazer.luciferase.common.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Coordinates lifecycle operations across multiple components with dependency ordering.
 *
 * <p>Uses Kahn's topological sort to compute dependency layers:
 * <ul>
 *   <li>Startup: Process layers 0→N sequentially, components within layer in parallel</li>
 *   <li>Shutdown: Process layers N→0 sequentially (reverse order)</li>
 *   <li>Circular dependencies: Detected and rejected with {@link LifecycleException}</li>
 * </ul>
 *
 * <h2>Thread-Safety Guarantees and Constraints</h2>
 *
 * <h3>Coordinator Operations (What the Coordinator Provides)</h3>
 * <ul>
 *   <li>All public methods are thread-safe for concurrent access from multiple threads</li>
 *   <li>{@link ConcurrentHashMap} provides atomic map operations for registration/unregistration</li>
 *   <li>{@link #start()} and {@link #stop(long)} are idempotent via {@link java.util.concurrent.atomic.AtomicBoolean} guards</li>
 *   <li>{@link #unregister(String)} synchronizes on components to prevent state-change races</li>
 *   <li>{@link #stopAndUnregister(String)} synchronizes on component during state check,
 *       preventing concurrent state changes during stop operation</li>
 *   <li>{@link #register(LifecycleComponent)} and {@link #registerAndStart(LifecycleComponent)} use
 *       atomic {@code computeIfAbsent} to prevent dual-map inconsistencies</li>
 * </ul>
 *
 * <h3>Component Implementation Requirements (What Components Must Provide)</h3>
 * <ul>
 *   <li><b>Memory Visibility</b>: State storage MUST use {@code volatile} fields or
 *       {@link java.util.concurrent.atomic} classes to ensure cross-thread visibility.
 *       See {@link LifecycleComponent} javadoc for correct patterns.</li>
 *   <li><b>No Re-entrant Calls</b>: {@link LifecycleComponent#getState()} MUST NOT call back into
 *       the coordinator. The coordinator holds internal locks while querying component state.
 *       Re-entrant calls create lock cycles causing deadlock.</li>
 *   <li><b>State Transition Visibility</b>: State changes in {@link LifecycleComponent#start()} and
 *       {@link LifecycleComponent#stop()} MUST be visible to concurrent {@code getState()} calls
 *       without additional synchronization.</li>
 * </ul>
 *
 * <h3>Caller Responsibilities (How to Use the Coordinator Safely)</h3>
 * <ul>
 *   <li><b>Avoid Concurrent Lifecycle Changes</b>: Do NOT call {@link #unregister(String)} and
 *       {@link #registerAndStart(LifecycleComponent)} concurrently for the same component.
 *       While registerAndStart marks state as STARTING to reduce risk, external synchronization
 *       is recommended if these operations may race.</li>
 *   <li><b>Coordinate Start Operations</b>: Do NOT call {@link #unregister(String)} while another
 *       thread may call {@link LifecycleComponent#start()} directly on the same component.
 *       Use the coordinator's start methods or provide external synchronization.</li>
 *   <li><b>Choose Registration Pattern</b>: Use {@link #register(LifecycleComponent)} followed by
 *       {@link #start()} OR use {@link #registerAndStart(LifecycleComponent)}, but not both
 *       concurrently for the same component.</li>
 * </ul>
 *
 * <h3>Known Limitations</h3>
 * <ul>
 *   <li><b>State Check Atomicity</b>: While {@link #unregister(String)} synchronizes on the component
 *       to check state, there remains a small window where external state changes (outside coordinator
 *       control) could cause unexpected behavior. Components should primarily use coordinator methods
 *       for state transitions.</li>
 *   <li><b>Deadlock Detection</b>: No automatic detection of component callback deadlocks. Component
 *       implementations must follow the no-callback contract documented in {@link LifecycleComponent}.</li>
 *   <li><b>Dependency Resolution</b>: Dependencies are resolved at {@link #start()} time only.
 *       Components added via {@link #registerAndStart(LifecycleComponent)} after coordinator has
 *       started will have dependencies checked at registration but not re-validated against the
 *       existing dependency graph.</li>
 * </ul>
 *
 * <h3>Example Usage</h3>
 * <pre>
 * // Create coordinator
 * var coordinator = new LifecycleCoordinator();
 *
 * // Register components with dependencies
 * var database = new DatabaseComponent();
 * var cache = new CacheComponent();
 * cache.addDependency(database.name());  // Cache depends on Database
 *
 * coordinator.register(database);
 * coordinator.register(cache);
 *
 * // Start all (database starts first due to dependency)
 * coordinator.start();
 *
 * // Later: graceful shutdown (cache stops first)
 * coordinator.stop(5000);  // 5 second timeout
 * </pre>
 *
 * @author hal.hildebrand
 * @see LifecycleComponent
 * @see LifecycleState
 */
public class LifecycleCoordinator {
    private static final Logger log = LoggerFactory.getLogger(LifecycleCoordinator.class);
    private static final ThreadLocal<Boolean> inCoordinatorCall = ThreadLocal.withInitial(() -> false);
    private static final long MAX_LAYER_TIMEOUT_MS = 300_000; // 5 minutes
    private static final long DEFAULT_COMPONENT_TIMEOUT_MS = 5000L; // 5 seconds per component

    // Package-private for Test 27 dual-map race detection AND the componentNames() production
    // read (RDR-021 S3) — do not make private without relocating both.
    final ConcurrentHashMap<String, LifecycleComponent> components;
    private final ConcurrentHashMap<String, LifecycleState> states;
    private final ConcurrentHashMap<String, ReentrantReadWriteLock> componentLocks;  // Luciferase-ucks: Per-component locks
    private final AtomicBoolean isStarted;
    private final ViewStabilityGate viewStabilityGate;  // Optional Fireflies integration
    private final long componentTimeoutMs;
    private final Clock clock;  // Luciferase-43bat: injectable for deterministic shutdown-budget tests

    /**
     * Create a new lifecycle coordinator without Fireflies integration.
     * Uses default timeout of 5 seconds per component.
     */
    public LifecycleCoordinator() {
        this(DEFAULT_COMPONENT_TIMEOUT_MS, null);
    }

    /**
     * Create a new lifecycle coordinator with custom component timeout.
     * <p>
     * The timeout is used to calculate layer timeouts during startup:
     * layerTimeout = min(layer.size() * componentTimeoutMs, MAX_LAYER_TIMEOUT_MS)
     *
     * @param componentTimeoutMs timeout in milliseconds per component (default: 5000ms)
     */
    public LifecycleCoordinator(long componentTimeoutMs) {
        this(componentTimeoutMs, null);
    }

    /**
     * Create a new lifecycle coordinator with Fireflies view stability integration.
     * <p>
     * When a ViewStabilityGate is provided, shutdown will wait for view stability
     * before closing components, ensuring all messages sent within the current view
     * are delivered (Fireflies virtual synchrony guarantee).
     * <p>
     * Uses default timeout of 5 seconds per component.
     *
     * @param viewStabilityGate optional gate for view stability checking (null for no Fireflies integration)
     */
    public LifecycleCoordinator(ViewStabilityGate viewStabilityGate) {
        this(DEFAULT_COMPONENT_TIMEOUT_MS, viewStabilityGate);
    }

    /**
     * Create a new lifecycle coordinator with custom component timeout and Fireflies integration.
     * <p>
     * Delegates to the master constructor with a {@link Clock#system()} clock.
     *
     * @param componentTimeoutMs timeout in milliseconds per component
     * @param viewStabilityGate optional gate for view stability checking (null for no Fireflies integration)
     */
    public LifecycleCoordinator(long componentTimeoutMs, ViewStabilityGate viewStabilityGate) {
        this(componentTimeoutMs, viewStabilityGate, Clock.system());
    }

    /**
     * Create a new lifecycle coordinator with custom component timeout, Fireflies integration, and an injectable
     * clock.
     * <p>
     * Master constructor - all other constructors delegate to this one. The clock governs ONLY the shutdown-budget
     * deadline <em>arithmetic</em> in {@link #stop(long)} (Luciferase-43bat) — i.e. how large each layer's budget
     * is computed to be from elapsed time. It does NOT drive the layer barrier's {@code orTimeout} enforcement,
     * which always uses the JVM scheduler (real wall-clock). Consequently a frozen test clock yields a constant
     * per-layer budget (rolling slack does not advance) while real components still stop in real time; tests that
     * need rolling-slack behavior must use {@link Clock#system()}. A null clock falls back to {@link Clock#system()}.
     *
     * @param componentTimeoutMs timeout in milliseconds per component
     * @param viewStabilityGate optional gate for view stability checking (null for no Fireflies integration)
     * @param clock clock used for shutdown-budget elapsed-time measurement (null → {@link Clock#system()})
     */
    public LifecycleCoordinator(long componentTimeoutMs, ViewStabilityGate viewStabilityGate, Clock clock) {
        this.components = new ConcurrentHashMap<>();
        this.states = new ConcurrentHashMap<>();
        this.componentLocks = new ConcurrentHashMap<>();  // Luciferase-ucks: Initialize per-component locks
        this.isStarted = new AtomicBoolean(false);
        this.componentTimeoutMs = componentTimeoutMs;
        this.viewStabilityGate = viewStabilityGate;
        this.clock = clock != null ? clock : Clock.system();

        if (viewStabilityGate != null) {
            log.debug("LifecycleCoordinator created with Fireflies view stability integration");
        }
    }

    /**
     * Get or create a lock for the specified component.
     * <p>
     * Luciferase-ucks: Replaces synchronizing on external component instances with
     * coordinator-managed per-component locks for thread-safe state checking.
     *
     * @param componentName the component name
     * @return lock for the component
     */
    private ReentrantReadWriteLock getComponentLock(String componentName) {
        return componentLocks.computeIfAbsent(componentName, k -> new ReentrantReadWriteLock());
    }

    /**
     * Check for re-entrant calls from component callbacks.
     * <p>
     * Re-entrant calls occur when a component's getState() callback calls back into
     * the coordinator while the coordinator holds internal locks. This creates
     * lock cycles leading to deadlock.
     * <p>
     * Components must follow the no-callback contract documented in {@link LifecycleComponent}.
     *
     * @throws IllegalStateException if re-entrant call detected
     */
    private void checkReentrancy() {
        if (inCoordinatorCall.get()) {
            throw new IllegalStateException(
                "Re-entrant coordinator call detected - component called back into " +
                "coordinator from getState(). This violates the thread-safety contract " +
                "and will cause deadlock. See LifecycleComponent javadoc.");
        }
    }

    /**
     * Register a component for lifecycle management.
     * <p>
     * Component must not be already registered.
     *
     * @param component the component to register
     * @throws LifecycleException if component already registered
     */
    public void register(LifecycleComponent component) {
        checkReentrancy();
        inCoordinatorCall.set(true);
        try {
            var name = component.name();
            // FIX Issue #3 (Luciferase-qxy6): Use atomic pattern to prevent dual-map race
            // Same pattern as registerAndStart() to ensure components and states updated atomically
            var result = components.computeIfAbsent(name, k -> {
                // Use actual component state (typically CREATED) rather than STARTING sentinel.
                // Unlike registerAndStart(), this component won't start immediately,
                // so no need to block concurrent unregister() with STARTING marker.
                states.put(name, component.getState());
                log.debug("Registered component: {}", name);
                return component;
            });
            if (result != component) {
                throw new LifecycleException("Component already registered: " + name);
            }
        } finally {
            inCoordinatorCall.set(false);
        }
    }

    /**
     * Unregister a component from lifecycle management.
     * <p>
     * Component must be in STOPPED or CREATED state.
     *
     * @param componentName the name of the component to unregister
     * @throws LifecycleException if component is not stopped
     */
    public void unregister(String componentName) {
        checkReentrancy();
        inCoordinatorCall.set(true);
        try {
            // FIX Issue #1 (Luciferase-7q6q): Use computeIfPresent for atomic check-and-remove
            // FIX Issue #1 (Luciferase-bo26): Synchronize on component to prevent state-change race
            // Luciferase-ucks: Use coordinator-managed per-component lock instead of synchronizing on external component
            // Previous: check-then-act race between get() and remove()
            var lock = getComponentLock(componentName);
            lock.writeLock().lock();
            try {
                components.computeIfPresent(componentName, (name, comp) -> {
                    var state = comp.getState();
                    // FIX Luciferase-vt8d: Defensive null check for contract violation
                    if (state == null) {
                        throw new LifecycleException(
                            "Component " + name + " violated contract: getState() returned null");
                    }
                    if (state != LifecycleState.STOPPED && state != LifecycleState.CREATED) {
                        throw new LifecycleException("Cannot unregister component in state: " + state);
                    }
                    states.remove(name);
                    log.debug("Unregistered component: {}", name);
                    return null; // Remove from map
                });
            } finally {
                lock.writeLock().unlock();
                // Clean up lock if component was removed
                if (!components.containsKey(componentName)) {
                    componentLocks.remove(componentName);
                }
            }
        } finally {
            inCoordinatorCall.set(false);
        }
    }

    /**
     * Register and optionally start a component.
     * <p>
     * If the coordinator is already started, the component is started immediately.
     * If not started, the component is only registered and will start when coordinator.start() is called.
     * <p>
     * Dependencies must already be registered and satisfied.
     * <p>
     * FIX Luciferase-g4ww: Remove STARTING sentinel to fix race with coordinator.start()
     * Component is registered with its actual state (typically CREATED), preventing race condition
     * where start() would try to start a component already in STARTING state.
     *
     * @param component the component to register and start
     * @throws LifecycleException if component already registered or dependencies not satisfied
     */
    public void registerAndStart(LifecycleComponent component) {
        checkReentrancy();
        inCoordinatorCall.set(true);
        try {
            var name = component.name();

            // FIX Issue #2 (Luciferase-7q6q): Use computeIfAbsent for atomic registration
            // FIX Luciferase-3nio: Move dependency validation inside atomic block to prevent TOCTOU race
            // FIX Luciferase-g4ww: Register with actual component state, not STARTING sentinel
            // Previous: validation happened outside atomic block, allowing dependency removal between check and registration
            var result = components.computeIfAbsent(name, k -> {
                // Validate dependencies exist NOW, inside atomic block
                for (var depName : component.dependencies()) {
                    if (!components.containsKey(depName)) {
                        throw new LifecycleException(
                            "Component " + name + " depends on non-existent component: " + depName);
                    }
                }
                // Register with component's actual state to avoid STARTING sentinel race
                states.put(name, component.getState());
                log.debug("Registered component with dependencies: {}", name);
                return component;
            });
            if (result != component) {
                throw new LifecycleException("Component already registered: " + name);
            }

            // If coordinator is started, start this component immediately
            if (isStarted.get()) {
                try {
                    component.start()
                        .orTimeout(5, TimeUnit.SECONDS)
                        .whenComplete((v, ex) -> {
                            if (ex != null) {
                                log.error("Component {} failed to start", name, ex);
                                states.put(name, LifecycleState.FAILED);
                            } else {
                                states.put(name, component.getState());
                            }
                        })
                        .join(); // Wait for completion
                    log.debug("Started component immediately: {}", name);
                } catch (Exception e) {
                    states.put(name, LifecycleState.FAILED);
                    throw new LifecycleException("Failed to start component: " + name, e);
                }
            }
            // FIX Luciferase-g4ww: No else block needed - state already set during registration
        } finally {
            inCoordinatorCall.set(false);
        }
    }

    /**
     * Stop and unregister a component.
     * <p>
     * If the component is RUNNING, it is stopped first.
     * Then the component is unregistered from lifecycle management.
     * <p>
     * This method checks if any other components depend on this one and throws if so.
     * This prevents removing components that are dependencies of others. Dependents whose
     * dependencies are {@linkplain LifecycleComponent#dependenciesAreOrderingOnly() ordering-only}
     * (shutdown-ordering hints over a dynamic set, e.g. {@code RecoveryIntegrationAdapter}) do
     * not block removal — they tolerate dependencies vanishing at any time (RDR-021 S3).
     *
     * @param componentName the name of the component to stop and remove
     * @throws LifecycleException if other components depend on this one
     */
    public void stopAndUnregister(String componentName) {
        checkReentrancy();
        inCoordinatorCall.set(true);
        try {
            var component = components.get(componentName);
            if (component == null) {
                log.debug("Component {} not found - no-op", componentName);
                return;
            }

            // CRITICAL: Check if any component depends on this one
            for (var comp : components.values()) {
                if (!comp.dependenciesAreOrderingOnly() && comp.dependencies().contains(componentName)) {
                    throw new LifecycleException(
                        "Cannot remove " + componentName + " - " + comp.name() + " depends on it");
                }
            }

            // Stop component if it's running
            // FIX Luciferase-3f3o: Synchronize on component to prevent state-change race
            // Luciferase-ucks: Use coordinator-managed per-component lock instead of synchronizing on external component
            var lock = getComponentLock(componentName);
            lock.writeLock().lock();
            try {
                var state = component.getState();
                // FIX Luciferase-vt8d: Defensive null check for contract violation
                if (state == null) {
                    throw new LifecycleException(
                        "Component " + componentName + " violated contract: getState() returned null");
                }

                // STARTING state: registerAndStart() uses .join() which blocks until
                // component reaches RUNNING or FAILED, so STARTING is transient and
                // rarely observed here. If encountered, treat as CREATED/STOPPED.
                if (state == LifecycleState.RUNNING) {
                    // FIX Issue #3 (Luciferase-7q6q): Only unregister on successful stop
                    // Previous: component removed even if stop() failed
                    try {
                        component.stop()
                            .orTimeout(5, TimeUnit.SECONDS)
                            .join();
                        states.put(componentName, component.getState());
                        log.debug("Stopped component: {}", componentName);
                    } catch (Exception e) {
                        // Distinguish timeout from other errors for better diagnostics
                        if (e instanceof java.util.concurrent.TimeoutException ||
                            (e.getCause() instanceof java.util.concurrent.TimeoutException)) {
                            log.error("Component {} stop timed out after 5s, keeping in coordinator",
                                      componentName, e);
                        } else {
                            log.error("Component {} stop failed with exception, keeping in coordinator",
                                      componentName, e);
                        }
                        states.put(componentName, LifecycleState.FAILED);
                        throw new LifecycleException("Cannot unregister component that failed to stop", e);
                    }
                }
                // STOPPED/CREATED/FAILED: Just remove without stop

                // Unregister the component (only reached if stop succeeded or component wasn't running)
                components.remove(componentName);
                states.remove(componentName);
                log.debug("Unregistered component: {}", componentName);
            } finally {
                lock.writeLock().unlock();
                // Clean up lock after component removal
                componentLocks.remove(componentName);
            }
        } finally {
            inCoordinatorCall.set(false);
        }
    }

    /**
     * Start all registered components in dependency order.
     * <p>
     * Uses Kahn's algorithm to compute layers, starts each layer in parallel.
     * If any component fails, stops the startup process and throws exception.
     * <p>
     * Idempotent: If already started, returns immediately.
     *
     * @throws LifecycleException if circular dependency detected or component fails to start
     */
    public void start() {
        checkReentrancy();
        inCoordinatorCall.set(true);
        try {
            // Idempotent: already started
            if (!isStarted.compareAndSet(false, true)) {
                log.debug("start() called but already started - idempotent no-op");
                return;
            }

            log.info("Starting lifecycle coordinator with {} components", components.size());
            // Compute dependency layers using Kahn's algorithm
            var layers = computeLayers();

            // Start each layer sequentially (0→N)
            for (int i = 0; i < layers.size(); i++) {
                var layer = layers.get(i);
                log.debug("Starting layer {} with {} components: {}", i, layer.size(), layer);

                // Start all components in this layer in parallel
                // FIX Luciferase-g4ww: Skip components already starting/running to avoid double-start race
                // Each name is resolved ONCE: a component unregistered after computeLayers() is skipped, not
                // dereferenced as null (Luciferase-8znoq.75, Luciferase-uxsji: the filter and the map each read the map)
                var futures = layer.stream()
                                   .map(name -> Map.entry(name, Optional.ofNullable(components.get(name))))
                                   .filter(entry -> entry.getValue().isPresent())
                                   .map(entry -> Map.entry(entry.getKey(), entry.getValue().get()))
                                   .filter(entry -> {
                                       var state = entry.getValue().getState();
                                       // Only start components in CREATED, STOPPED, or FAILED state
                                       // FAILED allows retry, STARTING/RUNNING skipped to prevent double-start
                                       return state == LifecycleState.CREATED ||
                                              state == LifecycleState.STOPPED ||
                                              state == LifecycleState.FAILED;
                                   })
                                   .map(entry -> {
                                       var name = entry.getKey();
                                       var component = entry.getValue();
                                       try {
                                           return component.start()
                                                           .whenComplete((v, ex) -> {
                                                               if (ex != null) {
                                                                   log.error("Component {} failed to start", name, ex);
                                                                   states.put(name, LifecycleState.FAILED);
                                                               } else {
                                                                   states.put(name, component.getState());
                                                               }
                                                           });
                                       } catch (Exception e) {
                                           // TOCTOU race: filter() checked CREATED but by the time start() is
                                           // called here, registerAndStart() on another thread has advanced
                                           // the state to STARTING or RUNNING. Treat as "already being started"
                                           // rather than a fatal failure so the layer continues normally.
                                           var stateNow = component.getState();
                                           if (stateNow == LifecycleState.STARTING || stateNow == LifecycleState.RUNNING) {
                                               log.debug("Component {} already in state {} (concurrent registerAndStart), skipping",
                                                         name, stateNow);
                                               return CompletableFuture.completedFuture(null);
                                           }
                                           log.error("Exception starting component {}", name, e);
                                           states.put(name, LifecycleState.FAILED);
                                           return CompletableFuture.<Void>failedFuture(e);
                                       }
                                   })
                                   .toList();

                // Wait for all components in this layer to complete (with timeout)
                try {
                    // Configurable timeout per component, capped at 5 minutes to prevent overflow
                    var layerTimeout = Math.min(layer.size() * componentTimeoutMs, MAX_LAYER_TIMEOUT_MS);
                    CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                        .orTimeout(layerTimeout, TimeUnit.MILLISECONDS)
                        .join();
                } catch (Exception e) {
                    isStarted.set(false); // Reset on failure
                    log.error("Startup failed at layer {}, rolling back {} previously started layers", i, i);

                    // Track rollback failures for complete error reporting
                    // Fix for Luciferase-b8al: report which components failed rollback
                    java.util.List<String> rollbackFailures = new java.util.ArrayList<>();

                    // Rollback: Stop already-started layers in reverse order
                    for (int rollback = i - 1; rollback >= 0; rollback--) {
                        var rollbackLayer = layers.get(rollback);
                        log.info("Rolling back layer {}: {}", rollback, rollbackLayer);
                        try {
                            stopLayer(rollbackLayer, 5000); // 5s timeout per layer rollback

                            // Force states map update after layer rollback to ensure test visibility
                            for (String compName : rollbackLayer) {
                                var comp = components.get(compName);
                                if (comp != null) {
                                    states.put(compName, comp.getState());
                                }
                            }
                        } catch (Exception rollbackError) {
                            String failure = String.format("Layer %d (%s): %s",
                                rollback,
                                String.join(", ", rollbackLayer),
                                rollbackError.getMessage()
                            );
                            rollbackFailures.add(failure);
                            log.error("Rollback failed for layer {}", rollback, rollbackError);
                            // Continue with remaining rollback despite error
                        }
                    }

                    // Include rollback failures in exception for complete error context
                    String errorMsg = "Failed to start layer " + i + ": " + layer;
                    if (!rollbackFailures.isEmpty()) {
                        errorMsg += "; Rollback also failed: " + String.join("; ", rollbackFailures);
                    }
                    throw new LifecycleException(errorMsg, e);
                }
            }

            log.info("All components started successfully");

        } catch (LifecycleException e) {
            isStarted.set(false);
            throw e;
        } catch (Exception e) {
            isStarted.set(false);
            throw new LifecycleException("Unexpected error during startup", e);
        } finally {
            inCoordinatorCall.set(false);
        }
    }

    /**
     * Stop all registered components in reverse dependency order.
     * <p>
     * Processes layers N→0 sequentially, components within layer in parallel.
     * Gracefully handles timeouts - continues with remaining components.
     * <p>
     * Idempotent: If already stopped, returns immediately.
     *
     * @param timeoutMs total timeout in milliseconds for entire shutdown
     * @throws LifecycleException if shutdown fails
     */
    public void stop(long timeoutMs) {
        checkReentrancy();
        inCoordinatorCall.set(true);
        try {
            // Idempotent: already stopped
            if (!isStarted.compareAndSet(true, false)) {
                log.debug("stop() called but already stopped - idempotent no-op");
                return;
            }

            log.info("Stopping lifecycle coordinator with {} components, timeout: {}ms", components.size(), timeoutMs);
            // Phase 4: Wait for Fireflies view stability (if configured)
            if (viewStabilityGate != null) {
                log.debug("Waiting for Fireflies view stability before shutdown");
                try {
                    viewStabilityGate.awaitStability()
                        .get(5, TimeUnit.SECONDS);  // 5s timeout for view stability
                    log.info("View stable, proceeding with shutdown");
                } catch (java.util.concurrent.TimeoutException e) {
                    log.warn("View stability timeout after 5s, proceeding with shutdown anyway (graceful degradation)");
                } catch (Exception e) {
                    log.warn("View stability check failed, proceeding with shutdown anyway", e);
                }
            }

            // Compute dependency layers
            var layers = computeLayers();

            // Luciferase-43bat: budget per LAYER, not per component. Layers are bounded by dependency depth
            // (~3-4), NOT by component count, so a per-layer budget is k-independent — at scale all bubbles
            // collapse into one layer and each gets the whole layer's wall-clock budget rather than
            // timeoutMs/totalComponents (which collapsed to tens of ms at k=100). A rolling deadline hands the
            // unused slack from fast layers down to slower lower layers.
            long deadlineNanos = clock.nanoTime() + timeoutMs * 1_000_000L;
            int layersRemaining = layers.size();

            // Stop each layer sequentially in reverse order (N→0)
            for (int i = layers.size() - 1; i >= 0; i--) {
                var layer = layers.get(i);
                long remainingMs = Math.max(0L, (deadlineNanos - clock.nanoTime()) / 1_000_000L);
                long layerBudgetMs = computeLayerBudgetMs(remainingMs, layersRemaining);
                layersRemaining--;
                log.debug("Stopping layer {} with {} components (budget {}ms): {}", i, layer.size(), layerBudgetMs,
                          layer);

                // Stop all running components in this layer in parallel. No per-component orTimeout: the layer
                // barrier below carries the single budget so a slow component is surfaced, not starved of an
                // absurdly small slice. Name↔future correlation lets the barrier name any straggler.
                var inFlight = new LinkedHashMap<String, CompletableFuture<Void>>();
                for (var name : layer) {
                    if (states.get(name) != LifecycleState.RUNNING) {
                        continue;
                    }
                    var component = components.get(name);
                    if (component == null) {
                        // unregistered while the stop was running
                        continue;
                    }
                    try {
                        inFlight.put(name, component.stop()
                                                    .whenComplete((v, ex) -> {
                                                        if (ex != null) {
                                                            log.warn("Component {} stop error", name, ex);
                                                            // Don't set FAILED - allow graceful continuation
                                                        } else {
                                                            recordStopState(name, component);
                                                        }
                                                    })
                                                    .exceptionally(ex -> null)); // graceful degradation
                    } catch (Exception e) {
                        log.error("Exception stopping component {}", name, e);
                        inFlight.put(name, CompletableFuture.completedFuture(null));
                    }
                }

                if (inFlight.isEmpty()) {
                    continue;
                }

                // Honest barrier: wait up to the layer budget for ALL components, then proceed. orTimeout fires
                // on the aggregate (not per component); a straggler keeps stopping in the background — but the
                // overrun is now bounded and surfaced rather than silently starved. Interrupting stragglers is
                // out of scope (Luciferase-ut59r); the WAL-truncation data-loss seam is independently defended by
                // PersistenceManagerAdapter's clean-shutdown gate (Luciferase-n6jrh.2).
                var barrier = CompletableFuture.allOf(inFlight.values().toArray(new CompletableFuture[0]));
                boolean timedOut;
                if (layerBudgetMs <= 0) {
                    // No budget remaining: do not schedule a timeout, just record whatever has not completed.
                    timedOut = !barrier.isDone();
                } else {
                    timedOut = false;
                    try {
                        barrier.orTimeout(layerBudgetMs, TimeUnit.MILLISECONDS).join();
                    } catch (Exception e) {
                        var cause = (e instanceof java.util.concurrent.CompletionException) ? e.getCause() : e;
                        if (cause instanceof java.util.concurrent.TimeoutException) {
                            timedOut = true;
                        } else {
                            // Defensive: every component future is wrapped .exceptionally(ex -> null), so the only
                            // EXPECTED exceptional completion of the barrier is orTimeout's TimeoutException above.
                            // Anything else (e.g. an external cancellation) is unexpected — log rather than swallow.
                            log.warn("Layer {} stop encountered an unexpected error (continuing with remaining "
                                     + "layers)", i, e);
                        }
                    }
                }
                if (timedOut) {
                    var stragglers = inFlight.entrySet().stream()
                                             .filter(en -> !en.getValue().isDone())
                                             .map(Map.Entry::getKey)
                                             .toList();
                    log.error("Layer {} shutdown budget of {}ms exhausted — {} component(s) still stopping in the "
                              + "background: {}", i, layerBudgetMs, stragglers.size(), stragglers);
                }
            }

            log.info("All components stopped");

        } catch (Exception e) {
            throw new LifecycleException("Unexpected error during shutdown", e);
        } finally {
            inCoordinatorCall.set(false);
        }
    }

    /**
     * Live view of registered component names, for dynamic dependency resolution (RDR-021 S3).
     * <p>
     * Package-private by design: the only sanctioned production caller is
     * {@link RecoveryIntegrationAdapter#dependencies()}, which is invoked from inside
     * {@code computeLayers()} while {@code inCoordinatorCall} is set — it must therefore be a
     * plain map read with <b>no</b> {@code checkReentrancy()} guard and must never call back
     * into a public coordinator method. Do NOT widen visibility.
     *
     * @return the live key set of registered components (weakly-consistent concurrent view)
     */
    java.util.Set<String> componentNames() {
        return components.keySet();
    }

    /**
     * Get the current lifecycle state of a component.
     *
     * @param componentName the component name
     * @return current state, or null if component not registered
     */
    public LifecycleState getState(String componentName) {
        checkReentrancy();
        inCoordinatorCall.set(true);
        try {
            return states.get(componentName);
        } finally {
            inCoordinatorCall.set(false);
        }
    }

    /**
     * Compute the wall-clock budget for a single shutdown layer (Luciferase-43bat).
     * <p>
     * Divides the remaining shutdown time by the number of layers still to process — NOT by component count.
     * Components within a layer stop in parallel and share the layer budget, so the result is independent of how
     * many components (e.g. bubbles) the layer holds: at scale, where all bubbles collapse into a single layer,
     * each gets the whole layer budget instead of {@code timeoutMs / totalComponents}. Because it is recomputed
     * from the live remaining time each layer, unused slack from fast layers rolls down to slower lower layers.
     * Clamps to zero for exhausted/negative remaining time or when no layers remain.
     *
     * @param remainingMs     remaining shutdown time in milliseconds
     * @param layersRemaining number of layers still to stop, including the current one
     * @return per-layer budget in milliseconds, always ≥ 0
     */
    static long computeLayerBudgetMs(long remainingMs, int layersRemaining) {
        if (layersRemaining <= 0 || remainingMs <= 0) {
            return 0L;
        }
        return remainingMs / layersRemaining;
    }

    /**
     * Compute dependency layers using Kahn's topological sort algorithm.
     * <p>
     * Algorithm:
     * <ol>
     *   <li>Count in-degrees (number of dependencies per component)</li>
     *   <li>Queue components with 0 in-degree (Layer 0 - no dependencies)</li>
     *   <li>Process each layer:
     *     <ul>
     *       <li>Dequeue all components at current layer</li>
     *       <li>Add to result layer</li>
     *       <li>Decrement in-degree of their dependents</li>
     *       <li>Enqueue dependents with 0 in-degree (next layer)</li>
     *     </ul>
     *   </li>
     *   <li>If components remain with non-zero in-degree → circular dependency</li>
     * </ol>
     *
     * @return list of layers, each layer is a list of component names
     * @throws LifecycleException if circular dependency detected
     */
    // Package-private (was private) so layering tests can assert the computed dependency
    // grouping directly without driving a full start() (RDR-017 P0, Luciferase-vhhu0).
    List<List<String>> computeLayers() {
        var layers = new ArrayList<List<String>>();

        // Build in-degree map (count of dependencies for each component)
        var inDegree = new HashMap<String, Integer>();
        var dependents = new HashMap<String, List<String>>(); // reverse mapping: who depends on me

        for (var component : components.values()) {
            var name = component.name();
            inDegree.putIfAbsent(name, 0);

            for (var depName : component.dependencies()) {
                // Validate dependency exists
                if (!components.containsKey(depName)) {
                    if (component.dependenciesAreOrderingOnly()) {
                        // RDR-021 S3 TOCTOU: an ordering-only (dynamic) dependency can vanish
                        // between the dependencies() snapshot and this check (concurrent
                        // stopAndUnregister during stop()). The vanished component cannot
                        // participate in shutdown ordering anyway — skip it rather than abort
                        // the whole coordinated shutdown.
                        log.debug("Ordering-only dependency {} of {} vanished concurrently - skipping",
                                  depName, name);
                        continue;
                    }
                    throw new LifecycleException(
                    "Component " + name + " depends on non-existent component: " + depName);
                }

                // Increment in-degree for this component
                inDegree.put(name, inDegree.getOrDefault(name, 0) + 1);

                // Track reverse dependency
                dependents.computeIfAbsent(depName, k -> new ArrayList<>()).add(name);
            }
        }

        // Layer 0: Components with no dependencies (in-degree = 0)
        var currentLayer = new ArrayList<String>();
        for (var entry : inDegree.entrySet()) {
            if (entry.getValue() == 0) {
                currentLayer.add(entry.getKey());
            }
        }

        // Process layers using Kahn's algorithm
        var processed = new HashSet<String>();

        while (!currentLayer.isEmpty()) {
            layers.add(new ArrayList<>(currentLayer));
            processed.addAll(currentLayer);

            var nextLayer = new ArrayList<String>();

            // For each component in current layer
            for (var name : currentLayer) {
                // Decrement in-degree of dependents
                var deps = dependents.getOrDefault(name, List.of());
                for (var dependent : deps) {
                    var newInDegree = inDegree.get(dependent) - 1;
                    inDegree.put(dependent, newInDegree);

                    // If in-degree becomes 0, add to next layer
                    if (newInDegree == 0) {
                        nextLayer.add(dependent);
                    }
                }
            }

            currentLayer = nextLayer;
        }

        // Check for circular dependencies. Against the components this computation saw (inDegree), not the live map:
        // a component registered by registerAndStart() while the layers were being computed is not in them, and
        // comparing with the live size made start() fail with a "circular dependency" that did not exist
        if (processed.size() != inDegree.size()) {
            var unprocessed = new ArrayList<String>();
            for (var name : inDegree.keySet()) {
                if (!processed.contains(name)) {
                    unprocessed.add(name);
                }
            }
            throw new LifecycleException("Circular dependency detected among components: " + unprocessed);
        }

        log.debug("Computed {} layers: {}", layers.size(), layers);
        return layers;
    }

    /**
     * Stop all components in a single layer.
     * <p>
     * Helper method for rollback during startup failures.
     * Gracefully handles errors in individual component stops - logs and continues.
     *
     * @param layer list of component names to stop
     * @param timeoutMs timeout for the entire layer
     */
    private void stopLayer(List<String> layer, long timeoutMs) {
        var perComponentTimeout = layer.isEmpty() ? timeoutMs : timeoutMs / layer.size();

        // Luciferase-ucks: Use coordinator-managed per-component locks instead of synchronizing on external components
        var componentsToStop = layer.stream()
            .map(name -> components.get(name))
            .filter(Objects::nonNull)
            .filter(comp -> {
                var lock = getComponentLock(comp.name());
                lock.readLock().lock();  // Read lock sufficient for state check
                try {
                    var state = comp.getState();
                    // During rollback, stop components that are STARTING or RUNNING
                    return state == LifecycleState.STARTING || state == LifecycleState.RUNNING;
                } finally {
                    lock.readLock().unlock();
                }
            })
            .toList();

        var futures = componentsToStop.stream()
            .map(comp -> comp.stop()
                .orTimeout(perComponentTimeout, TimeUnit.MILLISECONDS)
                .exceptionally(ex -> {
                    log.warn("Component {} stop failed during rollback: {}", comp.name(), ex.getMessage());
                    return null;
                }))
            .toList();

        try {
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
            // Update states immediately - components use volatile/atomic per contract
            for (var comp : componentsToStop) {
                recordStopState(comp.name(), comp);
            }
        } catch (Exception e) {
            log.warn("stopLayer encountered errors (continuing)", e);
        }
    }

    /**
     * Record a stopped component's state, unless it was unregistered while the stop ran: writing it then would
     * leave a state for a component the coordinator no longer holds.
     */
    private void recordStopState(String name, LifecycleComponent component) {
        var state = component.getState();   // outside the map's compute: it is the component's code
        states.computeIfPresent(name, (n, recorded) -> components.get(n) == component ? state : recorded);
    }
}
