/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.bubble;

import com.hellblazer.luciferase.simulation.behavior.CompositeEntityBehavior;
import com.hellblazer.luciferase.simulation.behavior.EntityBehavior;
import com.hellblazer.luciferase.simulation.behavior.FlockingBehavior;
import com.hellblazer.luciferase.simulation.config.SimulationMetrics;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.tick.ControllerThreads;
import com.hellblazer.luciferase.simulation.tick.ControllerTime;
import com.hellblazer.luciferase.simulation.tick.EventChain;
import com.hellblazer.primeMover.annotations.Entity;
import com.hellblazer.primeMover.annotations.NonEvent;
import com.hellblazer.primeMover.api.Event;
import com.hellblazer.primeMover.api.EventListener;
import com.hellblazer.primeMover.api.Kronos;
import com.hellblazer.primeMover.runtime.Kairos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

/**
 * Prime-Mover event-driven simulation bubble.
 * <p>
 * Replaces timer-based SimulationLoop with @Entity physicsTick() events.
 * Uses the proven VolumeAnimator.AnimationFrame pattern: inner @Entity class
 * with Kronos.sleep() timing and recursive event scheduling.
 * <p>
 * <b>Pattern</b>:
 * <ul>
 *   <li>Orchestrator class (SimulationBubble) with inner @Entity class</li>
 *   <li>Inner class (SimulationBubbleEntity) has physicsTick() event method</li>
 *   <li>Kronos.sleep() for timing, recursive this.physicsTick() for scheduling</li>
 *   <li>@NonEvent on all getter methods</li>
 * </ul>
 * <p>
 * <b>Threading</b>: Single-threaded per bubble in Prime-Mover event loop.
 * <p>
 * <b>Clock Sources</b>:
 * <ul>
 *   <li>Local Clock interface: for deterministic testing (millis/nanos)</li>
 *   <li>Kronos.sleep(): for Prime-Mover event scheduling</li>
 * </ul>
 * <p>
 * <b>Performance Targets</b>:
 * <ul>
 *   <li>TPS: >= 94 TPS (Phase 7A baseline)</li>
 *   <li>Latency p99: < 40ms per tick</li>
 *   <li>Memory: No unbounded growth</li>
 * </ul>
 *
 * <p>
 * <b>Controller scope</b>: a bubble has one Prime-Mover {@code RealTimeController} for its life. It runs from the first
 * {@link #start()} to {@link #shutdown()}; {@link #stop()} leaves it running with nothing to do, because one stopped
 * and started again with {@code start()} begins its clock at zero, and would hold the next tick back until that clock
 * reached the tick's time. {@code Kairos.setController} is thread-local, so {@link #start()} binds the controller to
 * the calling thread only while it posts the first tick and puts the caller's binding back; later ticks are posted from
 * the controller's own thread. Several simulations can be built and started on one thread.
 * <p>
 * <b>Stopping</b>: {@link #stop()} waits up to two seconds for the tick in flight (not at all when called from a tick);
 * two ticks never run at once, also across a restart. A restart takes up the controller's time where it would stand had
 * the ticks not stopped ({@link ControllerTime}): that time never goes back, and the ticks of the time stood stopped are
 * not run. {@link #shutdown()} is final.
 *
 * @author hal.hildebrand
 * @see com.hellblazer.luciferase.simulation.loop.SimulationLoop
 * @see com.hellblazer.luciferase.simulation.animation.VolumeAnimator.AnimationFrame
 */
public class SimulationBubble {

    private static final Logger log = LoggerFactory.getLogger(SimulationBubble.class);

    private final RefusedMoveLog refusedPositions = new RefusedMoveLog();

    /**
     * Default tick rate: 60 ticks per second (16.67ms per tick).
     * Matches SimulationLoop.DEFAULT_TICK_INTERVAL_MS for compatibility.
     */
    public static final long DEFAULT_TICK_INTERVAL_MS = 16;

    /**
     * Cleanup frequency: every 30 seconds at 60fps (1800 ticks).
     * Matches SimulationLoop.CLEANUP_INTERVAL_TICKS for consistency.
     */
    private static final long CLEANUP_INTERVAL_TICKS = 1800;

    /**
     * Logging interval: every 10 seconds at 60fps (600 ticks).
     */
    private static final long LOG_INTERVAL_TICKS = 600;

