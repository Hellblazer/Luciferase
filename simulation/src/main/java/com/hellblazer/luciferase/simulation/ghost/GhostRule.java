/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.simulation.ghost;

import com.hellblazer.luciferase.lucien.tetree.Tet;

/**
 * The ghost rule (RDR-024, Technical Design): bubble A sends entity e to bubble B when B is not empty and
 * both hold
 * <ul>
 *   <li>the distance from e to B's leaf (the tetrahedron) is at most R(B), and</li>
 *   <li>the distance from e to B's entity box is at most R(B).</li>
 * </ul>
 * Every entity B owns lies inside both its leaf and its entity box, so anything it can sense passes both
 * tests. The rule is sufficient: it may send an entity nothing in B senses. The leaf test is needed because a
 * tetrahedron's bounding box is its whole cube; the entity box alone would send nearly everything.
 * <p>
 * Tolerance: both tests are at most {@code R + tol}, where {@link #TOLERANCE} is {@value #TOLERANCE}, so
 * rounding cannot drop an entity that sits exactly at the radius. It is about 16 times the float spacing at
 * 1024 (6.1e-5), the largest world the design considers, so a receiver that measures the same distance in
 * float cannot find an entity the sender dropped. Sending one that is just beyond R costs one record copy.
 *
 * @author hal.hildebrand
 */
public final class GhostRule {

    /** Absolute slack added to R in both tests, in world units. */
    public static final double TOLERANCE = 1.0e-3;

    private GhostRule() {
    }

    /**
     * Should the owner of the entity at (x, y, z) send it to bubble B?
     *
     * @param leafOfB the leaf (tetrahedron) B owns
     * @param boxOfB  B's entity box; an empty box never receives
     * @param radiusB R(B), the largest sensing radius over the entities B owns
     */
    public static boolean shouldSend(float x, float y, float z, Tet leafOfB, EntityBox boxOfB, float radiusB) {
        return shouldSend(x, y, z, leafOfB, boxOfB, radiusB, TOLERANCE);
    }

    /** As {@link #shouldSend(float, float, float, Tet, EntityBox, float)} with an explicit tolerance. */
    public static boolean shouldSend(float x, float y, float z, Tet leafOfB, EntityBox boxOfB, float radiusB,
                                     double tol) {
        if (boxOfB.empty()) {
            return false;
        }
        if (!(radiusB >= 0.0f) || !(tol >= 0.0)) {
            throw new IllegalArgumentException("radius and tolerance must be non-negative: " + radiusB + ", " + tol);
        }
        var limit = (double) radiusB + tol;
        var limitSquared = limit * limit;
        // Box first: it is the cheaper test and the one that rejects an entity inside B's leaf but far from
        // B's entities.
        return boxOfB.distanceSquared(x, y, z) <= limitSquared
        && TetDistance.distanceSquared(leafOfB, x, y, z) <= limitSquared;
    }
}
