package com.hellblazer.luciferase.simulation.scheduling;

import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.simulation.tick.ControllerThreads;
import com.hellblazer.luciferase.simulation.tick.ControllerTime;
import com.hellblazer.luciferase.simulation.tick.EventChain;
import com.hellblazer.primeMover.annotations.Entity;
import com.hellblazer.primeMover.annotations.NonEvent;
import com.hellblazer.primeMover.api.Kronos;
import com.hellblazer.primeMover.runtime.Kairos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongConsumer;
import java.util.stream.Collectors;

/**
 * Prime-Mover event-driven bucket scheduler for distributed simulation coordination.
 * <p>
 * Coordinates bucket advancement with checkpointing, neighbor synchronization, and physics processing
 * using event-driven polling instead of blocking waits.
 * <p>
 * BucketScheduler manages the lifecycle of each simulation bucket:
 * <ol>
 *   <li>Create checkpoint for current bucket (rollback safety)</li>
 *   <li>Poll for neighbor synchronization via BucketBarrier (1ms intervals)</li>
 *   <li>Advance bucket counter</li>
 *   <li>Process physics for new bucket</li>
 * </ol>
 * <p>
 * Handles timeout failures gracefully by proceeding with available neighbors after 200ms.
 * <p>
 * <b>Pattern</b>: Inner @Entity class with event-driven polling (follows SimulationBubble pattern)
 * <p>
 * <b>Performance</b>: 1ms polling = 0.1% CPU overhead (1ms / 100ms bucket)
 * <p>
 * Usage:
 * <pre>
 * var scheduler = new BucketScheduler<>(
 *     rollback,
 *     barrier,
 *     bucket -> createCheckpoint(bucket),
 *     bucket -> processPhysics(bucket),
 *     controller
 * );
 *
 * // Start event-driven advancement
 * scheduler.start();
 *
 * // Stop when done
 * scheduler.stop();
 * </pre>
 *
 * @param <ID>      Entity identifier type
 * @param <Content> Entity content type
 * @author hal.hildebrand
 * @see com.hellblazer.luciferase.simulation.bubble.SimulationBubble
 */
public class BucketScheduler<ID extends EntityID, Content> {

    private static final Logger log = LoggerFactory.getLogger(BucketScheduler.class);

    /**
     * Bucket duration in milliseconds (100ms per frame).
     */
    public static final long BUCKET_DURATION_MS = 100;

    /**
     * Result of bucket advancement.
     *
     * @param isSuccess         Whether advancement succeeded (all neighbors ready)
     * @param previousBucket    Bucket number before advancement
     * @param newBucket         Bucket number after advancement
     * @param missingNeighbors  Neighbors that didn't respond (empty if isSuccess)
     */
    public record AdvanceResult(
        boolean isSuccess,
        long previousBucket,
        long newBucket,
        Set<UUID> missingNeighbors
    ) {
        /**
         * Successful advancement with all neighbors.
         */
        public static AdvanceResult success(long previousBucket, long newBucket) {
            return new AdvanceResult(true, previousBucket, newBucket, Set.of());
        }

        /**
         * Advancement with timeout (some neighbors missing).
         */
        public static AdvanceResult timeout(long previousBucket, long newBucket, Set<UUID> missing) {
            return new AdvanceResult(false, previousBucket, newBucket, Set.copyOf(missing));
        }
    }

    private final CausalRollback<ID, Content> rollback;
    private final BucketBarrier barrier;
    private final LongConsumer checkpointCallback;
    private final LongConsumer physicsCallback;
    private final com.hellblazer.primeMover.controllers.RealTimeController controller;
    private final ControllerThreads controllerThreads; // listens until shutdown(); null on the legacy scheduler
    private final BucketSchedulerEntity entity;
    private volatile boolean    running  = false;
    private boolean             shutDown;    // shutdown() was called: the controller is not started again
    private volatile EventChain chain;       // the polls of the last start()
    private volatile Duration   stopWait = Duration.ofSeconds(2);
    private final Clock         wallClock;   // the time the controller runs on; null on the legacy blocking scheduler
    private final ReentrantLock  pollLock = new ReentrantLock(); // held over the work of every poll

    // Pluggable clock for deterministic testing - defaults to system time
    private volatile Clock clock = Clock.system();

