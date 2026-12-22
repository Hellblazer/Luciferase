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

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.entity.EntityID;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.concurrent.locks.StampedLock;
import java.util.function.Supplier;

/**
 * Fine-grained locking strategy for spatial indices to maximize concurrency. Implements node-level locking with
 * lock-free read operations where possible.
 *
 * Key features: - Node-level read/write locks for maximum parallelism - Optimistic read locks using StampedLock for
 * traversal operations - Lock ordering to prevent deadlocks during multi-node operations - Lock-free snapshot reads for
 * query operations - Configurable lock timeout and retry strategies
 *
 * @param <ID>       The type of EntityID used
 * @param <Content>  The type of content stored
 * @param <NodeType> The type of spatial node used by the implementation
 * @author hal.hildebrand
 */
public class FineGrainedLockingStrategy<ID extends EntityID, Content> {

    private static final int RETIRED = Integer.MIN_VALUE; // a node lock that cleanup is removing

    // Lock storage: index -> NodeLock
    private final ConcurrentHashMap<Long, NodeLock>              nodeLocks = new ConcurrentHashMap<>();
    private final LockingConfig                                  config;
    private final AbstractSpatialIndex<?, ID, Content> spatialIndex;
    private final Clock                                          clock;
    // Lock ordering for deadlock prevention
    private final ThreadLocal<java.util.Set<Long>>               heldLocks = ThreadLocal.withInitial(
    java.util.HashSet::new);

    public FineGrainedLockingStrategy(AbstractSpatialIndex<?, ID, Content> spatialIndex,
                                      LockingConfig config) {
        this(spatialIndex, config, Clock.system());
    }

    /**
     * @param spatialIndex the index whose nodes are locked
     * @param config       locking configuration
     * @param clock        time source for the last-access age of a node lock
     */
    public FineGrainedLockingStrategy(AbstractSpatialIndex<?, ID, Content> spatialIndex,
                                      LockingConfig config, Clock clock) {
        this.spatialIndex = spatialIndex;
        this.config = config;
        this.clock = java.util.Objects.requireNonNull(clock, "clock cannot be null");
    }

    /**
     * Create conservative locking configuration for maximum safety
     */
    public static LockingConfig conservativeConfig() {
        return new LockingConfig().withMode(LockingConfig.LockingMode.CONSERVATIVE)
                                  .withOptimisticReads(false)
                                  .withLockTimeout(10000)
                                  .withMaxRetries(1);
    }

    /**
     * Create default locking configuration
     */
    public static LockingConfig defaultConfig() {
        return new LockingConfig();
    }

    /**
     * Create high-concurrency locking configuration
     */
    public static LockingConfig highConcurrencyConfig() {
        return new LockingConfig().withMode(LockingConfig.LockingMode.OPTIMISTIC)
                                  .withOptimisticReads(true)
                                  .withLockTimeout(1000)
                                  .withMaxRetries(5);
    }

    /**
     * Acquire a read lock for manual management. Every successful result, an optimistic one included, is to be given
     * to {@link #releaseLock(LockResult)}: validating does not release it, and until it is released
     * {@link #cleanupUnusedLocks} keeps the node's lock, so that {@link #validateOptimisticLock} is never answered by
     * a replacement lock.
     */
    public LockResult acquireReadLock(long nodeIndex) {
        NodeLock nodeLock = pin(nodeIndex); // until releaseLock

        if (config.isUseOptimisticReads() && config.getMode() == LockingConfig.LockingMode.OPTIMISTIC) {
            long stamp = nodeLock.tryOptimisticRead();
            if (stamp != 0) {
                return held(nodeIndex, nodeLock, stamp, true, false);
            }
        }

        try {
            long stamp = nodeLock.tryReadLock(config.getLockTimeoutMs(), TimeUnit.MILLISECONDS);
            if (stamp == 0) {
                unpin(nodeLock);
                return LockResult.failure(new RuntimeException("Failed to acquire read lock"));
            }

            return held(nodeIndex, nodeLock, stamp, false, false);

        } catch (Exception e) {
            unpin(nodeLock);
            return LockResult.failure(e);
        }
    }

