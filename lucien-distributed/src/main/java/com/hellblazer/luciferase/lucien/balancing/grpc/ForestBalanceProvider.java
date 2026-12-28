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
package com.hellblazer.luciferase.lucien.balancing.grpc;

import com.hellblazer.luciferase.common.time.Clock;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceCoordinationRequest;
import com.hellblazer.luciferase.lucien.balancing.proto.BalanceStatistics;
import com.hellblazer.luciferase.lucien.balancing.proto.RefinementRequest;
import com.hellblazer.luciferase.lucien.balancing.proto.ViolationBatch;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.TreeNode;
import com.hellblazer.luciferase.lucien.forest.ghost.ContentSerializer;
import com.hellblazer.luciferase.lucien.forest.ghost.grpc.ProtobufConverters;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostElement;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;

/**
 * Answers refinement requests from a partition's own forest: a ghost for every entity a tree of it holds in a cell at or
 * below one asked about, as the requester takes a response to mean
 * ({@link com.hellblazer.luciferase.lucien.balancing.RefinementExchange#requestRefinementAsync}). It subdivides
 * nothing; the partition's own balance does that, and this answers with what the forest holds when asked. Each request
 * walks every cell of every tree.
 * <p>
 * The ghosts carry this partition's rank and, for each tree, the ID {@code ghostTreeId} gives it, which has to be the one
 * the partition publishes that tree's ghosts under (a {@code DistributedGhostManager} uses its channel's
 * {@code getTreeId()}): a requester tells ghosts apart by rank, tree and entity.
 * <p>
 * It keeps no violations, so it serves no violation exchange: {@link #processViolations} answers with none and names
 * this rank as missing, which a requester reads as a result that is short of this partition's.
 *
 * @param <Key> the spatial key type
 * @param <ID> the entity ID type
 * @param <Content> the content type stored with entities
 * @author hal.hildebrand
 */
public class ForestBalanceProvider<Key extends SpatialKey<Key>, ID extends EntityID, Content>
implements BalanceCoordinatorServer.BalanceProvider {

    private final int rank;
    private final Forest<Key, ID, Content> forest;
    private final ToLongFunction<TreeNode<Key, ID, Content>> ghostTreeId;
    private final ContentSerializer<Content> contentSerializer;
    private final Clock clock;
    private final AtomicInteger roundsAssigned = new AtomicInteger();
    private final AtomicInteger requested = new AtomicInteger();
    private final AtomicInteger sent = new AtomicInteger();

    public ForestBalanceProvider(int rank, Forest<Key, ID, Content> forest,
                                 ToLongFunction<TreeNode<Key, ID, Content>> ghostTreeId,
                                 ContentSerializer<Content> contentSerializer) {
        this(rank, forest, ghostTreeId, contentSerializer, Clock.system());
    }

    public ForestBalanceProvider(int rank, Forest<Key, ID, Content> forest,
                                 ToLongFunction<TreeNode<Key, ID, Content>> ghostTreeId,
                                 ContentSerializer<Content> contentSerializer, Clock clock) {
        this.rank = rank;
        this.forest = Objects.requireNonNull(forest, "forest cannot be null");
        this.ghostTreeId = Objects.requireNonNull(ghostTreeId, "ghostTreeId cannot be null");
        this.contentSerializer = Objects.requireNonNull(contentSerializer, "contentSerializer cannot be null");
        this.clock = Objects.requireNonNull(clock, "clock cannot be null");
    }

    @Override
    public int getCurrentRank() {
        return rank;
    }

    @Override
    public List<GhostElement> getGhostElementsForRefinement(RefinementRequest request) {
        return held(request, Integer.MAX_VALUE);
    }

    @Override
    public List<GhostElement> getGhostElementsForRefinement(RefinementRequest request, int maxElements) {
        return held(request, maxElements);
    }

    /** Every element of every asked cell is given: a request whose answer cannot be built whole fails. */
    @Override
    public boolean answersEveryAskedCell(RefinementRequest request) {
        return true;
    }

    /** The ghosts of what is held in the asked cells, stopping at one past {@code maxElements}. */
    @SuppressWarnings("unchecked")
    private List<GhostElement> held(RefinementRequest request, int maxElements) {
        Set<Key> asked = request.getBoundaryKeysList()
                                .stream()
                                .map(key -> (Key) ProtobufConverters.spatialKeyFromProtobuf(key))
                                .collect(Collectors.toSet());
        var now = clock.currentTimeMillis();
        var held = new ArrayList<GhostElement>();
        for (var tree : forest.getAllTrees()) {
            var index = tree.getSpatialIndex();
            var treeId = ghostTreeId.applyAsLong(tree);
            for (var key : index.getSpatialKeys()) {
                if (!within(key, asked)) {
                    continue;
                }
                for (var id : index.getEntityIdsAt(key)) {
                    // Presence, content and position in one lookup; content may be null
                    var entity = index.getEntityManager().getEntity(id);
                    if (entity == null) {
                        continue; // removed since the cell was read
                    }
                    var ghost = new com.hellblazer.luciferase.lucien.forest.ghost.GhostElement<>(
                    key, id, entity.getContent(), new Point3f(entity.getPosition()), rank, treeId);
                    try {
                        held.add(ProtobufConverters.ghostElementToProtobuf(ghost, contentSerializer, now));
                    } catch (ContentSerializer.SerializationException e) {
                        // A response without it would say less than is held, so none is made
                        throw new IllegalStateException("Cannot serialize the content of entity " + id, e);
                    }
                    if (held.size() > maxElements) {
                        return held;
                    }
                }
            }
        }
        return held;
    }

    private static <K extends SpatialKey<K>> boolean within(K key, Set<K> cells) {
        for (var k = key; k != null; k = k.parent()) {
            if (cells.contains(k)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean acceptCoordination(BalanceCoordinationRequest request) {
        return true;
    }

    @Override
    public int assignRound(BalanceCoordinationRequest request) {
        return roundsAssigned.incrementAndGet();
    }

    @Override
    public BalanceStatistics getStatistics() {
        return BalanceStatistics.newBuilder()
                                .setTotalRoundsCompleted(0)
                                .setTotalRefinementsRequested(requested.get())
                                .setTotalRefinementsApplied(sent.get())
                                .build();
    }

    @Override
    public void recordRefinementRequest(RefinementRequest request) {
        requested.incrementAndGet();
    }

    @Override
    public void recordRefinementApplied(int requesterRank, int count) {
        sent.addAndGet(count);
    }

    @Override
    public ViolationBatch processViolations(ViolationBatch batch) {
        return ViolationBatch.newBuilder()
                             .setRequesterRank(rank)
                             .setResponderRank(batch.getRequesterRank())
                             .setRoundNumber(batch.getRoundNumber())
                             .setTimestamp(clock.currentTimeMillis())
                             .addMissingRanks(rank)
                             .build();
    }
}
