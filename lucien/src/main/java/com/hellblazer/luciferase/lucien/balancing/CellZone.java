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

import javax.vecmath.Point3i;

/**
 * A tetrahedron or pyramid cell as the bounds it puts on the differences of coordinates. Every face of a Kuhn
 * tetrahedron and of a t8code pyramid lies in a plane of the form {@code p_i - p_j = c}, with {@code i} and {@code j}
 * among x, y, z and a zero fourth coordinate, so the cell is the points whose differences are no greater than the
 * greatest its corners have, and two cells meet exactly when both sets of bounds can be satisfied at once. Integer
 * arithmetic throughout.
 */
final class CellZone {

    private static final int N = 4; // the zero coordinate, x, y, z

    private final long[] bound = new long[N * N]; // bound[i * N + j]: the most p_i - p_j may be

    CellZone(Point3i[] corners) {
        for (var i = 0; i < N; i++) {
            for (var j = 0; j < N; j++) {
                var most = Long.MIN_VALUE;
                for (var corner : corners) {
                    most = Math.max(most, coordinate(corner, i) - coordinate(corner, j));
                }
                bound[i * N + j] = most;
            }
        }
    }

    private static long coordinate(Point3i p, int axis) {
        return switch (axis) {
            case 1 -> p.x;
            case 2 -> p.y;
            case 3 -> p.z;
            default -> 0;
        };
    }

    /** Whether the closed cells have a point in common. */
    boolean meets(CellZone other) {
        var both = new long[N * N];
        for (var i = 0; i < N * N; i++) {
            both[i] = Math.min(bound[i], other.bound[i]);
        }
        // Differences bounded both ways can be satisfied unless a cycle of bounds adds up to less than nothing
        for (var k = 0; k < N; k++) {
            for (var i = 0; i < N; i++) {
                for (var j = 0; j < N; j++) {
                    both[i * N + j] = Math.min(both[i * N + j], both[i * N + k] + both[k * N + j]);
                }
            }
        }
        for (var i = 0; i < N; i++) {
            if (both[i * N + i] < 0) {
                return false;
            }
        }
        return true;
    }
}