    /**
     * Acquire a write lock for manual management; give a successful result to {@link #releaseLock(LockResult)}
     */
    public LockResult acquireWriteLock(long nodeIndex) {
        NodeLock nodeLock = pin(nodeIndex); // until releaseLock

        try {
            long stamp = nodeLock.tryWriteLock(config.getLockTimeoutMs(), TimeUnit.MILLISECONDS);
            if (stamp == 0) {
                unpin(nodeLock);
                return LockResult.failure(new RuntimeException("Failed to acquire write lock"));
            }

            return held(nodeIndex, nodeLock, stamp, false, true);

        } catch (Exception e) {
            unpin(nodeLock);
            return LockResult.failure(e);
        }
    }

    /**
     * Remove the node locks that nobody is using and that were last acquired more than {@code maxAgeMs} ago.
     */
    public void cleanupUnusedLocks(long maxAgeMs) {
        long cutoffTime = clock.currentTimeMillis() - maxAgeMs;

        nodeLocks.forEach((nodeIndex, lock) -> {
            // retiring fails if anyone has the lock pinned, and no one can pin it afterwards
            if (lock.getLastAccessTime() < cutoffTime && lock.pins.compareAndSet(0, RETIRED)) {
                nodeLocks.remove(nodeIndex, lock);
            }
        });
    }

    /**
     * Execute operation on multiple nodes with ordered locking to prevent deadlocks
     */
    public <T> T executeMultiNode(java.util.Set<Long> nodeIndices, Supplier<T> operation) {
        if (nodeIndices.isEmpty()) {
            return operation.get();
        }

        if (nodeIndices.size() == 1) {
            return executeWrite(nodeIndices.iterator().next(), operation);
        }

        // Sort indices to ensure consistent lock ordering
        java.util.List<Long> sortedIndices = new java.util.ArrayList<>(nodeIndices);
        sortedIndices.sort(Long::compareTo);

        // Check for potential deadlock
        if (config.isEnableDeadlockDetection()) {
            checkForDeadlock(sortedIndices);
        }

        return executeOrderedLocking(sortedIndices, operation);
    }

    /**
     * Execute a read operation with appropriate locking. Acquiring the lock is retried; the operation is not, and what it
     * throws propagates unchanged. An optimistic read that a writer overtook is run again under the read lock.
     */
    public <T> T executeRead(long nodeIndex, Supplier<T> operation) {
        return executeRead(nodeIndex, operation, config.getMaxRetries());
    }

    /**
     * Execute a write operation with write locking. Acquiring the lock is retried; the operation is not, and what it
     * throws propagates unchanged.
     */
    public <T> T executeWrite(long nodeIndex, Supplier<T> operation) {
        return executeWrite(nodeIndex, operation, config.getMaxRetries());
    }

    /**
     * Get locking statistics
     */
    public java.util.Map<String, Object> getLockingStatistics() {
        java.util.Map<String, Object> stats = new java.util.HashMap<>();
        stats.put("totalNodeLocks", nodeLocks.size());
        stats.put("currentlyHeldLocks", heldLocks.get().size());
        stats.put("lockingMode", config.getMode().toString());
        stats.put("optimisticReadsEnabled", config.isUseOptimisticReads());
        stats.put("deadlockDetectionEnabled", config.isEnableDeadlockDetection());

        // Aggregate access statistics
        int totalAccess = nodeLocks.values().stream().mapToInt(NodeLock::getAccessCount).sum();
        stats.put("totalLockAccesses", totalAccess);

        return stats;
    }

    /**
     * Release a manually acquired lock. A result is released once: releasing it again, or releasing a failed result,
     * does nothing.
     *
     * @throws IllegalArgumentException if the result was not handed out by {@code acquireReadLock} or
     *                                  {@code acquireWriteLock}
     */
    public void releaseLock(LockResult result) {
        if (!result.success) {
            return;
        }
        var nodeLock = result.nodeLock;
        if (nodeLock == null) {
            throw new IllegalArgumentException("Not a lock this strategy handed out");
        }
        if (!nodeLock.held.remove(result)) {
            return;
        }
        if (!result.isOptimistic) { // an optimistic read holds nothing but its pin
            if (result.isWrite) {
                nodeLock.unlockWrite(result.stamp);
            } else {
                nodeLock.unlockRead(result.stamp);
            }
        }
        releaseLockTracking(result.nodeIndex);
        unpin(nodeLock);
    }

