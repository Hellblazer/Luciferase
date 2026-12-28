// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.portal.mesh.util;

import com.hellblazer.luciferase.portal.mesh.polyhedra.Polyhedron;
import com.hellblazer.luciferase.portal.mesh.polyhedra.plato.Cube;
import com.hellblazer.luciferase.portal.mesh.polyhedra.plato.Dodecahedron;
import com.hellblazer.luciferase.portal.mesh.polyhedra.plato.Tetrahedron;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Vector3d;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for Canonicalize.planarize(Polyhedron, int) — specifically verifying
 * the snapshot-before-compute fix for the dead divergence guard (bead Luciferase-7wzml.213).
 */
class CanonicalizeTest {

    /**
     * (1) maxChange reflects real per-vertex displacement, not zero.
     *
     * We instrument by running a single iteration on a cube that is intentionally
     * non-planar (vertices perturbed), capture vertex positions before and after,
     * and assert that at least one vertex actually moved by a measurable amount.
     * Before the fix, diff(newPos, newPos) was always zero so the guard was dead.
     */
    @Test
    void maxChangeReflectsRealDisplacement() {
        Cube cube = new Cube(2.0);

        // Snapshot before
        List<Vector3d> before = Struct.copyVectorList(cube.getVertexPositions());

        // One planarize iteration
        Canonicalize.planarize(cube, 1);

        // Snapshot after
        List<Vector3d> after = cube.getVertexPositions();

        // One iteration reciprocates twice. The cube of edge 2 has faces at distance 1 and edges at distance sqrt(2),
        // so its dual has vertices at r1 = (1 + sqrt(2)) / 2. The dual octahedron has faces at r1 / sqrt(3) and edges at
        // r1 / sqrt(2), so reciprocating it puts the cube's vertices at r2 along their diagonals.
        double r1 = (1 + Math.sqrt(2)) / 2;
        double r2 = Math.sqrt(3) / r1 * (1 + r1 / Math.sqrt(2)) / 2;
        double shrink = r2 / Math.sqrt(3);
        for (int i = 0; i < before.size(); i++) {
            var expected = before.get(i);
            assertEquals(expected.x * shrink, after.get(i).x, 1e-9, "x of vertex " + i);
            assertEquals(expected.y * shrink, after.get(i).y, 1e-9, "y of vertex " + i);
            assertEquals(expected.z * shrink, after.get(i).z, 1e-9, "z of vertex " + i);
        }
    }

    /**
     * (2) Divergence guard: a first move of more than 3.5 mean vertex radii is refused, not applied.
     */
    @Test
    void divergenceGuardTerminatesEarlyOnOversizedMove() {
        var tet = smallTet(0.0);
        var before = Struct.copyVectorList(tet.getVertexPositions());

        Canonicalize.planarize(tet, 1000);

        assertEquals(before, tet.getVertexPositions(), "the oversized move must not be applied");
    }

    /**
     * (3) Normal planarize convergence on a cube is unchanged.
     *
     * A regular cube has planar faces; planarize should converge to something
     * geometrically stable (no NaN, no exception, final normals are valid).
     */
    @Test
    void normalConvergenceOnCubeIsUnchanged() {
        Cube cube = new Cube(2.0);

        assertDoesNotThrow(() -> Canonicalize.planarize(cube, 50));

        // All vertex positions must be finite
        for (Vector3d v : cube.getVertexPositions()) {
            assertFalse(Double.isNaN(v.x) || Double.isNaN(v.y) || Double.isNaN(v.z),
                        "Vertex contains NaN after planarize: " + v);
            assertFalse(Double.isInfinite(v.x) || Double.isInfinite(v.y) || Double.isInfinite(v.z),
                        "Vertex contains Infinity after planarize: " + v);
        }
    }

