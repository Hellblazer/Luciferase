/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien;

import java.lang.invoke.MethodHandles;
import com.hellblazer.luciferase.lucien.internal.GateAccess;
import com.hellblazer.luciferase.lucien.internal.StandingBatch;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.lang.management.ManagementFactory;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * High-performance parallel bulk operations for spatial indices. Implements concurrent processing with optimized
 * locking strategies.
 *
 * Key features: - Concurrent Morton code preprocessing - Lock-free entity grouping by spatial regions - Parallel
 * insertion with minimized lock contention - Work-stealing task distribution - NUMA-aware processing for large
 * datasets
 *
 * @param <ID>       The type of EntityID used
 * @param <Content>  The type of content stored
 * @param <NodeType> The type of spatial node used by the implementation
 * @author hal.hildebrand
 */
public class ParallelBulkOperations<Key extends SpatialKey<Key>, ID extends EntityID, Content>
implements AutoCloseable {
    
    private static final Logger log = LoggerFactory.getLogger(ParallelBulkOperations.class);

    // Dependencies
    private static final GateAccess GATES = GateAccess.forLibrary(MethodHandles.lookup());

    private final AbstractSpatialIndex<Key, ID, Content> spatialIndex;
    private final BulkOperationProcessor<Key, ID, Content>         bulkProcessor;
    private final ParallelConfig                                   config;
    // Thread pools
    private final ForkJoinPool                                     workStealingPool;
    private final ExecutorService                                  fixedThreadPool;
    // Spatial partitioning for reduced lock contention
    private final Map<Key, SpatialRegion>                          spatialRegions      = new ConcurrentHashMap<>();
    private final int                                              regionPartitionBits = 6; // 64 regions per dimension
    // Performance tracking
    private final Map<String, Long>                                operationTimings    = new ConcurrentHashMap<>();
    private final Map<String, Integer>                             operationCounts     = new ConcurrentHashMap<>();
    private volatile Clock                                         clock               = Clock.system(); // Luciferase-mt7hi

    public ParallelBulkOperations(AbstractSpatialIndex<Key, ID, Content> spatialIndex,
                                  BulkOperationProcessor<Key, ID, Content> bulkProcessor, ParallelConfig config) {
        this.spatialIndex = spatialIndex;
        this.bulkProcessor = bulkProcessor;
        this.config = config;

        // Initialize thread pools
        if (config.isUseWorkStealing()) {
            this.workStealingPool = new ForkJoinPool(config.getThreadCount());
            this.fixedThreadPool = null;
        } else {
            this.workStealingPool = null;
            // Daemon threads so stray pool threads never block JVM exit (Luciferase-7wzml.60)
            var daemonFactory = new DaemonThreadFactory("lucien-parallel");
            this.fixedThreadPool = Executors.newFixedThreadPool(config.getThreadCount(), daemonFactory);
        }
    }

    /** The configuration these operations were built with. */
    ParallelConfig getConfig() {
        return config;
    }

    /**
     * Create default parallel configuration
     */
    public static ParallelConfig defaultConfig() {
        return new ParallelConfig();
    }

    /**
     * Create high-performance parallel configuration
     */
    public static ParallelConfig highPerformanceConfig() {
        return new ParallelConfig().withThreadCount(Runtime.getRuntime().availableProcessors() * 2)
                                   .withBatchSize(500)
                                   .withWorkStealing(true)
                                   .withTaskThreshold(50);
    }

    /**
     * Create configuration optimized for large datasets
     */
    public static ParallelConfig largeDatasetConfig() {
        return new ParallelConfig().withThreadCount(Runtime.getRuntime().availableProcessors())
                                   .withBatchSize(2000)
                                   .withWorkStealing(true)
                                   .withNUMAOptimization(true)
                                   .withTaskThreshold(200);
    }

    /** Inject a deterministic clock for tests (Luciferase-mt7hi). Defaults to {@code Clock.system()}. */
    public ParallelBulkOperations<Key, ID, Content> setClock(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
        return this;
    }

    /**
     * Get performance statistics
     */
    public Map<String, Object> getPerformanceStatistics() {
        Map<String, Object> stats = new HashMap<>();
        stats.put("spatialRegions", spatialRegions.size());
        stats.put("threadCount", config.getThreadCount());
        stats.put("useWorkStealing", config.isUseWorkStealing());
        stats.put("operationTimings", new HashMap<>(operationTimings));
        stats.put("operationCounts", new HashMap<>(operationCounts));
        return stats;
    }

    /**
     * Perform parallel bulk insertion with optimized batch operations.
     *
     * <p>A batch of fewer than {@code threadCount * taskThreshold} inputs is stored by one
     * {@link AbstractSpatialIndex#insertBatch} call on the calling thread, as is every batch of a caller that is
     * inside a write to the index (a listener), which the pool's threads could not get past. That call waits for the index's lock however
     * long it takes: the lock timeout does not apply to it. A larger batch is split into regions stored on the pool. A
     * region that has not begun to store is given up, and stores nothing, when the call has made no progress for the
     * lock timeout: none of its regions storing or finishing. A region that has begun cannot be stopped and is waited
     * for however long it takes, unless it is waiting for this thread (below).
     *
     * <p>Every position is checked before anything is stored. A batch holding one the index cannot take stores nothing,
     * whatever its size: the result names all of its inputs as failed and carries the
     * {@link IllegalArgumentException}.
     *
     * <p>A region, or a small batch, that fails stores nothing ({@code insertBatch} takes out what it had stored), so
     * the inputs of {@link ParallelOperationResult#getFailedInputs()} are not in the index and can be inserted again.
     * A small batch whose tree left its forest or was split after it was stored stands (see
     * {@link SpatialIndex#insertBatch}): none of its inputs is named as failed, and a failure other than the index's
     * refusal is still in {@link ParallelOperationResult#getErrors()}.
     *
     * <p>An interrupt of the caller gives up every region that has not begun; those that have begun are still waited
     * for, and the thread's interrupt status is left set. The method declares {@link InterruptedException} but does
     * not throw it: the result says what was stored.
     *
     * <p>For a batch split into regions, change listeners and the ghost update run on the pool's threads. One that takes
     * a monitor, or an exclusive {@code java.util.concurrent} lock, that the calling thread holds cannot go on while the
     * call waits for it. The call finds this within the lock timeout, gives up that region and the ones not begun, and
     * reports their inputs as failed with an error saying why; regions already stored stay. The stuck region takes out
     * what it stored once the caller releases the lock, before it releases the index's lock, so until then the caller
     * must not read or write the index. Not found, and still a hang: a lock with no single owner (a read lock, a
     * semaphore, a latch), anything involving a virtual thread, which the JVM's thread management does not report, and
     * a listener or ghost update that waits for the caller by other means.
     */
    public ParallelOperationResult<ID> insertBatchParallel(List<Point3f> positions, List<Content> contents, byte level)
    throws InterruptedException {
        long startTime = clock.currentTimeMillis();

        // Validate inputs
        if (positions.size() != contents.size()) {
            throw new IllegalArgumentException("Positions and contents lists must have the same size");
        }

        Map<String, Long> timings = new ConcurrentHashMap<>();
        Map<String, Integer> statistics = new ConcurrentHashMap<>();
        List<Exception> errors = Collections.synchronizedList(new ArrayList<>());
        List<ID> allInsertedIds = Collections.synchronizedList(new ArrayList<>());
        var failedInputs = new ArrayList<Integer>();

        try {
            positions.forEach(spatialIndex::validateEntityPosition);
        } catch (IllegalArgumentException e) {
            errors.add(e);
            allInsertedIds.addAll(Collections.nCopies(positions.size(), null));
            IntStream.range(0, positions.size()).forEach(failedInputs::add);
            statistics.put("totalEntities", positions.size());
            statistics.put("successfulInsertions", 0);
            statistics.put("errors", 1);
            timings.put("total", clock.currentTimeMillis() - startTime);
            return new ParallelOperationResult<>(allInsertedIds, timings, statistics, errors, failedInputs);
        }

        // For small datasets, use single-threaded batch insertion. So does a caller that holds the write gate, which
        // the pool's threads could not get past
        if (positions.size() < config.getThreadCount() * config.getTaskThreshold() || holdsWriteGate()) {
            try {
                long singleThreadStart = clock.currentTimeMillis();
                List<ID> ids = spatialIndex.insertBatch(positions, contents, level);
                allInsertedIds.addAll(ids);
                timings.put("singleThreadedBatch", clock.currentTimeMillis() - singleThreadStart);
                statistics.put("totalEntities", positions.size());
                statistics.put("partitionCount", 1);
                statistics.put("threadsUsed", 1);
                statistics.put("successfulInsertions", ids.size());
                statistics.put("errors", 0);
            } catch (Throwable e) {
                // An Error too, as a split batch's regions record it
                errors.add(e instanceof Exception exception ? exception : new RuntimeException("The batch failed", e));
                var standing = StandingBatch.of(e, spatialIndex.lock);
                if (standing != null) {
                    // It failed with its entities stored in a tree that takes no more writes: they are not to be
                    // inserted again
                    @SuppressWarnings("unchecked")
                    var ids = (List<ID>) standing.ids();
                    allInsertedIds.addAll(ids);
                } else {
                    allInsertedIds.addAll(Collections.nCopies(positions.size(), null));
                    IntStream.range(0, positions.size()).forEach(failedInputs::add);
                }
            }
            timings.put("total", clock.currentTimeMillis() - startTime);
            return new ParallelOperationResult<>(allInsertedIds, timings, statistics, errors, failedInputs);
        }

        try {
            // Phase 1: Parallel Morton code preprocessing (keep this parallel)
            long preprocessStart = clock.currentTimeMillis();
            List<BulkOperationProcessor.SfcEntity<Key, Content>> mortonEntities = preprocessParallel(positions,
                                                                                                     contents, level);
            timings.put("preprocessing", clock.currentTimeMillis() - preprocessStart);

            // Phase 2: Adaptive spatial partitioning
            long partitionStart = clock.currentTimeMillis();
            var partitionedEntities = adaptivePartitioning(mortonEntities, level);
            timings.put("partitioning", clock.currentTimeMillis() - partitionStart);

            // Phase 3: Parallel batch insertion with coarse-grained locking
            long insertionStart = clock.currentTimeMillis();
            insertPartitionsParallel(partitionedEntities, level, allInsertedIds, failedInputs, errors);
            timings.put("insertion", clock.currentTimeMillis() - insertionStart);

            // Collect statistics
            statistics.put("totalEntities", positions.size());
            statistics.put("partitionCount", partitionedEntities.size());
            statistics.put("threadsUsed", config.getThreadCount());
            statistics.put("successfulInsertions", countIds(allInsertedIds));
            statistics.put("errors", errors.size());

        } catch (Exception e) {
            errors.add(e);
            if (allInsertedIds.isEmpty() && failedInputs.isEmpty()) {
                allInsertedIds.addAll(Collections.nCopies(positions.size(), null));
                IntStream.range(0, positions.size()).forEach(failedInputs::add);
            }
        }

        timings.put("total", clock.currentTimeMillis() - startTime);

        return new ParallelOperationResult<>(allInsertedIds, timings, statistics, errors, failedInputs);
    }

    /**
     * Batch remove. Runs serially under one global write-lock critical section so the batch is atomic versus
     * concurrent readers that take the global read lock (range queries, collision, {@code entityCount}). Despite the
     * {@code Parallel} name (kept for API shape), the mutation is serial — writes already serialize on the single
     * global lock. Note: kNN uses an independent fine-grained locking strategy and is NOT excluded by this lock
     * (tracked separately, Luciferase-us4zr). A caller inside a write to the index runs the batch itself.
     */
    public CompletableFuture<Integer> removeBatchParallel(List<ID> entityIds) {
        // Luciferase-aqx6x: the whole batch removes under a single write-lock critical section, serially. The
        // previous per-entity parallel removes raced for spanning entities that share nodes, and exposed partial
        // batch state to concurrent range/kNN/collision readers. One critical section makes the batch atomic vs
        // readers (they observe the index before or after the batch, never mid-batch).
        return CompletableFuture.supplyAsync(() -> {
            int removed = 0;
            spatialIndex.lock.writeLock().lock();
            try {
                for (ID id : entityIds) {
                    var held = spatialIndex.containsEntity(id);
                    try {
                        spatialIndex.removeEntity(id);
                    } catch (Exception e) {
                        // skip individual failures, preserving the prior best-effort contract
                    }
                    // A listener may throw with the entity already removed
                    if (held && !spatialIndex.containsEntity(id)) {
                        removed++;
                    }
                }
            } finally {
                spatialIndex.lock.writeLock().unlock();
            }
            return removed;
        }, writeExecutor());
    }

    /**
     * AutoCloseable entry point — shuts down pools and waits for orderly termination (Luciferase-7wzml.60).
     * Suitable for try-with-resources.
     */
    @Override
    public void close() {
        shutdown();
        // Await termination with a reasonable timeout so callers get deterministic cleanup
        try {
            if (workStealingPool != null) {
                workStealingPool.awaitTermination(5, TimeUnit.SECONDS);
            }
            if (fixedThreadPool != null) {
                fixedThreadPool.awaitTermination(5, TimeUnit.SECONDS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Interrupted while awaiting parallel-operations pool termination");
        }
    }

    /**
     * Clean up resources (initiates shutdown without waiting; use {@link #close()} for orderly termination).
     */
    public void shutdown() {
        if (workStealingPool != null && !workStealingPool.isShutdown()) {
            workStealingPool.shutdown();
        }
        if (fixedThreadPool != null && !fixedThreadPool.isShutdown()) {
            fixedThreadPool.shutdown();
        }
        spatialRegions.clear();
    }

    /**
     * Batch update each entity to a new position, preserving its entity ID. Runs serially under one global write-lock
     * critical section so the batch is atomic versus concurrent readers that take the global read lock (range
     * queries, collision, {@code entityCount}); kNN's independent fine-grained path is not excluded
     * (Luciferase-us4zr). Despite the {@code Parallel} name, the mutation is serial.
     *
     * <p><b>ID semantics:</b> uses {@code updateEntity} which moves each entity in-place; the entity ID is
     * preserved across the call. The returned list contains the same IDs as the input list (in the same order,
     * skipping any entity that was absent or threw). Callers' held IDs remain valid after this call
     * (Luciferase-7wzml.61). A caller inside a write to the index runs the batch itself.
     */
    public CompletableFuture<List<ID>> updateBatchParallel(List<ID> entityIds, List<Point3f> newPositions, byte level) {
        if (entityIds.size() != newPositions.size()) {
            throw new IllegalArgumentException("Entity IDs and positions lists must have the same size");
        }

        // Luciferase-aqx6x: hold ONE write-lock critical section across the whole batch so the update is atomic
        // versus concurrent readers. The write lock is reentrant; spatialIndex.updateEntity() re-acquires it safely.
        // Luciferase-7wzml.61: use updateEntity (id-preserving) instead of the old remove+insert pattern which
        // silently assigned new IDs, invalidating every caller-held ID after the batch.
        return CompletableFuture.supplyAsync(() -> {
            var updatedIds = new ArrayList<ID>(entityIds.size());
            spatialIndex.lock.writeLock().lock();
            try {
                for (int i = 0; i < entityIds.size(); i++) {
                    try {
                        ID id = entityIds.get(i);
                        Point3f newPos = newPositions.get(i);
                        spatialIndex.updateEntity(id, newPos, level);
                        updatedIds.add(id);
                    } catch (Exception e) {
                        // skip individual failures, preserving the prior best-effort contract
                        log.debug("updateBatchParallel: skipping entity {} — {}", entityIds.get(i), e.getMessage());
                    }
                }
            } finally {
                spatialIndex.lock.writeLock().unlock();
            }
            return updatedIds;
        }, writeExecutor());
    }

    /** Whether this thread holds the index's write gate, shared or exclusive. A lock it holds it took the gate for. */
    private boolean holdsWriteGate() {
        var gate = GATES.gate(spatialIndex); // null for a lock with no gate, which a test can put in the index
        return gate != null && (gate.getReadHoldCount() > 0 || gate.isWriteLockedByCurrentThread());
    }

    /**
     * Where a serial batch runs: the pool, or the calling thread when it holds the write gate. The gate is per thread,
     * so a pool thread would wait for the caller, which waits for it.
     */
    private Executor writeExecutor() {
        return holdsWriteGate() ? Runnable::run : getExecutor();
    }

    /**
     * Adaptive partitioning based on entity count and distribution
     */
    private Map<Key, List<BulkOperationProcessor.SfcEntity<Key, Content>>> adaptivePartitioning(
    List<BulkOperationProcessor.SfcEntity<Key, Content>> entities, byte level) {

        // Calculate optimal partition count based on entity count and thread count
        int optimalPartitions = Math.min(config.getThreadCount() * 2,  // Some oversubscription for load balancing
                                         Math.max(1, entities.size() / config.getBatchSize())
                                         // Ensure reasonable batch sizes
                                        );

        // For sorted Morton entities, partition by ranges for better spatial locality
        Map<Key, List<BulkOperationProcessor.SfcEntity<Key, Content>>> partitions = new LinkedHashMap<>();
        int entitiesPerPartition = Math.max(1, entities.size() / optimalPartitions);

        for (int i = 0; i < optimalPartitions; i++) {
            int startIdx = i * entitiesPerPartition;
            int endIdx = (i == optimalPartitions - 1) ? entities.size() : Math.min((i + 1) * entitiesPerPartition,
                                                                                   entities.size());

            if (startIdx < entities.size()) {
                List<BulkOperationProcessor.SfcEntity<Key, Content>> partition = entities.subList(startIdx, endIdx);
                if (!partition.isEmpty()) {
                    // Use the first entity's Morton code as partition key
                    // Two ranges can start in the same cell: they share a partition, not replace one another
                    partitions.computeIfAbsent(partition.get(0).sfcIndex, _ -> new ArrayList<>()).addAll(partition);
                }
            }
        }

        return partitions;
    }

    /**
     * Calculate spatial region ID for an entity position
     */
    private long calculateSpatialRegion(Point3f position, byte level) {
        // Quantize position to region grid
        long x = (long) (position.x * (1L << regionPartitionBits)) >> regionPartitionBits;
        long y = (long) (position.y * (1L << regionPartitionBits)) >> regionPartitionBits;
        long z = (long) (position.z * (1L << regionPartitionBits)) >> regionPartitionBits;

        // Combine coordinates into region ID
        return (x << 24) | (y << 12) | z;
    }

    /**
     * Get the appropriate executor service
     */
    private ExecutorService getExecutor() {
        return config.isUseWorkStealing() ? workStealingPool : fixedThreadPool;
    }

    /**
     * Insert partitions in parallel with region-based locking. A region that has not begun to store is given up when
     * the call makes no progress for the lock timeout, and stores nothing; one that has begun cannot be stopped and is
     * waited for, unless it waits for a lock the caller holds: it is then given up, and takes out what it stored.
     * Either way, what the caller is told about a region holds once the index's lock can be had again.
     */
    private void insertPartitionsParallel(
    Map<Key, List<BulkOperationProcessor.SfcEntity<Key, Content>>> partitionedEntities, byte level,
    List<ID> allInsertedIds, List<Integer> failedInputs, List<Exception> errors) throws InterruptedException {

        ExecutorService executor = getExecutor();

        var regions = List.copyOf(partitionedEntities.entrySet());
        var states = Stream.generate(Region::new).limit(regions.size()).toList();
        var progress = new Progress(new AtomicReference<>(), new AtomicInteger(), new AtomicBoolean());
        var futures = IntStream.range(0, regions.size()).parallel().<Future<List<ID>>>mapToObj(region -> {
            var regionId = regions.get(region).getKey();
            List<BulkOperationProcessor.SfcEntity<Key, Content>> entities = regions.get(region).getValue();
            var state = states.get(region);

            try {
                return executor.submit(() -> insertUnlessGivenUp(state, progress, regionId, entities, level));
            } catch (RejectedExecutionException e) {
                // The pool was shut down under this call: this region stores nothing, those submitted still do
                return CompletableFuture.failedFuture(e);
            }
        }).collect(Collectors.toList());

        // Collect results, each id at the place its entity had in the input; a failed region leaves its places null
        var byInput = new ArrayList<ID>(Collections.<ID>nCopies(
        regions.stream().mapToInt(entry -> entry.getValue().size()).sum(), null));
        var failed = false;
        var untracked = false;
        for (int region = 0; region < futures.size(); region++) {
            var entities = regions.get(region).getValue();
            try {
                List<ID> regionIds = awaitRegion(futures.get(region), states.get(region), progress);
                // A region has inputs, so none of their ids means that the index does not track them
                untracked |= regionIds.isEmpty();
                for (int i = 0; i < regionIds.size(); i++) {
                    byInput.set(entities.get(i).originalIndex, regionIds.get(i));
                }
            } catch (ExecutionException | TimeoutException | InterruptedException | HeldLockException e) {
                if (e instanceof InterruptedException) {
                    Thread.currentThread().interrupt(); // the regions not yet begun are given up in turn
                }
                failed = true;
                entities.forEach(entity -> failedInputs.add(entity.originalIndex));
                var message = "Region " + regions.get(region).getKey() + " of " + entities.size() + " inputs, from input "
                + entities.getFirst().originalIndex + ", " + switch (e) {
                    case TimeoutException t -> "did not begin, and no region stored or finished in "
                    + config.getLockTimeoutMs() + " ms (it was given up and stores nothing)";
                    case InterruptedException i -> "was given up when the caller was interrupted (it stores nothing)";
                    case HeldLockException h -> "was given up: a region was waiting for a lock that the calling thread "
                    + "holds, which a change listener or ghost update takes (it stores nothing; release that lock "
                    + "before reading or writing the index)";
                    default -> "failed (it stores nothing)";
                };
                log.error(message, e);
                errors.add(new RuntimeException(message, e));
            }
        }
        Collections.sort(failedInputs);
        // With ids not tracked (the stack builder's trackInsertedIds off) there are none to place: a list of nulls
        // would say that nothing was inserted
        if (!untracked && (failed || byInput.stream().anyMatch(Objects::nonNull))) {
            allInsertedIds.addAll(byInput);
        }
    }

    /**
     * The ids of a region, once it is known whether it is stored: see {@link #insertPartitionsParallel}. A region that
     * has not begun is waited for as long as the call makes progress.
     */
    private List<ID> awaitRegion(Future<List<ID>> future, Region region, Progress progress)
    throws ExecutionException, TimeoutException, InterruptedException, HeldLockException {
        var claim = region.claim();
        while (true) {
            var ended = progress.ended().get();
            // While this thread holds what a stuck region waits for, no other region can get the index's lock
            if (progress.stuck().get() && (region.abandoned().get() || claim.compareAndSet(false, true))) {
                throw new HeldLockException();
            }
            try {
                return future.get(config.getLockTimeoutMs(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                if (abandonStuckRegion(progress)) {
                    continue;
                }
                // Another region storing now, or one that ended during the wait: this one is waiting its turn
                if (!claim.get() && (progress.storer().get() != null || progress.ended().get() != ended)) {
                    continue;
                }
                if (claim.compareAndSet(false, true)) {
                    throw e;
                }
            } catch (InterruptedException e) {
                if (claim.compareAndSet(false, true)) {
                    throw e;
                }
                Thread.currentThread().interrupt();
            }
            return awaitBegunRegion(future, region, progress);
        }
    }

    /**
     * Waits for a region that is storing, unless it can never finish while this thread waits. An interrupt does not end
     * the wait; it is left set for the caller.
     */
    private List<ID> awaitBegunRegion(Future<List<ID>> future, Region region, Progress progress)
    throws ExecutionException, HeldLockException {
        var interrupted = false;
        try {
            while (true) {
                try {
                    return future.get(config.getLockTimeoutMs(), TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    interrupted = true;
                } catch (TimeoutException e) {
                    abandonStuckRegion(progress);
                    if (region.abandoned().get()) {
                        throw new HeldLockException();
                    }
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Gives up the region now storing if it waits for a lock that this thread holds, so that neither could go on. The
     * region takes out what it stored before it lets go of the index's lock.
     */
    private boolean abandonStuckRegion(Progress progress) {
        var storer = progress.storer().get();
        if (storer == null || !waitsForThisThread(storer.thread())
        || !storer.region().settled().compareAndSet(false, true)) {
            return false;
        }
        storer.region().abandoned().set(true);
        progress.stuck().set(true);
        return true;
    }

    /**
     * Whether {@code thread} is blocked, directly or through the owners in turn, on a monitor or an exclusive lock of
     * the {@code java.util.concurrent} kind that the calling thread owns. A timed wait does not count, since it ends.
     * The JVM does not report this of virtual threads.
     */
    private static boolean waitsForThisThread(Thread thread) {
        var threads = ManagementFactory.getThreadMXBean();
        var self = Thread.currentThread().threadId();
        var seen = new HashSet<Long>();
        for (var id = thread.threadId(); seen.add(id); ) {
            var info = threads.getThreadInfo(id);
            if (info == null
            || (info.getThreadState() != Thread.State.BLOCKED && info.getThreadState() != Thread.State.WAITING)) {
                return false;
            }
            var owner = info.getLockOwnerId();
            if (owner == self) {
                return true;
            }
            if (owner <= 0) {
                return false;
            }
            id = owner;
        }
        return false;
    }

    private List<ID> insertUnlessGivenUp(Region region, Progress progress, Key regionId,
                                         List<BulkOperationProcessor.SfcEntity<Key, Content>> entities, byte level) {
        // The write lock is what a region waits for, so it claims itself only once it holds it: until then the caller
        // can give it up. It keeps the lock through the insert, so a region that has claimed itself waits for no one.
        var writeLock = spatialIndex.lock.writeLock();
        writeLock.lock();
        try {
            if (!region.claim().compareAndSet(false, true)) {
                return List.of();
            }
            progress.storer().set(new Storer(Thread.currentThread(), region));
            spatialIndex.regionSettled = region.settled();
            try {
                return insertRegionEntities(regionId, entities, level);
            } finally {
                spatialIndex.regionSettled = null;
                progress.ended().incrementAndGet();
                progress.storer().set(null);
            }
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * Insert entities for a specific spatial region using true batch operations
     */
    private List<ID> insertRegionEntities(Key regionId, List<BulkOperationProcessor.SfcEntity<Key, Content>> entities,
                                          byte level) {
        // Extract positions and contents for batch insertion
        List<Point3f> positions = new ArrayList<>(entities.size());
        List<Content> contents = new ArrayList<>(entities.size());

        for (BulkOperationProcessor.SfcEntity<Key, Content> entity : entities) {
            positions.add(entity.position);
            contents.add(entity.content);
        }

        // Use coarse-grained locking for the entire batch operation
        // This is much more efficient than fine-grained per-entity locking. A failure goes to the caller, which records
        // it against the region's inputs.
        List<ID> insertedIds = spatialIndex.insertBatch(positions, contents, level);

        // Track the spatial region for statistics
        SpatialRegion region = spatialRegions.computeIfAbsent(regionId, SpatialRegion::new);
        for (BulkOperationProcessor.SfcEntity<Key, Content> entity : entities) {
            region.nodeIndices.add(entity.sfcIndex);
        }

        return insertedIds;
    }

    /**
     * Parallel Morton code preprocessing with optimized batching
     */
    private List<BulkOperationProcessor.SfcEntity<Key, Content>> preprocessParallel(List<Point3f> positions,
                                                                                    List<Content> contents, byte level)
    throws InterruptedException {

        // Use the bulk processor's parallel preprocessing which already handles this efficiently
        return bulkProcessor.preprocessBatchParallel(positions, contents, level, true, config.getTaskThreshold());
    }

    /**
     * The region of one call that is storing now, or null; how many have ended, stored or failed; and whether one is
     * waiting for a lock that the caller holds.
     */
    private record Progress(AtomicReference<Storer> storer, AtomicInteger ended, AtomicBoolean stuck) {
    }

    /**
     * One region of a call. {@code claim} is set once, by its task when it begins to store or by the caller when it
     * gives the region up. {@code settled} is set once, by its task when it keeps what it stored or by the caller when
     * it gives the stuck region up, which {@code abandoned} then records.
     */
    private record Region(AtomicBoolean claim, AtomicBoolean settled, AtomicBoolean abandoned) {
        Region() {
            this(new AtomicBoolean(), new AtomicBoolean(), new AtomicBoolean());
        }
    }

    private record Storer(Thread thread, Region region) {
    }

    private static final class HeldLockException extends Exception {
    }

    /**
     * Configuration for parallel processing
     */
    public static class ParallelConfig implements Cloneable {
        private int     threadCount            = Runtime.getRuntime().availableProcessors();
        private int     batchSize              = 1000;
        private int     taskThreshold          = 100; // Minimum entities per task
        private boolean useWorkStealing        = true;
        private boolean enableNUMAOptimization = false;
        private long    lockTimeoutMs          = 5000;

        /** A configuration with these settings, changed independently of this one. */
        public ParallelConfig copy() {
            try {
                return (ParallelConfig) clone();
            } catch (CloneNotSupportedException e) {
                throw new AssertionError(e);
            }
        }

        public int getBatchSize() {
            return batchSize;
        }

        public long getLockTimeoutMs() {
            return lockTimeoutMs;
        }

        public int getTaskThreshold() {
            return taskThreshold;
        }

        // Getters
        public int getThreadCount() {
            return threadCount;
        }

        public boolean isEnableNUMAOptimization() {
            return enableNUMAOptimization;
        }

        public boolean isUseWorkStealing() {
            return useWorkStealing;
        }

        public ParallelConfig withBatchSize(int size) {
            this.batchSize = Math.max(1, size);
            return this;
        }

        /**
         * How long a parallel insert goes on without progress, none of its regions storing or finishing, before it
         * gives up a region that has not begun to store: that is the case while another thread holds the index's lock.
         * A region that has begun is waited for however long it takes. A batch below
         * {@code threadCount * taskThreshold} is stored on the calling thread, which waits without a timeout.
         */
        public ParallelConfig withLockTimeout(long timeoutMs) {
            this.lockTimeoutMs = Math.max(100, timeoutMs);
            return this;
        }

        public ParallelConfig withNUMAOptimization(boolean enable) {
            this.enableNUMAOptimization = enable;
            return this;
        }

        public ParallelConfig withTaskThreshold(int threshold) {
            this.taskThreshold = Math.max(1, threshold);
            return this;
        }

        public ParallelConfig withThreadCount(int count) {
            this.threadCount = Math.max(1, count);
            return this;
        }

        public ParallelConfig withWorkStealing(boolean enable) {
            this.useWorkStealing = enable;
            return this;
        }
    }

    private static int countIds(List<?> ids) {
        synchronized (ids) {
            return (int) ids.stream().filter(Objects::nonNull).count();
        }
    }

    /**
     * Result of parallel bulk operation
     */
    public static class ParallelOperationResult<ID extends EntityID> {
        private final List<ID>             insertedIds;
        private final Map<String, Long>    timings;
        private final Map<String, Integer> statistics;
        private final List<Exception>      errors;
        private final List<Integer>        failedInputs;

        public ParallelOperationResult(List<ID> insertedIds, Map<String, Long> timings, Map<String, Integer> statistics,
                                       List<Exception> errors) {
            this(insertedIds, timings, statistics, errors, List.of());
        }

        private ParallelOperationResult(List<ID> insertedIds, Map<String, Long> timings,
                                        Map<String, Integer> statistics, List<Exception> errors,
                                        List<Integer> failedInputs) {
            this.insertedIds = insertedIds;
            this.timings = timings;
            this.statistics = statistics;
            this.errors = errors;
            this.failedInputs = Collections.unmodifiableList(failedInputs);
        }

        /**
         * The positions in the input, ascending, of the entities that were not inserted, whether or not the index
         * tracks ids. None of them is in the index, so they can be inserted again: a region that was given up never
         * stored, and one that threw took out what it had stored.
         */
        public List<Integer> getFailedInputs() {
            return failedInputs;
        }

        public List<Exception> getErrors() {
            return errors;
        }

        /**
         * The ids of an insert, in the order of its input: the i-th belongs to the i-th position. A {@code null} is an
         * input that was not inserted ({@link #getErrors()} says why, {@link #getFailedInputs()} lists them), and every
         * other id is that of an entity the insert stored. When the index does not track ids the list is empty, unless
         * nothing at all was stored, where every place is null.
         */
        public List<ID> getInsertedIds() {
            return insertedIds;
        }

        public Map<String, Integer> getStatistics() {
            return statistics;
        }

        public double getThroughput() {
            long totalTime = getTotalTime();
            return totalTime > 0 ? (countIds(insertedIds) * 1000.0) / totalTime : 0.0;
        }

        public Map<String, Long> getTimings() {
            return timings;
        }

        public long getTotalTime() {
            return timings.values().stream().mapToLong(Long::longValue).sum();
        }

        public boolean hasErrors() {
            return !errors.isEmpty();
        }
    }

    /**
     * ThreadFactory that creates daemon threads so stray pool threads never pin JVM exit (Luciferase-7wzml.60).
     */
    private static class DaemonThreadFactory implements java.util.concurrent.ThreadFactory {
        private final String namePrefix;
        private final java.util.concurrent.atomic.AtomicInteger counter = new java.util.concurrent.atomic.AtomicInteger(
        1);

        DaemonThreadFactory(String namePrefix) {
            this.namePrefix = namePrefix;
        }

        @Override
        public Thread newThread(Runnable r) {
            var t = new Thread(r, namePrefix + "-" + counter.getAndIncrement());
            t.setDaemon(true);
            return t;
        }
    }

    /**
     * Entity batch for parallel processing
     */
    private static class EntityBatch<Content> {
        final List<Point3f> positions;
        final List<Content> contents;
        final byte          level;
        final int           startIndex;
        final int           endIndex;

        EntityBatch(List<Point3f> positions, List<Content> contents, byte level, int startIndex, int endIndex) {
            this.positions = positions;
            this.contents = contents;
            this.level = level;
            this.startIndex = startIndex;
            this.endIndex = endIndex;
        }

        List<Content> getContents() {
            return contents.subList(startIndex, endIndex);
        }

        List<Point3f> getPositions() {
            return positions.subList(startIndex, endIndex);
        }

        int size() {
            return endIndex - startIndex;
        }
    }

    /**
     * Spatial region for lock partitioning
     */
    private static class SpatialRegion<Key extends SpatialKey<Key>> {
        final Key      regionId;
        final Set<Key> nodeIndices;
        final Object   lock = new Object();

        SpatialRegion(Key regionId) {
            this.regionId = regionId;
            this.nodeIndices = ConcurrentHashMap.newKeySet();
        }
    }
}
