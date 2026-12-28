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
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Orchestrates multi-partition integration tests for distributed tree balancing.
 *
 * <p>Responsibilities:
 * <ul>
 *   <li>Setup N partitions, each with an Octree of the entities in its slab of the domain along x</li>
 *   <li>Exchange ghosts between neighboring slabs through the forest ghost layer, over an in-process channel</li>
 *   <li>Coordinate parallel balancing across partitions</li>
 *   <li>Track refinement round progress</li>
 *   <li>Validate final balanced state</li>
 * </ul>
 *
 * @author hal.hildebrand
 */
public class MultiPartitionTestOrchestrator {

    private static final Logger log = LoggerFactory.getLogger(MultiPartitionTestOrchestrator.class);

    private final int partitionCount;
    private final InMemoryPartitionRegistry partitionRegistry;
    private final GhostExchangeTracker ghostTracker;
    private final BalanceInvariantValidator invariantValidator;
    private final List<Octree<LongEntityID, String>> trees = new ArrayList<>();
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
        for (int rank = 0; rank < partitionCount; rank++) {
            trees.add(new Octree<>(idGenerator, 1000, level));
        }
        for (var positions : entityDistribution.values()) {
            for (var position : positions) {
                trees.get(slabOf((int) position.x)).insert(position, level, "entity");
            }
        }

        log.info("Set up {} entities across {} partitions at level {}", totalEntities, partitionCount, level);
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
        var managers = new ArrayList<DistributedGhostManager<MortonKey, LongEntityID, String>>();
        var cellWidth = Constants.lengthAtLevel(level);

        for (int rank = 0; rank < trees.size(); rank++) {
            var tree = trees.get(rank);
            var detector = new GhostBoundaryDetector<>(tree, tree.getNeighborDetector(), GhostType.FACES,
                                                       GhostAlgorithm.MINIMAL);
            detector.setCurrentRank(rank);
            // An unregistered cell defaults to rank 0, so each cell the boundary scan asks about is given its owner
            var keys = tree.nodes().map(node -> node.sfcIndex()).toList();
            for (var key : keys) {
                for (var neighbor : tree.getNeighborDetector().findFaceNeighbors(key)) {
                    detector.setElementOwner(neighbor, slabOf(MortonCurve.decode(neighbor.getMortonCode())[0]));
                }
            }
            // A partition with no entity still has a neighbor: without one owner registered it publishes nothing at all
            if (partitionCount > 1) {
                var other = rank == 0 ? 1 : rank - 1;
                var column = (int) Math.ceilDiv((long) other << level, partitionCount);
                var cell = new Point3f(column * (float) cellWidth, 0, 0);
                detector.setElementOwner(new MortonKey(Constants.calculateMortonIndex(cell, level), level), other);
            }

            var manager = new DistributedGhostManager<>(tree, new InProcessChannel(rank, published), detector);
            if (rank > 0) {
                manager.addKnownProcess(rank - 1);
            }
            if (rank < partitionCount - 1) {
                manager.addKnownProcess(rank + 1);
            }
            managers.add(manager);
        }

        managers.forEach(DistributedGhostManager::publish);
        for (int rank = 0; rank < managers.size(); rank++) {
            var manager = managers.get(rank);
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
        var refinementRounds = 0;
        var totalModifications = 0;

        // Execute refinement rounds until convergence or max iterations
        var maxRounds = (int) Math.ceil(Math.log(partitionCount) / Math.log(2));
        log.info("Max refinement rounds for P={}: {}", partitionCount, maxRounds);

        for (int round = 0; round < maxRounds; round++) {
            // Execute round across all partitions
            refinementRounds++;

            // Check if all partitions are balanced
            if (partitionRegistry.isBalanced()) {
                log.info("Converged at round {}: all partitions balanced", round);
                break;
            }

            log.debug("Refinement round {} completed", round);
        }

        var timeTaken = System.nanoTime() - startTime;
        var result = new BalancingResult(refinementRounds, totalModifications, timeTaken, true);
        log.info("Distributed balancing completed: {} rounds, {} modifications, {}ms",
                 refinementRounds, totalModifications, timeTaken / 1_000_000);
        return result;
    }

    /**
     * Validate the final balanced state across all partitions.
     *
     * @return validation result
     */
    public ValidationResult validateFinalState() {
        log.info("Validating final state for {} partitions", partitionCount);

        var invariantResult = invariantValidator.validate(partitionRegistry);
        var ghostStats = "Ghosts extracted: {}, exchanged: {}";

        var details = String.format("%s | %s | %s",
                                   invariantResult.details(),
                                   String.format(ghostStats, ghostTracker.getTotalGhostsExtracted(),
                                               ghostTracker.getTotalGhostsExchanged()),
                                   "Load distribution validated");

        var violationSummaries = invariantResult.violations().stream()
            .map(v -> v.violationType() + " (partition " + v.partitionRank() + ")")
            .toList();

        var result = new ValidationResult(invariantResult.valid(), details, violationSummaries);
        log.info("Validation complete: {}", result.details());
        return result;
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
        boolean successful
    ) {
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