    private final EnhancedBubble           bubble;
    private final EntityBehavior           behavior;
    private final WorldBounds              worldBounds;
    private final com.hellblazer.primeMover.controllers.RealTimeController controller;
    private final SimulationBubbleEntity   entity;
    private final Clock                    wallClock;   // the time the controller runs on
    private final ControllerTime           controllerTime;
    // The simulated time the run's latest tick was posted at. The controller's own time does not say: an event of a
    // caller's own moves it back to now while the tick is still queued
    private volatile long                  nextTickAt;
    private final ReentrantLock            tickLock = new ReentrantLock(); // held over the work of every tick
    private       boolean                  shutDown;    // guarded by this: shutdown() was called
    private       volatile Clock           clock = Clock.system();
    private       volatile boolean         running = false;
    private       volatile EventChain      chain;       // the ticks of the last start()
    private final AtomicReference<Event>   evaluating = new AtomicReference<>(); // the event being evaluated
    private final ControllerThreads        controllerThreads;
    private       volatile Duration        stopWait = Duration.ofSeconds(2);
    private       volatile Consumer<com.hellblazer.primeMover.controllers.RealTimeController> controllerStop =
    com.hellblazer.primeMover.controllers.RealTimeController::stop;
    private final Map<String, Vector3f>    velocities = new ConcurrentHashMap<>();
    private final SimulationMetrics        metrics = new SimulationMetrics();

    /**
     * Create a simulation bubble with default tick rate and world bounds.
     *
     * @param bubble   The bubble to simulate
     * @param behavior The behavior to apply to all entities
     */
    public SimulationBubble(EnhancedBubble bubble, EntityBehavior behavior) {
        this(bubble, behavior, DEFAULT_TICK_INTERVAL_MS, WorldBounds.DEFAULT);
    }

    /**
     * Create a simulation bubble with custom tick rate.
     *
     * @param bubble         The bubble to simulate
     * @param behavior       The behavior to apply to all entities
     * @param tickIntervalMs Milliseconds between ticks
     */
    public SimulationBubble(EnhancedBubble bubble, EntityBehavior behavior, long tickIntervalMs) {
        this(bubble, behavior, tickIntervalMs, WorldBounds.DEFAULT);
    }

    /**
     * Create a simulation bubble with full customization.
     *
     * @param bubble         The bubble to simulate
     * @param behavior       The behavior to apply to all entities
     * @param tickIntervalMs Milliseconds between ticks
     * @param worldBounds    World boundary configuration
     */
    public SimulationBubble(EnhancedBubble bubble, EntityBehavior behavior,
                            long tickIntervalMs, WorldBounds worldBounds) {
        this(bubble, behavior, tickIntervalMs, worldBounds, Clock.system());
    }

    /**
     * Create a simulation bubble that paces its controller by a clock of the caller's.
     *
     * @param bubble         The bubble to simulate
     * @param behavior       The behavior to apply to all entities
     * @param tickIntervalMs Milliseconds between ticks
     * @param worldBounds    World boundary configuration
     * @param wallClock      The time the controller's simulated time is held against. Prime-Mover reads
     *                       {@code System.nanoTime()} itself to decide when an event falls due, so this clock's
     *                       {@code nanoTime()} must advance with it; {@link Clock#system()} unless a test offsets it.
     *                       {@link #setClock(Clock)} is a different clock, which times ticks for the metrics
     */
    public SimulationBubble(EnhancedBubble bubble, EntityBehavior behavior,
                            long tickIntervalMs, WorldBounds worldBounds, Clock wallClock) {
        if (bubble == null) {
            throw new IllegalArgumentException("Bubble cannot be null");
        }
        if (behavior == null) {
            throw new IllegalArgumentException("Behavior cannot be null");
        }
        if (tickIntervalMs <= 0) {
            throw new IllegalArgumentException("Tick interval must be positive");
        }
        if (worldBounds == null) {
            throw new IllegalArgumentException("World bounds cannot be null");
        }

        this.bubble = bubble;
        this.behavior = behavior;
        this.worldBounds = worldBounds;
        this.wallClock = Objects.requireNonNull(wallClock, "wallClock");
        this.controllerTime = new ControllerTime(wallClock);
        this.controller = new com.hellblazer.primeMover.controllers.RealTimeController("SimBubble-" + bubble.id());
        this.entity = new SimulationBubbleEntity(tickIntervalMs);
        this.controllerThreads = ControllerThreads.of(controller);
        watchEvents();

        log.debug("Created SimulationBubble: bubble={}, tickIntervalMs={}, worldBounds={}",
                  bubble.id(), tickIntervalMs, worldBounds);
    }