    /**
     * Release a manually acquired lock, named by its stamp. Releases one outstanding acquisition that matches all four
     * arguments. It cannot tell apart two holders that were given the same stamp, as optimistic readers are; use
     * {@link #releaseLock(LockResult)} for that.
     *
     * @throws IllegalMonitorStateException if a read or write lock is named that nobody holds; nothing changes. A
     *                                      release of an optimistic read that nobody holds does nothing.
     */
    public void releaseLock(long nodeIndex, long stamp, boolean isOptimistic, boolean isWrite) {
        var nodeLock = nodeLocks.get(nodeIndex);
        if (nodeLock != null) {
            for (var result : nodeLock.held) {
                if (result.stamp == stamp && result.isOptimistic == isOptimistic
                && (isOptimistic || result.isWrite == isWrite)) {
                    releaseLock(result);
                    return;
                }
            }
        }
        if (!isOptimistic) {
            throw new IllegalMonitorStateException("No such lock is held on node " + nodeIndex);
        }
    }

    /**
     * Validate an optimistic read lock
     */
    public boolean validateOptimisticLock(long nodeIndex, long stamp) {
        NodeLock nodeLock = nodeLocks.get(nodeIndex);
        return nodeLock != null && nodeLock.validate(stamp);
    }

    // Private helper methods

    private void checkForDeadlock(java.util.List<Long> requestedIndices) {
        java.util.Set<Long> currentlyHeld = heldLocks.get();

        for (Long requested : requestedIndices) {
            if (currentlyHeld.contains(requested)) {
                continue; // Already held by this thread
            }

            // Check if any held lock has higher index than requested
            for (Long held : currentlyHeld) {
                if (held > requested) {
                    throw new RuntimeException(
                    "Potential deadlock detected: holding " + held + " while requesting " + requested);
                }
            }
        }
    }

    private <T> T executeOrderedLocking(java.util.List<Long> sortedIndices, Supplier<T> operation) {
        java.util.List<LockResult> acquiredLocks = new java.util.ArrayList<>();

        try {
            // Acquire locks in order
            for (Long index : sortedIndices) {
                LockResult result = acquireWriteLock(index);
                if (!result.isSuccess()) {
                    throw new RuntimeException("Failed to acquire lock for node " + index, result.getError());
                }
                acquiredLocks.add(result);
            }

            // Execute operation with all locks held
            return operation.get();

        } finally {
            // Release locks in reverse order
            for (int i = acquiredLocks.size() - 1; i >= 0; i--) {
                releaseLock(acquiredLocks.get(i));
            }
        }
    }

    // In both, only the acquisition is retried: the operation runs under one hold, and what it throws comes out as is.

    private <T> T executeRead(long nodeIndex, Supplier<T> operation, int retries) {
        NodeLock nodeLock = pin(nodeIndex);
        try {

            if (config.isUseOptimisticReads() && config.getMode() != LockingConfig.LockingMode.CONSERVATIVE) {
                // Try optimistic read first
                long stamp = nodeLock.tryOptimisticRead();
                if (stamp != 0) {
                    T result = operation.get();
                    if (nodeLock.validate(stamp)) {
                        return result;
                    }
                    // Optimistic read failed, fall back to read lock
                }
            }

            long stamp = acquire(nodeIndex, "read", retries,
                                 () -> nodeLock.tryReadLock(config.getLockTimeoutMs(), TimeUnit.MILLISECONDS));
            try {
                trackLockAcquisition(nodeIndex);
                return operation.get();
            } finally {
                nodeLock.unlockRead(stamp);
                releaseLockTracking(nodeIndex);
            }
        } finally {
            unpin(nodeLock);
        }
    }

