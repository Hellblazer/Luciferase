/*
 * Copyright (c) 2026 Hal Hildebrand. All rights reserved.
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
 * You should have received a copy of the GNU Affero General Public License along with this program.  If not,
 * see <http://www.gnu.org/licenses/>.
 */

package com.hellblazer.luciferase.lucien.distributed;

import com.hellblazer.luciferase.lucien.balancing.proto.BalanceStatistics;
import com.hellblazer.luciferase.lucien.balancing.proto.RefinementResponse;
import com.hellblazer.luciferase.lucien.balancing.proto.ViolationBatch;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostBatch;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.GhostElement;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.StatsResponse;
import com.hellblazer.luciferase.lucien.forest.ghost.proto.SyncResponse;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;

/**
 * Server-side range check for the process rank a remote caller claims in a request (Luciferase-06ujn).
 *
 * <p>A rank is a process index in {@code [0, maxRank]}. A negative or oversized value is never a real peer.
 *
 * <p><b>Requests (server side).</b> A server rejects such a rank with {@code INVALID_ARGUMENT}. A unary request is
 * rejected before it is counted or handed to a provider or a task; a streamed message is checked first thing in the
 * stream's serial task, before it is converted or reaches the provider. Every rejection is counted once in the
 * server's {@code rejectedCount}, not in its request counters. Every rank a request carries is checked:
 * <ul>
 *   <li>the {@code requester_rank} or {@code initiator_rank} of each unary request;</li>
 *   <li>{@code ViolationBatch.responder_rank}, each {@code BalanceViolation.source_rank} and each of
 *       {@code missing_ranks} of an {@code ExchangeViolations} request;</li>
 *   <li>{@code GhostElement.owner_rank} of each insert and update on {@code StreamGhostUpdates};</li>
 *   <li>the {@code refinements_per_rank} keys of each message on {@code StreamBalanceUpdates}.</li>
 * </ul>
 * On a unary call the rejection is the call's status; on a stream it ends the stream with {@code INVALID_ARGUMENT}.
 *
 * <p><b>Responses (client side).</b> A client rejects a whole response, before it hands any element of it to the
 * caller or stores it, when a rank in it is out of range ({@link #badRank} names the first). The fields checked:
 * {@code GhostElement.owner_rank} and {@code GhostBatch.source_rank} (a ghost batch and each batch of a sync
 * response, and the elements of a refinement response), {@code RefinementResponse.requester_rank} and
 * {@code responder_rank}, {@code ViolationBatch.requester_rank}, {@code responder_rank}, each
 * {@code source_rank} and each of {@code missing_ranks}, and the keys of {@code ghosts_per_rank},
 * {@code remotes_per_rank} and {@code refinements_per_rank}. The clients take the bound from their constructor or
 * the manager that builds them; a client built without one uses {@link #DEFAULT_MAX_RANK}.
 *
 * <p>What this does and does not establish: a sender that is not an active member cannot inject a rank (the peer
 * verifier of the mTLS layer refuses it before any handler runs); a claimed rank must be in range; a rank is not bound
 * to the authenticated member, so any active member may claim any rank in range. Binding a rank to an identity is part
 * of the identity and certificate work in Luciferase-ah3.
 *
 * @author hal.hildebrand
 */
public final class RankBounds {

    /** Largest rank a server accepts unless it is configured otherwise. */
    public static final int DEFAULT_MAX_RANK = 1 << 20;

    private RankBounds() {
    }

    /**
     * @param maxRank the configured upper bound
     * @throws IllegalArgumentException if {@code maxRank} is negative
     */
    public static int requireValidMaxRank(int maxRank) {
        if (maxRank < 0) {
            throw new IllegalArgumentException("maxRank must not be negative, got " + maxRank);
        }
        return maxRank;
    }

    /** True when {@code rank} lies in {@code [0, maxRank]}. */
    public static boolean inRange(int rank, int maxRank) {
        return rank >= 0 && rank <= maxRank;
    }

    /** The first out-of-range rank in an element, as {@code field=value}, or null when there is none. */
    public static String badRank(GhostElement element, int maxRank) {
        return inRange(element.getOwnerRank(), maxRank) ? null : "owner_rank=" + element.getOwnerRank();
    }

    /** The first out-of-range rank in a ghost batch or its elements, or null when there is none. */
    public static String badRank(GhostBatch batch, int maxRank) {
        if (!inRange(batch.getSourceRank(), maxRank)) {
            return "source_rank=" + batch.getSourceRank();
        }
        for (var element : batch.getElementsList()) {
            var bad = badRank(element, maxRank);
            if (bad != null) {
                return bad;
            }
        }
        return null;
    }

    /** The first out-of-range rank in any batch of a sync response, or null when there is none. */
    public static String badRank(SyncResponse response, int maxRank) {
        for (var batch : response.getBatchesList()) {
            var bad = badRank(batch, maxRank);
            if (bad != null) {
                return bad;
            }
        }
        return null;
    }

    /** The first out-of-range key of the per-rank maps of a ghost statistics response, or null when there is none. */
    public static String badRank(StatsResponse response, int maxRank) {
        for (var rank : response.getGhostsPerRankMap().keySet()) {
            if (!inRange(rank, maxRank)) {
                return "ghosts_per_rank key=" + rank;
            }
        }
        for (var rank : response.getRemotesPerRankMap().keySet()) {
            if (!inRange(rank, maxRank)) {
                return "remotes_per_rank key=" + rank;
            }
        }
        return null;
    }

    /** The first out-of-range rank in a refinement response or its elements, or null when there is none. */
    public static String badRank(RefinementResponse response, int maxRank) {
        if (!inRange(response.getRequesterRank(), maxRank)) {
            return "requester_rank=" + response.getRequesterRank();
        }
        if (!inRange(response.getResponderRank(), maxRank)) {
            return "responder_rank=" + response.getResponderRank();
        }
        for (var element : response.getGhostElementsList()) {
            var bad = badRank(element, maxRank);
            if (bad != null) {
                return bad;
            }
        }
        return null;
    }

    /** The first out-of-range rank in a violation batch or its violations, or null when there is none. */
    public static String badRank(ViolationBatch batch, int maxRank) {
        if (!inRange(batch.getRequesterRank(), maxRank)) {
            return "requester_rank=" + batch.getRequesterRank();
        }
        if (!inRange(batch.getResponderRank(), maxRank)) {
            return "responder_rank=" + batch.getResponderRank();
        }
        for (var violation : batch.getViolationsList()) {
            if (!inRange(violation.getSourceRank(), maxRank)) {
                return "source_rank=" + violation.getSourceRank();
            }
        }
        for (var rank : batch.getMissingRanksList()) {
            if (!inRange(rank, maxRank)) {
                return "missing_ranks=" + rank;
            }
        }
        return null;
    }

    /** The first out-of-range key of {@code refinements_per_rank}, or null when there is none. */
    public static String badRank(BalanceStatistics statistics, int maxRank) {
        for (var rank : statistics.getRefinementsPerRankMap().keySet()) {
            if (!inRange(rank, maxRank)) {
                return "refinements_per_rank key=" + rank;
            }
        }
        return null;
    }

    /** The {@code INVALID_ARGUMENT} error for a request whose {@code field} holds an out-of-range rank. */
    public static StatusRuntimeException invalid(String field, int rank, int maxRank) {
        return Status.INVALID_ARGUMENT
                     .withDescription(field + " out of range: " + rank + " not in [0, " + maxRank + "]")
                     .asRuntimeException();
    }
}
