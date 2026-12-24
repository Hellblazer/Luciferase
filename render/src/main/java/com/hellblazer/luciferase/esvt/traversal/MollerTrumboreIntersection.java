/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.esvt.traversal;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;

/**
 * Möller-Trumbore ray-triangle and ray-tetrahedron intersection.
 *
 * <p>Based on H1 validation (2025-12-27): Plücker coordinates were invalidated for
 * S0-S5 tetrahedral intersection. Möller-Trumbore is used instead.
 *
 * <p>For tetrahedra, we test all 4 triangular faces and find the first (entry)
 * and last (exit) intersections.
 *
 * <p><b>Face Convention:</b>
 * <ul>
 *   <li>Face 0: opposite vertex 0 (triangle v1, v2, v3)</li>
 *   <li>Face 1: opposite vertex 1 (triangle v0, v2, v3)</li>
 *   <li>Face 2: opposite vertex 2 (triangle v0, v1, v3)</li>
 *   <li>Face 3: opposite vertex 3 (triangle v0, v1, v2)</li>
 * </ul>
 *
 * @author hal.hildebrand
 */
public final class MollerTrumboreIntersection {

    /** The least distance along the ray of a triangle hit: a hit at or before the origin is none. */
    private static final float EPSILON = 1e-7f;

    /**
     * The determinant test of a triangle hit: a triangle is rejected when {@code |a|}, the determinant, is at most this
     * times the largest component of each of its two edges from v0 and of the ray's direction, {@code 2^-19}. It asks
     * about the angle between the ray and the face, so it is the same test for a triangle of any size and a direction of
     * any length; the absolute {@code |a| < 1e-7} it replaces rejected every face of a leaf from depth 12 on, where the
     * determinant of a head-on ray is {@code 2^-24}.
     * <p>
     * The figure is the float error of the determinant. It is a triple product of two cross-product terms, three products
     * and two sums, at most five roundings on a path, so its error is at most {@code 5u} ({@code u = 2^-24}) of the sum of
     * the magnitudes of the six triple products, which is at most {@code 6 m1 m2 md} with the three largest components:
     * {@code 30u}. {@code 2^-19} is {@code 32u}, so a determinant that is zero in exact arithmetic is rejected however it
     * rounds. A ray it rejects is within {@code 2^-19} radians of the face, for every face of a tree (their two edges
     * span at least the product of their largest components).
     * <p>
     * No square and no square root: the product is of three magnitudes, {@code 2^-61} for a leaf of depth 21, far above
     * the least normal float ({@code 2^-126}), where a test on {@code a * a} against the squared edge lengths would be at
     * {@code 2^-124}. Only multiplications and comparisons are used, which the CPU reader, the OpenCL kernel and the GLSL
     * shader round alike; the same constant, with the same value and order of factors, is in the other two.
     */
    static final float DETERMINANT_TOLERANCE = 0x1p-19f;

    /**
     * Slack on the barycentric bounds of a triangle hit. A ray that lies in a plane two root tetrahedra share crosses
     * a tetrahedron only along edges, where u or v is 0 or u + v is 1, and the CPU reader, the OpenCL kernel and the
     * GLSL shader round those values differently: with the exact bounds the kernel missed 0 to 13 of the 116 to 236 CPU hits in a view,
     * and in some views hit a different tetrahedron than the CPU reader did. The same constant is in the kernel and the shader
     * (Luciferase-r8jrw).
     */
    static final float BOUNDARY_TOLERANCE = 1e-5f;

    /**
     * The float error of the ray's position relative to a triangle, in the unit cube: the origin and the triangle's
     * vertex each carry a rounding of up to half an ulp of a coordinate below 1 (6e-8), the difference of the two and the
     * products that follow add a few more, so a position is known to about 3e-7. In barycentric units of a triangle whose
     * shorter edge from v0 is {@code e} that is {@code 3e-7 / e} (u runs along edge 1, v along edge 2, u + v along both,
     * so the shorter edge sets the slack of every bound): 1.5e-4 for a leaf of depth 9 (an edge of 1/512), 1.2e-3 at
     * depth 12. The constant {@link #BOUNDARY_TOLERANCE} is 1e-5 and misses a ray that touches a leaf only along an edge
     * or at a vertex (a ray that runs along an edge shared by several leaves enters none of them at depth 9). The slack
     * on a triangle hit is the larger of the two; the scaled one exceeds the constant from an edge under
     * 4e-7 / 1e-5 = 0.04, a leaf of depth 5 or deeper (its edges are at least its size, 1/32 at depth 5). It applies to
     * every tree, with contours or without, and no measured hit changed. 4e-7 holds the 3e-7 with margin. The same
     * constant, with the same value, is in the kernel and the shader (Luciferase-r8jrw).
     */
    static final float BOUNDARY_FLOAT_ERROR = 4e-7f;