    /**
     * Keep {@link #evaluating}. The event is kept rather than a flag: an event that closes its controller is still
     * running when the blocked events have failed, and theirs must not clear it.
     */
    private void watchEvents() {
        controller.addEventListener(new EventListener() {
            @Override
            public void started(Event event, long time) {
                evaluating.set(event);
            }

            @Override
            public void resumed(Event event, long time) {
                evaluating.set(event);
            }

            @Override
            public void blocked(Event event, Event on, long time) {
                evaluating.compareAndSet(event, null);
            }

            @Override
            public void ended(Event event, long time) {
                evaluating.compareAndSet(event, null);
            }

            @Override
            public void failed(Event event, Throwable failure, long time) {
                evaluating.compareAndSet(event, null);
            }
        });
    }

    /**
     * Set the clock for deterministic testing.
     *
     * @param clock Clock instance to use
     */
    public void setClock(Clock clock) {
        this.clock = clock;
    }

    /**
     * Start the simulation bubble.
     * Triggers the initial physicsTick() event, and starts the Prime-Mover controller on the first call. Does nothing
     * if the simulation is already running. A tick that threw schedules no next one, so a start() after it begins a new
     * run.
     * <p>
     * A restart within one tick interval of the last tick runs its first tick only when the stopped run's next one
     * would have fallen due: up to one interval late.
     *
     * @throws IllegalStateException after {@link #shutdown()}
     */
    public synchronized void start() {
        if (shutDown) {
            throw new IllegalStateException("SimulationBubble has been shut down");
        }
        if (running) {
            if (!chain.hasFailed()) {
                return;
            }
            log.warn("A tick of the last run threw: starting a new run");
        }
        running = true;
        var run = new EventChain(controller::getTotalEvents, controllerThreads::isCurrent, wallClock);
        chain = run;

        // The event goes to the controller bound to the posting thread, which belongs to the caller
        var previous = Kairos.queryController();
        Kairos.setController(controller);
        try {
            nextTickAt = controller.getCurrentTime();
            entity.physicsTick(run);
        } finally {
            Kairos.setController(previous);
        }

        controller.start(); // does nothing while it runs, which is until shutdown()
        log.info("Simulation started: {} entities", bubble.entityCount());
    }

    /**
     * Stop the simulation bubble. A tick in flight completes, and this returns after it has, waiting up to two seconds;
     * an interrupt does not cut the wait short. A tick that takes longer, or a call made from within a tick, is not
     * waited for; it schedules nothing after itself. The controller runs on, idle, for the next {@link #start()};
     * {@link #shutdown()} stops it.
     */
    public void stop() {
        synchronized (this) {
            running = false;
            if (chain != null) {
                chain.stop();
            }
        }
        // Waited for outside the monitor: the tick in flight may itself call into this object
        EventChain.awaitRelease(tickLock, stopWait, wallClock);
        log.info("Simulation stopped after {} ticks", entity.getTickCount());
    }

    /** Package-private seam: how long {@link #stop()} waits for the tick in flight. */
    void setStopWaitForTesting(Duration wait) {
        stopWait = wait;
    }

    /** Package-private seam: the lock every tick holds over its work, so that a test can hold a tick before it. */
    ReentrantLock tickLockForTesting() {
        return tickLock;
    }

    /** Package-private seam: how a controller is stopped, so that a test can see when it is. */
    void setControllerStopForTesting(Consumer<com.hellblazer.primeMover.controllers.RealTimeController> stop) {
        controllerStop = stop;
    }

