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

package com.hellblazer.luciferase.lucien.forest.ghost;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.SpatialIndex;
import com.hellblazer.luciferase.lucien.balancing.fault.GhostSyncCallback;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.neighbor.NeighborDetector;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.Lock;
import java.util.stream.Collectors;

/**
 * Manages distributed ghost layers across multiple processes.
 *
 * <p>This class coordinates ghost element creation, synchronization, and updates
 * between distributed spatial index processes. It uses {@link GhostChannel}
 * for batched communication and integrates with the local ghost boundary detection.
 *
 * <p>Simplified from original implementation by delegating communication to
 * {@link GhostChannel}, reducing LOC from 430 to ~320.
 *
 * <p><strong>Two kinds of channel.</strong> Over a plain {@link GhostChannel} a synchronization queues this rank's
 * boundary ghosts for each rank and flushes them. Over a {@link PublishingGhostChannel} it {@link #publish publishes}
 * this rank's boundary and then fetches each rank's publication, which replaces that rank's ghosts in the ghost layer
 * whole or not at all: a rank that has published nothing, does not answer, answers with something that cannot be taken,
 * or answers with a publication older than the one held when it was asked keeps the ghosts it had, and is reported as
 * timed out or failed. A reply that another synchronization of this manager has overtaken, having taken a newer
 * publication while this one was being fetched, is dropped and reported as a success: the ghosts held are newer than
 * it. A reply is also dropped when its rank was removed, or this manager shut down, while it was being fetched; that is
 * a failure unless a publication at least as new is held of the rank.
 *
 * <p>A synchronization waits for flushes or fetches no longer than the time it is given, or
 * {@link #DEFAULT_SYNC_TIMEOUT}. A flush or fetch still out then is cancelled. The time covers those waits only:
 * publishing comes before them, waits for the boundary lock and scans every key of the index. A method that returns a {@link SyncOutcome} reports in it what became of each rank and
 * throws nothing for that; a method that returns nothing throws a {@link CompletionException} when the synchronization
 * was not complete. An incomplete one is owed: the next {@link #synchronizeIfDue} runs, whatever the sync interval.
 *
 * @param <Key> the type of spatial key used by the spatial index
 * @param <ID> the type of entity identifier
 * @param <Content> the type of content stored in entities
 *
 * @author Hal Hildebrand
 */
public class DistributedGhostManager<Key extends SpatialKey<Key>, ID extends EntityID, Content> {

    /** How long a synchronization waits for the other ranks when it is not told otherwise. */
    public static final Duration DEFAULT_SYNC_TIMEOUT = Duration.ofSeconds(30);

    private static final Logger log = LoggerFactory.getLogger(DistributedGhostManager.class);

    /**
     * What became of a synchronization.
     *
     * @param timedOut    the ranks whose flush or fetch was not completed in time, and was cancelled
     * @param failed      the ranks whose flush or fetch failed, or whose publication was refused, or dropped with
     *                    nothing as new held
     * @param interrupted whether the wait was interrupted; the thread's interrupt status is kept
     * @param error       why the synchronization could not be run at all, or null
     */
    public record SyncOutcome(List<Integer> timedOut, List<Integer> failed, boolean interrupted, String error) {

        /**
         * Every rank was dealt with, or there was none. Over a {@link PublishingGhostChannel}, the ghosts of each are
         * what it had published when it was asked. Over a plain channel every flush succeeded, and what a flush has
         * delivered is the channel's.
         */
        public static final SyncOutcome COMPLETE = new SyncOutcome(List.of(), List.of(), false, null);

        public SyncOutcome {
            timedOut = List.copyOf(timedOut);
            failed = List.copyOf(failed);
        }

        public boolean complete() {
            return timedOut.isEmpty() && failed.isEmpty() && !interrupted && error == null;
        }
    }

    /** A flush and the future that completes once the fault-detection callback has heard of it. */
    private record PendingFlush(int rank, CompletableFuture<Void> flush, CompletableFuture<Void> done) {
    }

    // SpatialIndex back-reference used by createGhostsForBoundaryElement to populate real content/position
    // (Luciferase-7wzml.2). Previously unused (placeholder values were transmitted); the null-check in the
    // constructor still serves as a contract guard. RDR-008 P2 follow-up (Luciferase-703) narrowed the type
    // from AbstractSpatialIndex to SpatialIndex.
    private final SpatialIndex<Key, ID, Content> spatialIndex;
    private final GhostChannel<Key, ID, Content> ghostChannel;
    private final GhostBoundaryDetector<Key, ID, Content> localGhostManager;

    // Configuration
    private final int currentRank;
    private final long treeId;

    // Process management
    private final Set<Integer> knownRanks;

    // Synchronization control
    private volatile boolean autoSyncEnabled = true;
    private volatile long lastSyncTime = 0;
    private volatile long syncIntervalMs = 30000; // 30 seconds default
    private volatile Duration syncTimeout = DEFAULT_SYNC_TIMEOUT;