    /**
     * Create a bucket scheduler with event-driven advancement.
     *
     * @param rollback            CausalRollback for checkpoint management
     * @param barrier             BucketBarrier for neighbor synchronization
     * @param checkpointCallback  Callback to create checkpoint (called with bucket number)
     * @param physicsCallback     Callback to process physics (called with bucket number)
     * @param controller          Prime-Mover RealTimeController for event scheduling
     */
    public BucketScheduler(
        CausalRollback<ID, Content> rollback,
        BucketBarrier barrier,
        LongConsumer checkpointCallback,
        LongConsumer physicsCallback,
        com.hellblazer.primeMover.controllers.RealTimeController controller
    ) {
        this(rollback, barrier, checkpointCallback, physicsCallback, controller, Clock.system());
    }

    /**
     * Create a bucket scheduler that paces its controller by a clock of the caller's.
     *
     * @param rollback            CausalRollback for checkpoint management
     * @param barrier             BucketBarrier for neighbor synchronization
     * @param checkpointCallback  Callback to create checkpoint (called with bucket number)
     * @param physicsCallback     Callback to process physics (called with bucket number)
     * @param controller          Prime-Mover RealTimeController for event scheduling
     * @param wallClock           The time the controller's simulated time is held against. Prime-Mover reads
     *                            {@code System.nanoTime()} itself to decide when an event falls due, so this clock's
     *                            {@code nanoTime()} must advance with it; {@link Clock#system()} unless a test offsets
     *                            it. {@link #setClock(Clock)} is a different clock, which times the barrier wait
     */
    public BucketScheduler(
        CausalRollback<ID, Content> rollback,
        BucketBarrier barrier,
        LongConsumer checkpointCallback,
        LongConsumer physicsCallback,
        com.hellblazer.primeMover.controllers.RealTimeController controller,
        Clock wallClock
    ) {
        if (rollback == null) {
            throw new IllegalArgumentException("Rollback cannot be null");
        }
        if (barrier == null) {
            throw new IllegalArgumentException("Barrier cannot be null");
        }
        if (checkpointCallback == null) {
            throw new IllegalArgumentException("Checkpoint callback cannot be null");
        }
        if (physicsCallback == null) {
            throw new IllegalArgumentException("Physics callback cannot be null");
        }
        if (controller == null) {
            throw new IllegalArgumentException("Controller cannot be null");
        }

        this.rollback = rollback;
        this.barrier = barrier;
        this.checkpointCallback = checkpointCallback;
        this.physicsCallback = physicsCallback;
        this.controller = controller;
        this.controllerThreads = ControllerThreads.of(controller);
        this.wallClock = Objects.requireNonNull(wallClock, "wallClock");
        this.entity = new BucketSchedulerEntity(barrier, checkpointCallback, physicsCallback, controller,
                                                new ControllerTime(wallClock), pollLock);
        controllerThreads.bind();

        log.debug("Created BucketScheduler with event-driven advancement");
    }

    /**
     * Start the event-driven bucket advancement.
     * Triggers the initial advanceBucket() event and starts the Prime-Mover controller. Does nothing if the scheduler
     * is already running; a run whose poll threw is not running, and this begins another.
     * <p>
     * A start after a {@link #stop()} takes up the bucket the scheduler was on. A wait for neighbors that the stop
     * cut short begins again in full. The controller's time is moved up over the time it stood still, never back, so the
     * polls of that time are not run ({@link ControllerTime}); this holds also for a controller that two schedulers
     * share.
     *
     * @throws IllegalStateException after {@link #shutdown()}
     */
    public synchronized void start() {
        if (shutDown) {
            throw new IllegalStateException("BucketScheduler has been shut down");
        }
        if (running) {
            if (!chain.hasFailed()) {
                return;
            }
            log.warn("A poll of the last run threw: starting a new run");
        }
        running = true;
        var run = new EventChain(controller::getTotalEvents, controllerThreads::isCurrent, wallClock);
        chain = run;

        // The event goes to the controller of the posting thread, which another scheduler may have replaced
        var previous = Kairos.queryController();
        Kairos.setController(controller);
        try {
            entity.advanceBucket(run);
        } finally {
            Kairos.setController(previous);
        }

        // Starts a controller that is not running, taking up its simulated time where it stands: the first event of a
        // run is posted at that time, so a start counting from zero would hold it back for as long as it had run
        controller.start(wallClock.nanoTime() - controller.getCurrentTime());
        log.info("BucketScheduler started: event-driven advancement active");
    }