    /**
     * Stop the simulation for good and release resources: {@link #start()} throws from here on.
     * <p>
     * The controller is stopped while no tick is being evaluated, as its {@code stop()} does not wait for one
     * ({@link EventChain}): once the stopped run's last tick has been evaluated, or while no event is being evaluated
     * and the queued tick is not due for more than a second, which the stop then drops. This waits up
     * to two seconds for the first, after {@link #stop()} has waited up to two seconds for a tick in flight. Where
     * neither holds by then, as with a tick interval of a few seconds or a tick still running, a thread of its own
     * stops the controller when one does.
     * <p>
     * Called from within a tick, this leaves all of that to another thread. Called on a thread the controller's events
     * run on, from another of its events or a listener callback made there, it does not wait: it stops the controller
     * at once if one of the two holds already, and leaves it to a thread of its own otherwise. Within an event the
     * second cannot hold, that event being evaluated; in a listener's ended, failed or blocked callback it can. A
     * listener callback made on another thread, as posted and cancelled are when that thread posts or cancels, waits as
     * any other caller does. So does an event of another controller which holds this one without being on one of its
     * threads ({@link ControllerThreads} has the cases): up to two seconds, or about four where the event of this
     * controller that waits for it is itself a tick of this bubble, which both waits above then run out on.
     * <p>
     * Releases the EnhancedBubble's ghost coordinator and owned controller via bubble.close().
     * EnhancedBubble.close() is idempotent; safe to call even if caller also closes the bubble.
     */
    public void shutdown() {
        synchronized (this) {
            shutDown = true;
        }
        stop();
        if (tickLock.isHeldByCurrentThread()) {
            // the calling tick cannot wait for itself
            Thread.ofVirtual().name("SimBubble-stop-" + bubble.id()).start(this::stopController);
        } else {
            stopController();
        }
        bubble.close();
    }

