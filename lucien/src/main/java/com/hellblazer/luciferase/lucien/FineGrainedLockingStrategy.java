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
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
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
    // names optimistic reads; negative, so that no name is also a StampedLock stamp
    private final AtomicLong                                     optimisticNames = new AtomicLong();
    // Lock ordering for deadlock prevention
    private final ThreadLocal<java.util.Set<Long>>               heldLocks = ThreadLocal.withInitial(
    java.util.HashSet::new);

    /** The configuration this strategy was built with. */
    LockingConfig getConfig() {
        return config;
    }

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
     * Acquire a read lock for manual management.
     *
     * <p>A successful result that is not optimistic holds the lock and is to be released with
     * {@link #releaseLock(LockResult)}. An optimistic result ({@link LockResult#isOptimistic}) holds nothing and keeps
     * nothing: it may be dropped without a release. Its stamp means something only to
     * {@link #validateOptimisticLock} on this node, which answers false once a writer has had the node or
     * {@link #cleanupUnusedLocks} has removed its lock.
     */
    public LockResult acquireReadLock(long nodeIndex) {
        if (config.isUseOptimisticReads() && config.getMode() == LockingConfig.LockingMode.OPTIMISTIC) {
            var nodeLock = lockFor(nodeIndex);
            long stamp = nodeLock.tryOptimisticRead();
            if (stamp != 0) { // zero under a writer, and for good on a lock that cleanup has retired
                beforeNaming();
                return new LockResult(nodeIndex, null, name(nodeLock, stamp), true, false);
            }
        }

        NodeLock nodeLock = pin(nodeIndex); // until the lock is held, which keeps cleanup off it from then on
        try {
            long stamp = nodeLock.tryReadLock(config.getLockTimeoutMs(), TimeUnit.MILLISECONDS);
            if (stamp == 0) {
                return LockResult.failure(new RuntimeException("Failed to acquire read lock"));
            }

            trackLockAcquisition(nodeIndex);
            return new LockResult(nodeIndex, nodeLock, stamp, false, false);

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return LockResult.failure(e);
        } catch (Exception e) {
            return LockResult.failure(e);
        } finally {
            unpin(nodeLock);
        }
    }

    /**
     * Acquire a write lock for manual management; give a successful result to {@link #releaseLock(LockResult)}
     */
    public LockResult acquireWriteLock(long nodeIndex) {
        NodeLock nodeLock = pin(nodeIndex); // until the lock is held, which keeps cleanup off it from then on
        try {
            long stamp = nodeLock.tryWriteLock(config.getLockTimeoutMs(), TimeUnit.MILLISECONDS);
            if (stamp == 0) {
                return LockResult.failure(new RuntimeException("Failed to acquire write lock"));
            }

            trackLockAcquisition(nodeIndex);
            return new LockResult(nodeIndex, nodeLock, stamp, false, true);

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return LockResult.failure(e);
        } catch (Exception e) {
            return LockResult.failure(e);
        } finally {
            unpin(nodeLock);
        }
    }

    /**
     * Remove the node locks that nobody is using and that were last acquired more than {@code maxAgeMs} ago.
     */
    public void cleanupUnusedLocks(long maxAgeMs) {
        long cutoffTime = clock.currentTimeMillis() - maxAgeMs;

        nodeLocks.forEach((nodeIndex, lock) -> {
            if (lock.getLastAccessTime() >= cutoffTime || lock.pins.get() != 0) {
                return;
            }
            long stamp = lock.stampedLock.tryWriteLock();
            if (stamp == 0) {
                return; // held
            }
            // retiring fails if someone has pinned the lock meanwhile, and no one can pin it afterwards
            if (lock.pins.compareAndSet(0, RETIRED)) {
                nodeLocks.remove(nodeIndex, lock); // left write-locked: it is never used again
            } else {
                lock.unlockWrite(stamp);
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
     * Release a manually acquired lock. A result releases its hold once: releasing it again does nothing, as does
     * releasing a failed result or an optimistic one, which holds nothing.
     *
     * @throws IllegalArgumentException if a successful pessimistic result was not handed out by
     *                                  {@code acquireReadLock} or {@code acquireWriteLock}
     */
    public void releaseLock(LockResult result) {
        if (!result.success || result.isOptimistic) {
            return;
        }
        var nodeLock = result.nodeLock;
        if (nodeLock == null) {
            throw new IllegalArgumentException("Not a lock this strategy handed out");
        }
        if (!LockResult.RELEASED.compareAndSet(result, 0, 1)) {
            return;
        }
        nodeLock.unlock(result.stamp, result.isWrite);
        releaseLockTracking(result.nodeIndex);
    }

    /**
     * Release one read or write hold on a node, named by its stamp. For an optimistic read it does nothing.
     *
     * @throws IllegalMonitorStateException if no such lock is held; nothing changes
     * @deprecated a stamp does not name an acquisition: {@link StampedLock} gives equal stamps to different readers.
     *             This method releases one hold of the named kind, whoever took it, and cannot mark any
     *             {@link LockResult} released, so releasing one acquisition both here and with
     *             {@link #releaseLock(LockResult)} releases two holds. Use {@link #releaseLock(LockResult)}.
     */
    @Deprecated
    public void releaseLock(long nodeIndex, long stamp, boolean isOptimistic, boolean isWrite) {
        if (isOptimistic) {
            return;
        }
        var nodeLock = nodeLocks.get(nodeIndex);
        if (nodeLock == null || nodeLock.pins.get() == RETIRED) {
            throw new IllegalMonitorStateException("No lock is held on node " + nodeIndex);
        }
        nodeLock.unlock(stamp, isWrite);
        releaseLockTracking(nodeIndex);
    }

    /**
     * Whether the node is as it was when the stamp was taken: no writer has had it since. False may also be answered
     * for an unwritten node, after {@link #cleanupUnusedLocks} has removed its lock.
     *
     * @param stamp the stamp of an optimistic read of this node, or of a lock still held on it
     */
    public boolean validateOptimisticLock(long nodeIndex, long stamp) {
        NodeLock nodeLock = nodeLocks.get(nodeIndex);
        if (nodeLock == null) {
            return false;
        }
        if (stamp >= 0) {
            return nodeLock.validate(stamp);
        }
        var named = nodeLock.named.get(); // names are never reused, so a replacement lock cannot answer to this one
        return named != null && named.name() == stamp && nodeLock.validate(named.stamp());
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

    /**
     * The name under which an optimistic read's stamp is handed out. Reads that see the same state of a lock share one
     * name, so a node lock remembers one, however many reads are made.
     */
    private long name(NodeLock nodeLock, long stamp) {
        while (true) {
            var named = nodeLock.named.get();
            if (named != null && named.stamp() == stamp) {
                return named.name();
            }
            var name = -optimisticNames.incrementAndGet();
            // The remembered stamp only moves forward. A stamp that still validates is newer than the one remembered,
            // and a later read naming its own in between makes the compareAndSet fail. A read that a writer has
            // overtaken gets a name that is never remembered: it never validates and displaces nothing.
            if (!nodeLock.validate(stamp) || nodeLock.named.compareAndSet(named, new NamedStamp(stamp, name))) {
                return name;
            }
        }
    }

    /** Runs between an optimistic read and the naming of its stamp. A test overrides it to put a writer there. */
    void beforeNaming() {
    }

    private NodeLock lockFor(long nodeIndex) {
        return nodeLocks.computeIfAbsent(nodeIndex, k -> new NodeLock(clock));
    }

    /**
     * The node's lock, created if need be, which cleanup leaves alone until the matching {@link #unpin}. Without
     * locking the map: this is on the path of every k-NN and collision query.
     */
    private NodeLock pin(long nodeIndex) {
        while (true) {
            var lock = lockFor(nodeIndex);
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

    /** A {@link StampedLock} optimistic stamp and the name it was handed out under. */
    private record NamedStamp(long stamp, long name) {
    }

    /** One bounded attempt at a stamp, zero if the lock could not be had. */
    @FunctionalInterface
    private interface Acquisition {
        long tryAcquire() throws InterruptedException;
    }

    /**
     * Locking configuration and policies
     */
    public static class LockingConfig implements Cloneable {
        private long        lockTimeoutMs           = 5000;
        private int         maxRetries              = 3;
        private boolean     useOptimisticReads      = true;
        private boolean     enableDeadlockDetection = true;
        private LockingMode mode                    = LockingMode.ADAPTIVE;

        /** A configuration with these settings, changed independently of this one. */
        public LockingConfig copy() {
            try {
                return (LockingConfig) clone();
            } catch (CloneNotSupportedException e) {
                throw new AssertionError(e);
            }
        }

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
        private final    AtomicReference<NamedStamp> named = new AtomicReference<>(); // the last optimistic stamp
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

        private void unlock(long stamp, boolean isWrite) {
            if (isWrite) {
                stampedLock.unlockWrite(stamp);
            } else {
                stampedLock.unlockRead(stamp);
            }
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
        // what is held, for releaseLock; no lock for an optimistic read or a result the strategy did not hand out
        private static final AtomicIntegerFieldUpdater<LockResult> RELEASED =
        AtomicIntegerFieldUpdater.newUpdater(LockResult.class, "released");
        private final    NodeLock nodeLock;
        private final    long     nodeIndex;
        private final    boolean  isWrite;
        private volatile int      released;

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
