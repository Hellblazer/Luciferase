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

import javax.vecmath.Point3f;

/**
 * The tight axis-aligned box around the positions of the entities a bubble owns (RDR-024 "entity box").
 * <p>
 * A bubble that owns nothing has the {@linkplain #EMPTY empty} box: {@code empty} is true, {@code min} is
 * (+inf, +inf, +inf) and {@code max} is (-inf, -inf, -inf), so it contains no point and every point is
 * infinitely far from it. A non-empty box has finite corners with {@code min <= max} on every axis. The
 * box is a value: the corners are copied in and copied out.
 * <p>
 * The <em>reach</em> of a bubble (this box grown by R) is a term for explanation and drawing; no method
 * here or elsewhere returns it.
 *
 * @param min   the least corner (copied)
 * @param max   the greatest corner (copied)
 * @param empty true when the bubble owns no entity
 * @author hal.hildebrand
 */
public record EntityBox(Point3f min, Point3f max, boolean empty) {

    /** The box of a bubble that owns nothing. */
    public static final EntityBox EMPTY = new EntityBox(new Point3f(Float.POSITIVE_INFINITY,
                                                                    Float.POSITIVE_INFINITY,
                                                                    Float.POSITIVE_INFINITY),
                                                        new Point3f(Float.NEGATIVE_INFINITY,
                                                                    Float.NEGATIVE_INFINITY,
                                                                    Float.NEGATIVE_INFINITY), true);

    public EntityBox {
        if (empty) {
            min = new Point3f(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY);
            max = new Point3f(Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY);
        } else {
            if (min == null || max == null) {
                throw new IllegalArgumentException("a non-empty entity box needs both corners");
            }
            if (!finite(min) || !finite(max)) {
                throw new IllegalArgumentException("entity box corners must be finite: " + min + ", " + max);
            }
            if (min.x > max.x || min.y > max.y || min.z > max.z) {
                throw new IllegalArgumentException("entity box min " + min + " exceeds max " + max);
            }
            min = new Point3f(min);
            max = new Point3f(max);
        }
    }

    /** A non-empty box with the given corners. */
    public static EntityBox of(Point3f min, Point3f max) {
        return new EntityBox(min, max, false);
    }

    @Override
    public Point3f min() {
        return new Point3f(min);
    }

    @Override
    public Point3f max() {
        return new Point3f(max);
    }

    /** True when the point lies in the closed box; never true for the empty box. NaN or infinite coordinates are refused. */
    public boolean contains(float x, float y, float z) {
        TetPointDistance.requireFinite(x, y, z);
        return !empty && x >= min.x && x <= max.x && y >= min.y && y <= max.y && z >= min.z && z <= max.z;
    }

    /** Euclidean distance from the point to the closed box; zero inside, +infinity for the empty box. NaN or infinite coordinates are refused. */
    public double distance(float x, float y, float z) {
        return Math.sqrt(distanceSquared(x, y, z));
    }

    /** Squared distance from the point to the closed box; +infinity for the empty box. */
    public double distanceSquared(float x, float y, float z) {
        TetPointDistance.requireFinite(x, y, z);
        if (empty) {
            return Double.POSITIVE_INFINITY;
        }
        double dx = axis(x, min.x, max.x);
        double dy = axis(y, min.y, max.y);
        double dz = axis(z, min.z, max.z);
        return dx * dx + dy * dy + dz * dz;
    }

    private static double axis(double v, double lo, double hi) {
        return v < lo ? lo - v : v > hi ? v - hi : 0.0;
    }

    private static boolean finite(Point3f p) {
        return Float.isFinite(p.x) && Float.isFinite(p.y) && Float.isFinite(p.z);
    }
}
