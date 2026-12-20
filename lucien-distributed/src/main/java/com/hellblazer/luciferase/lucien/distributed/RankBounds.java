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

import io.grpc.Status;
import io.grpc.StatusRuntimeException;

/**
 * Server-side range check for the process rank a remote caller claims in a request (Luciferase-06ujn).
 *
 * <p>A rank is a process index in {@code [0, maxRank]}. A negative or oversized value is never a real peer, so the
 * servers reject it with {@code INVALID_ARGUMENT} before doing any work. The rank is still the caller's own claim:
 * which member may speak for which rank is decided by the peer verifier of the mTLS layer, not here.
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

    /** The {@code INVALID_ARGUMENT} error for a request whose {@code field} holds an out-of-range rank. */
    public static StatusRuntimeException invalid(String field, int rank, int maxRank) {
        return Status.INVALID_ARGUMENT
                     .withDescription(field + " out of range: " + rank + " not in [0, " + maxRank + "]")
                     .asRuntimeException();
    }
}
