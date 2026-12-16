// SPDX-License-Identifier: AGPL-3.0
package com.hellblazer.luciferase.lucien.tetree;

import javax.vecmath.Point3i;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Correctness tests for {@link Tet#mayIntersectTet12DOP(Tet)} (a conservative overlap test, never a
 * false negative, some false positives) covering the full 6×6 type matrix.
 *
 * <p>Key invariants under the closed-slab (≥) convention:
 * <ul>
 *   <li>All 36 type pairs in the same cube intersect (shared faces/edges/vertices)</li>
 *   <li>Every tet intersects itself</li>
 *   <li>The method is symmetric: a.intersects(b) == b.intersects(a)</li>
 *   <li>Distant tets (gap > 0) do not intersect</li>
 *   <li>Each Bey child intersects its parent</li>
 *   <li>If a point is in both A and B then A and B intersect</li>
 * </ul>
 */
public class Tet12DOPTetVsTetCorrectnessTest {

    // ------ Test 1: Full 6×6 matrix at multiple levels ------

    /**
     * For levels 5, 10, and 15 and all 36 (type_a, type_b) pairs at the same anchor,
     * mayIntersectTet12DOP must return true and must be symmetric.
     */
    @Test
    void sameCubeFull6x6Matrix_multipleLevel() {
        for (byte level : new byte[] { 5, 10, 15 }) {
            for (byte ta = 0; ta < 6; ta++) {
                for (byte tb = 0; tb < 6; tb++) {
                    var a = new Tet(0, 0, 0, level, ta);
                    var b = new Tet(0, 0, 0, level, tb);
                    assertTrue(a.mayIntersectTet12DOP(b),
                               "level=" + level + " S" + ta + " vs S" + tb + " same cube should intersect");
                    // Symmetry
                    assertEquals(a.mayIntersectTet12DOP(b), b.mayIntersectTet12DOP(a),
                                 "level=" + level + " S" + ta + " vs S" + tb + " symmetry violated");
                }
            }
        }
    }

    // ------ Test 2: Self-intersection ------

    /**
     * Every tet must intersect itself for all 6 types and representative levels.
     */
    @Test
    void selfIntersection_allTypesAndLevels() {
        for (byte level : new byte[] { 1, 5, 10, 15, 20 }) {
            for (byte type = 0; type < 6; type++) {
                var tet = new Tet(0, 0, 0, level, type);
                assertTrue(tet.mayIntersectTet12DOP(tet),
                           "level=" + level + " S" + type + " must intersect itself");
            }
        }
    }

    // ------ Test 3: Adjacent cubes — type matrix ------

    /**
     * For adjacent cubes along each axis at level 2, test all 36 type pairs.
     * Under the closed convention, face-touching tets always intersect.
     */
    @Test
    void adjacentCubesXAxis_allTypePairs() {
        byte level = 2;
        int h = 1 << (21 - level);
        for (byte ta = 0; ta < 6; ta++) {
            for (byte tb = 0; tb < 6; tb++) {
                var a = new Tet(0, 0, 0, level, ta);
                var b = new Tet(h, 0, 0, level, tb);
                boolean ab = a.mayIntersectTet12DOP(b);
                boolean ba = b.mayIntersectTet12DOP(a);
                assertEquals(ab, ba,
                             "x-adjacent level=" + level + " S" + ta + " vs S" + tb + " symmetry violated");
            }
        }
    }

    @Test
    void adjacentCubesYAxis_allTypePairs() {
        byte level = 2;
        int h = 1 << (21 - level);
        for (byte ta = 0; ta < 6; ta++) {
            for (byte tb = 0; tb < 6; tb++) {
                var a = new Tet(0, 0, 0, level, ta);
                var b = new Tet(0, h, 0, level, tb);
                boolean ab = a.mayIntersectTet12DOP(b);
                boolean ba = b.mayIntersectTet12DOP(a);
                assertEquals(ab, ba,
                             "y-adjacent level=" + level + " S" + ta + " vs S" + tb + " symmetry violated");
            }
        }
    }

    @Test
    void adjacentCubesZAxis_allTypePairs() {
        byte level = 2;
        int h = 1 << (21 - level);
        for (byte ta = 0; ta < 6; ta++) {
            for (byte tb = 0; tb < 6; tb++) {
                var a = new Tet(0, 0, 0, level, ta);
                var b = new Tet(0, 0, h, level, tb);
                boolean ab = a.mayIntersectTet12DOP(b);
                boolean ba = b.mayIntersectTet12DOP(a);
                assertEquals(ab, ba,
                             "z-adjacent level=" + level + " S" + ta + " vs S" + tb + " symmetry violated");
            }
        }
    }