    // Clock — injected for deterministic testing; defaults to wall-clock
    private volatile Clock clock = Clock.system();

    // Fault detection callback for sync operations
    private volatile GhostSyncCallback syncCallback = null;

    // How many times a synchronization has come to be owed, and how many of those a complete one has since answered
    private final AtomicLong owedMarks = new AtomicLong();
    private final AtomicLong settledMarks = new AtomicLong();

    // Holds off writers of the index while this rank's boundary is read to be published; null if none was given
    private final Lock boundaryLock;
    // Publications are made one at a time, so the later one is the later boundary
    private final Object publishMonitor = new Object();
    private volatile boolean shutDown;
    private volatile boolean hasPublished;
    // Guards what changes the fetched ghosts: the version applied of each rank, and how often each has been removed
    private final Object replaceMonitor = new Object();
    private final Map<Integer, Long> appliedVersions = new HashMap<>();
    private final Map<Integer, Long> removals = new HashMap<>();

    /**
     * Create a distributed ghost manager. Over a {@link PublishingGhostChannel}, a caller whose index is written while
     * ghosts are published needs {@link #DistributedGhostManager(SpatialIndex, GhostChannel, GhostBoundaryDetector,
     * Lock) the constructor that takes a lock}.
     *
     * @param spatialIndex the spatial index to manage ghosts for
     * @param ghostChannel the ghost communication channel
     * @param localGhostManager the local ghost manager
     */
    public DistributedGhostManager(SpatialIndex<Key, ID, Content> spatialIndex,
                                  GhostChannel<Key, ID, Content> ghostChannel,
                                  GhostBoundaryDetector<Key, ID, Content> localGhostManager) {
        this(spatialIndex, ghostChannel, localGhostManager, null);
    }

    /**
     * As {@link #DistributedGhostManager(SpatialIndex, GhostChannel, GhostBoundaryDetector)}, with the lock that holds
     * off writers of the index.
     *
     * @param boundaryLock held while this rank's boundary is read to be published, so that the publication is the
     *                     boundary between two writes; the read lock of the index's read-write lock. Null for none
     */
    public DistributedGhostManager(SpatialIndex<Key, ID, Content> spatialIndex,
                                  GhostChannel<Key, ID, Content> ghostChannel,
                                  GhostBoundaryDetector<Key, ID, Content> localGhostManager, Lock boundaryLock) {
        this.boundaryLock = boundaryLock;
        this.spatialIndex = Objects.requireNonNull(spatialIndex);
        this.ghostChannel = Objects.requireNonNull(ghostChannel);
        this.localGhostManager = Objects.requireNonNull(localGhostManager);
        this.currentRank = ghostChannel.getCurrentRank();
        this.treeId = ghostChannel.getTreeId();

        this.knownRanks = new CopyOnWriteArraySet<>();

        log.info("Created distributed ghost manager for rank {} tree {}",
                currentRank, treeId);
    }
    
    /**
     * Inject a clock for deterministic testing.
     *
     * @param clock the clock to use (must not be null)
     */
    public void setClock(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Set how long a synchronization waits for the other ranks when no time is passed to it.
     *
     * @param timeout the wait, positive
     */
    public void setSyncTimeout(Duration timeout) {
        this.syncTimeout = requirePositive(timeout);
    }

    /** {@code timeout}, if it is one that {@link #setSyncTimeout} takes. */
    static Duration requirePositive(Duration timeout) {
        Objects.requireNonNull(timeout, "timeout must not be null");
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("timeout must be positive: " + timeout);
        }
        return timeout;
    }

    /**
     * Get the ghost layer for this distributed manager.
     * @return the ghost layer for boundary violation checking
     */
    public GhostLayer<Key, ID, Content> getGhostLayer() {
        return localGhostManager.getGhostLayer();
    }

    /**
     * Initialize the distributed ghost layer by discovering other processes
     * and performing initial synchronization.
     *
     * <p>Over a {@link PublishingGhostChannel} a rank that has not published yet makes this throw. A deployment that
     * calls {@link #publish} on every rank first does not see that. Otherwise the synchronization stays owed, and a
     * later one succeeds once the other ranks have published.
     *
     * @param serviceDiscovery the service discovery to find other processes
     * @throws CompletionException if the initial synchronization was not complete
     */
    public void initialize(ServiceDiscovery serviceDiscovery) {
        log.info("Initializing distributed ghost layer for rank {}", currentRank);

        // Discover other processes
        var endpoints = serviceDiscovery.getAllEndpoints();
        for (var rank : endpoints.keySet()) {
            if (rank != currentRank) {
                addKnownProcess(rank);
            }
        }

        // Perform initial synchronization
        synchronizeOrThrow();

        log.info("Distributed ghost layer initialized with {} known processes", knownRanks.size());
    }