    /**
     * Stop the event-driven bucket advancement. A poll in flight completes, and this returns after it has, waiting up
     * to two seconds; an interrupt does not cut the wait short. A poll that takes longer, or a call made from within a
     * poll (the checkpoint or physics callback), is not waited for; it schedules nothing after itself. The controller
     * runs on, for the next {@link #start()} and for whoever else uses it: it is its maker's to stop.
     */
    public void stop() {
        synchronized (this) {
            running = false;
            if (chain != null) {
                chain.stop();
            }
        }
        // Waited for outside the monitor: the poll in flight may itself call into this object
        if (wallClock != null) { // the legacy blocking scheduler has no polls
            EventChain.awaitRelease(pollLock, stopWait, wallClock);
        }
        log.info("BucketScheduler stopped after bucket {}", getCurrentBucket());
    }

    /** Package-private seam: how long {@link #stop()} waits for the poll in flight. */
    @NonEvent
    void setStopWaitForTesting(Duration wait) {
        stopWait = wait;
    }

    /**
     * Stop the scheduler for good: {@link #start()} throws from here on. The controller was given to the scheduler and
     * is left running, for its maker to stop. On return none of this scheduler's polls is queued or being evaluated, so
     * the controller may be stopped as far as this scheduler goes ({@link EventChain}); a sharer's polls are not waited
     * for. A poll that takes over two seconds is not waited for, nor is any poll by a call made on a thread the
     * controller's events run on, from one of its events or a listener callback made there.
     * <p>
     * The constructor leaves the controller bound to the calling thread, which does not make an event of another
     * controller that builds the scheduler one of this controller's: a call made in it waits. Events that were running
     * or blocked when the scheduler was built can be told wrongly ({@link ControllerThreads}): one of this controller
     * that does not, or did not when it built a scheduler, have this controller bound may hold the controller for the
     * two seconds the call waits and return with the poll queued, and one of another controller that has bound this one
     * itself may be taken for this controller's, so that the call does not wait.
     */
    public void shutdown() {
        synchronized (this) {
            shutDown = true;
        }
        stop();
        var ending = chain;
        if (ending != null) {
            ending.awaitEnd(stopWait);
        }
        if (controllerThreads != null) {
            controller.removeEventListener(controllerThreads); // the controller is not this scheduler's, and runs on
        }
    }

    /**
     * Check if the scheduler is running.
     *
     * @return true if started, not stopped, and no poll of the run has thrown
     */
    @NonEvent
    public boolean isRunning() {
        var run = chain;
        return running && run != null && !run.hasFailed();
    }

    /**
     * Sets the clock to use for barrier timing.
     * <p>
     * For deterministic testing, inject a {@link com.hellblazer.luciferase.common.time.TestClock}
     * to control time progression.
     *
     * @param clock the clock to use (must not be null)
     * @throws NullPointerException if clock is null
     */
    @NonEvent
    public void setClock(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        entity.setClock(clock);
    }

    /**
     * Legacy constructor for backward compatibility (blocking advanceBucket).
     * <p>
     * @deprecated Use new constructor with RealTimeController for event-driven advancement
     *
     * @param rollback            CausalRollback for checkpoint management
     * @param barrier             BucketBarrier for neighbor synchronization
     * @param checkpointCallback  Callback to create checkpoint (called with bucket number)
     * @param physicsCallback     Callback to process physics (called with bucket number)
     */
    @Deprecated(forRemoval = false)
    public BucketScheduler(
        CausalRollback<ID, Content> rollback,
        BucketBarrier barrier,
        LongConsumer checkpointCallback,
        LongConsumer physicsCallback
    ) {
        this.rollback = rollback;
        this.barrier = barrier;
        this.checkpointCallback = checkpointCallback;
        this.physicsCallback = physicsCallback;
        this.controller = null;
        this.controllerThreads = null;
        this.wallClock = null;
        this.entity = null;
        log.debug("Created BucketScheduler with legacy blocking advancement");
    }

    /**
     * Legacy blocking bucket advancement (for backward compatibility).
     * <p>
     * @deprecated Use start() for event-driven advancement
     *
     * @return AdvanceResult indicating success/failure and missing neighbors
     */
    @Deprecated(forRemoval = false)
    public AdvanceResult advanceBucket() {
        if (entity != null) {
            throw new IllegalStateException("Cannot call advanceBucket() on event-driven scheduler. Use start() instead.");
        }

        long currentBucket = legacyCurrentBucket;
        long previousBucket = currentBucket;

        // Step 1: Create checkpoint before advancing
        checkpointCallback.accept(currentBucket);

        // Step 2: Wait for neighbor synchronization
        var waitOutcome = barrier.waitForNeighbors(currentBucket);

        // Step 3: Advance bucket (even if timeout occurred)
        legacyCurrentBucket++;

        // Step 4: Process physics for new bucket
        physicsCallback.accept(legacyCurrentBucket);

        // Return result
        if (waitOutcome.allReady()) {
            return AdvanceResult.success(previousBucket, legacyCurrentBucket);
        } else {
            return AdvanceResult.timeout(previousBucket, legacyCurrentBucket, waitOutcome.missingNeighbors());
        }
    }