    /**
     * Same-type tets in adjacent cubes share a face and must intersect.
     */
    @Test
    void adjacentCubesSameType_mustIntersect() {
        byte level = 2;
        int h = 1 << (21 - level);
        int[][] offsets = { { h, 0, 0 }, { 0, h, 0 }, { 0, 0, h } };
        for (byte type = 0; type < 6; type++) {
            for (int[] offset : offsets) {
                var a = new Tet(0, 0, 0, level, type);
                var b = new Tet(offset[0], offset[1], offset[2], level, type);
                assertTrue(a.mayIntersectTet12DOP(b),
                           "S" + type + " adjacent cubes offset " + offset[0] + "," + offset[1] + "," + offset[2]
                           + " must intersect");
            }
        }
    }

    // ------ Test 4: Different levels (parent-child) ------

    /**
     * Every Bey child of a parent intersects the parent (the child is contained in it), so the
     * conservative test must report true, and the exact SAT must agree that they intersect.
     */
    @Test
    void parentChildIntersection_beyChildren_alwaysIntersect() {
        byte parentLevel = 10;
        for (byte parentType = 0; parentType < 6; parentType++) {
            var parent = new Tet(0, 0, 0, parentLevel, parentType);
            for (int i = 0; i < 8; i++) {
                var child = parent.child(i);
                assertTrue(TetExactIntersection.intersects(parent, child),
                           "exact SAT: S" + parentType + " parent and child[" + i + "] must intersect");
                assertTrue(parent.mayIntersectTet12DOP(child),
                           "S" + parentType + " parent vs child[" + i + "] must report intersect");
                assertTrue(child.mayIntersectTet12DOP(parent),
                           "child[" + i + "] vs S" + parentType + " parent must report intersect (symmetry)");
            }
        }
    }

    /**
     * Non-overlapping siblings (children at distinct locations within the parent) should not
     * intersect each other via the 12-DOP test. We identify non-overlapping pairs by checking
     * that their AABBs don't overlap.
     */
    @Test
    void siblingChildren_nonOverlappingDoNotIntersect() {
        byte parentLevel = 10;
        var parent = new Tet(0, 0, 0, parentLevel, (byte) 0);
        var children = new Tet[8];
        for (int i = 0; i < 8; i++) {
            children[i] = parent.child(i);
        }

        // For each pair of children, if their AABB cubes don't overlap then they must
        // not intersect via 12-DOP either.
        for (int i = 0; i < 8; i++) {
            for (int j = i + 1; j < 8; j++) {
                var ci = children[i];
                var cj = children[j];
                if (!aabbOverlap(ci, cj)) {
                    assertFalse(ci.mayIntersectTet12DOP(cj),
                                "Siblings [" + i + "] and [" + j + "] with non-overlapping AABB must not intersect");
                }
            }
        }
    }

    // ------ Test 5: Distant cubes ------

    /**
     * Tets separated by a gap of 2*h along each axis must NOT intersect.
     */
    @Test
    void distantTets_noIntersection() {
        byte level = 10;
        int h = 1 << (21 - level);
        int gap = 2 * h;

        for (byte type = 0; type < 6; type++) {
            var origin = new Tet(0, 0, 0, level, type);

            // Separate along each axis by a clear gap: [0,h] vs [h+gap, h+gap+h]
            var farX = new Tet(h + gap, 0, 0, level, type);
            assertFalse(origin.mayIntersectTet12DOP(farX),
                        "S" + type + " distant on x by gap " + gap + " must not intersect");
            assertFalse(farX.mayIntersectTet12DOP(origin), "symmetry: S" + type + " distant on x");

            var farY = new Tet(0, h + gap, 0, level, type);
            assertFalse(origin.mayIntersectTet12DOP(farY),
                        "S" + type + " distant on y by gap " + gap + " must not intersect");

            var farZ = new Tet(0, 0, h + gap, level, type);
            assertFalse(origin.mayIntersectTet12DOP(farZ),
                        "S" + type + " distant on z by gap " + gap + " must not intersect");
        }
    }

    /**
     * Test across all 36 type pairs at distance 2*h on the x-axis.
     */
    @Test
    void distantTets_allTypePairs_noIntersection() {
        byte level = 10;
        int h = 1 << (21 - level);
        int gap = 2 * h;

        for (byte ta = 0; ta < 6; ta++) {
            for (byte tb = 0; tb < 6; tb++) {
                var a = new Tet(0, 0, 0, level, ta);
                var b = new Tet(h + gap, 0, 0, level, tb);
                assertFalse(a.mayIntersectTet12DOP(b),
                            "S" + ta + " vs S" + tb + " with gap " + gap + " must not intersect");
                assertFalse(b.mayIntersectTet12DOP(a),
                            "S" + tb + " vs S" + ta + " with gap " + gap + " must not intersect (symmetry)");
            }
        }
    }

