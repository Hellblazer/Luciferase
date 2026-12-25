/*
 * Copyright (c) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published
 * by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.lucien.forest.ghost.grpc;

import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.forest.ghost.PublishingGhostChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.locks.ReentrantLock;

/**
 * gRPC-based ghost channel: a {@link PublishingGhostChannel} over {@link GhostCommunicationManager}.
 *
 * <p><strong>Publish and fetch.</strong> Ghost content moves by {@link #publish} and {@link #fetch}, which is how
 * {@code DistributedGhostManager} uses this channel. A publication is held by this rank's communication manager and is
 * the reply to another rank's request for the tree that names no boundary keys; a fetch sends that request. The tree
 * identifier names one distributed tree, so every rank uses the same one for it, and one channel publishes each tree of
 * a communication manager.
 *
 * <p><strong>Queue and flush.</strong> {@link #queueGhost} and the flushes remain for callers that use them. A batch is
 * sent as a ghost request that carries the keys of its ghosts, the sender's own elements, and the reply is dropped: a
 * flush moves no ghost content in either direction, and a successful one says only that the rank answered.
 *
 * @param <Key> the type of spatial key
 * @param <ID> the type of entity identifier
 * @param <Content> the type of content stored in entities
 *
 * @author Hal Hildebrand
 */