    /**
     * Slack on the barycentric coordinates of the "origin is inside" test ({@link #containsPoint}): a coordinate of
     * -INSIDE_TOLERANCE still counts as inside. The same constant, with the same value, is in the kernel's and the
     * shader's {@code pointInTetrahedron} (Luciferase-r8jrw).
     */
    static final float INSIDE_TOLERANCE = 1e-5f;

    /**
     * Result of a single triangle intersection test.
     */
    public static final class TriangleResult {
        public boolean hit;
        public float t;
        public float u;
        public float v;

        public TriangleResult() {
            reset();
        }

        public void reset() {
            hit = false;
            t = Float.MAX_VALUE;
            u = 0;
            v = 0;
        }
    }

    /**
     * Result of tetrahedron intersection test.
     */
    public static final class TetrahedronResult {
        public boolean hit;
        public float tEntry;         // Entry t-parameter
        public float tExit;          // Exit t-parameter
        public int entryFace;        // Face ray enters through (0-3)
        public int exitFace;         // Face ray exits through (0-3)
        public float entryU, entryV; // Barycentric coords at entry

        public TetrahedronResult() {
            reset();
        }

        public void reset() {
            hit = false;
            tEntry = Float.MAX_VALUE;
            tExit = -Float.MAX_VALUE;
            entryFace = -1;
            exitFace = -1;
            entryU = 0;
            entryV = 0;
        }
    }

    // Reusable scratch vectors to avoid allocation
    private final Vector3f edge1 = new Vector3f();
    private final Vector3f edge2 = new Vector3f();
    private final Vector3f h = new Vector3f();
    private final Vector3f s = new Vector3f();
    private final Vector3f q = new Vector3f();
    private final float[]  slabT = new float[2];

    private MollerTrumboreIntersection() {
        // Utility class - use static methods or create instance for thread-local use
    }

    /**
     * Create a new intersection tester (thread-local scratch space).
     */
    public static MollerTrumboreIntersection create() {
        return new MollerTrumboreIntersection();
    }

    /**
     * Test ray-triangle intersection using Möller-Trumbore algorithm.
     *
     * @param rayOrigin Ray origin point
     * @param rayDir Ray direction (should be normalized)
     * @param v0 Triangle vertex 0
     * @param v1 Triangle vertex 1
     * @param v2 Triangle vertex 2
     * @param result Result object to fill
     * @return true if ray intersects triangle
     */
    public boolean intersectTriangle(Point3f rayOrigin, Vector3f rayDir,
                                     Point3f v0, Point3f v1, Point3f v2,
                                     TriangleResult result) {
        result.reset();

        // Edge vectors
        edge1.set(v1.x - v0.x, v1.y - v0.y, v1.z - v0.z);
        edge2.set(v2.x - v0.x, v2.y - v0.y, v2.z - v0.z);

        // h = rayDir × edge2
        h.cross(rayDir, edge2);

        // a = edge1 · h (determinant)
        float a = edge1.dot(h);

        // If determinant is near zero, ray is parallel to triangle (DETERMINANT_TOLERANCE; "at most", so that a
        // degenerate triangle or a ray with no direction, where both sides are 0, is rejected)
        float leastA = DETERMINANT_TOLERANCE * maxAbs(edge1) * maxAbs(edge2) * maxAbs(rayDir);
        if (Math.abs(a) <= leastA) {
            return false;
        }

        float f = 1.0f / a;

        // s = rayOrigin - v0
        s.set(rayOrigin.x - v0.x, rayOrigin.y - v0.y, rayOrigin.z - v0.z);

        float tol = Math.max(BOUNDARY_TOLERANCE,
                             BOUNDARY_FLOAT_ERROR / (float) Math.sqrt(Math.min(edge1.dot(edge1), edge2.dot(edge2))));
        // u = f * (s · h)
        float u = f * s.dot(h);
        if (u < -tol || u > 1.0f + tol) {
            return false;
        }

        // q = s × edge1
        q.cross(s, edge1);

        // v = f * (rayDir · q)
        float v = f * rayDir.dot(q);
        if (v < -tol || u + v > 1.0f + tol) {
            return false;
        }

        // t = f * (edge2 · q)
        float t = f * edge2.dot(q);

        // Ray intersection (t > epsilon means intersection in front of ray origin)
        if (t > EPSILON) {
            result.hit = true;
            result.t = t;
            result.u = u;
            result.v = v;
            return true;
        }

        return false;
    }

