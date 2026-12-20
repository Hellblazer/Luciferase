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
 * <b>Tolerance.</b> Both tests are at most {@code R + tolerance(R)}. The sender measures distance to the leaf
 * and the box in double. The receiver that decides what a behaviour senses measures entity-to-entity distance,
 * and may do it in float. A float subtraction, three squares and a sum carry a relative error of about
 * 2e-7 of the distance, so an entity the receiver finds at exactly R can be, in exact arithmetic, a few
 * 1e-7 of R beyond it. That error grows with R, so the slack does too: {@link #tolerance(float)} is
 * {@code max(1e-3, 1e-6 * R)}. The relative term covers the float receiver with margin (measured worst case
 * in {@code GhostRuleTest}); the floor of 1e-3 covers small R, where the coordinates' own float spacing (6.1e-5
 * just below 1024) dominates. An entity sent only because of the slack costs one record copy.
 *
 * @author hal.hildebrand
 */
public final class GhostRule {

    /** Smallest slack added to R in both tests, in world units. */
    public static final double MIN_TOLERANCE = 1.0e-3;

    /** Relative slack: the fraction of R added to R in both tests, once it exceeds {@link #MIN_TOLERANCE}. */
    public static final double RELATIVE_TOLERANCE = 1.0e-6;

    private GhostRule() {
    }

    /**
     * The slack the default {@code shouldSend} adds to R: {@code max(1e-3, 1e-6 * R)}.
     *
     * @throws IllegalArgumentException if {@code radius} is negative or NaN
     */
    public static double tolerance(float radius) {
        if (!(radius >= 0.0f)) {
            throw new IllegalArgumentException("radius must be non-negative, got " + radius);
        }
        return Math.max(MIN_TOLERANCE, RELATIVE_TOLERANCE * radius);
    }

    /**
     * Should the owner of the entity at (x, y, z) send it to bubble B? Uses {@link #tolerance(float)}.
     *
     * @param leafOfB the leaf (tetrahedron) B owns
     * @param boxOfB  B's entity box; an empty box never receives
     * @param radiusB R(B), the largest sensing radius over the entities B owns
     * @throws IllegalArgumentException if an argument is null, the radius is negative or NaN, or a coordinate
     *                                  is NaN or infinite (checked before the empty-box test, so an empty
     *                                  box does not hide a bad radius)
     */
    public static boolean shouldSend(float x, float y, float z, Tet leafOfB, EntityBox boxOfB, float radiusB) {
        return shouldSend(x, y, z, leafOfB, boxOfB, radiusB, tolerance(radiusB));
    }

    /** As {@link #shouldSend(float, float, float, Tet, EntityBox, float)} with an explicit tolerance. */
    public static boolean shouldSend(float x, float y, float z, Tet leafOfB, EntityBox boxOfB, float radiusB,
                                     double tol) {
        return shouldSend(x, y, z, leafOfB, boxOfB, radiusB, 0.0, tol);
    }

    /**
     * As {@link #shouldSend(float, float, float, Tet, EntityBox, float)}, for a bubble B that may own an entity
     * outside its leaf. The never-miss argument above needs every entity of B inside B's leaf; that is not
     * enforced ({@code BubbleSplitter} gives an entity no child's tetrahedron accepts to the child with the
     * nearest centroid). If B's entity f lies {@code d(f)} outside the leaf, an entity e within R of f is within
     * {@code R + d(f)} of the leaf, so the leaf test is widened by {@code leafSlack}, the largest {@code d(f)}
     * over B's entities, which B reports in its advert. The box test needs no widening: the box is built from
     * B's positions. {@code leafSlack} is zero when every entity of B is inside its leaf.
     * <p>
     * <b>Bound.</b> The slack widens this test only. The caller decides which bubbles B's entities can reach by the
     * leaves that touch B's, and for two leaves A and B that is sound only while {@code R + slackA + slackB} is below the
     * clearance of the smaller of the two; a slack at or past that bound can need a ghost from a leaf that is not a
     * candidate, which this method cannot supply. The demo counts the weaker form, B's own {@code R_max + leafSlack}
     * against the clearance of the smallest leaf present in the grid (see {@link Advert}).
     *
     * @param leafSlack the largest distance from any entity B owns to B's leaf; zero or more
     * @throws IllegalArgumentException as the other overloads, and if {@code leafSlack} is negative or NaN
     */
    public static boolean shouldSend(float x, float y, float z, Tet leafOfB, EntityBox boxOfB, float radiusB,
                                     double leafSlack, double tol) {
        if (!(leafSlack >= 0.0)) {
            throw new IllegalArgumentException("leafSlack must be non-negative, got " + leafSlack);
        }
        if (leafOfB == null) {
            throw new IllegalArgumentException("leafOfB must not be null");
        }
        if (boxOfB == null) {
            throw new IllegalArgumentException("boxOfB must not be null");
        }
        if (!(radiusB >= 0.0f)) {
            throw new IllegalArgumentException("radius must be non-negative, got " + radiusB);
        }
        if (!(tol >= 0.0)) {
            throw new IllegalArgumentException("tolerance must be non-negative, got " + tol);
        }
        TetPointDistance.requireFinite(x, y, z);
        if (boxOfB.empty()) {
            return false;
        }
        var limit = (double) radiusB + tol;
        var limitSquared = limit * limit;
        var leafLimit = limit + leafSlack;
        // Box first: it is the cheaper test and the one that rejects an entity inside B's leaf but far from
        // B's entities.
        return boxOfB.distanceSquared(x, y, z) <= limitSquared
        && TetPointDistance.distanceSquared(leafOfB, x, y, z) <= leafLimit * leafLimit;
    }
}