    /** Stop the controller while no tick is being evaluated ({@link EventChain}), now or from a thread that waits. */
    private void stopController() {
        var ending = chain;
        if (ending == null || nextTickFarOff() || ending.awaitEnd(stopWait) || nextTickFarOff()) {
            controllerStop.accept(controller);
            return;
        }
        Thread.ofVirtual().name("SimBubble-stop-" + bubble.id()).start(() -> {
            while (!ending.hasEnded() && !nextTickFarOff()) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
            }
            controllerStop.accept(controller);
        });
    }

    /**
     * Whether no event is being evaluated and the stopped run's queued tick is over a second off, as with a long tick
     * interval, so that stopping the controller drops that tick and leaves none running.
     */
    private boolean nextTickFarOff() {
        return evaluating.get() == null && controllerTime.until(nextTickAt) > TimeUnit.SECONDS.toNanos(1);
    }

    /**
     * Whether the simulation is running: true from {@link #start()} until {@link #stop()} or {@link #shutdown()}. A tick
     * that throws ends the run, so this is false from then on, until {@link #start()} begins another.
     *
     * @return true if running
     */
    @NonEvent
    public boolean isRunning() {
        var run = chain;
        return running && run != null && !run.hasFailed();
    }

    /**
     * Get the total tick count.
     *
     * @return Number of ticks executed
     */
    @NonEvent
    public long getTickCount() {
        return entity.getTickCount();
    }

    /**
     * Get the bubble being simulated.
     *
     * @return EnhancedBubble
     */
    @NonEvent
    public EnhancedBubble getBubble() {
        return bubble;
    }

    /**
     * Get the behavior being used.
     *
     * @return EntityBehavior
     */
    @NonEvent
    public EntityBehavior getBehavior() {
        return behavior;
    }

    /**
     * Get the world bounds configuration.
     *
     * @return WorldBounds
     */
    @NonEvent
    public WorldBounds getWorldBounds() {
        return worldBounds;
    }

    /**
     * Get simulation metrics.
     *
     * @return SimulationMetrics
     */
    @NonEvent
    public SimulationMetrics getMetrics() {
        return metrics;
    }

    /**
     * Get the bubble's Prime-Mover controller, the same one for its life. A caller does not stop it: {@link #shutdown()}
     * does. A stop drops the queued tick, and a later {@code start()} begins the controller's clock at zero.
     *
     * @return RealTimeController
     */
    @NonEvent
    public com.hellblazer.primeMover.controllers.RealTimeController getController() {
        return controller;
    }

    /** How many entity moves the bubble's store has refused since this simulation was created. */
    long refusedPositionCount() {
        return refusedPositions.total();
    }

    /**
     * Clean up velocity entries for entities that no longer exist.
     * <p>
     * This prevents memory leaks in long-running simulations where entities
     * are dynamically added and removed. Called automatically every
     * {@link #CLEANUP_INTERVAL_TICKS} ticks by {@link SimulationBubbleEntity#physicsTick()}.
     * <p>
     * Complexity: O(n) where n = number of velocity entries.
     * Thread-safe: Uses ConcurrentHashMap.keySet().retainAll().
     */
    void cleanupRemovedEntities() {
        var activeIds = bubble.getAllEntityRecords().stream()
            .map(EnhancedBubble.EntityRecord::id)
            .collect(java.util.stream.Collectors.toSet());

        int beforeSize = velocities.size();
        velocities.keySet().retainAll(activeIds);
        int afterSize = velocities.size();

        if (beforeSize != afterSize) {
            log.debug("Cleanup: {} velocities retained, {} removed",
                      afterSize, beforeSize - afterSize);
        }
    }

    /** Number of entities the velocity cache holds an entry for (for tests of {@link #cleanupRemovedEntities()}). */
    int velocityCacheSize() {
        return velocities.size();
    }

    /**
     * Package-private seam: place the timer-driven tick counter, so that a test reaches the cleanup tick
     * ({@link #CLEANUP_INTERVAL_TICKS}) on the first tick of the real timer path instead of after 1800 of them.
     */
    void setTickCountForTesting(long ticks) {
        entity.setTickCountForTesting(ticks);
    }

    /** True when the periodic velocity-cache cleanup runs on this tick: every {@link #CLEANUP_INTERVAL_TICKS} ticks. */
    static boolean cleanupDue(long tickCount) {
        return tickCount > 0 && tickCount % CLEANUP_INTERVAL_TICKS == 0;
    }

    /**
     * Advance the simulation by exactly one physics tick, synchronously.
     * <p>
     * Deterministic test seam: runs the same per-tick work as the Prime-Mover
     * {@code physicsTick()} event (buffer swap, per-entity behavior + integration,
     * metrics) but without {@code Kronos.sleep()}, the wall-clock-driven
     * {@code RealTimeController}, or a {@link com.hellblazer.primeMover.runtime.Kairos}
     * controller binding. Callers drive a fixed number of ticks to obtain
     * reproducible, clock-independent behavior instead of starting the bubble and
     * sleeping. Does not touch the {@code running} flag and never starts the controller.
     * <p>
     * It is not the whole timer-driven event. It does not increment {@link #getTickCount()}, does not
     * emit the periodic log line, and does not run the periodic {@code cleanupRemovedEntities()}
     * (every {@code CLEANUP_INTERVAL_TICKS} ticks). The counter it advances is
     * {@code getMetrics().getTotalTicks()}.
     *
     * @param deltaTime time step in seconds (must be {@code > 0})
     */
    @NonEvent
    public void step(float deltaTime) {
        if (deltaTime <= 0f) {
            throw new IllegalArgumentException("deltaTime must be positive, got: " + deltaTime);
        }
        // performPhysicsTick already performs the velocity-buffer swap before integration.
        performPhysicsTick(deltaTime);
    }

    /**
     * Perform a single physics tick.
     * <p>
     * This method is called from SimulationBubbleEntity.physicsTick() and performs
     * all the actual entity behavior simulation work.
     * <p>
     * <b>Shutdown Semantics</b>: Completes the current tick even if {@link #stop()}
     * is called mid-execution. This ensures entities are left in a consistent state
     * without partial updates. The event loop terminates after the current tick completes.
     *
     * @param deltaTime Time step in seconds
     */
    void performPhysicsTick(float deltaTime) {
        long startNs = clock.nanoTime();

        // 1. Swap velocity buffers for behaviors that support it (thread-safe double-buffering)
        if (behavior instanceof FlockingBehavior fb) {
            fb.swapVelocityBuffers();
        } else if (behavior instanceof CompositeEntityBehavior composite) {
            composite.swapVelocityBuffers();
        }

        // 2. Update each entity
        var entities = bubble.getAllEntityRecords();
        for (var entity : entities) {
            var velocity = velocities.computeIfAbsent(entity.id(), k -> new Vector3f());

            // Compute new velocity
            var newVelocity = behavior.computeVelocity(
                entity.id(),
                entity.position(),
                velocity,
                bubble,
                deltaTime
            );

            // Compute new position
            var newPosition = new Point3f(entity.position());
            newPosition.x += newVelocity.x * deltaTime;
            newPosition.y += newVelocity.y * deltaTime;
            newPosition.z += newVelocity.z * deltaTime;

            // Clamp to world bounds
            newPosition.x = worldBounds.clamp(newPosition.x);
            newPosition.y = worldBounds.clamp(newPosition.y);
            newPosition.z = worldBounds.clamp(newPosition.z);

            // Update position in bubble. The store refuses a position it cannot index (NaN, infinite, negative);
            // one refused entity stays where it was and does not stop the tick for the others (Luciferase-bh09s).
            try {
                // With its velocity: a behaviour reads how a neighbour is moving from the neighbour's record.
                bubble.updateEntityPosition(entity.id(), newPosition, newVelocity);
            } catch (IllegalArgumentException refused) {
                var logged = refusedPositions.record(entity.id());
                if (logged != null) {
                    log.warn("Entity {} stays at {}: its new position {} was refused: {} ({}; logged first and every {}th)",
                             entity.id(), entity.position(), newPosition, refused.getMessage(), logged.describe(),
                             RefusedMoveLog.EVERY);
                }
                continue;
            }

            // Store velocity for next tick
            velocities.put(entity.id(), newVelocity);
        }

        // 3. Record metrics
        long frameTimeNs = clock.nanoTime() - startNs;
        bubble.recordFrameTime(frameTimeNs);
        metrics.recordTick(frameTimeNs, entities.size());
    }

    /**
     * Prime-Mover @Entity for physics simulation.
     * <p>
     * Follows VolumeAnimator.AnimationFrame pattern:
     * <ul>
     *   <li>Mutable state for frame/tick tracking</li>
     *   <li>@NonEvent on all getters</li>
     *   <li>physicsTick() as event method</li>
     *   <li>Kronos.sleep() for timing</li>
     *   <li>Recursive this.physicsTick() for continuous execution</li>
     * </ul>
     * <p>
     * Ported logic from SimulationLoop.tick():
     * <ol>
     *   <li>Swap velocity buffers (FlockingBehavior support)</li>
     *   <li>Update each entity (velocity computation, position update, bounds clamping)</li>
     *   <li>Record frame time metrics</li>
     *   <li>Schedule next tick</li>
     * </ol>
     */
    @Entity
    public class SimulationBubbleEntity {
        private final long frameRateNs;
        private       long tickCount = 0;
        private       EventChain ticking;   // the run the last tick belonged to

        public SimulationBubbleEntity(long tickIntervalMs) {
            this.frameRateNs = TimeUnit.NANOSECONDS.convert(tickIntervalMs, TimeUnit.MILLISECONDS);
        }

        @NonEvent
        public long getTickCount() {
            return tickCount;
        }

        @NonEvent
        void setTickCountForTesting(long ticks) {
            tickCount = ticks;
        }

        /**
         * Execute a single physics tick.
         * <p>
         * Prime-Mover event method that drives entity behavior simulation.
         * Delegates to outer class for actual work, manages timing and recursive scheduling.
         * Follows VolumeAnimator.AnimationFrame.track() pattern exactly.
         */
        public void physicsTick(EventChain run) {
            if (!run.enter()) {
                return;
            }
            tickLock.lock();
            try {
                if (run.isStopped()) { // stop() may have returned between enter() and the lock: no work after it
                    run.end();
                    return;
                }
                if (run != ticking) {
                    ticking = run;
                    controllerTime.resume(controller);
                } else {
                    controllerTime.observe(controller);
                }
                tick(run);
            } catch (RuntimeException | Error e) {
                run.fail();
                throw e;
            } finally {
                tickLock.unlock();
            }
        }

        private void tick(EventChain run) {
            tickCount++;
            float deltaTime = frameRateNs / 1_000_000_000.0f;

            // Delegate to outer class for actual physics work
            performPhysicsTick(deltaTime);

            // Periodic maintenance
            if (tickCount > 0) {
                // Log periodically (every 10 seconds at 60fps)
                if (tickCount % LOG_INTERVAL_TICKS == 0) {
                    var entityCount = bubble.entityCount();
                    log.debug("Tick {}: {} entities", tickCount, entityCount);
                }

                // Cleanup removed entities (every 30 seconds at 60fps)
                if (cleanupDue(tickCount)) {
                    cleanupRemovedEntities();
                }
            }

            // Stop rescheduling once the bubble has been stopped, so the entity does not
            // re-queue itself indefinitely.
            if (run.isStopped()) {
                run.end();
                return;
            }

            // Schedule next tick (recursive event scheduling)
            Kronos.sleep(frameRateNs);
            nextTickAt = controller.getCurrentTime();
            this.physicsTick(run);
        }
    }
}