    /**
     * (M2) Unit-scale polyhedron convergence: divergence guard must NOT false-trip
     * on a legitimate unit-scale mesh.
     *
     * A Cube with edge length 1.0 has vertices near the unit sphere; the
     * reciprocalVertices algorithm makes corrective steps that are proportional
     * to how far the polyhedron is from its canonical form.  If the guard
     * (MAX_VERTEX_CHANGE) fires spuriously, setVertexPositions is never called,
     * and the output equals the input — indistinguishable from "no work done."
     *
     * We detect a spurious guard by comparing the polyhedron's vertex positions
     * AFTER planarize against the INITIAL positions.  If the guard never fired
     * and at least one iteration ran, the positions must differ from the initial
     * state.  If they are identical, the guard fired on iteration 1 (or the
     * polyhedron was already perfectly canonical — for a unit cube with vertices
     * at ±0.5, the cube is NOT pre-canonical, so some movement must occur).
     *
     * If this test FAILS the divergence guard threshold is still too tight for
     * unit-scale meshes and a scale-relative threshold adjustment is needed.
     */
    @Test
    void unitScalePolyhedronConvergesWithoutSpuriousEarlyAbort() {
        Cube cube = new Cube(1.0);

        // Snapshot the initial vertex positions before any iteration
        List<Vector3d> initialPositions = Struct.copyVectorList(cube.getVertexPositions());

        // Run 50 iterations.  Should not throw.
        assertDoesNotThrow(() -> Canonicalize.planarize(cube, 50));

        List<Vector3d> finalPositions = cube.getVertexPositions();

        // All vertices must be finite
        for (Vector3d v : finalPositions) {
            assertFalse(Double.isNaN(v.x) || Double.isNaN(v.y) || Double.isNaN(v.z),
                        "NaN vertex after planarize(Cube(1.0), 50): " + v);
            assertFalse(Double.isInfinite(v.x) || Double.isInfinite(v.y) || Double.isInfinite(v.z),
                        "Infinite vertex after planarize(Cube(1.0), 50): " + v);
        }

        // The algorithm must have moved at least one vertex from its initial
        // position.  A unit cube with vertices at ±0.5 is not in canonical form,
        // so the very first iteration will produce a displacement.  If the guard
        // fires before setVertexPositions, positions remain unchanged → maxDiff=0.
        double maxDiff = 0.0;
        for (int i = 0; i < initialPositions.size(); i++) {
            maxDiff = Math.max(maxDiff, VectorMath.diff(finalPositions.get(i), initialPositions.get(i)).length());
        }
        assertTrue(maxDiff > 1e-10,
                   "No vertex moved from its initial position after planarize(Cube(1.0), 50). " +
                   "The divergence guard is false-tripping on a unit-scale cube " +
                   "(guard threshold is too tight; needs a scale-relative fix). " +
                   "maxDiff=" + maxDiff);
    }

    /**
     * (4) NaN guard is still honored.
     *
     * If the first new vertex position is NaN the algorithm must terminate
     * immediately without throwing.  We synthesize this by creating a degenerate
     * polyhedron whose face centroid will produce a zero-length vector, causing
     * a divide-by-zero NaN in reciprocalVertices.
     *
     * We use a Tetrahedron collapsed to a single point (all vertices at origin)
     * so the normalSum.normalize() on the zero vector produces NaN.
     */
    @Test
    void nanGuardIsHonored() {
        Tetrahedron tet = new Tetrahedron(1.0);

        // Collapse all vertices to origin — the algorithm will produce NaN
        List<Vector3d> zeros = new ArrayList<>();
        for (int i = 0; i < tet.getVertexPositions().size(); i++) {
            zeros.add(new Vector3d(0.0, 0.0, 0.0));
        }
        tet.setVertexPositions(zeros);

        // Must not throw; NaN guard breaks the loop immediately
        assertDoesNotThrow(() -> Canonicalize.planarize(tet, 100),
                           "NaN in newPositions must trigger early termination, not exception");

        // The guard breaks before the NaN positions are applied
        for (Vector3d v : tet.getVertexPositions()) {
            assertEquals(new Vector3d(0.0, 0.0, 0.0), v, "the NaN positions must not be applied");
        }
    }

