/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.lucien.balancing;

import com.hellblazer.luciferase.lucien.internal.TimingClocks;
import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ghost.DistributedGhostManager;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostLayer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Implements Phase 3 of parallel balancing: the cross-partition refinement protocol.
 *
 * <p>This class coordinates distributed tree balancing across multiple partitions using
 * an iterative refinement protocol. Rounds run until every partition reports itself balanced, up to
 * {@link BalanceConfiguration#maxRounds()} of them; the number is not derived from the number of partitions.
 *
 * <p>Each refinement round:
 * <ol>
 *   <li>Identifies boundary elements needing refinement using level information</li>
 *   <li>Sends RefinementRequest to neighbor partitions via the domain exchange interface</li>
 *   <li>Receives RefinementResponse with already-deserialized domain ghost elements</li>
 *   <li>Applies ghost elements to local forest</li>
 *   <li>Synchronizes all partitions via barrier</li>
 *   <li>Checks convergence (no more refinements needed)</li>
 * </ol>
 *
 * <p>A round waits for its neighbours no longer than {@link BalanceConfiguration#timeoutPerRound()}, its own local work
 * apart. Three quarters of that, from when the requests are sent, are for the responses. A request still unanswered
 * then is cancelled; one that failed or was cancelled is counted in {@link BalanceMetrics#requestsUnanswered()} and
 * logged. The round proceeds with the responses it has, and the next round finds the violations again and asks again.
 * The ghost re-synchronization that follows the local subdivisions has the last quarter and whatever the responses left
 * of theirs, so a silent neighbour does not use up its time. One that fails or is not complete in that time is counted
 * by rank in {@link BalanceMetrics#resyncsUnanswered()} and run again in the next round. A round that sent a request or
 * ran a re-synchronization is not locally balanced, so a silent neighbour never yields a convergence claim.
 *
 * <p>Where ghosts are pushed to this partition ({@link #setGhostRefetch} unset), nothing fetches a neighbour's ghosts
 * again, so the answers retire what is gone, of the ghosts of the answering rank that were held, when the request was
 * sent, in one of the asked cells or below one. Any response retires those it supersedes: held in a cell that strictly
 * contains one where the response places the same entity, of the same tree, and not listed in their own cell. A
 * complete response ({@link RefinementResponse#complete()}) retires every one it does not list in its cell, whether its
 * entity has moved away or gone too; one that is not complete says nothing of an entity it leaves out, so that ghost
 * stays. Nothing outside the asked cells is touched, and neither is a ghost that arrived after the request was sent. A
 * responder therefore answers with all it holds in the cells it was asked about, not only the elements beside the
 * requester's: a ghost it leaves out of a complete answer is dropped. A ghost of an entity the responder's tree already
 * has one of in that cell replaces it.
 *
 * <p>So where a responder's answers are not complete, no answer retires the ghost of an entity that has gone. The
 * result may name it ({@link BalanceResult#unconfirmedGhosts()}), but only if this partition asks about it often
 * enough. A request is sent only for a violation where the ghost is the coarser side, and asks about that ghost's
 * cell and the local one, so a ghost is counted only if it is held in a cell so asked, or below one. A round counts
 * when that request went out and was not reported failed, and no answer listed the ghost. A request that timed out
 * on this partition's wait is such a round; one answered with {@link RefinementResponse#empty()}, which stands for a
 * rank not reached, is not. After {@link BalanceConfiguration#unconfirmedGhostRounds()} such rounds of one balance the
 * ghost is named. Much is not named: a
 * departed ghost finer than the local element beside it makes this partition refine its own element and sends no
 * request, a ghost that causes no violation is not asked about for its own sake, over a publishing channel nothing is
 * counted, and a balance with fewer asking rounds names nothing. An empty list is therefore no evidence that the
 * ghosts held are current. A named ghost stays held: over a publishing channel every round already fetches the
 * owner's whole set, which drops a departed entity's ghost (next paragraph), and over a channel that only pushes
 * there is nothing to ask for it again with.
 *
 * <p>Where this partition has another's ghosts only as of its last fetch from it, {@link #setGhostRefetch} is set, and
 * every round after the first fetches before it looks for violations: a partition that subdivided in a round published
 * before the barrier that ended it, so the next round's fetch sees it, and no agreement between partitions is needed.
 * Such a fetch is not a re-synchronization in the sense above, so a round that only fetched can be locally balanced; one
 * whose fetch was not complete cannot. Nor can the first round, whose ghosts no barrier orders after the other
 * partitions' publications, so a balance takes at least two rounds. The fetch has up to a quarter of the round, which
 * comes out of the wait for the responses.
 *
 * <p>A round ends with the registry's barrier and all-reduce, which wait for every other partition. They are waited for
 * no longer than {@link BalanceConfiguration#endOfRoundFactor()} times {@link BalanceConfiguration#timeoutPerRound()};
 * if they have not returned by then the call is interrupted and the balance is a failure. The number given to the
 * barrier counts on from one balance to the next, so a late arrival at a round of an abandoned balance does not meet a
 * round of the next one. The count belongs to the instance: use one phase, or one balancer, per registry, since two on
 * one registry give the same numbers.
 *
 * <p>{@link #execute} reports success only when the partitions converged; otherwise the result is a failure whose
 * message says why.
 *
 * <p>Based on the p4est parallel AMR algorithm (Burstedde et al., SIAM 2011).
 *
 * <p>Thread-safe: Uses immutable configuration and thread-safe exchange/registry.
 *
 * @param <Key> the spatial key type (MortonKey, TetreeKey, etc.)
 * @param <ID> the entity ID type
 * @param <Content> the content type stored with entities
 * @author hal.hildebrand
 */
public class CrossPartitionBalancePhase<Key extends SpatialKey<Key>, ID extends EntityID, Content> {

    private static final Logger log = LoggerFactory.getLogger(CrossPartitionBalancePhase.class);

    private final RefinementExchange<Key, ID, Content> exchange;
    private final ParallelBalancer.PartitionRegistry registry;
    private final BalanceConfiguration config;

    private volatile Clock clock = Clock.system();

    // Forest context for violation detection and ghost element application
    private volatile Forest<Key, ID, Content> forest;
    private volatile GhostLayer<Key, ID, Content> ghostLayer;
    private volatile TwoOneBalanceChecker<Key, ID, Content> balanceChecker;

    // Luciferase-m27q (S9): hook invoked once per round after local subdivisions to re-synchronize the ghost layer
    // before the next balance-check. Default is a no-op (single-partition / tests that re-sync externally);
    // cross-partition wiring sets the ghost manager's refresh. What that refresh delivers is its channel's.
    private volatile GhostResync ghostResync = remaining -> DistributedGhostManager.SyncOutcome.COMPLETE;
    // The fetch run at the start of each round after the first; null where ghosts are delivered without being asked for
    private volatile GhostResync ghostRefetch;

    // How many balances this instance has been asked to run, for the numbers given to the barrier
    private final AtomicInteger balances = new AtomicInteger();
    // Set while a re-synchronization is owed: by a run that ended without a complete one
    private volatile boolean resyncPending;

    /**
     * Create a new cross-partition balance phase.
     *
     * @param exchange the domain exchange interface for refinement requests
     * @param registry the partition registry for coordination
     * @param config the balance configuration
     * @throws NullPointerException if any parameter is null
     */
    public CrossPartitionBalancePhase(RefinementExchange<Key, ID, Content> exchange,
                                      ParallelBalancer.PartitionRegistry registry,
                                      BalanceConfiguration config) {
        this.exchange = Objects.requireNonNull(exchange, "exchange cannot be null");
        this.registry = Objects.requireNonNull(registry, "registry cannot be null");
        this.config = Objects.requireNonNull(config, "config cannot be null");
    }

    /**
     * Set forest context for violation detection and refinement.
     *
     * @param forest the local forest containing local elements
     * @param ghostLayer the ghost layer for boundary element checking
     * @throws NullPointerException if forest or ghostLayer is null
     */
    public void setForestContext(Forest<Key, ID, Content> forest,
                                 GhostLayer<Key, ID, Content> ghostLayer) {
        this.forest = Objects.requireNonNull(forest, "forest cannot be null");
        this.ghostLayer = Objects.requireNonNull(ghostLayer, "ghostLayer cannot be null");
        this.balanceChecker = new TwoOneBalanceChecker<>();
        log.debug("Forest context set: forest with {} trees, {} ghost elements",
                 forest.getTreeCount(), ghostLayer.getNumGhostElements());
    }

    /**
     * Override the balance checker after {@link #setForestContext} (test seam, Luciferase-m27q). Lets a test drive
     * the round loop with a controlled violation set, since constructing a Morton-detectable local-coarser violation
     * geometrically is intricate and orthogonal to the local-refinement path under test. Not used in production.
     *
     * @param balanceChecker the checker to use (must not be null)
     */
    void setBalanceChecker(TwoOneBalanceChecker<Key, ID, Content> balanceChecker) {
        this.balanceChecker = Objects.requireNonNull(balanceChecker, "balanceChecker cannot be null");
    }

    /**
     * Set the ghost re-synchronization hook (Luciferase-m27q, S9). Invoked after this partition's local subdivisions,
     * and again in each later round until it reports itself complete, so that the ranks' ghosts can be brought up to
     * date before the next balance-check. Defaults to a no-op.
     *
     * <p>A complete outcome says only what the hook's transport says. Over a
     * {@link com.hellblazer.luciferase.lucien.forest.ghost.PublishingGhostChannel}, {@code GrpcGhostChannel} among
     * them, this partition's ghosts of each rank are what that rank had published when it was asked. A partition that
     * subdivides publishes in this hook, and the others see that only when they fetch again: set
     * {@link #setGhostRefetch} as well, or a partition that subdivides nothing keeps the ghosts it started with.
     *
     * @param ghostResync the re-sync action (must not be null)
     */
    public void setGhostResync(GhostResync ghostResync) {
        this.ghostResync = Objects.requireNonNull(ghostResync, "ghostResync cannot be null");
    }

    /**
     * Set the fetch that every round after the first starts with, for a transport that hands this partition another
     * rank's ghosts only when it asks, as a
     * {@link com.hellblazer.luciferase.lucien.forest.ghost.PublishingGhostChannel} does. Setting it also means that the
     * first round claims no balance, and that a response's ghosts are not added beside ghosts already held. Unset by
     * default. {@link DefaultParallelBalancer} sets it over a publishing channel.
     *
     * @param ghostRefetch brings this partition's ghosts of the other ranks up to date
     */
    public void setGhostRefetch(GhostResync ghostRefetch) {
        this.ghostRefetch = Objects.requireNonNull(ghostRefetch, "ghostRefetch cannot be null");
    }

    /**
     * Inject a clock for deterministic testing (Clock-injection mandate, Luciferase-mt7hi).
     *
     * @param clock the clock to use
     * @throws IllegalArgumentException if the clock has no {@code nanoTime()}; nothing changes
     */
    public void setClock(Clock clock) {
        this.clock = TimingClocks.requireTiming(clock);
    }

    /**
     * Execute refinement rounds for cross-partition balance.
     *
     * <p>Rounds are run until:
     * <ul>
     *   <li>Convergence is detected (no more refinements needed)</li>
     *   <li>Maximum rounds configured is reached</li>
     *   <li>The thread is interrupted while waiting for the other partitions; the result is a failure and the interrupt
     *   is kept</li>
     *   <li>The other partitions do not end a round in time; the result is a failure</li>
     * </ul>
     * The result is also a failure when the rounds run out before the partitions converge, for whatever reason.
     *
     * @param forest the forest to balance
     * @param initiatorRank the rank of the partition initiating balance
     * @param totalPartitions the total number of partitions
     * @return the balance result with metrics
     * @throws NullPointerException if forest is null
     */
    public BalanceResult execute(Forest<Key, ID, Content> forest, int initiatorRank, int totalPartitions) {
        return execute(forest, initiatorRank, totalPartitions, false);
    }

    /**
     * As {@link #execute(Forest, int, int)}, for a caller whose ghost exchange did not complete: with
     * {@code resyncOwed} the first round runs the re-synchronization hook whether or not it subdivides anything.
     */
    BalanceResult execute(Forest<Key, ID, Content> forest, int initiatorRank, int totalPartitions, boolean resyncOwed) {
        return execute(forest, initiatorRank, totalPartitions, resyncOwed, balances.incrementAndGet());
    }

    /**
     * As {@link #execute(Forest, int, int, boolean)}, for a caller that counts its own balances: {@code balance} is the
     * number of this one, from 1, and every partition has to give the same one to the same balance.
     */
    BalanceResult execute(Forest<Key, ID, Content> forest, int initiatorRank, int totalPartitions, boolean resyncOwed,
                          int balance) {
        Objects.requireNonNull(forest, "forest cannot be null");

        // Rounds that have asked about each pushed ghost without an answer listing it, by the ghost object held
        var unconfirmed = new IdentityHashMap<GhostElement<Key, ID, Content>, Integer>();
        var result = runRounds(forest, initiatorRank, totalPartitions, resyncOwed, balance, unconfirmed);
        return reportUnconfirmed(result, unconfirmed);
    }

    private BalanceResult runRounds(Forest<Key, ID, Content> forest, int initiatorRank, int totalPartitions,
                                    boolean resyncOwed, int balance,
                                    Map<GhostElement<Key, ID, Content>, Integer> unconfirmed) {

        log.info("Starting cross-partition balance: initiator={}, partitions={}", initiatorRank, totalPartitions);

        // Luciferase-uhsn: execute() is the canonical LIVE path — it detects violations and sends per-target-rank
        // requests inline via the exchange (see executeRefinementRound). RefinementCoordinator.coordinateRefinement
        // is the separate unit-level convergence harness and is intentionally NOT on this path (driving it here would
        // discard the response->ghostLayer application that executeRefinementRound performs).

        var metrics = new BalanceMetrics();
        var startTime = clock.currentTimeMillis();
        var totalRefinements = 0;
        var owed = resyncOwed || resyncPending;

        try {
            // The exchange's own deadline has to reach as far as a round does
            exchange.setRequestTimeout(config.timeoutPerRound());

            // Luciferase-uhsn (B10b — D2): iterate until a global Allreduce-LAND reports EVERY partition is locally
            // balanced (no 2:1 violations this round), mirroring t8_forest_balance's `while (!done_global)`. The
            // round count is therefore data-driven — a balanced forest converges in one round — NOT a fixed
            // ceil(log2 P). config.maxRounds() is only a safety cap against non-termination.
            log.debug("Executing cross-partition balance via Allreduce-LAND convergence (maxRounds={})",
                     config.maxRounds());

            var converged = false;
            RefinementRoundResult last = null;

            for (int round = 1; round <= config.maxRounds(); round++) {
                var roundResult = executeRefinementRound(round, owed, metrics, unconfirmed);
                totalRefinements += roundResult.refinementsApplied();
                metrics.recordRound(java.time.Duration.ofMillis(roundResult.roundTimeMillis()));
                last = roundResult;
                owed = roundResult.owed();
                if (roundResult.interrupted()) {
                    return new BalanceResult(false, metrics.snapshot(), totalRefinements,
                                             "Interrupted waiting for refinement responses at round " + round);
                }
                if (roundResult.resync().interrupted()) {
                    return new BalanceResult(false, metrics.snapshot(), totalRefinements,
                                             "Interrupted during ghost resync at round " + round);
                }

                // Synchronize after each round, and terminate globally: logical-AND every partition's "I am locally
                // balanced" flag. A round that did not end for every partition claims nothing, so it is a failure
                // (BalanceResult has no converged flag of its own to carry the shortfall).
                boolean globallyConverged;
                try {
                    globallyConverged = endRound(round, (balance - 1) * config.maxRounds() + round,
                                                 roundResult.locallyBalanced());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    log.warn("Interrupted while synchronizing at round {}", round);
                    return new BalanceResult(false, metrics.snapshot(), totalRefinements,
                                             "Interrupted while synchronizing at round " + round);
                } catch (TimeoutException e) {
                    log.warn(e.getMessage());
                    return new BalanceResult(false, metrics.snapshot(), totalRefinements, e.getMessage());
                }
                if (globallyConverged) {
                    log.info("Converged after {} rounds (global Allreduce-LAND)", round);
                    converged = true;
                    break;
                }
            }

            var elapsed = clock.currentTimeMillis() - startTime;
            log.info("Cross-partition balance complete: refinements={}, converged={}, time={}ms",
                    totalRefinements, converged, elapsed);

            if (!converged) {
                var message = String.format("Balance did not converge in %d rounds; in the last of them %s",
                                            config.maxRounds(), shortfall(last));
                log.warn(message);
                return new BalanceResult(false, metrics.snapshot(), totalRefinements, message);
            }

            return BalanceResult.success(metrics.snapshot(), totalRefinements);

        } catch (Exception e) {
            log.error("Cross-partition balance failed", e);
            return new BalanceResult(false, metrics.snapshot(), totalRefinements, e.getMessage());
        } finally {
            resyncPending = owed;
        }
    }

    /** Whether the last run ended with a ghost re-synchronization still owed. */
    boolean resyncOwed() {
        return resyncPending;
    }

    /**
     * How long the end of a round is waited for: {@link BalanceConfiguration#endOfRoundFactor()} round timeouts.
     * Another partition may still be in the ghost exchange that precedes the rounds, in its round, or at local work.
     */
    Duration roundEndWait() {
        return BoundedCall.times(config.timeoutPerRound(), config.endOfRoundFactor());
    }

    /**
     * The barrier and the all-reduce that end a round, waited for no longer than {@link #roundEndWait()}. The registry
     * blocks and another partition may never arrive, so they run on a thread of their own, which is interrupted when
     * this one stops waiting.
     *
     * @param round   the round of this balance
     * @param barrier the number the barrier is given
     * @return whether every partition reported itself balanced
     */
    private boolean endRound(int round, int barrier, boolean locallyBalanced)
    throws InterruptedException, TimeoutException {
        var wait = roundEndWait();
        var abandoned = new AtomicBoolean();
        try {
            return BoundedCall.within(wait, "balance-round-end-" + barrier, abandoned, () -> {
                registry.barrier(barrier);
                // Nobody waits for this thread any more: it casts no vote
                if (abandoned.get()) {
                    throw new InterruptedException("abandoned after the barrier of round " + round);
                }
                log.trace("Barrier synchronization complete for round {}", round);
                return registry.allReduceConverged(locallyBalanced);
            });
        } catch (TimeoutException e) {
            throw new TimeoutException("The partitions did not end round " + round + " within " + wait);
        }
    }

    /**
     * Execute a single refinement round with neighbor communication.
     *
     * <p>Executes the refinement protocol:
     * <ol>
     *   <li>Identify boundary elements needing refinement</li>
     *   <li>Create refinement requests for each boundary</li>
     *   <li>Send requests to neighbors (using butterfly pattern in Phase C)</li>
     *   <li>Collect and process responses</li>
     *   <li>Apply refinements to local forest</li>
     *   <li>Determine if more refinement is needed</li>
     * </ol>
     *
     * @param roundNumber the current round number
     * @param resyncOwed whether the ghost re-synchronization has to run even if this round subdivides nothing
     * @param metrics where requests sent, requests unanswered and re-synchronizations unanswered are counted
     * @return the result of this refinement round
     */
    private RefinementRoundResult executeRefinementRound(int roundNumber, boolean resyncOwed, BalanceMetrics metrics,
                                                         Map<GhostElement<Key, ID, Content>, Integer> unconfirmed) {
        log.debug("Executing refinement round {}", roundNumber);
        var startTime = clock.nanoTime();
        // Set once the round may have changed a tree: from then on a failure leaves a re-synchronization owed
        var adapting = false;
        var applied = new AtomicInteger();

        try {
            // No forest context => nothing to detect; the partition is trivially locally balanced
            // (t8_forest_balance's done=1). No vacuous request is synthesized (Luciferase-uhsn).
            if (balanceChecker == null || forest == null || ghostLayer == null) {
                log.warn("Forest context not set; round {} has no violations to process", roundNumber);
                var elapsed0 = Math.max(1L, (clock.nanoTime() - startTime) / 1_000_000L);
                return new RefinementRoundResult(0, true, false, elapsed0, List.of(), List.of(), false,
                                                 DistributedGhostManager.SyncOutcome.COMPLETE, resyncOwed, null);
            }

            // Over a transport that only hands over what is asked for, ask: every other rank published what it did in
            // the rounds before this one ahead of the barrier that ended the last of them
            var fetch = ghostRefetch;
            var fetched = DistributedGhostManager.SyncOutcome.COMPLETE;
            var fetchTook = Duration.ZERO;
            var owedAtStart = resyncOwed;
            if (fetch != null && roundNumber > 1) {
                var from = clock.nanoTime();
                fetched = resync(fetch, roundNumber, resyncReserve(), metrics);
                fetchTook = Duration.ofNanos(clock.nanoTime() - from);
                if (fetched.interrupted()) {
                    var elapsedMs = Math.max(1L, (clock.nanoTime() - startTime) / 1_000_000L);
                    return new RefinementRoundResult(0, false, false, elapsedMs, List.of(), List.of(), false, fetched,
                                                     resyncOwed, null);
                }
                // It publishes as well as fetches, so a complete one pays what was owed
                owedAtStart = resyncOwed && !fetched.complete();
            }

            // Phase 1: detect 2:1 violations. "Locally balanced" iff none remain (the Allreduce-LAND input). Every
            // violation is either local-coarser (-> local queue) or ghost-coarser (-> remote request), so
            // violations.isEmpty() is exactly the design's "produced no remote requests AND queued no local
            // refinements this round". NOTE: this partition does not subdivide (m27q/B10c owns that), so a forest with
            // unresolved violations stays locally-unbalanced every round and the loop runs to the maxRounds safety
            // cap — convergence of a genuinely unbalanced forest only becomes reachable once m27q applies refinements.
            var violations = balanceChecker.findViolations(ghostLayer, forest);

            // Phase 2: build per-target-rank requests. Grouping ALL violations by sourceRank and routing each group
            // through createRefinementRequests applies D3 (ghost-coarser -> remote request keyed by that rank;
            // local-coarser -> the checker's local refinement queue for m27q/B10c) and yields one request per remote
            // rank. Overwrite the placeholder roundNumber with the actual round (D1; 0 collides with the butterfly
            // sentinel and must never reach the wire).
            var ts = clock.currentTimeMillis();
            var localRank = registry.getCurrentPartitionId();
            var byRank = violations.stream()
                .collect(Collectors.groupingBy(TwoOneBalanceChecker.BalanceViolation::sourceRank));
            var requestsByRank = new java.util.HashMap<Integer, RefinementRequest<Key>>();
            for (var entry : byRank.entrySet()) {
                var reqs = balanceChecker.createRefinementRequests(entry.getValue(), ts, localRank);
                if (!reqs.isEmpty()) {
                    var r = reqs.get(0); // createRefinementRequests emits exactly one request per sourceRank group
                    requestsByRank.put(entry.getKey(),
                        new RefinementRequest<>(r.requesterRank(), r.requesterTreeId(), roundNumber,
                                                r.treeLevel(), r.boundaryKeys(), r.timestamp()));
                }
            }

            // Phase 3: send each request to its target (ghost-owner) rank carrying REAL boundary keys, all of them
            // before waiting on any, so that a silent rank uses none of another's time.
            var pending = new LinkedHashMap<Integer, CompletableFuture<RefinementResponse<Key, ID, Content>>>();
            var heldWhenAsked = new HashMap<Integer, List<GhostElement<Key, ID, Content>>>();
            // Taken as the requests are sent, once for all of them: what arrives after this is not retired
            var ghostsByRank = requestsByRank.isEmpty() ? Map.<Integer, List<GhostElement<Key, ID, Content>>>of()
                                                        : ghostsByRank();
            var unsent = new ArrayList<Integer>();
            for (var entry : requestsByRank.entrySet()) {
                var targetRank = entry.getKey();
                var req = entry.getValue();
                try {
                    heldWhenAsked.put(targetRank, ResponseGhosts.heldIn(ghostsByRank.getOrDefault(targetRank, List.of()),
                                                                        req.boundaryKeys()));
                    pending.put(targetRank, exchange.requestRefinementAsync(
                        targetRank, req.requesterTreeId(), req.roundNumber(), req.treeLevel(), req.boundaryKeys()));
                    metrics.recordRefinementRequested();
                } catch (Exception e) {
                    log.warn("Round {}: request to rank {} failed: {}", roundNumber, targetRank, e.getMessage());
                    unsent.add(targetRank);
                }
            }
            // The wait starts now that the requests are out: finding the violations does not use up the neighbours' time
            var sentAt = pending.isEmpty() ? 0L : clock.nanoTime();
            var answers = awaitResponses(roundNumber, pending,
                                         pending.isEmpty() ? Duration.ZERO : requestWait(fetchTook));
            var waited = pending.isEmpty() ? Duration.ZERO : Duration.ofNanos(clock.nanoTime() - sentAt);
            answers.unanswered().forEach(rank -> metrics.recordRequestUnanswered());
            answers.failed().forEach(rank -> metrics.recordRequestUnanswered());
            unsent.forEach(rank -> metrics.recordRequestUnanswered());
            var responses = answers.responses();

            // Phase 4: apply returned domain ghost elements (the remote's refined children become finer local
            // ghosts). This stays ghost-only — the LOCAL SpatialIndex refinement is Phase 5.
            applyRefinementResponses(answers.byRank(), heldWhenAsked);
            var asked = new HashMap<>(heldWhenAsked);
            asked.keySet().removeAll(unsent);
            asked.keySet().removeAll(answers.failed());
            countUnconfirmed(unconfirmed, asked, answers.byRank());

            // Phase 5 (Luciferase-m27q, B10c): consume the local refinement queue — for violations where the LOCAL
            // element is the coarser side (createRefinementRequests routed these to the queue, not the wire),
            // subdivide the local node by one level so the next round sees it balanced. The ghost re-sync hook runs
            // once after the local adapt (partition-balance S9), before the next balance-check.
            adapting = true;
            applyLocalRefinements(roundNumber, applied);
            var localSubdivides = applied.get();

            // Re-synchronize the ghosts after a local adapt or while one is owed
            var resync = fetched;
            var due = localSubdivides > 0 || owedAtStart;
            var resynced = !answers.interrupted() && due;
            if (resynced) {
                resync = resync(ghostResync, roundNumber, resyncWait(fetchTook.plus(waited)), metrics);
            }
            // An interrupted round does not run it and still owes it
            var owed = resynced ? !resync.complete() : due;
            // The neighbours may still be judging by the ghosts this round replaced, or had not yet been given them when
            // it started, so it claims nothing
            var judgedCurrent = fetch == null || (roundNumber > 1 && fetched.complete());
            var locallyBalanced = violations.isEmpty() && !resynced && !resyncOwed && judgedCurrent;

            log.debug("Refinement round {}: {} violations, {} remote requests, {} responses, {} local subdivides, "
                     + "locallyBalanced={}",
                     roundNumber, violations.size(), requestsByRank.size(), responses.size(), localSubdivides,
                     locallyBalanced);

            var elapsedMs = Math.max(1L, (clock.nanoTime() - startTime) / 1_000_000L);
            // refinementsApplied counts ACTUAL local subdivisions this round (review MEDIUM-1) — not the violation
            // count — so totalRefinements / converged() reflect work done, and a round that drains keys but cannot
            // subdivide any of them (see applyLocalRefinements warn) is distinguishable from real progress.
            var failed = new ArrayList<>(unsent);
            failed.addAll(answers.failed());
            Collections.sort(failed);
            return new RefinementRoundResult(localSubdivides, locallyBalanced, !violations.isEmpty(), elapsedMs,
                                             answers.unanswered(), failed, answers.interrupted(), resync, owed,
                                             null);

        } catch (Exception e) {
            log.error("Error in refinement round {}", roundNumber, e);
            var elapsedMs = Math.max(1L, (clock.nanoTime() - startTime) / 1_000_000L);
            // On error, do not claim convergence — let the loop continue up to maxRounds.
            var owed = resyncOwed || adapting;
            return new RefinementRoundResult(applied.get(), false, false, elapsedMs, List.of(), List.of(), false,
                                             owed ? notRun(e) : DistributedGhostManager.SyncOutcome.COMPLETE, owed,
                                             String.valueOf(e.getMessage()));
        }
    }

    /**
     * Wait for the responses of a round. A request still unanswered after the wait is cancelled, which releases the
     * transport's call, and its rank is reported, as is the rank of a failed request.
     *
     * @param roundNumber current round (logging only)
     * @param pending the requests sent, by target rank
     * @param wait how long to wait for all of them together
     * @return the responses, the ranks that did not answer in time or failed, and whether the wait was interrupted
     */
    private Answers<Key, ID, Content> awaitResponses(
        int roundNumber, Map<Integer, CompletableFuture<RefinementResponse<Key, ID, Content>>> pending,
        Duration wait) {
        var interrupted = false;
        try {
            CompletableFuture.allOf(pending.values().toArray(CompletableFuture<?>[]::new))
                             .get(TimeUnit.NANOSECONDS.convert(wait), TimeUnit.NANOSECONDS);
        } catch (TimeoutException | ExecutionException | CancellationException e) {
            // each request is examined below
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            interrupted = true;
        }

        var responses = new LinkedHashMap<Integer, RefinementResponse<Key, ID, Content>>();
        var unanswered = new ArrayList<Integer>();
        var failed = new ArrayList<Integer>();
        for (var entry : pending.entrySet()) {
            var rank = entry.getKey();
            var future = entry.getValue();
            if (!future.isDone() && future.cancel(true)) {
                if (interrupted) {
                    log.warn("Round {}: interrupted; request to rank {} cancelled", roundNumber, rank);
                } else {
                    unanswered.add(rank);
                    log.warn("Round {}: rank {} did not answer within {}; request cancelled", roundNumber, rank, wait);
                }
                continue;
            }
            try {
                responses.put(rank, future.join());
            } catch (CompletionException | CancellationException e) {
                log.warn("Round {}: request to rank {} failed: {}", roundNumber, rank, e.getMessage());
                failed.add(rank);
            }
        }
        return new Answers<>(responses, List.copyOf(unanswered), List.copyOf(failed), interrupted);
    }

    /** The part of a round kept for the re-synchronization, whatever the requests take. */
    private Duration resyncReserve() {
        return config.timeoutPerRound().dividedBy(4);
    }

    /** How long the responses of a round are waited for. */
    private Duration requestWait() {
        return config.timeoutPerRound().minus(resyncReserve());
    }

    /** {@link #requestWait()}, less the time the fetch at the start of the round took of its quarter. */
    private Duration requestWait(Duration fetchTook) {
        var reserve = resyncReserve();
        return requestWait().minus(fetchTook.compareTo(reserve) < 0 ? fetchTook : reserve);
    }

    /** How long the re-synchronization has, after {@code waited} on the fetch and the responses. */
    private Duration resyncWait(Duration waited) {
        var left = config.timeoutPerRound().minus(waited);
        var reserve = resyncReserve();
        return left.compareTo(reserve) < 0 ? reserve : left;
    }

    /** Run a re-synchronization hook, counting the ranks it did not reach. */
    private DistributedGhostManager.SyncOutcome resync(GhostResync hook, int roundNumber, Duration wait,
                                                       BalanceMetrics metrics) {
        DistributedGhostManager.SyncOutcome outcome;
        try {
            outcome = Objects.requireNonNull(hook.resync(wait), "the ghost resync reported no outcome");
        } catch (RuntimeException e) {
            log.warn("Round {}: ghost resync failed", roundNumber, e);
            return notRun(e);
        }
        outcome.timedOut().forEach(rank -> metrics.recordResyncUnanswered());
        outcome.failed().forEach(rank -> metrics.recordResyncUnanswered());
        return outcome;
    }

    private static DistributedGhostManager.SyncOutcome notRun(Exception e) {
        return new DistributedGhostManager.SyncOutcome(List.of(), List.of(), false, String.valueOf(e.getMessage()));
    }

    /** Why the last round left the partitions unconverged. */
    private String shortfall(RefinementRoundResult last) {
        var reasons = new ArrayList<String>();
        if (!last.unanswered().isEmpty()) {
            reasons.add("rank(s) " + last.unanswered() + " did not answer within " + requestWait());
        }
        if (!last.failed().isEmpty()) {
            reasons.add("request(s) to rank(s) " + last.failed() + " failed");
        }
        var resync = last.resync();
        if (!resync.timedOut().isEmpty()) {
            reasons.add("ghost resync to rank(s) " + resync.timedOut() + " was not completed in the round's time");
        }
        if (!resync.failed().isEmpty()) {
            reasons.add("ghost resync to rank(s) " + resync.failed() + " failed");
        }
        if (resync.error() != null) {
            reasons.add("ghost resync could not run: " + resync.error());
        }
        if (last.error() != null) {
            reasons.add("the round failed: " + last.error());
        }
        if (reasons.isEmpty()) {
            reasons.add(last.violations() ? "2:1 violations remain" : "the partitions did not all report balanced");
        }
        if (ghostRefetch != null && config.maxRounds() < 2) {
            reasons.add("over a publishing channel the first round claims no balance, so maxRounds must be at least 2");
        }
        return String.join("; ", reasons);
    }

    /**
     * Consume the local refinement queue and subdivide each local-coarser node by one level (Luciferase-m27q, B10c).
     *
     * <p>{@link TwoOneBalanceChecker#createRefinementRequests} routed local-coarser violations (where this partition
     * is the side that must refine) to {@link TwoOneBalanceChecker#drainLocalRefinements}. Here we drain that queue
     * and call {@link SpatialIndex#subdivide} on the owning tree for each key, refining the coarse node by one level
     * so the next round's {@code findViolations} sees the boundary balanced. If any node was actually refined, the
     * caller runs the ghost re-sync hook (S9) so a stale ghost cannot mask a violation before the next
     * balance-check.
     *
     * @param roundNumber current round (logging only)
     * @param applied     counts each node as it is subdivided, so that a failure part way leaves the count
     */
    private void applyLocalRefinements(int roundNumber, AtomicInteger applied) {
        if (balanceChecker == null || forest == null) {
            return;
        }
        var localKeys = balanceChecker.drainLocalRefinements();
        if (localKeys.isEmpty()) {
            return;
        }
        for (var key : localKeys) {
            for (var tree : forest.getAllTrees()) {
                // A split tree's entities are in its children, and its index takes no writes
                if (tree.isSubdivided()) {
                    continue;
                }
                var index = tree.getSpatialIndex();
                if (index.containsSpatialKey(key)) {
                    boolean refined;
                    try {
                        refined = index.subdivide(key);
                    } catch (IllegalStateException e) {
                        // A tree removed, merged away or split since the listing has an index that takes no writes
                        if (forest.getTree(tree.getTreeId()) == tree && !tree.isSubdivided()) {
                            throw e;
                        }
                        log.warn("Round {}: tree {} is not refined: it has been removed or split since the trees "
                                 + "were listed", roundNumber, tree.getTreeId(), e);
                        continue;
                    }
                    if (refined) {
                        applied.incrementAndGet();
                    } else {
                        // subdivide() forces geometric refinement (Luciferase-7gnh2), so the single-octant case is
                        // now resolvable. A false here means the key is absent, already at maxDepth, or the index
                        // has no on-demand subdivision (e.g. SFCArrayIndex). The violation can't be resolved
                        // locally, so the Allreduce-LAND loop would run to maxRounds for it; surface it.
                        log.warn("Round {}: local refinement key {} could not be subdivided (unresolvable local "
                                 + "violation for index {})", roundNumber, key, index.getClass().getSimpleName());
                    }
                    break;
                }
            }
        }
        log.debug("Round {}: drained {} local refinement key(s), subdivided {}", roundNumber, localKeys.size(),
                  applied.get());
    }

    /**
     * Identify refinement needs using TwoOneBalanceChecker and coordinate with RefinementCoordinator.
     *
     * <p>This method implements the core refinement protocol:
     * <ol>
     *   <li>Uses balanceChecker to find all 2:1 violations</li>
     *   <li>Groups violations by source rank (partition)</li>
     *   <li>Builds RefinementRequest for each rank group</li>
     *   <li>Sends requests in parallel via coordinator</li>
     *   <li>Collects and aggregates responses</li>
     * </ol>
     *
     * @param roundNumber the current round number
     * @param targetRounds the target number of rounds
     * @param balanceChecker the checker to detect violations
     * @param sender the {@link RefinementRequestSender} seam that dispatches the requests
     * @return RoundResult with violations processed, round status, and timing
     * @throws java.util.concurrent.TimeoutException if requests timeout
     * @throws InterruptedException if interrupted while waiting
     */
    public RefinementCoordinator.RoundResult identifyRefinementNeeds(
        int roundNumber,
        int targetRounds,
        TwoOneBalanceChecker<Key, ID, Content> balanceChecker,
        RefinementRequestSender<Key, ID, Content> sender
    ) throws java.util.concurrent.TimeoutException, InterruptedException {
        var startTime = clock.currentTimeMillis();

        // Step 1: Identify violations using balanceChecker
        var violations = balanceChecker.findViolations(ghostLayer, forest);

        log.info("Round {}: Found {} balance violations", roundNumber, violations.size());

        // Return empty result if no violations
        if (violations.isEmpty()) {
            var elapsed = clock.currentTimeMillis() - startTime;
            return new RefinementCoordinator.RoundResult(
                roundNumber,
                0,  // refinementsApplied
                false,  // needsMoreRefinement
                elapsed
            );
        }

        // Step 2: Group violations by rank
        var violationsByRank = new java.util.HashMap<Integer, java.util.ArrayList<TwoOneBalanceChecker.BalanceViolation<Key>>>();
        for (var violation : violations) {
            violationsByRank.computeIfAbsent(violation.sourceRank(), rank -> new java.util.ArrayList<>())
                           .add(violation);
        }

        log.debug("Round {}: Grouped {} violations into {} rank groups",
                 roundNumber, violations.size(), violationsByRank.size());

        // Step 3: Build domain RefinementRequests
        var requests = new java.util.ArrayList<RefinementRequest<Key>>();
        for (var entry : violationsByRank.entrySet()) {
            var sourceRank = entry.getKey();
            var groupViolations = entry.getValue();

            // Extract max level from violations
            var maxLevel = groupViolations.stream()
                .mapToInt(v -> Math.max(v.localLevel(), v.ghostLevel()))
                .max()
                .orElse(0);

            // Collect boundary keys from violations (domain SpatialKey, no proto conversion)
            var boundaryKeys = groupViolations.stream()
                .flatMap(v -> Stream.of(v.localKey(), v.ghostKey()))
                .collect(Collectors.toList());

            var request = new RefinementRequest<>(
                registry.getCurrentPartitionId(),
                0L,
                roundNumber,
                maxLevel,
                boundaryKeys,
                clock.currentTimeMillis()
            );

            requests.add(request);
            log.trace("Round {}: Created request for rank {} with {} violations, level={}",
                     roundNumber, sourceRank, groupViolations.size(), maxLevel);
        }

        // Step 4: Send async requests via the RefinementRequestSender seam (Luciferase-ln6wu — was a
        // reflective getMethod("sendRequestsParallel") lookup, a runtime-only failure mode). This 4-arg
        // form is a TEST-ONLY entry point (no production caller); the production round path is
        // execute() -> executeRefinementRound(int), which sends per-target-rank requests directly via the
        // exchange (Luciferase-uhsn). A RuntimeException from the sender propagates directly to the caller.
        List<java.util.concurrent.CompletableFuture<RefinementResponse<Key, ID, Content>>> futures =
            sender.sendRequestsParallel(requests);

        // Step 5: Await all futures with timeout
        var responses = new java.util.ArrayList<RefinementResponse<Key, ID, Content>>();
        for (var future : futures) {
            try {
                var response = future.get(5, java.util.concurrent.TimeUnit.SECONDS);
                responses.add(response);
            } catch (java.util.concurrent.TimeoutException e) {
                log.warn("Round {}: Request timed out", roundNumber);
                throw e;
            } catch (java.util.concurrent.ExecutionException e) {
                log.warn("Round {}: Request execution failed: {}", roundNumber, e.getMessage());
            }
        }

        // Step 6: Build RoundResult
        var refinementsApplied = violations.size();
        var needsMoreRefinement = roundNumber < targetRounds;
        var elapsed = clock.currentTimeMillis() - startTime;

        log.info("Round {}: Processed {} violations, {} responses, time={}ms",
                roundNumber, refinementsApplied, responses.size(), elapsed);

        return new RefinementCoordinator.RoundResult(
            roundNumber,
            refinementsApplied,
            needsMoreRefinement,
            elapsed
        );
    }

    /**
     * {@link #applyRefinementResponses(RefinementResponse, Collection, RefinementCoordinator)} for a response whose
     * request is not at hand: its ghosts are taken in, and nothing held is retired, since a response does not say what
     * it was asked about.
     *
     * @param response the domain refinement response from a remote partition (null is a no-op)
     * @param coordinator the refinement coordinator (for context/logging)
     */
    public void applyRefinementResponses(
            RefinementResponse<Key, ID, Content> response,
            RefinementCoordinator<Key, ID, Content> coordinator) {
        applyRefinementResponses(response, List.of(), coordinator);
    }

    /**
     * Process a single refinement response: retire what it shows is gone from the cells asked about (see
     * {@link RefinementExchange#requestRefinementAsync}) and apply its ghost elements to the ghost layer.
     *
     * <p>Ghost elements are already deserialized domain objects (deserialization happens in the
     * grpc adapter, not here). Each element is applied individually with a per-element guard so
     * a single bad element does not abort the whole batch.
     *
     * @param response the domain refinement response from a remote partition (null and the empty sentinel are no-ops)
     * @param asked the cells the request asked about
     * @param coordinator the refinement coordinator (for context/logging)
     */
    public void applyRefinementResponses(
            RefinementResponse<Key, ID, Content> response, Collection<Key> asked,
            RefinementCoordinator<Key, ID, Content> coordinator) {

        // Validate input
        if (response == null || response.isEmpty()) {
            log.debug("Received no response, skipping ghost element application");
            return;
        }

        if (ghostLayer == null) {
            log.debug("No ghost layer context, skipping response processing");
            return;
        }

        // Extract already-deserialized domain ghost elements from response
        var ghosts = response.ghostElements();

        log.debug("Processing {} ghost elements from response (responder rank: {})",
                 ghosts.size(), response.responderRank());

        retire(ResponseGhosts.heldIn(ghostsByRank().getOrDefault(response.responderRank(), List.of()), asked),
               response);

        var addedCount = 0;
        var skippedCount = 0;

        // Process each domain ghost element with per-element guard
        for (var ghost : ghosts) {
            try {
                if (!addResponseGhost(ghost)) {
                    continue;
                }
                addedCount++;

                log.trace("Added ghost element: key={}, entityId={}, ownerRank={}",
                         ghost.getSpatialKey(),
                         ghost.getEntityId(),
                         ghost.getOwnerRank());
            } catch (Exception e) {
                log.warn("Unexpected error adding ghost element: {}", e.getMessage(), e);
                skippedCount++;
            }
        }

        log.debug("Applied {} ghost elements from response (rank {}), skipped {} invalid elements",
                 addedCount, response.responderRank(), skippedCount);
    }

    /**
     * Process refinement responses and apply domain ghost elements to forest.
     *
     * @param responses the domain refinement responses from neighbors
     */
    private void applyRefinementResponses(Map<Integer, RefinementResponse<Key, ID, Content>> responses,
                                          Map<Integer, List<GhostElement<Key, ID, Content>>> heldWhenAsked) {
        if (ghostLayer == null) {
            log.debug("No ghost layer context, skipping response processing");
            return;
        }

        int appliedCount = 0;

        for (var answer : responses.entrySet()) {
            var response = answer.getValue();
            // Skip empty/sentinel responses (unreachable peers) for symmetry with the convergence-vote
            // filter. They carry no ghost elements so this is a no-op, but keeps the two paths aligned.
            if (response.isEmpty()) {
                continue;
            }
            retire(heldWhenAsked.getOrDefault(answer.getKey(), List.of()), response);
            // Apply each already-deserialized domain ghost element with per-element guard
            for (var ghost : response.ghostElements()) {
                try {
                    if (!addResponseGhost(ghost)) {
                        continue;
                    }
                    appliedCount++;
                    log.trace("Applied ghost element from response");
                } catch (Exception e) {
                    log.warn("Failed to apply ghost element from response: {}", e.getMessage());
                }
            }
        }

        log.debug("Applied {} ghost elements from {} responses", appliedCount, responses.size());
    }

    /**
     * What is held of each rank's, where ghosts are pushed. A fetch replaces a rank's ghosts itself, so where one is
     * set nothing is retired.
     */
    private Map<Integer, List<GhostElement<Key, ID, Content>>> ghostsByRank() {
        return ghostRefetch == null && ghostLayer != null ? ResponseGhosts.byRank(ghostLayer) : Map.of();
    }

    private void retire(List<GhostElement<Key, ID, Content>> held, RefinementResponse<Key, ID, Content> response) {
        ResponseGhosts.retire(ghostLayer, held, response.ghostElements(), response.complete());
    }

    /**
     * One more round for each ghost of a rank that {@code heldWhenAsked} names, the ranks whose request went out and
     * was not reported failed, unless that rank's answer lists it. The empty response stands for a rank not reached.
     */
    private void countUnconfirmed(Map<GhostElement<Key, ID, Content>, Integer> unconfirmed,
                                  Map<Integer, List<GhostElement<Key, ID, Content>>> heldWhenAsked,
                                  Map<Integer, RefinementResponse<Key, ID, Content>> answers) {
        heldWhenAsked.forEach((rank, held) -> {
            var answer = answers.get(rank);
            if (answer != null && answer.isEmpty()) {
                return;
            }
            var listed = ResponseGhosts.listedIn(answer == null ? List.<GhostElement<Key, ID, Content>>of()
                                                                : answer.ghostElements());
            for (var ghost : held) {
                if (listed.test(ghost)) {
                    unconfirmed.remove(ghost);
                } else {
                    unconfirmed.merge(ghost, 1, Integer::sum);
                }
            }
        });
    }

    /** The result with the ghosts still held that went unconfirmed for the configured number of rounds. */
    private BalanceResult reportUnconfirmed(BalanceResult result,
                                            Map<GhostElement<Key, ID, Content>, Integer> unconfirmed) {
        var ghosts = new ArrayList<BalanceResult.UnconfirmedGhost>();
        unconfirmed.forEach((ghost, rounds) -> {
            // Retired, or replaced by one pushed or listed since: no longer the ghost that was counted
            if (rounds >= config.unconfirmedGhostRounds()
                && ghostLayer.getGhostElements(ghost.getSpatialKey()).stream().anyMatch(held -> held == ghost)) {
                ghosts.add(new BalanceResult.UnconfirmedGhost(ghost.getOwnerRank(), ghost.getGlobalTreeId(),
                                                              ghost.getEntityId(), ghost.getSpatialKey(), rounds));
            }
        });
        if (ghosts.isEmpty()) {
            return result;
        }
        var message = result.message() + "; " + ghosts.size() + " pushed ghost(s) not confirmed by their owners in "
                      + config.unconfirmedGhostRounds() + " or more rounds";
        log.warn("{}: {}", message, ghosts);
        return new BalanceResult(result.successful(), result.finalMetrics(), result.refinementsApplied(), message,
                                 ghosts);
    }

    private boolean addResponseGhost(GhostElement<Key, ID, Content> ghost) {
        return ResponseGhosts.add(ghostLayer, ghost, ghostRefetch != null);
    }

    /**
     * Result of a single refinement round.
     */
    private record RefinementRoundResult(int refinementsApplied, boolean locallyBalanced, boolean violations,
                                         long roundTimeMillis, List<Integer> unanswered, List<Integer> failed,
                                         boolean interrupted, DistributedGhostManager.SyncOutcome resync, boolean owed,
                                         String error) {}

    /** Re-synchronizes the ghost layer of this partition with the others. */
    @FunctionalInterface
    public interface GhostResync {
        /**
         * @param remaining what the round has left for this; wait no longer, and cancel what was not answered
         * @return what became of the synchronization
         */
        DistributedGhostManager.SyncOutcome resync(Duration remaining);
    }

    /** What the requests of a round brought back. */
    private record Answers<Key extends SpatialKey<Key>, ID extends EntityID, Content>(
        Map<Integer, RefinementResponse<Key, ID, Content>> byRank, List<Integer> unanswered, List<Integer> failed,
        boolean interrupted) {
        List<RefinementResponse<Key, ID, Content>> responses() {
            return List.copyOf(byRank.values());
        }
    }
}
