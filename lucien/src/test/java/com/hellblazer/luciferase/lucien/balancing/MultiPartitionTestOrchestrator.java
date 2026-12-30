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

import com.hellblazer.luciferase.geometry.MortonCurve;
import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ForestConfig;
import com.hellblazer.luciferase.lucien.forest.ghost.DistributedGhostManager;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostAlgorithm;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostBoundaryDetector;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.forest.ghost.PublishingGhostChannel;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.vecmath.Point3f;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Orchestrates multi-partition integration tests for distributed tree balancing.
 *
 * <p>Responsibilities:
 * <ul>
 *   <li>Setup N partitions, each with an Octree of the entities in its slab of the domain along x</li>
 *   <li>Put a 2:1 violation of a chosen level difference on every seam between two slabs</li>
 *   <li>Exchange ghosts between neighboring slabs through the forest ghost layer, over an in-process channel</li>
 *   <li>Balance with a {@link DefaultParallelBalancer} a partition, each on a thread of its own, sharing a barrier
 *   and an all-reduce. No rank answers a refinement request: what a rank learns, it learns by its ghosts</li>
 *   <li>Validate the final state with the checker over each rank's ghosts, and against the trees themselves</li>
 * </ul>
 *
 * @author hal.hildebrand
 */
public class MultiPartitionTestOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(MultiPartitionTestOrchestrator.class);

    /** The widest level difference a seam violation can have. */
    private static final int MAX_LEVEL_DIFFERENCE = 4;

    private final int partitionCount;
    private final InMemoryPartitionRegistry partitionRegistry;
    private final GhostExchangeTracker ghostTracker;
    private final BalanceInvariantValidator invariantValidator;
    private final List<Octree<LongEntityID, String>> trees = new ArrayList<>();
    private final List<Forest<MortonKey, LongEntityID, String>> forests = new ArrayList<>();
    private final List<SeamViolation> seamViolations = new ArrayList<>();
    private List<DistributedGhostManager<MortonKey, LongEntityID, String>> managers = List.of();
    private byte level;

    public MultiPartitionTestOrchestrator(int partitionCount) {
        this.partitionCount = partitionCount;
        this.partitionRegistry = new InMemoryPartitionRegistry(partitionCount);
        this.ghostTracker = new GhostExchangeTracker(partitionCount);
        this.invariantValidator = new BalanceInvariantValidator(partitionCount);
        log.info("Created orchestrator for {} partitions", partitionCount);
    }

    /**
     * Setup N partitions with initial entity distribution.
     *
     * @param totalEntities total entities to distribute across partitions
     * @param distribution the entity distribution pattern
     */
    public void setupPartitions(int totalEntities, EntityDistributionPattern distribution) {
        log.info("Setting up {} partitions with {} entities, distribution={}",
                 partitionCount, totalEntities, distribution);

        var distributor = new TestEntityDistributor(partitionCount, 12345L);
        var entityDistribution = switch(distribution) {
            case UNIFORM -> distributor.generateUniformDistribution(totalEntities);
            case SKEWED_80_20 -> distributor.generateSkewedDistribution(totalEntities);
            case BOUNDARY_HEAVY -> distributor.generateBoundaryHeavyDistribution(totalEntities);
        };

        // Partition r owns the cells whose column c along x has c * P / columns == r. At least four columns a partition.
        level = (byte) Math.max(8, 34 - Integer.numberOfLeadingZeros(partitionCount - 1));
        var idGenerator = new SequentialLongIDGenerator();
        trees.clear();
        forests.clear();
        seamViolations.clear();
        managers = List.of();
        for (int rank = 0; rank < partitionCount; rank++) {
            var tree = new Octree<LongEntityID, String>(idGenerator, 1000, (byte) (level + MAX_LEVEL_DIFFERENCE));
            trees.add(tree);
            var forest = new Forest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig());
            forest.addTree(tree);
            forests.add(forest);
            partitionRegistry.registerPartition(rank, forest, new GhostFedBalancer());
        }
        for (var positions : entityDistribution.values()) {
            for (var position : positions) {
                trees.get(slabOf((int) position.x)).insert(position, level, "entity");
            }
        }

        log.info("Set up {} entities across {} partitions at level {}", totalEntities, partitionCount, level);
    }

    /**
     * On every seam between two slabs, a cell of the partitions' level on one side and, touching it across the seam, a
     * cell {@code levelDifference} levels finer on the other: one entity in each. The coarse side alternates from seam
     * to seam. Balancing it takes {@code levelDifference - 1} splits of the coarse cell.
     *
     * @param levelDifference levels between the two cells, from 2
     */
    public void addSeamViolations(int levelDifference) {
        if (levelDifference < 2 || levelDifference > MAX_LEVEL_DIFFERENCE) {
            throw new IllegalArgumentException("level difference " + levelDifference);
        }
        var cellWidth = Constants.lengthAtLevel(level);
        var row = 3.0f * cellWidth + 1;
        for (int seam = 0; seam < partitionCount - 1; seam++) {
            var x = (float) firstColumnOf(seam + 1) * cellWidth;
            var coarseIsLower = seam % 2 == 0;
            var coarseRank = coarseIsLower ? seam : seam + 1;
            var fineRank = coarseIsLower ? seam + 1 : seam;
            var coarseAt = new Point3f(coarseIsLower ? x - 1 : x + 1, row, row);
            var fineAt = new Point3f(coarseIsLower ? x + 1 : x - 1, row, row);
            var coarse = trees.get(coarseRank).insert(coarseAt, level, "coarse");
            trees.get(fineRank).insert(fineAt, (byte) (level + levelDifference), "fine");
            seamViolations.add(new SeamViolation(coarseRank, fineRank, coarse));
        }
    }

    /** The violations {@link #addSeamViolations} made. */
    public List<SeamViolation> getSeamViolations() {
        return List.copyOf(seamViolations);
    }

    /** The level of the partitions' own cells. */
    public byte getLevel() {
        return level;
    }

    /**
     * For each partition, the level of the cell that holds each of its entities.
     *
     * @throws IllegalStateException if an entity is held by two cells
     */
    public List<Map<LongEntityID, Byte>> entityLevels() {
        var levels = new ArrayList<Map<LongEntityID, Byte>>();
        for (var tree : trees) {
            var held = new HashMap<LongEntityID, Byte>();
            tree.nodes().forEach(node -> node.entityIds().forEach(id -> {
                if (held.put(id, node.sfcIndex().getLevel()) != null) {
                    throw new IllegalStateException("entity " + id + " is held by two cells");
                }
            }));
            levels.add(held);
        }
        return levels;
    }

    private long firstColumnOf(int rank) {
        return Math.ceilDiv((long) rank << level, partitionCount);
    }

    private static BalanceConfiguration configuration() {
        return BalanceConfiguration.defaultConfig()
                                   .withMaxRounds(MAX_LEVEL_DIFFERENCE + 2)
                                   .withTimeoutPerRound(Duration.ofSeconds(60));
    }

    private int slabOf(int x) {
        var column = x / Constants.lengthAtLevel(level);
        return (int) ((long) column * partitionCount >> level);
    }

    /**
     * Publish every partition's boundary and then fetch each one's two neighbors', recording what was published and
     * what each partition's ghost layer holds of each neighbor.
     */
    private void exchangeGhosts() {
        var published = new ConcurrentHashMap<Integer, PublishingGhostChannel.Publication<MortonKey, LongEntityID, String>>();
        var exchanging = new ArrayList<DistributedGhostManager<MortonKey, LongEntityID, String>>();
        var cellWidth = Constants.lengthAtLevel(level);

        for (int rank = 0; rank < trees.size(); rank++) {
            var tree = trees.get(rank);
            // A cell is owned by the slab its origin is in, at any level: a split makes cells nobody has named yet
            var detector = new GhostBoundaryDetector<>(tree, tree.getNeighborDetector(), GhostType.FACES,
                                                       GhostAlgorithm.MINIMAL) {
                @Override
                public int getElementOwner(MortonKey key) {
                    return slabOf(MortonCurve.decode(key.getMortonCode())[0]);
                }
            };
            detector.setCurrentRank(rank);
            // Without one owner registered, rank 0 takes every cell to be its own and publishes nothing at all
            if (partitionCount > 1) {
                var other = rank == 0 ? 1 : rank - 1;
                var cell = new Point3f(firstColumnOf(other) * (float) cellWidth, 0, 0);
                detector.setElementOwner(new MortonKey(Constants.calculateMortonIndex(cell, level), level), other);
            }

            var manager = new DistributedGhostManager<>(tree, new InProcessChannel(rank, published), detector);
            if (rank > 0) {
                manager.addKnownProcess(rank - 1);
            }
            if (rank < partitionCount - 1) {
                manager.addKnownProcess(rank + 1);
            }
            exchanging.add(manager);
        }

        exchanging.forEach(DistributedGhostManager::publish);
        for (int rank = 0; rank < exchanging.size(); rank++) {
            var manager = exchanging.get(rank);
            var outcome = manager.synchronizeWithAllProcesses();
            if (!outcome.complete()) {
                throw new IllegalStateException("Partition " + rank + " did not get its ghosts: " + outcome);
            }
            var publication = published.get(rank);
            ghostTracker.recordExtractedGhosts(rank, publication == null ? List.of() : publication.ghosts());
            for (var neighbor : List.of(rank - 1, rank + 1)) {
                if (neighbor < 0 || neighbor >= partitionCount) {
                    continue;
                }
                var held = manager.getGhostLayer()
                                  .getAllGhostElements()
                                  .stream()
                                  .filter(ghost -> ghost.getOwnerRank() == neighbor)
                                  .count();
                ghostTracker.recordExchange(neighbor, rank, (int) held, 1);
            }
        }
        managers = exchanging;
    }

    /**
     * Execute distributed tree balancing across all partitions.
     *
     * @return the result of the balancing operation
     */
    public BalancingResult executeBalancing() {
        log.info("Executing distributed balancing for {} partitions", partitionCount);

        var startTime = System.nanoTime();
        exchangeGhosts();

        var votes = new Votes();
        var results = new ArrayList<BalanceResult>();
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        try {
            var balancing = new ArrayList<Future<BalanceResult>>();
            for (int rank = 0; rank < partitionCount; rank++) {
                var balancer = balancerOf(rank);
                var forest = distributed(forests.get(rank), managers.get(rank), votes.of(rank));
                balancing.add(executor.submit(() -> balancer.balance(forest)));
            }
            for (var future : balancing) {
                results.add(future.get(60, TimeUnit.SECONDS));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while balancing", e);
        } catch (ExecutionException | TimeoutException e) {
            throw new IllegalStateException("A partition did not finish balancing", e);
        } finally {
            executor.shutdownNow();
        }

        var timeTaken = System.nanoTime() - startTime;
        var rounds = results.stream().mapToInt(r -> r.finalMetrics().roundCount()).max().orElse(0);
        var modifications = results.stream().mapToInt(BalanceResult::refinementsApplied).sum();
        var failures = results.stream().filter(r -> !r.successful()).map(BalanceResult::message).toList();
        var result = new BalancingResult(rounds, modifications, timeTaken, failures.isEmpty(), failures);
        log.info("Distributed balancing completed: {} rounds, {} modifications, {}ms",
                 rounds, modifications, timeTaken / 1_000_000);
        return result;
    }

    /**
     * Validate the state across all partitions: the invariants of the trees themselves, and, once ghosts have been
     * exchanged, what the balance checker finds in each partition's ghosts as they are now.
     *
     * @return validation result
     */
    public ValidationResult validateFinalState() {
        log.info("Validating final state for {} partitions", partitionCount);

        var invariantResult = invariantValidator.validate(partitionRegistry);
        var violationSummaries = new ArrayList<>(invariantResult.violations()
                                                                .stream()
                                                                .map(v -> v.violationType() + " (partition "
                                                                          + v.partitionRank() + "): " + v.details())
                                                                .toList());
        for (int rank = 0; rank < managers.size(); rank++) {
            var manager = managers.get(rank);
            var outcome = manager.synchronizeWithAllProcesses();
            if (!outcome.complete()) {
                violationSummaries.add("partition " + rank + " did not get its ghosts: " + outcome);
            }
            for (var violation : new TwoOneBalanceChecker<MortonKey, LongEntityID, String>().findViolations(
            manager.getGhostLayer(), forests.get(rank))) {
                violationSummaries.add("checker (partition " + rank + "): " + violation);
            }
        }

        var details = String.format("%s | Ghosts extracted: %d, exchanged: %d", invariantResult.details(),
                                    ghostTracker.getTotalGhostsExtracted(), ghostTracker.getTotalGhostsExchanged());

        var result = new ValidationResult(violationSummaries.isEmpty(), details, violationSummaries);
        log.info("Validation complete: {}", result.details());
        return result;
    }

    @SuppressWarnings("unchecked")
    private DefaultParallelBalancer<MortonKey, LongEntityID, String> balancerOf(int rank) {
        return (DefaultParallelBalancer<MortonKey, LongEntityID, String>) partitionRegistry.getPartition(rank)
                                                                                           .balancer();
    }

    private static ParallelBalancer.DistributedForest<MortonKey, LongEntityID, String> distributed(
    Forest<MortonKey, LongEntityID, String> forest, DistributedGhostManager<MortonKey, LongEntityID, String> ghosts,
    ParallelBalancer.PartitionRegistry registry) {
        return new ParallelBalancer.DistributedForest<>() {
            @Override
            public Forest<MortonKey, LongEntityID, String> getLocalForest() {
                return forest;
            }

            @Override
            public DistributedGhostManager<MortonKey, LongEntityID, String> getGhostManager() {
                return ghosts;
            }

            @Override
            public ParallelBalancer.PartitionRegistry getPartitionRegistry() {
                return registry;
            }
        };
    }

    /**
     * Get the partition registry for this orchestration.
     */
    public InMemoryPartitionRegistry getPartitionRegistry() {
        return partitionRegistry;
    }

    /**
     * Get the ghost exchange tracker.
     */
    public GhostExchangeTracker getGhostTracker() {
        return ghostTracker;
    }

    /**
     * Get the invariant validator.
     */
    public BalanceInvariantValidator getInvariantValidator() {
        return invariantValidator;
    }

    /**
     * Balancing result from distributed execution.
     */
    public record BalancingResult(
        int refinementRounds,
        int totalModifications,
        long executionTimeNanos,
        boolean successful,
        List<String> failures
    ) {
    }

    /** A violation on a seam: its two ranks, and the entity in the coarse cell. */
    public record SeamViolation(int coarseRank, int fineRank, LongEntityID coarse) {
    }

    /**
     * Validation result for final state.
     */
    public record ValidationResult(
        boolean valid,
        String details,
        List<String> violations
    ) {
    }

    /** The barrier and the all-reduce of the partitions of one balance. */
    private final class Votes {
        private final boolean[]     votes = new boolean[partitionCount];
        private volatile boolean    all;
        private final CyclicBarrier cast  = new CyclicBarrier(partitionCount, () -> {
            var every = true;
            for (var vote : votes) {
                every &= vote;
            }
            all = every;
        });

        private ParallelBalancer.PartitionRegistry of(int rank) {
            return new ParallelBalancer.PartitionRegistry() {
                @Override
                public int getCurrentPartitionId() {
                    return rank;
                }

                @Override
                public int getPartitionCount() {
                    return partitionCount;
                }

                @Override
                public void barrier(int round) throws InterruptedException {
                    try {
                        if (!partitionRegistry.barrier(60, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("not every partition arrived at round " + round);
                        }
                    } catch (BrokenBarrierException e) {
                        throw new IllegalStateException("another partition left round " + round, e);
                    }
                }

                @Override
                public void requestRefinement(Object elementKey) {
                }

                @Override
                public int getPendingRefinements() {
                    return 0;
                }

                @Override
                public boolean allReduceConverged(boolean locallyConverged) throws InterruptedException {
                    votes[rank] = locallyConverged;
                    try {
                        cast.await(60, TimeUnit.SECONDS);
                    } catch (BrokenBarrierException | TimeoutException e) {
                        throw new IllegalStateException("not every partition voted", e);
                    }
                    return all;
                }
            };
        }
    }

    /** A balancer whose refinement requests are answered with nothing. */
    private static final class GhostFedBalancer
    extends DefaultParallelBalancer<MortonKey, LongEntityID, String> {
        private GhostFedBalancer() {
            super(configuration());
        }

        @Override
        RefinementExchange<MortonKey, LongEntityID, String> createRefinementExchange(
        ParallelBalancer.PartitionRegistry registry) {
            return (target, treeId, round, level, keys) -> CompletableFuture.completedFuture(
            RefinementResponse.empty());
        }
    }

    /** A publishing channel between the partitions of one orchestrator: what a rank published is in a shared map. */
    private static final class InProcessChannel implements PublishingGhostChannel<MortonKey, LongEntityID, String> {
        private final int                                                                                 rank;
        private final Map<Integer, Publication<MortonKey, LongEntityID, String>> published;
        private       long                                                                                version;

        private InProcessChannel(int rank, Map<Integer, Publication<MortonKey, LongEntityID, String>> published) {
            this.rank = rank;
            this.published = published;
        }

        @Override
        public void publish(List<GhostElement<MortonKey, LongEntityID, String>> boundary) {
            published.put(rank, new Publication<>(++version, boundary));
        }

        @Override
        public CompletableFuture<Publication<MortonKey, LongEntityID, String>> fetch(int targetRank) {
            var publication = published.get(targetRank);
            return publication == null ? CompletableFuture.failedFuture(
            new IllegalStateException("Rank " + targetRank + " has published nothing"))
                                       : CompletableFuture.completedFuture(publication);
        }

        @Override
        public void withdraw() {
            published.remove(rank);
        }

        @Override
        public void queueGhost(int targetRank, GhostElement<MortonKey, LongEntityID, String> element) {
            throw new UnsupportedOperationException("ghosts are published, not pushed");
        }

        @Override
        public CompletableFuture<Void> flushToTarget(int targetRank) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public int getTotalPendingCount() {
            return 0;
        }

        @Override
        public void clear() {
        }

        @Override
        public int getCurrentRank() {
            return rank;
        }

        @Override
        public long getTreeId() {
            return 0L;
        }

        @Override
        public GhostType getGhostType() {
            return GhostType.FACES;
        }
    }

    /**
     * Entity distribution patterns for testing.
     */
    public enum EntityDistributionPattern {
        UNIFORM,
        SKEWED_80_20,
        BOUNDARY_HEAVY
    }
}