    private <T> T executeWrite(long nodeIndex, Supplier<T> operation, int retries) {
        NodeLock nodeLock = pin(nodeIndex);
        try {
            long stamp = acquire(nodeIndex, "write", retries,
                                 () -> nodeLock.tryWriteLock(config.getLockTimeoutMs(), TimeUnit.MILLISECONDS));
            try {
                trackLockAcquisition(nodeIndex);
                return operation.get();
            } finally {
                nodeLock.unlockWrite(stamp);
                releaseLockTracking(nodeIndex);
            }
        } finally {
            unpin(nodeLock);
        }
    }

    /** A stamp from {@code attempt}, which is made once and then up to {@code retries} more times. */
    private static long acquire(long nodeIndex, String mode, int retries, Acquisition attempt) {
        try {
            for (var i = 0; i <= retries; i++) {
                var stamp = attempt.tryAcquire();
                if (stamp != 0) {
                    return stamp;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("Interrupted while acquiring " + mode + " lock", e);
        }
        throw new RuntimeException("Failed to acquire " + mode + " lock for node " + nodeIndex);
    }

    private LockResult held(long nodeIndex, NodeLock nodeLock, long stamp, boolean isOptimistic, boolean isWrite) {
        var result = new LockResult(nodeIndex, nodeLock, stamp, isOptimistic, isWrite);
        nodeLock.held.add(result);
        trackLockAcquisition(nodeIndex);
        return result;
    }

    /**
     * The node's lock, created if need be, which cleanup leaves alone until the matching {@link #unpin}. Without
     * locking the map: this is on the path of every k-NN and collision query.
     */
    private NodeLock pin(long nodeIndex) {
        while (true) {
            var lock = nodeLocks.computeIfAbsent(nodeIndex, k -> new NodeLock(clock));
            var pins = lock.pins.get();
            if (pins == RETIRED) {
                nodeLocks.remove(nodeIndex, lock);
            } else if (lock.pins.compareAndSet(pins, pins + 1)) {
                return lock;
            }
        }
    }

    private static void unpin(NodeLock lock) {
        lock.pins.decrementAndGet();
    }

    private void releaseLockTracking(long nodeIndex) {
        if (config.isEnableDeadlockDetection()) {
            heldLocks.get().remove(nodeIndex);
        }
    }

    private void trackLockAcquisition(long nodeIndex) {
        if (config.isEnableDeadlockDetection()) {
            heldLocks.get().add(nodeIndex);
        }
    }

    /** One bounded attempt at a stamp, zero if the lock could not be had. */
    @FunctionalInterface
    private interface Acquisition {
        long tryAcquire() throws InterruptedException;
    }

    /**
     * Locking configuration and policies
     */
    public static class LockingConfig {
        private long        lockTimeoutMs           = 5000;
        private int         maxRetries              = 3;
        private boolean     useOptimisticReads      = true;
        private boolean     enableDeadlockDetection = true;
        private LockingMode mode                    = LockingMode.ADAPTIVE;

        // Getters
        public long getLockTimeoutMs() {
            return lockTimeoutMs;
        }

        public int getMaxRetries() {
            return maxRetries;
        }

        public LockingMode getMode() {
            return mode;
        }

        public boolean isEnableDeadlockDetection() {
            return enableDeadlockDetection;
        }

        public boolean isUseOptimisticReads() {
            return useOptimisticReads;
        }

        public LockingConfig withDeadlockDetection(boolean enable) {
            this.enableDeadlockDetection = enable;
            return this;
        }

        public LockingConfig withLockTimeout(long timeoutMs) {
            this.lockTimeoutMs = timeoutMs;
            return this;
        }

        public LockingConfig withMaxRetries(int retries) {
            this.maxRetries = Math.max(1, retries);
            return this;
        }

        public LockingConfig withMode(LockingMode mode) {
            this.mode = mode;
            return this;
        }

        public LockingConfig withOptimisticReads(boolean enable) {
            this.useOptimisticReads = enable;
            return this;
        }

        public enum LockingMode {
            CONSERVATIVE,   // Always use write locks, maximum safety
            ADAPTIVE,       // Use read locks when possible, write when necessary
            OPTIMISTIC     // Use optimistic reads, fallback to locks only when needed
        }
    }

    /**
     * Node-specific lock wrapper
     */
    private static class NodeLock {
        private final    java.util.Set<LockResult> held = ConcurrentHashMap.newKeySet(); // manual acquisitions
        private final    StampedLock   stampedLock    = new StampedLock();
        private final    ReadWriteLock readWriteLock  = new ReentrantReadWriteLock();
        private final    Clock         clock;
        private volatile long          lastAccessTime;
        private volatile int           accessCount    = 0;
        private final    AtomicInteger pins           = new AtomicInteger(); // users of this lock, or RETIRED

        private NodeLock(Clock clock) {
            this.clock = clock;
            this.lastAccessTime = clock.currentTimeMillis();
        }

        // Lock acquisition methods

        public int getAccessCount() {
            return accessCount;
        }

        // Statistics
        public long getLastAccessTime() {
            return lastAccessTime;
        }

        public long readLock() {
            updateAccess();
            return stampedLock.readLock();
        }

        public void readLockTraditional() {
            updateAccess();
            readWriteLock.readLock().lock();
        }

        public long tryOptimisticRead() {
            updateAccess();
            return stampedLock.tryOptimisticRead();
        }

        public long tryReadLock(long timeout, TimeUnit unit) throws InterruptedException {
            updateAccess();
            return stampedLock.tryReadLock(timeout, unit);
        }

        public boolean tryReadLockTraditional(long timeout, TimeUnit unit) throws InterruptedException {
            updateAccess();
            return readWriteLock.readLock().tryLock(timeout, unit);
        }

        public long tryWriteLock(long timeout, TimeUnit unit) throws InterruptedException {
            updateAccess();
            return stampedLock.tryWriteLock(timeout, unit);
        }

        // Traditional read/write locks for compatibility

        public boolean tryWriteLockTraditional(long timeout, TimeUnit unit) throws InterruptedException {
            updateAccess();
            return readWriteLock.writeLock().tryLock(timeout, unit);
        }

        public void unlockRead(long stamp) {
            stampedLock.unlockRead(stamp);
        }

        public void unlockReadTraditional() {
            readWriteLock.readLock().unlock();
        }

        public void unlockWrite(long stamp) {
            stampedLock.unlockWrite(stamp);
        }

        public void unlockWriteTraditional() {
            readWriteLock.writeLock().unlock();
        }

        public boolean validate(long stamp) {
            return stampedLock.validate(stamp);
        }

        public long writeLock() {
            updateAccess();
            return stampedLock.writeLock();
        }

        public void writeLockTraditional() {
            updateAccess();
            readWriteLock.writeLock().lock();
        }

        private void updateAccess() {
            lastAccessTime = clock.currentTimeMillis();
            accessCount++;
        }
    }

    /**
     * Lock acquisition result
     */
    public static class LockResult {
        private final boolean   success;
        private final long      stamp;
        private final boolean   isOptimistic;
        private final Exception error;
        // what was taken, for releaseLock; null unless the strategy handed the result out
        private final NodeLock  nodeLock;
        private final long      nodeIndex;
        private final boolean   isWrite;

        private LockResult(boolean success, long stamp, boolean isOptimistic, Exception error) {
            this.success = success;
            this.stamp = stamp;
            this.isOptimistic = isOptimistic;
            this.error = error;
            this.nodeLock = null;
            this.nodeIndex = 0;
            this.isWrite = false;
        }

        private LockResult(long nodeIndex, NodeLock nodeLock, long stamp, boolean isOptimistic, boolean isWrite) {
            this.success = true;
            this.stamp = stamp;
            this.isOptimistic = isOptimistic;
            this.error = null;
            this.nodeLock = nodeLock;
            this.nodeIndex = nodeIndex;
            this.isWrite = isWrite;
        }

        public static LockResult failure(Exception error) {
            return new LockResult(false, 0, false, error);
        }

        public static LockResult success(long stamp, boolean isOptimistic) {
            return new LockResult(true, stamp, isOptimistic, null);
        }

        public Exception getError() {
            return error;
        }

        public long getStamp() {
            return stamp;
        }

        public boolean isOptimistic() {
            return isOptimistic;
        }

        public boolean isSuccess() {
            return success;
        }
    }
}