    // ------ Test 6: Consistency with containment ------

    /**
     * If a random point P is inside both tet A and tet B (via contains12DOP), then
     * A and B must intersect (via mayIntersectTet12DOP).
     *
     * <p>We sample 1000 points uniformly within a reference cube and, for each point,
     * collect all tets (6 types × 3 levels at origin) that contain it. For every pair
     * (A, B) in the collected set, A.mayIntersectTet12DOP(B) must be true.
     */
    @Test
    void containmentImpliesIntersection_1000RandomPoints() {
        var rng = new Random(42);
        byte[] levels = { 5, 10, 15 };

        // Build the candidate tets: all 6 types at 3 levels, anchored at origin
        // For point sampling we use the coordinate range of the smallest cell (level 15)
        // but all three levels share the same anchor, so a point inside the level-15 cell
        // is also inside the level-5 and level-10 cells (they are larger).
        byte smallestLevel = 15;
        int h = 1 << (21 - smallestLevel);

        List<Tet> candidates = new ArrayList<>();
        for (byte level : levels) {
            for (byte type = 0; type < 6; type++) {
                candidates.add(new Tet(0, 0, 0, level, type));
            }
        }

        int totalPoints = 1000;
        int coinsuredPairs = 0;

        for (int p = 0; p < totalPoints; p++) {
            float px = rng.nextFloat() * h;
            float py = rng.nextFloat() * h;
            float pz = rng.nextFloat() * h;

            // Gather all tets that contain this point
            List<Tet> containing = new ArrayList<>();
            for (Tet tet : candidates) {
                if (tet.contains12DOP(px, py, pz)) {
                    containing.add(tet);
                }
            }

            // Every pair that both contain the point must intersect
            for (int i = 0; i < containing.size(); i++) {
                for (int j = i + 1; j < containing.size(); j++) {
                    var a = containing.get(i);
                    var b = containing.get(j);
                    assertTrue(a.mayIntersectTet12DOP(b),
                               "Point (" + px + "," + py + "," + pz + ") in both "
                               + "level=" + a.l() + " S" + a.type()
                               + " and level=" + b.l() + " S" + b.type()
                               + " but they do not intersect");
                    assertTrue(b.mayIntersectTet12DOP(a),
                               "Symmetry violated for pair containing point (" + px + "," + py + "," + pz + ")");
                    coinsuredPairs++;
                }
            }
        }

        // Sanity: we should have found at least some co-containing pairs
        assertTrue(coinsuredPairs > 0, "Expected to find co-containing pairs across 1000 random points");
    }

    // ------ Test 7: conservative, not exact (Luciferase-qv0vf) ------

    /**
     * Known disjoint pair: two type-0 tets of the same level anchored at (0,0,0) and (h,h,0).
     * They are disjoint (the exact SAT helper finds a separating axis; the vertex-containment checks are
     * only a sanity check), but all six 12-DOP projections overlap or touch, so
     * {@code mayIntersectTet12DOP} reports true. The separating axis is an edge-edge cross product,
     * which the six tested directions do not include. This pins the method as an over-approximation.
     */
    @Test
    void knownDisjointPair_conservativeTestReportsIntersect() {
        byte level = 10;
        int h = 1 << (21 - level);
        var a = new Tet(0, 0, 0, level, (byte) 0);
        var b = new Tet(h, h, 0, level, (byte) 0);

        // Sanity check only (not a proof: disjoint tets can also have no vertex inside the other)
        for (Point3i v : a.coordinates()) {
            assertFalse(b.contains12DOP(v.x, v.y, v.z), "vertex of A inside B: " + v);
        }
        for (Point3i v : b.coordinates()) {
            assertFalse(a.contains12DOP(v.x, v.y, v.z), "vertex of B inside A: " + v);
        }
        // Proof of disjointness: exact SAT (face normals + edge-edge cross products) finds a gap
        assertFalse(TetExactIntersection.intersects(a, b), "exact SAT must find A and B disjoint");
        assertFalse(TetExactIntersection.intersects(b, a), "exact SAT must find B and A disjoint");

        // The 12-DOP test over-approximates: it cannot see the edge-edge separating axis.
        // PINNED: if an exact tet-vs-tet variant is ever added, this pair must flip to false there;
        // these two assertTrue calls document the conservative method and must keep passing for it.
        assertTrue(a.mayIntersectTet12DOP(b), "conservative 12-DOP test reports the disjoint pair as intersecting");
        assertTrue(b.mayIntersectTet12DOP(a), "symmetry");
    }