    /**
     * Publish this rank's boundary, without fetching anyone else's, so that other ranks' synchronizations can take it.
     * Every synchronization does this first; a deployment calls it on its own to have every rank published before the
     * first one. It sends nothing. Over a channel that is not a {@link PublishingGhostChannel} it does nothing, as it
     * does after {@link #shutdown}.
     *
     * <p>What is published is found as the index is now, not as the last local rebuild found it: for each local element
     * with a face neighbor that another rank owns, one ghost per entity. It is read under the boundary lock, if one was
     * given, so it is the boundary between two writes of the index. An entity's content is shared with the index, not
     * copied.
     *
     * <p>Nothing is published while no owner is registered at the rank that an unregistered cell defaults to, rank 0:
     * every cell is then its own and the publication would be empty, which other ranks would take in place of its
     * ghosts. A fetch from it fails instead, as from a rank that has published nothing. A rank that has registered some
     * owners and not yet the rest is not told apart from one that has registered all: set owners before the first
     * publication.
     */
    public void publish() {
        if (!(ghostChannel instanceof PublishingGhostChannel<Key, ID, Content> publishing)) {
            return;
        }
        // The boundary lock comes first: a caller that holds the index's write lock must not wait for a publisher that
        // is waiting for that lock
        if (boundaryLock != null) {
            boundaryLock.lock();
        }
        try {
            synchronized (publishMonitor) {
                if (shutDown) {
                    return;
                }
                if (localGhostManager.ownsEveryCell()) {
                    log.debug("Rank {} has no owner registered, so nothing is another rank's: not publishing",
                              currentRank);
                    return;
                }
                var boundary = new ArrayList<GhostElement<Key, ID, Content>>();
                for (var key : localGhostManager.scanBoundary()) {
                    boundary.addAll(createGhostsForBoundaryElement(key));
                }
                publishing.publish(boundary);
                hasPublished = true;
            }
        } finally {
            if (boundaryLock != null) {
                boundaryLock.unlock();
            }
        }
    }

    /**
     * {@link #publish} again, if anything has been published: what was published may hold writes that have since been
     * taken back out of the index. A synchronization is owed when it fails.
     */
    void republish() {
        if (!hasPublished) {
            return;
        }
        try {
            publish();
        } catch (RuntimeException e) {
            markSyncOwed();
            throw e;
        }
    }

    /**
     * Whether the channel is a {@link PublishingGhostChannel}: this rank then has another rank's ghosts only as of its
     * last fetch from it.
     */
    public boolean isPublishing() {
        return ghostChannel instanceof PublishingGhostChannel;
    }

    /**
     * Create or update the distributed ghost layer: the local layer is rebuilt, and it is synchronized with the other
     * ranks as {@link #synchronizeWithAllProcesses()} does it.
     *
     * @throws CompletionException if the synchronization was not complete
     */
    public void createDistributedGhostLayer() {
        log.info("Creating distributed ghost layer for rank {}", currentRank);

        // First create local ghost layer to identify boundary elements
        localGhostManager.createGhostLayer();

        // Synchronize with all known processes
        synchronizeOrThrow();

        log.info("Distributed ghost layer creation complete");
    }
    
    /**
     * Update the distributed ghost layer after spatial index modifications.
     *
     * @throws CompletionException if a synchronization was due and was not complete
     */
    public void updateDistributedGhostLayer() {
        log.info("Updating distributed ghost layer for rank {}", currentRank);

        // Update local ghost layer
        localGhostManager.createGhostLayer(); // Recreate for now

        // Synchronize with other processes if auto-sync is enabled
        if (autoSyncEnabled && shouldPerformSync()) {
            synchronizeOrThrow();
        }

        log.info("Distributed ghost layer update complete");
    }

    /**
     * Update the distributed ghost layer after spatial index modifications that the other ranks must see now: they
     * are synchronized with whether or not auto-sync is enabled or the sync interval has passed, as
     * {@link #synchronizeWithAllProcesses(Duration)} does it.
     *
     * @param timeout how long to wait for the other ranks; none or less than none waits for nothing that is not done
     * @return what became of the synchronization
     */
    public SyncOutcome updateDistributedGhostLayer(Duration timeout) {
        localGhostManager.createGhostLayer();
        return synchronizeWithAllProcesses(timeout);
    }

    /**
     * Rebuild ONLY the local ghost layer (the two-phase clear-then-populate over the spatial index), without any
     * network sync (Luciferase-cfg4o). The caller is expected to hold the spatial-index write lock so the rebuild is
     * atomic against concurrent mutation; the (potentially blocking) sync is split out into {@link #synchronizeIfDue()}
     * so it never runs under the lock.
     */
    public void rebuildLocalGhostLayer() {
        localGhostManager.createGhostLayer();
    }

    /**
     * Run the auto-sync flush if enabled and due — intended to be called WITHOUT the index lock held
     * (Luciferase-cfg4o), since it blocks on network round-trips. It is due when the sync interval has passed or a
     * synchronization is owed.
     *
     * @throws CompletionException if it was due and was not complete
     */
    public void synchronizeIfDue() {
        if (autoSyncEnabled && shouldPerformSync()) {
            synchronizeOrThrow();
        }
    }