    private static float maxAbs(Vector3f v) {
        return Math.max(Math.abs(v.x), Math.max(Math.abs(v.y), Math.abs(v.z)));
    }

    /**
     * True when {@code p} is inside the tetrahedron (v0..v3) or within rounding of its boundary: all four
     * barycentric coordinates are at least -{@link #INSIDE_TOLERANCE}. The same test as the kernel's and the shader's
     * {@code pointInTetrahedron}.
     */
    static boolean containsPoint(Point3f p, Point3f v0, Point3f v1, Point3f v2, Point3f v3) {
        float ax = v1.x - v0.x, ay = v1.y - v0.y, az = v1.z - v0.z;
        float bx = v2.x - v0.x, by = v2.y - v0.y, bz = v2.z - v0.z;
        float cx = v3.x - v0.x, cy = v3.y - v0.y, cz = v3.z - v0.z;
        float dx = p.x - v0.x, dy = p.y - v0.y, dz = p.z - v0.z;
        // bc = b x c
        float bcx = by * cz - bz * cy, bcy = bz * cx - bx * cz, bcz = bx * cy - by * cx;
        float det = ax * bcx + ay * bcy + az * bcz;
        if (det > -1e-30f && det < 1e-30f) {
            return false;
        }
        float inv = 1.0f / det;
        float l1 = (dx * bcx + dy * bcy + dz * bcz) * inv;
        // a . (d x c)
        float l2 = (ax * (dy * cz - dz * cy) + ay * (dz * cx - dx * cz) + az * (dx * cy - dy * cx)) * inv;
        // a . (b x d)
        float l3 = (ax * (by * dz - bz * dy) + ay * (bz * dx - bx * dz) + az * (bx * dy - by * dx)) * inv;
        float l0 = 1.0f - l1 - l2 - l3;
        return l0 >= -INSIDE_TOLERANCE && l1 >= -INSIDE_TOLERANCE && l2 >= -INSIDE_TOLERANCE && l3 >= -INSIDE_TOLERANCE;
    }