    private volatile long legacyCurrentBucket = 0;  // For legacy blocking mode

    /**
     * Get the current bucket number.
     *
     * @return Current bucket
     */
    @NonEvent
    public long getCurrentBucket() {
        return entity != null ? entity.getCurrentBucket() : legacyCurrentBucket;
    }

    /**
     * Get the rollback manager.
     *
     * @return CausalRollback instance
     */
    @NonEvent
    public CausalRollback<ID, Content> getRollback() {
        return rollback;
    }

    /**
     * Get the synchronization barrier.
     *
     * @return BucketBarrier instance
     */
    @NonEvent
    public BucketBarrier getBarrier() {
        return barrier;
    }

    /**
     * Get the Prime-Mover controller.
     *
     * @return RealTimeController instance
     */
    @NonEvent
    public com.hellblazer.primeMover.controllers.RealTimeController getController() {
        return controller;
    }

    @Override
    public String toString() {
        return String.format("BucketScheduler{bucket=%d, running=%s, barrier=%s}",
                            getCurrentBucket(), running, barrier);
    }

    /**
     * Prime-Mover @Entity for event-driven bucket advancement.
     * <p>
     * Static nested class to avoid generic type issues with Prime-Mover bytecode transformer.
     * Follows SimulationBubble.SimulationBubbleEntity pattern:
     * <ul>
     *   <li>Mutable state for bucket tracking and barrier state</li>
     *   <li>@NonEvent on all getters</li>
     *   <li>advanceBucket() as event method</li>
     *   <li>Kronos.sleep() for polling timing</li>
     *   <li>Recursive this.advanceBucket() for continuous execution</li>
     * </ul>
     * <p>
     * Event-driven lifecycle:
     * <ol>
     *   <li>Create checkpoint (once per bucket)</li>
     *   <li>Poll barrier status (1ms intervals, non-blocking)</li>
     *   <li>On success or timeout: advance bucket and process physics</li>
     *   <li>Schedule next event (recursive)</li>
     * </ol>
     * <p>
     * Polling replaces blocking BucketBarrier.waitForNeighbors() with non-blocking queries.
     */
    @Entity
    public static class BucketSchedulerEntity {
        /**
         * Polling interval in nanoseconds (1ms).
         * Chosen to match tight polling pattern from SingleBubbleWithEntitiesTest.
         */
        private static final long POLL_INTERVAL_NS = 1_000_000;

        /**
         * Barrier timeout in milliseconds (200ms).
         * After timeout, advance bucket anyway (graceful degradation).
         */
        private static final long BARRIER_TIMEOUT_MS = 200;

        // References to outer scheduler components (passed in constructor)
        private final BucketBarrier barrier;
        private final LongConsumer checkpointCallback;
        private final LongConsumer physicsCallback;

        // Pluggable clock for deterministic testing
        private volatile Clock clock = Clock.system();

        private long currentBucket = 0;
        private long barrierStartTime = 0;
        private boolean waitingForBarrier = false;
        private EventChain polling;   // the chain the last poll belonged to
        private final com.hellblazer.primeMover.controllers.RealTimeController controller;
        private final ControllerTime controllerTime;
        private final ReentrantLock  pollLock;

        /**
         * Create the entity with references to outer scheduler components.
         *
         * @param barrier            BucketBarrier for neighbor queries
         * @param checkpointCallback Checkpoint creation callback
         * @param physicsCallback    Physics processing callback
         * @param controller         the controller the polls run on
         * @param controllerTime     keeps the controller's time up with the wall clock across stops
         * @param pollLock           held over the work of every poll
         */
        public BucketSchedulerEntity(
            BucketBarrier barrier,
            LongConsumer checkpointCallback,
            LongConsumer physicsCallback,
            com.hellblazer.primeMover.controllers.RealTimeController controller,
            ControllerTime controllerTime,
            ReentrantLock pollLock
        ) {
            this.barrier = barrier;
            this.checkpointCallback = checkpointCallback;
            this.physicsCallback = physicsCallback;
            this.controller = controller;
            this.controllerTime = controllerTime;
            this.pollLock = pollLock;
        }