    /**
     * Note that the other ranks do not have this rank's ghosts as they are now: the next {@link #synchronizeIfDue}
     * runs, whatever the sync interval. A complete {@link #synchronizeWithAllProcesses()} that starts after this
     * answers it.
     */
    public void markSyncOwed() {
        owedMarks.incrementAndGet();
    }

    /** Whether a synchronization is owed: one was marked, or was not complete, and no complete one has followed. */
    public boolean isSyncOwed() {
        return owedMarks.get() > settledMarks.get();
    }

    /** As {@link #synchronizeWithAllProcesses()}, for a caller that returns nothing: what is incomplete is thrown. */
    void synchronizeOrThrow() {
        var causes = new ArrayList<Throwable>();
        var timeout = syncTimeout; // one read: the message names the time this call waited
        var outcome = synchronizeAll(timeout, causes);
        if (outcome.complete()) {
            return;
        }
        var cause = !causes.isEmpty() ? causes.getFirst()
                                      : outcome.interrupted() ? new InterruptedException()
                                                              : new TimeoutException(
                                                              "rank(s) " + outcome.timedOut() + " did not complete in "
                                                              + timeout);
        throw new CompletionException("Ghost synchronization was not complete: " + outcome, cause);
    }
    
    /**
     * Synchronize ghost elements with a specific process, as {@link #synchronizeWithAllProcesses()} does with all of
     * them, waiting no longer than the configured sync timeout.
     *
     * @param targetRank the rank of the target process
     * @return what became of the synchronization
     */
    public SyncOutcome synchronizeWithProcess(int targetRank) {
        return synchronizeWithProcess(targetRank, syncTimeout);
    }

    /**
     * Synchronize ghost elements with a specific process.
     *
     * @param targetRank the rank of the target process
     * @param timeout    how long to wait for the flush or fetch
     * @return what became of the synchronization
     */
    public SyncOutcome synchronizeWithProcess(int targetRank, Duration timeout) {
        Objects.requireNonNull(timeout, "timeout must not be null");
        if (targetRank == currentRank) {
            return SyncOutcome.COMPLETE; // No need to sync with ourselves
        }
        var causes = new ArrayList<Throwable>();
        var unpublished = publishForSync(causes);
        var outcome = unpublished != null ? unpublished
                                          : shutDown ? refusedAsShutDown(causes)
                                                     : exchange(askedOf(List.of(targetRank)), timeout, causes);
        if (!outcome.complete()) {
            markSyncOwed();
        }
        return outcome;
    }

    /**
     * Queue this rank's boundary ghosts for {@code targetRank} and start the flush, returning the flush future
     * <em>without</em> blocking (Luciferase-9m31). Lets {@link #synchronizeWithAllProcesses()} fan out to all
     * ranks concurrently and wait on them together, instead of serializing one flush at a time.
     *
     * @param targetRank the rank of the target process
     * @return the flush to {@code targetRank}
     */
    private PendingFlush queueAndFlush(int targetRank) {
        log.debug("Synchronizing ghost elements with rank {}", targetRank);

        // Get boundary elements from local ghost manager
        var boundaryElements = localGhostManager.getBoundaryElements();

        // Queue ghosts for transmission through channel
        for (var key : boundaryElements) {
            for (var ghostElement : createGhostsForBoundaryElement(key)) {
                ghostChannel.queueGhost(targetRank, ghostElement);
            }
        }

        // Fire the fault-detection sync callback on completion (Luciferase-963vw): it was registered via
        // registerSyncCallback but never invoked, so the integration was dead. Hooking it here covers both the
        // single-target (synchronizeWithProcess) and the fan-out (synchronizeWithAllProcesses) paths.
        var flush = ghostChannel.flushToTarget(targetRank);
        return new PendingFlush(targetRank, flush,
                                flush.whenComplete((result, ex) -> tellCallback(targetRank, unwrapped(ex))));
    }

    /** Tell the sync callback, if there is one, what became of a rank: {@code failure} is null on success. */
    private void tellCallback(int rank, Throwable failure) {
        var cb = syncCallback;
        if (cb == null) {
            return;
        }
        // Isolate callback exceptions (Luciferase-963vw review): whenComplete swallows them, so a buggy callback
        // would otherwise appear as a silent no-op while the flush future still completes normally. Log instead.
        try {
            if (failure == null) {
                cb.onSyncSuccess(rank);
            } else {
                cb.onSyncFailure(rank, failure instanceof Exception e ? e : new RuntimeException(failure));
            }
        } catch (RuntimeException callbackEx) {
            log.error("GhostSyncCallback threw for rank {}: {}", rank, callbackEx.getMessage(), callbackEx);
        }
    }

    private static Throwable unwrapped(Throwable failure) {
        return failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
    }

    /** Publish ahead of a synchronization: null when that is done, else the outcome of one that cannot be run. */
    private SyncOutcome publishForSync(List<Throwable> causes) {
        try {
            publish();
            return null;
        } catch (RuntimeException e) {
            log.warn("Ghost sync: rank {} could not publish its boundary", currentRank, e);
            causes.add(e);
            return new SyncOutcome(List.of(), List.of(), false, "publication failed: " + e.getMessage());
        }
    }