    /**
     * Test ray-tetrahedron intersection by testing all 4 faces.
     *
     * @param rayOrigin Ray origin point
     * @param rayDir Ray direction (should be normalized)
     * @param v0 Tetrahedron vertex 0
     * @param v1 Tetrahedron vertex 1
     * @param v2 Tetrahedron vertex 2
     * @param v3 Tetrahedron vertex 3
     * @param result Result object to fill
     * @return true if ray intersects tetrahedron
     */
    public boolean intersectTetrahedron(Point3f rayOrigin, Vector3f rayDir,
                                        Point3f v0, Point3f v1, Point3f v2, Point3f v3,
                                        TetrahedronResult result) {
        result.reset();

        var triResult = new TriangleResult();
        float minT = Float.MAX_VALUE;
        float maxT = -Float.MAX_VALUE;
        int entryFace = -1;
        int exitFace = -1;
        float entryU = 0, entryV = 0;
        int hitCount = 0;

        // Face 0: opposite v0, triangle (v1, v2, v3)
        if (intersectTriangle(rayOrigin, rayDir, v1, v2, v3, triResult)) {
            hitCount++;
            if (triResult.t < minT) {
                minT = triResult.t;
                entryFace = 0;
                entryU = triResult.u;
                entryV = triResult.v;
            }
            if (triResult.t > maxT) {
                maxT = triResult.t;
                exitFace = 0;
            }
        }

        // Face 1: opposite v1, triangle (v0, v2, v3)
        if (intersectTriangle(rayOrigin, rayDir, v0, v2, v3, triResult)) {
            hitCount++;
            if (triResult.t < minT) {
                minT = triResult.t;
                entryFace = 1;
                entryU = triResult.u;
                entryV = triResult.v;
            }
            if (triResult.t > maxT) {
                maxT = triResult.t;
                exitFace = 1;
            }
        }

        // Face 2: opposite v2, triangle (v0, v1, v3)
        if (intersectTriangle(rayOrigin, rayDir, v0, v1, v3, triResult)) {
            hitCount++;
            if (triResult.t < minT) {
                minT = triResult.t;
                entryFace = 2;
                entryU = triResult.u;
                entryV = triResult.v;
            }
            if (triResult.t > maxT) {
                maxT = triResult.t;
                exitFace = 2;
            }
        }

        // Face 3: opposite v3, triangle (v0, v1, v2)
        if (intersectTriangle(rayOrigin, rayDir, v0, v1, v2, triResult)) {
            hitCount++;
            if (triResult.t < minT) {
                minT = triResult.t;
                entryFace = 3;
                entryU = triResult.u;
                entryV = triResult.v;
            }
            if (triResult.t > maxT) {
                maxT = triResult.t;
                exitFace = 3;
            }
        }

        // Check for valid intersection (ray must enter and exit)
        if (entryFace >= 0 && exitFace >= 0 && minT < maxT) {
            result.hit = true;
            result.tEntry = minT;
            result.tExit = maxT;
            result.entryFace = entryFace;
            result.exitFace = exitFace;
            result.entryU = entryU;
            result.entryV = entryV;
            return true;
        }

        // Origin inside the tetrahedron: the ray leaves it at one distance, so there is one forward hit, or two or three
        // at that distance when it leaves through an edge or a vertex. The same is what a ray gives that grazes a
        // tetrahedron it does not start in (for example a ray lying in the plane two root tetrahedra share); that is a
        // miss, so the origin must be inside. The OpenCL kernel and the GLSL shader apply the same rule
        // (Luciferase-r8jrw).
        if (hitCount >= 1 && exitFace >= 0 && maxT > 0 && containsPoint(rayOrigin, v0, v1, v2, v3)) {
            result.hit = true;
            result.tEntry = 0;
            result.tExit = maxT;
            result.entryFace = exitFace;
            result.exitFace = exitFace;
            result.entryU = entryU;
            result.entryV = entryV;
            return true;
        }

        return false;
    }

    /**
     * Test ray-tetrahedron intersection using float arrays for vertices.
     *
     * @param rayOrigin Ray origin point
     * @param rayDir Ray direction
     * @param vertices Array of 4 vertices, each as [x, y, z]
     * @param result Result object to fill
     * @return true if ray intersects tetrahedron
     */
    public boolean intersectTetrahedron(Point3f rayOrigin, Vector3f rayDir,
                                        float[][] vertices,
                                        TetrahedronResult result) {
        return intersectTetrahedron(rayOrigin, rayDir,
            new Point3f(vertices[0][0], vertices[0][1], vertices[0][2]),
            new Point3f(vertices[1][0], vertices[1][1], vertices[1][2]),
            new Point3f(vertices[2][0], vertices[2][1], vertices[2][2]),
            new Point3f(vertices[3][0], vertices[3][1], vertices[3][2]),
            result);
    }

    /**
     * Static convenience method for single intersection test.
     */
    public static boolean testTriangle(Point3f rayOrigin, Vector3f rayDir,
                                       Point3f v0, Point3f v1, Point3f v2,
                                       TriangleResult result) {
        return create().intersectTriangle(rayOrigin, rayDir, v0, v1, v2, result);
    }

    /**
     * Static convenience method for tetrahedron intersection test.
     */
    public static boolean testTetrahedron(Point3f rayOrigin, Vector3f rayDir,
                                          Point3f v0, Point3f v1, Point3f v2, Point3f v3,
                                          TetrahedronResult result) {
        return create().intersectTetrahedron(rayOrigin, rayDir, v0, v1, v2, v3, result);
    }

    // ============================================================================
    // RAY-AABB (UNIT CUBE) INTERSECTION
    // ============================================================================
    //
    // Used for the root-level test: it admits any ray that crosses the unit cube. The readers
    // then descend from the cube root (six root tetrahedra that tile the cube); a single-root file
    // (node 0 of type 0-5) covers only that simplex, 1/6 of the cube.