        @NonEvent
        public long getCurrentBucket() {
            return currentBucket;
        }

        /**
         * Sets the clock to use for barrier timing.
         *
         * @param clock the clock to use
         */
        @NonEvent
        public void setClock(Clock clock) {
            this.clock = clock;
        }

        /**
         * Execute a single bucket advancement cycle.
         * <p>
         * Prime-Mover event method that drives bucket coordination.
         * Uses state machine to handle barrier synchronization:
         * <ul>
         *   <li>State 0 (not waiting): Create checkpoint, start barrier wait</li>
         *   <li>State 1 (waiting): Poll barrier, check for success or timeout</li>
         * </ul>
         * <p>
         * Follows VolumeAnimator.AnimationFrame.track() pattern exactly.
         */
        public void advanceBucket(EventChain run) {
            // Check if scheduler should stop, or if this poll belongs to a run that has ended
            if (!run.enter()) {
                return;
            }
            pollLock.lock();
            try {
                if (run.isStopped()) { // stop() may have returned between enter() and the lock: no work after it
                    run.end();
                    return;
                }
                poll(run);
            } catch (RuntimeException | Error e) {
                run.fail();
                throw e;
            } finally {
                pollLock.unlock();
            }
        }

        private void poll(EventChain run) {
            // A wait for neighbors cut short by a stop begins again from the first poll of the new run
            if (run != polling) {
                polling = run;
                controllerTime.resume(controller);
                if (waitingForBarrier) {
                    barrierStartTime = clock.currentTimeMillis();
                }
            } else {
                controllerTime.observe(controller);
            }

            // State 0: Not waiting for barrier yet
            if (!waitingForBarrier) {
                // Step 1: Create checkpoint for current bucket
                checkpointCallback.accept(currentBucket);

                // Step 2: Begin barrier synchronization
                barrierStartTime = clock.currentTimeMillis();
                waitingForBarrier = true;

                log.debug("Bucket {}: checkpoint created, waiting for barrier", currentBucket);
            }

            // State 1: Waiting for barrier
            // Poll barrier status (non-blocking)
            if (checkBarrierReady(currentBucket)) {
                // Step 3: All neighbors ready - advance bucket
                long previousBucket = currentBucket;
                currentBucket++;
                waitingForBarrier = false;

                // Step 4: Process physics for new bucket
                physicsCallback.accept(currentBucket);

                log.debug("Bucket advancement: {} -> {} (success, all neighbors ready)",
                         previousBucket, currentBucket);
            } else {
                // Check timeout
                long elapsed = clock.currentTimeMillis() - barrierStartTime;
                if (elapsed > BARRIER_TIMEOUT_MS) {
                    // Timeout: proceed anyway (graceful degradation)
                    handleBarrierTimeout(currentBucket);
                    long previousBucket = currentBucket;
                    currentBucket++;
                    waitingForBarrier = false;

                    // Process physics even after timeout
                    physicsCallback.accept(currentBucket);

                    log.warn("Bucket advancement: {} -> {} (timeout after {}ms)",
                            previousBucket, currentBucket, elapsed);
                }
            }

            if (run.isStopped()) {
                run.end();
                return;
            }

            // Schedule next check (recursive event scheduling)
            Kronos.sleep(POLL_INTERVAL_NS);
            this.advanceBucket(run);
        }

        /**
         * Check if all neighbors are ready for the given bucket.
         * <p>
         * Non-blocking query using BucketBarrier's existing methods.
         * No BucketBarrier changes needed - uses getNeighborBucket() and stream operations.
         *
         * @param bucket Bucket number to check
         * @return true if all neighbors at or past this bucket
         */
        private boolean checkBarrierReady(long bucket) {
            return barrier.getExpectedNeighbors().stream()
                .allMatch(neighborId -> {
                    Long neighborBucket = barrier.getNeighborBucket(neighborId);
                    return neighborBucket != null && neighborBucket >= bucket;
                });
        }

        /**
         * Handle barrier timeout by logging missing neighbors.
         *
         * @param bucket Bucket that timed out
         */
        private void handleBarrierTimeout(long bucket) {
            var missing = barrier.getExpectedNeighbors().stream()
                .filter(neighborId -> {
                    Long neighborBucket = barrier.getNeighborBucket(neighborId);
                    return neighborBucket == null || neighborBucket < bucket;
                })
                .collect(Collectors.toSet());

            log.warn("Barrier timeout at bucket {}: missing neighbors {}", bucket, missing);
        }
    }
}