    /**
     * Synchronize with all known processes, waiting no longer than the configured sync timeout.
     *
     * @return what became of the synchronization
     */
    public SyncOutcome synchronizeWithAllProcesses() {
        return synchronizeWithAllProcesses(syncTimeout);
    }

    /**
     * Synchronize with all known processes.
     *
     * @param timeout how long to wait for all of their flushes or fetches together
     * @return what became of the synchronization
     */
    public SyncOutcome synchronizeWithAllProcesses(Duration timeout) {
        Objects.requireNonNull(timeout, "timeout must not be null");
        return synchronizeAll(timeout, new ArrayList<>());
    }

    /** The outcome of a synchronization asked of a manager that has been shut down, and so takes part in nothing. */
    private SyncOutcome refusedAsShutDown(List<Throwable> causes) {
        var refusal = new IllegalStateException("the ghost manager of rank " + currentRank + " is shut down");
        causes.add(refusal);
        return new SyncOutcome(List.of(), List.of(), false, refusal.getMessage());
    }

    private SyncOutcome synchronizeAll(Duration timeout, List<Throwable> causes) {
        // What is owed when this starts is what a complete run of it answers
        var owedAtStart = owedMarks.get();
        // Published even with no rank to fetch from: another rank may know this one
        var unpublished = publishForSync(causes);
        if (unpublished != null) {
            markSyncOwed();
            return unpublished;
        }
        // All noted before any is asked: a rank removed while another is being asked was removed during this run
        var asked = askedOf(knownRanks);
        // Looked at after the ranks: shutdown clears them, so that none is left says nothing by now
        if (shutDown) {
            return refusedAsShutDown(causes);
        }
        if (asked.isEmpty()) {
            log.debug("No known processes to synchronize with");
            lastSyncTime = clock.currentTimeMillis();
            settledMarks.accumulateAndGet(owedAtStart, Math::max);
            return SyncOutcome.COMPLETE;
        }

        log.info("Synchronizing with {} known processes", asked.size());

        // Fan out to all known remote processes concurrently (Luciferase-9m31), then wait on them together rather
        // than blocking on each rank's in turn.
        var outcome = exchange(asked, timeout, causes);

        // An incomplete synchronization is owed, however recent the last complete one
        if (outcome.complete()) {
            lastSyncTime = clock.currentTimeMillis();
            settledMarks.accumulateAndGet(owedAtStart, Math::max);
            log.info("Synchronization complete for {} processes", asked.size());
        } else {
            markSyncOwed();
        }
        return outcome;
    }

    /** Send to, or fetch from, the ranks of {@code asked}, as the channel does it. */
    private SyncOutcome exchange(Map<Integer, Asked> asked, Duration timeout, List<Throwable> causes) {
        if (ghostChannel instanceof PublishingGhostChannel<Key, ID, Content> publishing) {
            return fetch(publishing, asked, timeout, causes);
        }
        return await(asked.keySet().stream().map(this::queueAndFlush).toList(), timeout, causes);
    }

    /**
     * Fetch each rank's publication, waiting no longer than {@code timeout} for all of them, and put each that came in
     * place of that rank's ghosts. A publication is put there by this thread after the wait, so a fetch that was given
     * up on changes nothing whenever it ends.
     */
    private SyncOutcome fetch(PublishingGhostChannel<Key, ID, Content> publishing, Map<Integer, Asked> asked,
                              Duration timeout, List<Throwable> causes) {
        var calls = new LinkedHashMap<Integer, CompletableFuture<PublishingGhostChannel.Publication<Key, ID, Content>>>();
        for (var rank : asked.keySet()) {
            try {
                calls.put(rank, publishing.fetch(rank));
            } catch (RuntimeException e) {
                calls.put(rank, CompletableFuture.failedFuture(e));
            }
        }
        var interrupted = waitFor(calls.values(), timeout);

        var timedOut = new ArrayList<Integer>();
        var failed = new ArrayList<Integer>();
        calls.forEach((rank, call) -> {
            if (!call.isDone() && call.cancel(true)) {
                if (!interrupted) {
                    timedOut.add(rank);
                    log.warn("Ghost sync: rank {} did not answer within {}; fetch cancelled, its ghosts are kept",
                             rank, timeout);
                }
                tellCallbackOfAsked(rank, asked.get(rank),
                                    new CancellationException("fetch from rank " + rank + " cancelled"));
                return;
            }
            try {
                replaceGhosts(rank, asked.get(rank), call.join());
                tellCallbackOfAsked(rank, asked.get(rank), null);
            } catch (RuntimeException e) {
                var cause = unwrapped(e);
                failed.add(rank);
                causes.add(cause);
                log.warn("Ghost sync: nothing was taken from rank {}: {}", rank, cause.getMessage());
                tellCallbackOfAsked(rank, asked.get(rank), cause);
            }
        });
        Collections.sort(timedOut);
        Collections.sort(failed);
        return new SyncOutcome(timedOut, failed, interrupted, null);
    }

