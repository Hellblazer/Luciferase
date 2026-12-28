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

import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ghost.DistributedGhostManager;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Concrete implementation of DistributedForest providing unified interface for distributed operations.
 *
 * <p>This class wraps:
 * <ul>
 *   <li>Local forest for partition-specific tree operations</li>
 *   <li>Distributed ghost manager for inter-partition communication</li>
 *   <li>Partition registry for distributed coordination</li>
 *   <li>Refinement exchange for asking other partitions for their cells, injected by whoever assembles the distributed
 *   system: {@code GrpcBalanceExchange} of lucien-distributed, which this module does not depend on</li>
 * </ul>
 *
 * <p>Thread-safe: Uses thread-safe components and immutable wrappers.
 *
 * @param <Key> the spatial key type (MortonKey, TetreeKey, etc.)
 * @param <ID> the entity ID type
 * @param <Content> the content type stored with entities
 * @author hal.hildebrand
 */
public class DistributedForestImpl<Key extends SpatialKey<Key>, ID extends EntityID, Content>
    implements ParallelBalancer.DistributedForest<Key, ID, Content> {

    private static final Logger log = LoggerFactory.getLogger(DistributedForestImpl.class);

    /** The round a request outside a balance is stamped with; 0 is the butterfly exchange's sentinel. */
    private static final int REQUEST_ROUND = 1;

    private final Forest<Key, ID, Content> localForest;
    private final DistributedGhostManager<Key, ID, Content> ghostManager;
    private final ParallelBalancer.PartitionRegistry partitionRegistry;
    private final int partitionRank;
    private final int totalPartitions;
    private final RefinementExchange<Key, ID, Content> exchange; // null where no refinement is asked for

    /**
     * Create a new distributed forest wrapper that asks no other partition for refinement.
     *
     * @param localForest the local forest for this partition
     * @param ghostManager the distributed ghost manager
     * @param partitionRegistry the partition registry for coordination
     * @param partitionRank the rank of this partition
     * @param totalPartitions the total number of partitions
     * @throws NullPointerException if any parameter is null
     */
    public DistributedForestImpl(Forest<Key, ID, Content> localForest,
                                DistributedGhostManager<Key, ID, Content> ghostManager,
                                ParallelBalancer.PartitionRegistry partitionRegistry,
                                int partitionRank,
                                int totalPartitions) {
        this.localForest = Objects.requireNonNull(localForest, "localForest cannot be null");
        this.ghostManager = Objects.requireNonNull(ghostManager, "ghostManager cannot be null");
        this.partitionRegistry = Objects.requireNonNull(partitionRegistry, "partitionRegistry cannot be null");
        this.partitionRank = partitionRank;
        this.totalPartitions = totalPartitions;
        this.exchange = null;

        log.debug("Created DistributedForest: rank={}, total partitions={}", partitionRank, totalPartitions);
    }

    /**
     * Create a new distributed forest wrapper that can ask other partitions for refinement.
     *
     * @param exchange how the other partitions are asked
     * @see #DistributedForestImpl(Forest, DistributedGhostManager, ParallelBalancer.PartitionRegistry, int, int)
     */
    public DistributedForestImpl(Forest<Key, ID, Content> localForest,
                                DistributedGhostManager<Key, ID, Content> ghostManager,
                                ParallelBalancer.PartitionRegistry partitionRegistry,
                                int partitionRank,
                                int totalPartitions,
                                RefinementExchange<Key, ID, Content> exchange) {
        this.localForest = Objects.requireNonNull(localForest, "localForest cannot be null");
        this.ghostManager = Objects.requireNonNull(ghostManager, "ghostManager cannot be null");
        this.partitionRegistry = Objects.requireNonNull(partitionRegistry, "partitionRegistry cannot be null");
        this.partitionRank = partitionRank;
        this.totalPartitions = totalPartitions;
        this.exchange = Objects.requireNonNull(exchange, "exchange cannot be null");

        log.debug("Created DistributedForest: rank={}, total partitions={}", partitionRank, totalPartitions);
    }

    /**
     * Get the local forest for this partition.
     *
     * @return the local forest
     */
    @Override
    public Forest<Key, ID, Content> getLocalForest() {
        return localForest;
    }

    /**
     * Get the distributed ghost manager for inter-partition communication.
     *
     * @return the ghost manager
     */
    @Override
    public DistributedGhostManager<Key, ID, Content> getGhostManager() {
        return ghostManager;
    }

    /**
     * Get the partition registry for distributed coordination.
     *
     * @return the partition registry
     */
    @Override
    public ParallelBalancer.PartitionRegistry getPartitionRegistry() {
        return partitionRegistry;
    }

    /**
     * Get the rank of this partition.
     *
     * @return the partition rank
     */
    public int getPartitionRank() {
        return partitionRank;
    }

    /**
     * Get the total number of partitions in the system.
     *
     * @return the partition count
     */
    public int getTotalPartitions() {
        return totalPartitions;
    }

    /**
     * Route a spatial query across the forest, considering ghosts from neighboring partitions.
     *
     * <p>This method combines:
     * <ul>
     *   <li>Results from local forest operations</li>
     *   <li>Ghost elements from boundary regions in neighboring partitions</li>
     * </ul>
     *
     * @param queryType the type of query being performed
     * @return the combined query result including ghosts
     */
    public QueryResult<Key, ID, Content> routeQuery(QueryType queryType) {
        log.debug("Routing {} query from partition {}", queryType, partitionRank);

        // TODO: Implement full query routing with ghost inclusion
        // For now, return empty result structure
        var ghosts = java.util.List.of();

        log.debug("Query routed with {} ghosts", ghosts.size());

        return new QueryResult<>(null, ghosts, null);
    }

    /**
     * Ask every other partition what it holds in a cell, and take what they answer into the ghost layer. The answer of a
     * partition retires ghosts of that partition only, only of those held in the cell or below it when it was asked, and
     * never one it lists in that ghost's own cell, for that entity and tree. Any answer retires a coarse ghost that it
     * supersedes, one whose cell strictly contains a cell where the answer places the same entity of the same tree. A
     * complete answer also retires every other ghost it does not so list (see
     * {@link RefinementExchange#requestRefinementAsync}). A ghost already held of an entity in a cell is replaced.
     * Each partition is asked once; one that has only itself asks nobody.
     *
     * @param refinementKey the cell asked about
     * @param level         the tree level requiring refinement
     * @return future of the answers, by rank, completed when every partition asked has answered or failed and the
     *         answers that came are in the ghost layer; it fails if any request did
     * @throws IllegalStateException if this forest was built without a refinement exchange
     */
    public CompletableFuture<List<RefinementResponse<Key, ID, Content>>> submitRefinementRequest(Key refinementKey,
                                                                                               int level) {
        Objects.requireNonNull(refinementKey, "refinementKey cannot be null");
        if (exchange == null) {
            throw new IllegalStateException("This forest was built without a refinement exchange");
        }
        log.debug("Submitting refinement request: key={}, level={}, partition={}", refinementKey, level, partitionRank);

        var answers = new ArrayList<CompletableFuture<RefinementResponse<Key, ID, Content>>>();
        var ghostsByRank = ResponseGhosts.byRank(ghostManager.getGhostLayer());
        for (var rank = 0; rank < totalPartitions; rank++) {
            if (rank == partitionRank) {
                continue;
            }
            try {
                var held = ResponseGhosts.heldIn(ghostsByRank.getOrDefault(rank, List.of()), List.of(refinementKey));
                answers.add(exchange.requestRefinementAsync(rank, 0L, REQUEST_ROUND, level, List.of(refinementKey))
                                    .thenApply(answer -> take(answer, held)));
            } catch (RuntimeException e) {
                answers.add(CompletableFuture.failedFuture(e));
            }
        }
        return CompletableFuture.allOf(answers.toArray(CompletableFuture[]::new))
                                .thenApply(all -> answers.stream().map(CompletableFuture::join).toList());
    }

    /** Retire what an answer shows is gone, of what was held when it was asked for, and put its ghosts in. */
    private RefinementResponse<Key, ID, Content> take(RefinementResponse<Key, ID, Content> answer,
                                                      List<GhostElement<Key, ID, Content>> held) {
        var layer = ghostManager.getGhostLayer();
        ResponseGhosts.retire(layer, held, answer.ghostElements(), answer.complete());
        answer.ghostElements().forEach(ghost -> ResponseGhosts.add(layer, ghost, false));
        return answer;
    }

    /**
     * Get distributed statistics across all partitions.
     *
     * @return statistics aggregated from all partitions
     */
    public DistributedStats getDistributedStats() {
        // TODO: Implement proper stats collection from local forest and ghost manager
        // For now, return basic structure
        var ghostCount = 0L;

        log.debug("Distributed stats collected for partition {}", partitionRank);

        return new DistributedStats(partitionRank, totalPartitions, "stats", ghostCount);
    }

    /**
     * Type of spatial query being routed.
     */
    public enum QueryType {
        REGION_QUERY,
        K_NN_SEARCH,
        RAY_INTERSECTION,
        FRUSTUM_CULLING,
        BOUNDARY_ELEMENT_SEARCH
    }

    /**
     * Result of a distributed spatial query combining local and ghost results.
     */
    public record QueryResult<Key extends SpatialKey<Key>, ID extends EntityID, Content>(
        Object localResult,
        java.util.List<?> ghosts,
        Key queryKey
    ) {
    }

    /**
     * Distributed forest statistics across all partitions.
     */
    public record DistributedStats(
        int partitionRank,
        int totalPartitions,
        Object localStats,
        long boundaryGhosts
    ) {
    }

    /**
     * Interface for spatial queries to be routed across distributed forest.
     */
    public interface SpatialQuery<Key extends SpatialKey<Key>, Content> {
        /**
         * Get the spatial key associated with this query.
         */
        Key getSpatialKey();

        /**
         * Get the query description for logging.
         */
        String getDescription();
    }
}
