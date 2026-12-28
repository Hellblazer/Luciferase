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
import com.hellblazer.luciferase.lucien.forest.ghost.GhostElement;

import java.util.List;

/**
 * Pure-domain refinement response for cross-partition balance (RDR-007 Phase 0 Inc3).
 *
 * <p>Replaces the protobuf {@code RefinementResponse} message at the lucien-core boundary.
 * Ghost elements are carried as already-deserialized domain {@link GhostElement} instances; the protobuf
 * {@code GhostElement} deserialization happens in the grpc adapter.
 *
 * @param <Key> the spatial key type (MortonKey, TetreeKey, etc.)
 * @param <ID> the entity ID type
 * @param <Content> the content type stored with entities
 * @param complete whether this is everything the responder holds in the cells it was asked about: it claimed so, and
 *                 every element it sent was read. Any response retires the ghosts it supersedes: of its rank, held in
 *                 those cells or below them, in a cell that strictly contains one where it places the same entity of the
 *                 same tree, and not listed in their own cell. A complete response also retires every other such ghost
 *                 that it does not list in that ghost's own cell
 * @author hal.hildebrand
 */
public record RefinementResponse<Key extends SpatialKey<Key>, ID extends EntityID, Content>(
    int requesterRank,
    int responderRank,
    long responderTreeId,
    int roundNumber,
    List<GhostElement<Key, ID, Content>> ghostElements,
    boolean needsFurtherRefinement,
    long timestamp,
    boolean complete
) {
    public RefinementResponse {
        ghostElements = List.copyOf(ghostElements);
    }

    /**
     * A response that does not claim to carry everything its responder holds in the asked cells: {@code complete} is
     * false. One that does is made with {@link #ofAllHeld}.
     */
    public RefinementResponse(int requesterRank, int responderRank, long responderTreeId, int roundNumber,
                              List<GhostElement<Key, ID, Content>> ghostElements, boolean needsFurtherRefinement,
                              long timestamp) {
        this(requesterRank, responderRank, responderTreeId, roundNumber, ghostElements, needsFurtherRefinement,
             timestamp, false);
    }

    /**
     * A response whose {@code ghostElements} are everything its responder holds in every cell it was asked about:
     * {@code complete} is true, so the requester retires the ghosts of that rank it holds there that are not among
     * them.
     */
    public static <Key extends SpatialKey<Key>, ID extends EntityID, Content>
    RefinementResponse<Key, ID, Content> ofAllHeld(int requesterRank, int responderRank, long responderTreeId,
                                                   int roundNumber,
                                                   List<GhostElement<Key, ID, Content>> ghostElements,
                                                   boolean needsFurtherRefinement, long timestamp) {
        return new RefinementResponse<>(requesterRank, responderRank, responderTreeId, roundNumber, ghostElements,
                                        needsFurtherRefinement, timestamp, true);
    }

    /**
     * An empty response carrying proto3-default field values. Replaces the proto
     * {@code RefinementResponse.getDefaultInstance()} used as the coordinator's exceptionally-fallback:
     * no ghost elements, {@code needsFurtherRefinement == false} and not {@code complete}, so that it retires nothing.
     *
     * @return an empty refinement response
     */
    public static <Key extends SpatialKey<Key>, ID extends EntityID, Content>
    RefinementResponse<Key, ID, Content> empty() {
        return new RefinementResponse<>(0, 0, 0L, 0, List.of(), false, 0L);
    }

    /**
     * Returns true iff this response equals the {@link #empty()} sentinel (all fields at proto3 defaults).
     *
     * <p>Used by SIG-1 convergence guard: a round containing any empty response (unreachable peer mapped
     * to {@code empty()} by the adapter) must NOT update {@code lastRoundIndicatedConvergence}, because
     * the empty response's {@code needsFurtherRefinement == false} would otherwise prematurely signal
     * convergence when a peer is simply unreachable.
     *
     * <p>Collision safety: a real peer response cannot match this sentinel. Refinement rounds are
     * 1-based ({@code roundNumber >= 1}) so a genuine response carries {@code roundNumber != 0}, and a
     * real responder stamps a non-zero {@code timestamp}; either field alone rules out a false positive.
     * The full field conjunction is belt-and-suspenders on top of those two load-bearing invariants.
     *
     * @return true if this is an empty/sentinel response
     */
    public boolean isEmpty() {
        return requesterRank == 0
            && responderRank == 0
            && responderTreeId == 0L
            && roundNumber == 0
            && ghostElements.isEmpty()
            && !needsFurtherRefinement
            && timestamp == 0L;
    }
}