    /** What was so of a rank when it was asked: how often it had been removed, and the version held of it, if any. */
    private record Asked(long removals, Long version) {
    }

    /**
     * Put a publication in place of the rank's ghosts, or refuse it and leave them as they are. A publication is
     * dropped when the rank was removed, or this manager shut down, while it was being fetched, and when another
     * synchronization has overtaken it. A dropped one is a success only if ghosts at least as new are held of the rank.
     *
     * @throws IllegalStateException if the publication is refused, or is dropped with nothing as new held
     */
    private void replaceGhosts(int rank, Asked asked, PublishingGhostChannel.Publication<Key, ID, Content> publication) {
        synchronized (replaceMonitor) {
            var applied = appliedVersions.get(rank);
            if (shutDown) {
                throw new IllegalStateException(
                "the publication of rank " + rank + " was dropped: the manager was shut down while it was fetched");
            }
            if (removals.getOrDefault(rank, 0L) != asked.removals()) {
                // Added again, and fetched by another synchronization since
                if (applied != null && applied >= publication.version()) {
                    return;
                }
                throw new IllegalStateException(
                "the publication of rank " + rank + " was dropped: the rank was removed while it was fetched");
            }
            // The ghost layer cannot tell the kind of the first key it is given: the index can
            var root = spatialIndex instanceof AbstractSpatialIndex<Key, ID, Content> index ? index.rootKey() : null;
            for (var ghost : publication.ghosts()) {
                if (root != null) {
                    requireSameKind(root, ghost.getSpatialKey(), rank);
                }
                if (ghost.getOwnerRank() != rank) {
                    throw new IllegalStateException(
                    "the publication of rank " + rank + " holds a ghost owned by rank " + ghost.getOwnerRank());
                }
            }
            // Older than what was held when it was asked for: the publisher has gone back
            if (asked.version() != null && publication.version() < asked.version()) {
                throw new IllegalStateException(
                "stale publication from rank " + rank + ": version " + publication.version()
                + " is older than version " + asked.version() + " already held. A rank that restarted with its clock "
                + "behind stays stale until it is removed and added again, or its clock passes that version");
            }
            if (applied != null && publication.version() < applied) {
                log.debug("Another synchronization has taken version {} of rank {}: version {} is dropped", applied,
                          rank, publication.version());
                return;
            }
            localGhostManager.getGhostLayer().replaceRankGhosts(rank, publication.ghosts());
            appliedVersions.put(rank, publication.version());
        }
    }

    private void requireSameKind(Key root, Key key, int rank) {
        try {
            root.compareTo(key);
        } catch (ClassCastException e) {
            throw new IllegalStateException(
            "the publication of rank " + rank + " holds a key of another kind of index: " + key, e);
        }
    }

    /** What is so of each of {@code ranks} now. */
    private Map<Integer, Asked> askedOf(Collection<Integer> ranks) {
        synchronized (replaceMonitor) {
            var asked = new LinkedHashMap<Integer, Asked>();
            for (var rank : ranks) {
                asked.put(rank, new Asked(removals.getOrDefault(rank, 0L), appliedVersions.get(rank)));
            }
            return asked;
        }
    }

    /**
     * {@link #tellCallback}, for a rank that was fetched from. Nothing is told of a rank removed since it was asked and
     * not added again, nor after {@link #shutdown}: it is not a rank of this manager's to report healthy or failed.
     */
    private void tellCallbackOfAsked(int rank, Asked asked, Throwable failure) {
        synchronized (replaceMonitor) {
            if (shutDown || (removals.getOrDefault(rank, 0L) != asked.removals() && !knownRanks.contains(rank))) {
                return;
            }
        }
        tellCallback(rank, failure);
    }

    /** Wait for the calls, no longer than {@code timeout} in all. True if the wait was interrupted. */
    private static boolean waitFor(Collection<? extends CompletableFuture<?>> calls, Duration timeout) {
        try {
            CompletableFuture.allOf(calls.toArray(CompletableFuture<?>[]::new))
                             .get(TimeUnit.NANOSECONDS.convert(timeout), TimeUnit.NANOSECONDS);
        } catch (TimeoutException | ExecutionException | CancellationException e) {
            // each call is examined by the caller
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return true;
        }
        return false;
    }