    /**
     * Result of ray-AABB intersection test.
     */
    public static final class AABBResult {
        public boolean hit;
        public float tEntry;      // Entry t-parameter
        public float tExit;       // Exit t-parameter
        public int entryFace;     // Face ray enters through (0=+X, 1=-X, 2=+Y, 3=-Y, 4=+Z, 5=-Z)

        public AABBResult() {
            reset();
        }

        public void reset() {
            hit = false;
            tEntry = Float.MAX_VALUE;
            tExit = -Float.MAX_VALUE;
            entryFace = -1;
        }
    }

    /**
     * Test ray-AABB intersection for unit cube [0,1]³.
     *
     * <p>Uses the slab method with proper handling of direction signs.
     * This is used for root intersection in ESVT traversal because the
     * Tetree uses cubic octant subdivision, covering the full [0,1]³ cube.
     *
     * <p>A zero component is taken as it is: the ray is parallel to that axis' two faces, so it is between them for its
     * whole length or never, by its origin (the faces included). The direction is not nudged, so a ray given in a grid
     * plane stays in it.
     *
     * @param rayOrigin Ray origin point
     * @param rayDir Ray direction (should be normalized)
     * @param result Result object to fill
     * @return true if ray intersects the unit cube
     */
    public boolean intersectUnitCube(Point3f rayOrigin, Vector3f rayDir, AABBResult result) {
        result.reset();

        // Compute t values for each slab (unit cube bounds: min=0, max=1)
        slab(rayOrigin.x, rayDir.x, slabT);
        float txMin = slabT[0];
        float txMax = slabT[1];
        slab(rayOrigin.y, rayDir.y, slabT);
        float tyMin = slabT[0];
        float tyMax = slabT[1];
        slab(rayOrigin.z, rayDir.z, slabT);
        float tzMin = slabT[0];
        float tzMax = slabT[1];

        // Find overall entry/exit and track entry face
        float tEntry = txMin;
        int entryFace = (rayDir.x >= 0) ? 1 : 0;  // 0=+X face, 1=-X face

        if (tyMin > tEntry) {
            tEntry = tyMin;
            entryFace = (rayDir.y >= 0) ? 3 : 2;  // 2=+Y face, 3=-Y face
        }
        if (tzMin > tEntry) {
            tEntry = tzMin;
            entryFace = (rayDir.z >= 0) ? 5 : 4;  // 4=+Z face, 5=-Z face
        }

        float tExit = Math.min(txMax, Math.min(tyMax, tzMax));

        // Check for valid intersection
        boolean hit = (tEntry <= tExit) && (tExit > 0.0f);

        // Handle ray origin inside cube
        if (hit && tEntry < 0.0f) {
            tEntry = 0.0f;
        }

        if (hit) {
            result.hit = true;
            result.tEntry = tEntry;
            result.tExit = tExit;
            result.entryFace = entryFace;
            return true;
        }

        return false;
    }

    /**
     * The distances at which the ray enters and leaves the space between the planes 0 and 1 of one axis. A component
     * under the least normal float is a parallel ray (its reciprocal would overflow): everywhere between them, or
     * nowhere. The kernel and the shader have the same function.
     */
    private static void slab(float origin, float dir, float[] out) {
        if (dir < Float.MIN_NORMAL && dir > -Float.MIN_NORMAL) {
            boolean between = origin >= 0.0f && origin <= 1.0f;
            out[0] = between ? Float.NEGATIVE_INFINITY : Float.POSITIVE_INFINITY;
            out[1] = between ? Float.POSITIVE_INFINITY : Float.NEGATIVE_INFINITY;
            return;
        }
        float inverse = 1.0f / dir;
        float t1 = (0.0f - origin) * inverse;
        float t2 = (1.0f - origin) * inverse;
        out[0] = Math.min(t1, t2);
        out[1] = Math.max(t1, t2);
    }

    /**
     * Static convenience method for unit cube intersection test.
     */
    public static boolean testUnitCube(Point3f rayOrigin, Vector3f rayDir, AABBResult result) {
        return create().intersectUnitCube(rayOrigin, rayDir, result);
    }
}