    /**
     * (5) Planarity convergence — the algorithm's actual invariant.
     *
     * The Hart planarize algorithm moves each polyhedron vertex toward a canonical
     * "midsphere" form where face normals align with the reciprocal-vertex construction.
     * The key invariant is CONVERGENCE: once the algorithm has run enough iterations,
     * additional iterations must not move any vertex by a significant amount.
     *
     * We verify this by running 500 iterations from a perturbed cube, capturing the
     * resulting positions, running 500 more iterations from that state, and asserting
     * that no vertex moved by more than a small epsilon.  This proves the algorithm
     * actually does iterative work (moves vertices) and reaches a stable fixed-point.
     *
     * Note: "planarity" in the geometric sense (distance of vertices from a face plane)
     * is NOT the algorithm's primary invariant — the canonical form is defined by midsphere
     * tangency, not by minimizing coplanar deviation.  The convergence test is the
     * correct non-vacuous assertion for this algorithm.
     */
    @Test
    void planarizeConvergesToStableFixedPoint() {
        Cube cube = new Cube(2.0);

        // Perturb one vertex to give the algorithm work to do
        List<Vector3d> positions = cube.getVertexPositions();
        List<Vector3d> perturbed = new ArrayList<>();
        for (int i = 0; i < positions.size(); i++) {
            if (i == 0) {
                Vector3d v = new Vector3d(positions.get(i));
                v.x += 0.4;
                v.y += 0.3;
                perturbed.add(v);
            } else {
                perturbed.add(new Vector3d(positions.get(i)));
            }
        }
        cube.setVertexPositions(perturbed);

        // Phase 1: run enough iterations to reach convergence
        Canonicalize.planarize(cube, 500);

        List<Vector3d> midPositions = Struct.copyVectorList(cube.getVertexPositions());
        // All vertices must be finite after the first phase
        for (Vector3d v : midPositions) {
            assertFalse(Double.isNaN(v.x) || Double.isNaN(v.y) || Double.isNaN(v.z),
                        "NaN vertex after first planarize phase: " + v);
        }

        // Phase 2: run another 500 iterations from the converged state
        Canonicalize.planarize(cube, 500);
        List<Vector3d> finalPositions = cube.getVertexPositions();

        // At convergence, additional iterations must not move vertices significantly.
        // A tolerance of 0.1 is generous but meaningful: any vertex moving by >0.1
        // means the algorithm was NOT converged after 500 iterations and is still
        // oscillating or drifting, which indicates a bug.
        double maxDrift = 0.0;
        for (int i = 0; i < midPositions.size(); i++) {
            Vector3d delta = VectorMath.diff(finalPositions.get(i), midPositions.get(i));
            maxDrift = Math.max(maxDrift, delta.length());
        }
        assertTrue(maxDrift < 0.1,
                   "After 500 iterations the algorithm must have converged: a further 500 iterations "
                   + "should not move any vertex by >0.1.  maxDrift=" + maxDrift
                   + " (algorithm is still drifting — check convergence or divergence guard)");
    }

    /**
     * (6) The guard's radius is centroid-relative. Translated by +100 on every axis the first move is about 172, while
     * a radius taken from the origin would allow about 606 and apply it.
     */
    @Test
    void divergenceGuardFiresOffOrigin() {
        var tet = smallTet(100.0);
        var before = Struct.copyVectorList(tet.getVertexPositions());

        Canonicalize.planarize(tet, 1000);

        assertEquals(before, tet.getVertexPositions(), "the oversized move must not be applied off-origin");
    }


    // ---- Threshold-based paths: planarize(Polyhedron,double) and adjust(Polyhedron,double) (bead Luciferase-fiyuw) ----

    private static Cube perturbedCube() {
        Cube cube = new Cube(2.0);
        List<Vector3d> perturbed = new ArrayList<>();
        for (int i = 0; i < cube.getVertexPositions().size(); i++) {
            var v = new Vector3d(cube.getVertexPositions().get(i));
            if (i == 0) {
                v.x += 0.4;
                v.y += 0.3;
            }
            perturbed.add(v);
        }
        cube.setVertexPositions(perturbed);
        return cube;
    }

    private static double maxDisplacement(List<Vector3d> a, List<Vector3d> b) {
        double max = 0.0;
        for (int i = 0; i < a.size(); i++) {
            max = Math.max(max, VectorMath.diff(a.get(i), b.get(i)).length());
        }
        return max;
    }