    /**
     * Wait for the flushes, no longer than {@code timeout} in all, and cancel those not completed by then. What made a
     * flush fail is added to {@code causes}.
     */
    private SyncOutcome await(List<PendingFlush> flushes, Duration timeout, List<Throwable> causes) {
        var interrupted = waitFor(flushes.stream().map(PendingFlush::done).toList(), timeout);

        var timedOut = new ArrayList<Integer>();
        var failed = new ArrayList<Integer>();
        for (var pending : flushes) {
            if (!pending.flush().isDone() && pending.flush().cancel(true)) {
                if (!interrupted) {
                    timedOut.add(pending.rank());
                    log.warn("Ghost sync: rank {} did not complete within {}; flush cancelled", pending.rank(),
                             timeout);
                }
                continue;
            }
            try {
                // The flush is complete here. A callback still running on the thread that completed it is not waited
                // for past the deadline.
                (pending.done().isDone() ? pending.done() : pending.flush()).join();
            } catch (CompletionException | CancellationException e) {
                failed.add(pending.rank());
                causes.add(e.getCause() != null ? e.getCause() : e);
                log.warn("Ghost sync: flush to rank {} failed: {}", pending.rank(), e.getMessage());
            }
        }
        Collections.sort(timedOut);
        Collections.sort(failed);
        return new SyncOutcome(timedOut, failed, interrupted, null);
    }
    
    /**
     * Add a known process rank for ghost communication.
     * 
     * @param rank the process rank to add
     */
    public void addKnownProcess(int rank) {
        if (rank != currentRank) {
            knownRanks.add(rank);
            log.debug("Added known process rank: {}", rank);
        }
    }
    
    /**
     * Remove a process rank (e.g., if it becomes unavailable). Over a {@link PublishingGhostChannel} the rank's ghosts
     * are dropped from the ghost layer and the version held of it is forgotten, so a rank added again is taken whatever
     * its version, and the channel {@link PublishingGhostChannel#forget forgets} how it reached the rank, so that one
     * added again is found where it is then.
     *
     * <p>A rank that restarted has to be removed and added again by every rank that holds ghosts of it, when the
     * deployment's membership says it left and came back (a Fireflies view change, where Fireflies is the membership).
     *
     * @param rank the process rank to remove
     */
    public void removeKnownProcess(int rank) {
        synchronized (replaceMonitor) {
            knownRanks.remove(rank);
            removals.merge(rank, 1L, Long::sum);
            appliedVersions.remove(rank);
            if (rank != currentRank && ghostChannel instanceof PublishingGhostChannel) {
                localGhostManager.getGhostLayer().dropRankGhosts(rank);
            }
        }
        // Outside the monitor: closing a connection is the transport's business and may take its time
        if (rank != currentRank && ghostChannel instanceof PublishingGhostChannel<Key, ID, Content> publishing) {
            publishing.forget(rank);
        }
        log.debug("Removed process rank: {}", rank);
    }
    
    /**
     * Set element ownership information for distributed ghost detection.
     *
     * <p><b>Owner-map unification (Luciferase-9m31).</b> Delegates to
     * {@link GhostBoundaryDetector#setElementOwner} — the detector's owner map is the single source of truth.
     * The local boundary scan ({@link GhostBoundaryDetector#createGhostLayer}) reads that same map, so owners
     * set here <em>do</em> drive local cross-shape ghost creation. (Previously the manager kept a separate
     * map that the scan never read, so external Forest-partition ownership set via the manager silently had no
     * effect on the local scan.)
     *
     * @param key the spatial key
     * @param ownerRank the rank of the process that owns this element
     */
    public void setElementOwner(Key key, int ownerRank) {
        localGhostManager.setElementOwner(key, ownerRank);
    }

    /**
     * Get the owner rank for a spatial key, read through the unified owner map (Luciferase-9m31).
     *
     * <p>Delegates to {@link GhostBoundaryDetector#getElementOwner}, so the default for an unregistered key is
     * the detector's convention (rank 0), not the manager's former {@code currentRank} default. The two now
     * agree by construction. Callers that classify partition seams must, as the detector does, exclude
     * locally-present keys before consulting this default (see {@link GhostBoundaryDetector#getElementOwner}).
     *
     * @param key the spatial key
     * @return the registered owner rank, or 0 if none was registered
     */
    public int getElementOwner(Key key) {
        return localGhostManager.getElementOwner(key);
    }

    /** The rank registered for {@code key} with {@link #setElementOwner}, empty where none is. */
    public OptionalInt registeredOwner(Key key) {
        return localGhostManager.registeredOwner(key);
    }
    
    /**
     * Enable or disable automatic synchronization.
     * 
     * @param enabled true to enable auto-sync, false to disable
     */
    public void setAutoSyncEnabled(boolean enabled) {
        this.autoSyncEnabled = enabled;
        log.info("Auto-sync {}", enabled ? "enabled" : "disabled");
    }
    
    /**
     * Set the synchronization interval in milliseconds.
     *
     * @param intervalMs the sync interval in milliseconds
     */
    public void setSyncInterval(long intervalMs) {
        this.syncIntervalMs = intervalMs;
        log.info("Sync interval set to {} ms", intervalMs);
    }

    /**
     * Pause automatic ghost synchronization during recovery.
     * Prevents new sync operations from starting.
     */
    public void pauseAutoSync() {
        setAutoSyncEnabled(false);
        log.info("Ghost auto-sync paused for recovery");
    }

    /**
     * Resume automatic ghost synchronization after recovery.
     * Re-enables periodic sync operations.
     */
    public void resumeAutoSync() {
        setAutoSyncEnabled(true);
        log.info("Ghost auto-sync resumed after recovery");
    }

