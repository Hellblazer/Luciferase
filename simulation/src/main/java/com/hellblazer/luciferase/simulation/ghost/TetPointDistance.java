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

import javax.vecmath.Point3i;

/**
 * Euclidean distance from a point to a tetrahedron (RDR-024 step 3a).
 * <p>
 * The tetrahedron is the real one: its four vertices come from {@link Tet#coordinates()} (t8code dtet
 * vertices), never the cube or an axis-aligned box standing in for it. The distance is zero for every point
 * the tetrahedron contains, by the same closed-simplex test that {@link Tet#contains12DOP} applies. For a
 * point outside, the nearest point of a convex solid lies on its boundary, so the distance is the least of
 * the four point-to-triangle distances.
 * <p>
 * Vertices are integers and the point's coordinates are floats, so every input is exact in a double; the
 * result carries only double rounding (relative error of order 1e-15), no float rounding.
 *
 * @author hal.hildebrand
 */
public final class TetPointDistance {

    private TetPointDistance() {
    }

    /**
     * Distance from a point to a tetrahedron; zero when {@link Tet#contains12DOP} holds.
     */
    public static double distance(Tet tet, float px, float py, float pz) {
        return Math.sqrt(distanceSquared(tet, px, py, pz));
    }

    /**
     * Squared distance from a point to a tetrahedron; zero when {@link Tet#contains12DOP} holds.
     *
     * @throws IllegalArgumentException if a coordinate is NaN or infinite
     */
    public static double distanceSquared(Tet tet, float px, float py, float pz) {
        requireFinite(px, py, pz);
        if (tet.contains12DOP(px, py, pz)) {
            return 0.0;
        }
        var c = tet.coordinates();
        var best = Double.POSITIVE_INFINITY;
        // The four faces: each omits one vertex.
        for (int omit = 0; omit < 4; omit++) {
            var a = c[(omit + 1) & 3];
            var b = c[(omit + 2) & 3];
            var d = c[(omit + 3) & 3];
            best = Math.min(best, triangleDistanceSquared(a, b, d, px, py, pz));
        }
        return best;
    }

    /**
     * Squared distance from a point to the closed triangle abc (Ericson, Real-Time Collision Detection,
     * 5.1.5, evaluated by Voronoi-region cases).
     * <p>
     * Three of the edge guards, {@code d2 >= 0} (edge ac), {@code d4 - d3 >= 0} and {@code d5 - d6 >= 0}
     * (edge bc), are always true when reached: if the point lies beyond the near end of the edge (parameter
     * below 0) and on the outer side of it, the failures of the vertex test at that end, the vertex test at the
     * far end of the adjacent edge and the adjacent edge's test together force (ab.ac)^2 > |ab|^2 |ac|^2 (or its
     * relabelling), which Cauchy-Schwarz forbids. They are kept as written in the reference. The other guards
     * (d1, d3 on ab; d6 on ac) are needed, and the tests kill their removal.
     */
    static double triangleDistanceSquared(Point3i a, Point3i b, Point3i c, double px, double py, double pz) {
        double abx = b.x - a.x, aby = b.y - a.y, abz = b.z - a.z;
        double acx = c.x - a.x, acy = c.y - a.y, acz = c.z - a.z;
        double apx = px - a.x, apy = py - a.y, apz = pz - a.z;

        double d1 = abx * apx + aby * apy + abz * apz;
        double d2 = acx * apx + acy * apy + acz * apz;
        if (d1 <= 0 && d2 <= 0) {
            return sq(apx, apy, apz);                       // vertex region a
        }

        double bpx = px - b.x, bpy = py - b.y, bpz = pz - b.z;
        double d3 = abx * bpx + aby * bpy + abz * bpz;
        double d4 = acx * bpx + acy * bpy + acz * bpz;
        if (d3 >= 0 && d4 <= d3) {
            return sq(bpx, bpy, bpz);                       // vertex region b
        }

        double vc = d1 * d4 - d3 * d2;
        if (vc <= 0 && d1 >= 0 && d3 <= 0) {
            double v = d1 / (d1 - d3);                      // edge region ab
            return sq(apx - v * abx, apy - v * aby, apz - v * abz);
        }

        double cpx = px - c.x, cpy = py - c.y, cpz = pz - c.z;
        double d5 = abx * cpx + aby * cpy + abz * cpz;
        double d6 = acx * cpx + acy * cpy + acz * cpz;
        if (d6 >= 0 && d5 <= d6) {
            return sq(cpx, cpy, cpz);                       // vertex region c
        }

        double vb = d5 * d2 - d1 * d6;
        if (vb <= 0 && d2 >= 0 && d6 <= 0) {
            double w = d2 / (d2 - d6);                      // edge region ac
            return sq(apx - w * acx, apy - w * acy, apz - w * acz);
        }

        double va = d3 * d6 - d5 * d4;
        if (va <= 0 && (d4 - d3) >= 0 && (d5 - d6) >= 0) {
            double w = (d4 - d3) / ((d4 - d3) + (d5 - d6)); // edge region bc
            double ex = c.x - b.x, ey = c.y - b.y, ez = c.z - b.z;
            return sq(bpx - w * ex, bpy - w * ey, bpz - w * ez);
        }

        // Face region: project onto the plane through a, b, c.
        double denom = 1.0 / (va + vb + vc);
        double v = vb * denom;
        double w = vc * denom;
        return sq(apx - v * abx - w * acx, apy - v * aby - w * acy, apz - v * abz - w * acz);
    }

    /**
     * Refuse a NaN or infinite coordinate: left alone, NaN would compare false everywhere and come out as a
     * distance of 0 or NaN, which a caller reads as "inside" or "unknown".
     */
    static void requireFinite(float x, float y, float z) {
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
            throw new IllegalArgumentException("point coordinates must be finite, got (" + x + ", " + y + ", " + z + ")");
        }
    }

    private static double sq(double x, double y, double z) {
        return x * x + y * y + z * z;
    }
}