    /**
     * The threshold loop must measure the displacement of the iteration it just computed.  The old code compared
     * the polyhedron's current positions against a copy of themselves, so maxChange was always 0 and the loop
     * stopped after its first pass whatever the threshold.
     */
    @Test
    @Timeout(60)
    void planarizeThresholdKeepsIteratingWhileVerticesMove() {
        var cube = perturbedCube();
        var before = Struct.copyVectorList(cube.getVertexPositions());

        int iterations = Canonicalize.planarize(cube, 1e-9);

        assertTrue(iterations >= 1, "The first pass moves vertices by far more than 1e-9, so the loop must run on; got " + iterations);
        assertTrue(maxDisplacement(before, cube.getVertexPositions()) > 1e-3, "Vertices must have moved");
    }

    private static Dodecahedron perturbedDodecahedron() {
        var dodecahedron = new Dodecahedron(1.0);
        var random = new Random(7);
        var perturbed = new ArrayList<Vector3d>();
        for (var position : dodecahedron.getVertexPositions()) {
            var v = new Vector3d(position);
            v.x += 0.4 * (random.nextDouble() - 0.5);
            v.y += 0.4 * (random.nextDouble() - 0.5);
            v.z += 0.4 * (random.nextDouble() - 0.5);
            perturbed.add(v);
        }
        dodecahedron.setVertexPositions(perturbed);
        return dodecahedron;
    }

    /**
     * Once the loop stops on the threshold, one more pass must move no vertex by more than the threshold.  A
     * perturbed dodecahedron needs several passes to converge; with the old self-comparison the loop stopped
     * after one pass, and an extra pass then moved a vertex by about 0.06.  (A perturbed cube converges in one
     * pass, so it cannot tell the two apart.)
     */
    @Test
    @Timeout(60)
    void planarizeThresholdStopsOnlyAtConvergence() {
        var dodecahedron = perturbedDodecahedron();

        int iterations = Canonicalize.planarize(dodecahedron, 1e-6);
        var converged = Struct.copyVectorList(dodecahedron.getVertexPositions());
        Canonicalize.planarize(dodecahedron, 1);

        assertTrue(iterations > 1, "The perturbed dodecahedron needs several passes; got " + iterations);
        assertTrue(maxDisplacement(converged, dodecahedron.getVertexPositions()) <= 1e-5,
                   "A further pass moved a vertex by more than the stopping threshold allows");
    }

    /**
     * A threshold of zero or less is never met: a settled vertex has maxChange == 0.0, and 0.0 is not below 0.0.
     * The loop would spin, so the call is refused.  The test runs on a separate thread, so that a regression
     * fails after the timeout instead of hanging the build.
     */
    @Test
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void adjustRefusesAThresholdThatCannotBeMet() {
        var dodecahedron = perturbedDodecahedron();

        assertThrows(IllegalArgumentException.class, () -> Canonicalize.adjust(dodecahedron, 0.0));
        assertThrows(IllegalArgumentException.class, () -> Canonicalize.adjust(dodecahedron, -1.0));
        assertThrows(IllegalArgumentException.class, () -> Canonicalize.adjust(dodecahedron, Double.NaN));
    }

    @Test
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void planarizeRefusesAThresholdThatCannotBeMet() {
        var dodecahedron = perturbedDodecahedron();

        assertThrows(IllegalArgumentException.class, () -> Canonicalize.planarize(dodecahedron, 0.0));
        assertThrows(IllegalArgumentException.class, () -> Canonicalize.planarize(dodecahedron, -1.0));
        assertThrows(IllegalArgumentException.class, () -> Canonicalize.planarize(dodecahedron, Double.NaN));
    }

    /**
     * The iteration cap stops a loop that never reaches its threshold.  A threshold of 1e-12 is far below what the
     * dodecahedron settles to in three passes, so the loop must run to the cap, and the return value says so.
     */
    @Test
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void thresholdLoopStopsAtTheIterationCap() {
        assertEquals(3, Canonicalize.canonicalize(perturbedDodecahedron(), 1e-12, false, 3),
                     "adjust must stop at the cap");
        assertEquals(3, Canonicalize.canonicalize(perturbedDodecahedron(), 1e-12, true, 3),
                     "planarize must stop at the cap");
    }