    /**
     * Get statistics about the distributed ghost layer.
     *
     * @return map of statistics
     */
    public Map<String, Object> getStatistics() {
        var stats = new HashMap<String, Object>();
        stats.put("currentRank", currentRank);
        stats.put("treeId", treeId);
        stats.put("ghostType", ghostChannel.getGhostType());
        stats.put("knownProcesses", knownRanks.size());
        stats.put("trackedElements", localGhostManager.getTrackedOwnerCount());
        stats.put("autoSyncEnabled", autoSyncEnabled);
        stats.put("lastSyncTime", lastSyncTime);
        stats.put("syncIntervalMs", syncIntervalMs);
        stats.put("pendingGhosts", ghostChannel.getTotalPendingCount());

        return stats;
    }
    
    /**
     * Shutdown the distributed ghost manager. Over a {@link PublishingGhostChannel} this rank's publication is
     * withdrawn, and the ghosts fetched from other ranks are dropped; nothing is published or fetched into the ghost
     * layer afterwards.
     */
    public void shutdown() {
        log.info("Shutting down distributed ghost manager for rank {}", currentRank);

        retire();

        // Clear ghost channel
        ghostChannel.clear();

        // Clear internal state (owners live on the detector after unification — Luciferase-9m31)
        knownRanks.clear();
        localGhostManager.clearElementOwners();
    }

    /**
     * Take no further part: withdraw what was published and drop what was fetched. Nothing is published or fetched into
     * the ghost layer afterwards. The channel and the registered owners are left, for the manager that takes this one's
     * place.
     */
    void retire() {
        synchronized (publishMonitor) {
            shutDown = true;
            if (ghostChannel instanceof PublishingGhostChannel<Key, ID, Content> publishing) {
                publishing.withdraw();
            }
        }
        synchronized (replaceMonitor) {
            appliedVersions.keySet().forEach(localGhostManager.getGhostLayer()::dropRankGhosts);
            appliedVersions.clear();
        }
    }

    // Private helper methods

    /**
     * Create ghost elements for a locally-owned boundary element by looking up real entity data from the
     * spatial index (Luciferase-7wzml.2). Returns one {@link GhostElement} per entity stored at {@code key}.
     *
     * <p>Previous implementation used placeholder values ({@code (Content) new byte[0]}, position (0,0,0),
     * and {@code currentRank} as the owner) — the unchecked cast is gone and content/position are populated
     * from the live index. {@code ownerRank} remains {@code currentRank} because boundary elements are locally
     * owned by definition (they are present in the local index and at the partition seam).
     *
     * <p>Returns an empty list if the key is not found in the index (race: element removed between boundary
     * scan and transmission). The caller skips empty results.
     *
     * @param key a locally-owned spatial key identified as a partition-boundary element
     * @return list of ghost elements (one per entity at this key), or empty if the key is absent
     */
    private List<GhostElement<Key, ID, Content>> createGhostsForBoundaryElement(Key key) {
        // O(log N) direct key lookup — replaces former O(N) nodes().filter().findFirst() scan (Luciferase-7wzml.2 H1)
        var entityIds = spatialIndex.getEntityIdsAt(key);
        if (entityIds.isEmpty()) {
            log.debug("Boundary key {} has no entities in the local index — skipping ghost transmission", key);
            return List.of();
        }
        var result = new ArrayList<GhostElement<Key, ID, Content>>();
        for (var entityId : entityIds) {
            // Content is what the entity carries and may be null. The position, read after it, says whether the entity
            // is still there: one removed between the boundary scan and here is skipped.
            var content = spatialIndex.getEntity(entityId);
            var position = spatialIndex.getEntityPosition(entityId);
            if (position == null) {
                log.debug("Entity {} at boundary key {} has no position — skipping ghost", entityId, key);
                continue;
            }
            result.add(new GhostElement<>(key, entityId, content, new Point3f(position), currentRank, treeId));
        }
        return result;
    }

    /**
     * Register a sync callback for fault detection during ghost synchronization.
     *
     * <p>The callback will be invoked on sync success/failure events to enable
     * fault detection and recovery coordination. Use {@link com.hellblazer.luciferase.lucien.balancing.SimpleGhostSyncAdapter}
     * to adapt sync events to fault handler notifications.
     *
     * @param callback the sync callback to register (typically SimpleGhostSyncAdapter)
     */
    public void registerSyncCallback(GhostSyncCallback callback) {
        this.syncCallback = callback;
        if (callback != null) {
            log.debug("Registered sync callback for rank {}", currentRank);
        }
    }

    /**
     * Get the registered sync callback.
     *
     * @return the sync callback, or null if not registered
     */
    public GhostSyncCallback getSyncCallback() {
        return syncCallback;
    }

    private boolean shouldPerformSync() {
        return autoSyncEnabled &&
               (isSyncOwed() || (clock.currentTimeMillis() - lastSyncTime) > syncIntervalMs);
    }
}