    /**
     * Soundness over an exhaustive same-level grid: a 4x4x4 block of cubes, all 6 types (384 tets,
     * 147,456 ordered pairs). Whenever the exact SAT says two tets intersect, the 12-DOP test must say
     * true (no false negatives). The false-positive count must be positive, pinning that the test is
     * conservative and not exact.
     */
    @Test
    void sameLevelGrid_noFalseNegatives_someFalsePositives() {
        byte level = 10;
        int h = 1 << (21 - level);
        var tets = new ArrayList<Tet>();
        for (int i = 0; i < 4; i++) {
            for (int j = 0; j < 4; j++) {
                for (int k = 0; k < 4; k++) {
                    for (byte t = 0; t < 6; t++) {
                        tets.add(new Tet(i * h, j * h, k * h, level, t));
                    }
                }
            }
        }
        assertEquals(384, tets.size());

        int pairs = 0, exactHits = 0, falseNegatives = 0, falsePositives = 0;
        for (var a : tets) {
            for (var b : tets) {
                pairs++;
                boolean exact = TetExactIntersection.intersects(a, b);
                boolean dop = a.mayIntersectTet12DOP(b);
                if (exact) {
                    exactHits++;
                }
                if (exact && !dop) {
                    falseNegatives++;
                }
                if (!exact && dop) {
                    falsePositives++;
                }
            }
        }
        assertEquals(147_456, pairs);
        assertTrue(exactHits > tets.size(), "sanity: exact SAT must find intersections beyond self-pairs");
        assertEquals(0, falseNegatives, "12-DOP must never miss an intersecting pair");
        assertTrue(falsePositives > 0,
                   "12-DOP is conservative, not exact: expected some false positives, got " + falsePositives);
    }

    /**
     * Cross-level soundness: a coarse tet against fine tets whose cell size is 1, 2, 4 and 8 times
     * smaller. Every tet is drawn as the method expects: anchored on the grid of its own level (anchor a
     * multiple of its own cell size), with its own level and type. The coarse tets (level 8, all 6 types)
     * sit at (H,H,H); the fine tets (all 6 types) fill the 3x3x3 block of coarse cells around it, so the
     * block contains the coarse tet and a ring of non-overlapping cells. Whenever the exact SAT says the
     * pair intersects, the 12-DOP test must say true in both argument orders.
     */
    @Test
    void crossLevelGrid_noFalseNegatives() {
        byte coarseLevel = 8;
        int bigH = 1 << (21 - coarseLevel);
        for (int ratioLog = 0; ratioLog <= 3; ratioLog++) {
            byte fineLevel = (byte) (coarseLevel + ratioLog);
            int fineH = 1 << (21 - fineLevel);
            assertEquals(bigH, fineH << ratioLog);
            int cells = 3 << ratioLog;
            int pairs = 0, exactHits = 0, falseNegatives = 0, falsePositives = 0;
            for (byte ct = 0; ct < 6; ct++) {
                var coarse = new Tet(bigH, bigH, bigH, coarseLevel, ct);
                for (int i = 0; i < cells; i++) {
                    for (int j = 0; j < cells; j++) {
                        for (int k = 0; k < cells; k++) {
                            for (byte ft = 0; ft < 6; ft++) {
                                var fine = new Tet(i * fineH, j * fineH, k * fineH, fineLevel, ft);
                                pairs++;
                                boolean exact = TetExactIntersection.intersects(coarse, fine);
                                boolean ab = coarse.mayIntersectTet12DOP(fine);
                                boolean ba = fine.mayIntersectTet12DOP(coarse);
                                assertEquals(ab, ba, "symmetry: " + coarse + " vs " + fine);
                                if (exact) {
                                    exactHits++;
                                }
                                if (exact && !ab) {
                                    falseNegatives++;
                                }
                                if (!exact && ab) {
                                    falsePositives++;
                                }
                            }
                        }
                    }
                }
            }
            assertTrue(exactHits > 0, "ratio " + (1 << ratioLog) + ": sanity, expected exact intersections");
            assertEquals(0, falseNegatives, "ratio " + (1 << ratioLog) + ": 12-DOP must never miss an intersecting pair");
        }
    }