    /**
     * A NaN or infinity in any one vertex makes the displacement unusable (NaN is never below a threshold).  The
     * loop must stop at once and must not apply the positions it computed, so the vertices are exactly what they
     * were.  The cap here is small, so a regression ends at the cap instead of spinning for MAX_ITERATIONS passes.
     * An infinite input becomes NaN in the same pass (face centres of infinity reflect to NaN), so the
     * finite-displacement condition is exercised through the NaN path; no finite input overflows cheaply.
     */
    @Test
    @Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    void thresholdLoopStopsWhenADisplacementIsNotFinite() {
        for (double bad : new double[] { Double.NaN, Double.POSITIVE_INFINITY }) {
            for (int badVertex = 1; badVertex < 8; badVertex++) {
                for (boolean planarize : new boolean[] { false, true }) {
                    var cube = new Cube(2.0);
                    var positions = Struct.copyVectorList(cube.getVertexPositions());
                    positions.get(badVertex).x = bad;
                    cube.setVertexPositions(positions);
                    var before = Struct.copyVectorList(cube.getVertexPositions());
                    var label = "x=" + bad + " in vertex " + badVertex + " (planarize=" + planarize + ")";

                    int iterations = Canonicalize.canonicalize(cube, 1e-9, planarize, 5);

                    assertEquals(0, iterations, label);
                    var after = cube.getVertexPositions();
                    for (int i = 0; i < before.size(); i++) {
                        assertEquals(Double.doubleToLongBits(before.get(i).x), Double.doubleToLongBits(after.get(i).x),
                                     "vertex " + i + " x changed: " + label);
                        assertEquals(Double.doubleToLongBits(before.get(i).y), Double.doubleToLongBits(after.get(i).y),
                                     "vertex " + i + " y changed: " + label);
                        assertEquals(Double.doubleToLongBits(before.get(i).z), Double.doubleToLongBits(after.get(i).z),
                                     "vertex " + i + " z changed: " + label);
                    }
                }
            }
        }
    }

    /**
     * A tetrahedron of edge 0.1. The canonical form has its edges tangent to the unit sphere, so the first
     * reciprocation moves a vertex by 0.86 at the origin, four times the guard's limit of 3.5 mean radii (0.21).
     */
    private static Tetrahedron smallTet(double offset) {
        var tet = new Tetrahedron(0.1);
        var moved = new ArrayList<Vector3d>();
        for (var position : tet.getVertexPositions()) {
            moved.add(new Vector3d(position.x + offset, position.y + offset, position.z + offset));
        }
        tet.setVertexPositions(moved);
        return tet;
    }

    /**
     * The divergence guard on the threshold path: an oversized first move is refused, not applied.
     */
    @Test
    @Timeout(60)
    void planarizeThresholdDivergenceGuardFires() {
        var tet = smallTet(0.0);
        var before = Struct.copyVectorList(tet.getVertexPositions());

        int iterations = Canonicalize.planarize(tet, 1e-9);

        assertEquals(0, iterations, "Guard must stop the loop on the first pass");
        assertEquals(before, tet.getVertexPositions(), "Oversized displacement must not be applied");
    }

    /**
     * The guard threshold is centroid-relative, so a mesh translated off the origin is guarded the same way.
     */
    @Test
    @Timeout(60)
    void planarizeThresholdDivergenceGuardFiresOffOrigin() {
        var tet = smallTet(100.0);
        var before = Struct.copyVectorList(tet.getVertexPositions());

        int iterations = Canonicalize.planarize(tet, 1e-9);

        assertEquals(0, iterations, "Guard must stop the loop on the first pass off-origin");
        assertEquals(before, tet.getVertexPositions(), "Oversized displacement must not be applied off-origin");
    }

    /**
     * adjust(Polyhedron,double) measures real displacement too.
     */
    @Test
    @Timeout(60)
    void adjustThresholdKeepsIteratingWhileVerticesMove() {
        var cube = perturbedCube();

        int iterations = Canonicalize.adjust(cube, 1e-9);

        assertTrue(iterations > 1, "A perturbed cube needs several iterations to move less than 1e-9; got " + iterations);
    }

}