public class GrpcGhostChannel<Key extends SpatialKey<Key>, ID extends EntityID, Content>
    implements PublishingGhostChannel<Key, ID, Content> {

    private static final Logger log = LoggerFactory.getLogger(GrpcGhostChannel.class);

    private final GhostCommunicationManager<Key, ID, Content> communicationManager;
    private final int currentRank;
    private final long treeId;
    private final GhostType ghostType;

    // Batching infrastructure
    // Per-target queues. ConcurrentLinkedQueue is thread-safe for concurrent add/poll, and
    // flushToTarget drains via poll() (never removing the map entry), so a queueGhost racing a
    // concurrent flush of the same target can never NPE or lose an element (Luciferase-3ko).
    private final Map<Integer, Queue<GhostElement<Key, ID, Content>>> queuedGhosts;
    // Batches sent because their queue filled that are still out, which the next flushToTarget of that rank answers for.
    // One is forgotten as it completes; a failure is kept in earlyFailures, one for each rank, until that flush.
    private final Map<Integer, Set<CompletableFuture<Void>>> earlyBatches = new ConcurrentHashMap<>();
    private final Map<Integer, Throwable> earlyFailures = new ConcurrentHashMap<>();
    // Held, for one rank, while its queue is drained into a batch and the batch registered, and while a flush collects
    // the batches registered: a flush cannot run between the drain and the registration and miss the batch
    private final Map<Integer, ReentrantLock> rankLocks = new ConcurrentHashMap<>();
    private final int batchSize;

    /**
     * Create a gRPC ghost channel.
     *
     * @param communicationManager the underlying gRPC communication manager
     * @param currentRank the rank of this process
     * @param treeId the tree identifier
     * @param ghostType the type of ghosts to transmit
     */
    public GrpcGhostChannel(GhostCommunicationManager<Key, ID, Content> communicationManager,
                           int currentRank,
                           long treeId,
                           GhostType ghostType) {
        this(communicationManager, currentRank, treeId, ghostType, 100);
    }

    /**
     * Create a gRPC ghost channel with custom batch size.
     *
     * @param communicationManager the underlying gRPC communication manager
     * @param currentRank the rank of this process
     * @param treeId the tree identifier
     * @param ghostType the type of ghosts to transmit
     * @param batchSize the maximum number of ghosts to batch per transmission
     */
    public GrpcGhostChannel(GhostCommunicationManager<Key, ID, Content> communicationManager,
                           int currentRank,
                           long treeId,
                           GhostType ghostType,
                           int batchSize) {
        this.communicationManager = Objects.requireNonNull(communicationManager);
        this.currentRank = currentRank;
        this.treeId = treeId;
        this.ghostType = Objects.requireNonNull(ghostType);
        this.batchSize = batchSize;
        this.queuedGhosts = new ConcurrentHashMap<>();

        log.debug("Created GrpcGhostChannel for rank {} tree {} with batch size {}",
                 currentRank, treeId, batchSize);
    }

    @Override
    public void publish(List<GhostElement<Key, ID, Content>> boundary) {
        communicationManager.publishGhosts(treeId, this, ghostType, boundary);
    }

    @Override
    public CompletableFuture<Publication<Key, ID, Content>> fetch(int targetRank) {
        return communicationManager.fetchPublicationAsync(targetRank, treeId, ghostType);
    }

    @Override
    public void withdraw() {
        communicationManager.withdrawGhosts(treeId, this);
    }

    @Override
    public void forget(int rank) {
        communicationManager.forgetRank(rank);
    }

    /**
     * Queue a ghost element for batched transmission to a target process.
     *
     * @param targetRank the rank of the target process
     * @param ghostElement the ghost element to send
     */
    @Override
    public void queueGhost(int targetRank, GhostElement<Key, ID, Content> ghostElement) {
        if (targetRank == currentRank) {
            log.debug("Skipping ghost queue for self (rank {})", currentRank);
            return;
        }

        // Capture the queue reference rather than re-getting it: a concurrent flushToTarget must
        // not be able to null out the local 'queue' between the add and the size check.
        var queue = queuedGhosts.computeIfAbsent(targetRank, k -> new ConcurrentLinkedQueue<>());
        queue.add(ghostElement);

        // Auto-flush when the batch fills. Advisory/best-effort: ConcurrentLinkedQueue.size() is O(n) and
        // not atomic with add(), so the queue may transiently exceed batchSize under concurrent producers
        // -- acceptable for a batched best-effort ghost channel (batchSize is small, ~100 by default).
        if (queue.size() >= batchSize) {
            sendEarly(targetRank);
        }
    }

    private void sendEarly(int targetRank) {
        var lock = lockOf(targetRank);
        lock.lock();
        try {
            var sent = drainAndSend(targetRank);
            var early = earlyBatches.computeIfAbsent(targetRank, k -> ConcurrentHashMap.newKeySet());
            early.add(sent);
            sent.whenComplete((r, t) -> {
                lock.lock();
                try {
                    // A batch a flush has claimed is that flush's to report
                    if (early.remove(sent) && t != null) {
                        earlyFailures.put(targetRank, t);
                    }
                } finally {
                    lock.unlock();
                }
            });
        } finally {
            lock.unlock();
        }
    }

    private ReentrantLock lockOf(int targetRank) {
        return rankLocks.computeIfAbsent(targetRank, k -> new ReentrantLock());
    }

    /** The batches sent early to a rank that no flush has claimed and that are still out (test seam). */
    int earlyBatchCount(int targetRank) {
        var early = earlyBatches.get(targetRank);
        return early == null ? 0 : early.size();
    }

    /**
     * Send a batch of ghost elements immediately to a target process.
     * This bypasses the queue and sends directly.
     *
     * @param targetRank the rank of the target process
     * @param ghosts the ghost elements to send
     * @return CompletableFuture that completes when transmission finishes, and fails if the batch was not accepted.
     *         Cancelling it cancels the call
     */
    public CompletableFuture<Void> sendBatch(int targetRank, List<GhostElement<Key, ID, Content>> ghosts) {
        if (targetRank == currentRank || ghosts.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        log.debug("Sending batch of {} ghosts to rank {}", ghosts.size(), targetRank);

        // Convert ghost elements to keys for the request
        var boundaryKeys = ghosts.stream()
                                 .map(GhostElement::getSpatialKey)
                                 .toList();

        var call = communicationManager.requestGhostsAsync(targetRank, treeId, ghostType, boundaryKeys);
        var sent = call.thenAccept(response -> {
            if (response == null) {
                throw new IllegalStateException(
                    "rank " + targetRank + " did not accept a batch of " + ghosts.size() + " ghosts");
            }
            log.debug("Successfully sent batch of {} ghosts to rank {}", ghosts.size(), targetRank);
        });
        sent.whenComplete((r, e) -> {
            if (sent.isCancelled()) {
                call.cancel(true);
            } else if (e != null) {
                log.error("Error sending batch to rank {}: {}", targetRank, e.getMessage());
            }
        });
        return sent;
    }

    /**
     * Flush all queued ghosts to their target processes.
     * This sends all pending batches and clears the queues.
     *
     * @return CompletableFuture that completes when all flushes finish
     */
    public CompletableFuture<Void> flush() {
        if (queuedGhosts.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        log.debug("Flushing queued ghosts to {} targets", queuedGhosts.size());

        var futures = new ArrayList<CompletableFuture<Void>>();

        for (var targetRank : new ArrayList<>(queuedGhosts.keySet())) {
            var future = flushToTarget(targetRank);
            futures.add(future);
        }

        return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]));
    }

    /**
     * Flush queued ghosts to a specific target process.
     *
     * @param targetRank the rank of the target process
     * @return CompletableFuture that completes when the queued ghosts, and any batch sent early because the queue
     *         filled, have been sent; it fails if one of them was not. Cancelling it cancels the calls still out
     */
    @Override
    public CompletableFuture<Void> flushToTarget(int targetRank) {
        var batches = new ArrayList<CompletableFuture<Void>>();
        var lock = lockOf(targetRank);
        lock.lock();
        try {
            var failure = earlyFailures.remove(targetRank);
            if (failure != null) {
                batches.add(CompletableFuture.failedFuture(failure));
            }
            var early = earlyBatches.get(targetRank);
            if (early != null) {
                for (var sent : early) {
                    if (early.remove(sent)) {
                        batches.add(sent);
                    }
                }
            }
            batches.add(drainAndSend(targetRank));
        } finally {
            lock.unlock();
        }

        var flush = CompletableFuture.allOf(batches.toArray(CompletableFuture<?>[]::new));
        flush.whenComplete((r, e) -> {
            if (flush.isCancelled()) {
                batches.forEach(batch -> batch.cancel(true));
            }
        });
        return flush;
    }

    private CompletableFuture<Void> drainAndSend(int targetRank) {
        // Drain via poll() instead of remove()-then-read: the entry stays in the map, so a
        // concurrent queueGhost.add() to the same target is never orphaned — it either lands in
        // this batch (polled) or remains for the next flush. ConcurrentLinkedQueue makes the
        // concurrent add/poll safe (no ConcurrentModificationException). (Luciferase-3ko)
        var queue = queuedGhosts.get(targetRank);
        if (queue == null) {
            return CompletableFuture.completedFuture(null);
        }
        var batch = new ArrayList<GhostElement<Key, ID, Content>>();
        for (GhostElement<Key, ID, Content> element; (element = queue.poll()) != null; ) {
            batch.add(element);
        }
        if (batch.isEmpty()) {
            return CompletableFuture.completedFuture(null);
        }

        return sendBatch(targetRank, batch);
    }

    /**
     * Get the number of queued ghosts for a target process.
     *
     * @param targetRank the rank of the target process
     * @return the number of queued ghosts
     */
    public int getPendingCount(int targetRank) {
        var queue = queuedGhosts.get(targetRank);
        return queue != null ? queue.size() : 0;
    }

    /**
     * Get the total number of queued ghosts across all targets.
     *
     * @return the total number of queued ghosts
     */
    @Override
    public int getTotalPendingCount() {
        return queuedGhosts.values().stream()
                          .mapToInt(Queue::size)
                          .sum();
    }

    /**
     * Get all target ranks with pending ghosts.
     *
     * @return set of target ranks with queued ghosts
     */
    public Set<Integer> getTargetsWithPending() {
        return new HashSet<>(queuedGhosts.keySet());
    }

    /**
     * Clear all queued ghosts without sending them.
     */
    @Override
    public void clear() {
        queuedGhosts.clear();
        earlyBatches.clear();
        earlyFailures.clear();
        log.debug("Cleared all queued ghosts");
    }

    /**
     * Get the current rank.
     *
     * @return the current process rank
     */
    @Override
    public int getCurrentRank() {
        return currentRank;
    }

    /**
     * Get the tree ID.
     *
     * @return the tree identifier
     */
    @Override
    public long getTreeId() {
        return treeId;
    }

    /**
     * Get the ghost type.
     *
     * @return the ghost type
     */
    @Override
    public GhostType getGhostType() {
        return ghostType;
    }
}