    /**
     * Why box-vs-tet {@code intersects12DOP} is exact: the separating axes for an axis-aligned box and a
     * tetrahedron are the box face normals (the coordinate axes), the tet face normals, and the cross
     * products of box edges (the coordinate axes) with tet edges. For all 6 types, derive the 6 tet edge
     * vectors and the 4 face normals from {@code coordinates()} and assert that every non-zero cross
     * product, normalised for sign and scale, lies among the six tested directions: e_x, e_y, e_z and the
     * difference-axis normals (1,-1,0), (1,0,-1), (0,1,-1).
     */
    @Test
    void boxVsTet_separatingAxesReduceToSixTestedDirections() {
        var tested = Set.of(List.of(1L, 0L, 0L), List.of(0L, 1L, 0L), List.of(0L, 0L, 1L),
                            List.of(1L, -1L, 0L), List.of(1L, 0L, -1L), List.of(0L, 1L, -1L));
        long[][] axes = { { 1, 0, 0 }, { 0, 1, 0 }, { 0, 0, 1 } };
        for (byte type = 0; type < 6; type++) {
            Point3i[] c = new Tet(0, 0, 0, (byte) 10, type).coordinates();
            var edges = new ArrayList<long[]>();
            for (int i = 0; i < 4; i++) {
                for (int j = i + 1; j < 4; j++) {
                    edges.add(new long[] { c[j].x - c[i].x, c[j].y - c[i].y, c[j].z - c[i].z });
                }
            }
            var candidates = new ArrayList<long[]>();
            for (long[] e : edges) {
                for (long[] axis : axes) {
                    candidates.add(crossProduct(axis, e));
                }
            }
            // tet face normals: cross of two edges sharing a vertex
            for (int f = 0; f < 4; f++) {
                int i = (f + 1) % 4, j = (f + 2) % 4, k = (f + 3) % 4;
                long[] u = { c[j].x - c[i].x, c[j].y - c[i].y, c[j].z - c[i].z };
                long[] v = { c[k].x - c[i].x, c[k].y - c[i].y, c[k].z - c[i].z };
                candidates.add(crossProduct(u, v));
            }
            for (long[] cand : candidates) {
                var dir = normalise(cand);
                if (dir == null) {
                    continue; // zero: edge parallel to the box axis, no separating axis
                }
                assertTrue(tested.contains(dir), "type " + type + ": axis " + dir + " is not a tested direction");
            }
        }
    }

    private static long[] crossProduct(long[] p, long[] q) {
        return new long[] { p[1] * q[2] - p[2] * q[1], p[2] * q[0] - p[0] * q[2], p[0] * q[1] - p[1] * q[0] };
    }

    /** Direction in lowest terms with the first non-zero component positive; null for the zero vector. */
    private static List<Long> normalise(long[] v) {
        long g = 0;
        for (long x : v) {
            g = gcd(g, Math.abs(x));
        }
        if (g == 0) {
            return null;
        }
        long sign = 1;
        for (long x : v) {
            if (x != 0) {
                sign = x > 0 ? 1 : -1;
                break;
            }
        }
        return List.of(sign * v[0] / g, sign * v[1] / g, sign * v[2] / g);
    }

    private static long gcd(long a, long b) {
        return b == 0 ? a : gcd(b, a % b);
    }

    /** Sanity for the SAT helper itself: self, shared-face, shared-vertex and far pairs. */
    @Test
    void exactIntersectsHelper_sanity() {
        byte level = 10;
        int h = 1 << (21 - level);
        var a = new Tet(0, 0, 0, level, (byte) 0);
        assertTrue(TetExactIntersection.intersects(a, a));
        assertTrue(TetExactIntersection.intersects(a, new Tet(h, 0, 0, level, (byte) 0)), "closed convention: shared face");
        assertTrue(TetExactIntersection.intersects(a, new Tet(h, h, h, level, (byte) 0)), "closed convention: shared vertex (h,h,h)");
        assertFalse(TetExactIntersection.intersects(a, new Tet(3 * h, 0, 0, level, (byte) 0)));
    }

    // ------ helpers ------

    /** Returns true iff the bounding cubes of two tets overlap (closed interval). */
    private static boolean aabbOverlap(Tet a, Tet b) {
        int ha = 1 << (21 - a.l());
        int hb = 1 << (21 - b.l());
        // overlap on all three axes (closed)
        if (a.x() + ha < b.x() || b.x() + hb < a.x()) return false;
        if (a.y() + ha < b.y() || b.y() + hb < a.y()) return false;
        if (a.z() + ha < b.z() || b.z() + hb < a.z()) return false;
        return true;
    }
}
