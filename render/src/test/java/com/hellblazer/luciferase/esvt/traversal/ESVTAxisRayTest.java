// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.traversal;

import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.inspect.InspectionRays;
import com.hellblazer.luciferase.esvt.inspect.SeededScene;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rays whose direction has a zero component, and rays at leaf vertices, against {@link BruteForceOracle} on the ray as
 * given. The scenes are built without contours.
 * <p>
 * A ray may differ from the oracle only at a leaf's surface, and both sides of that are asserted. Distances from a leaf
 * here are how far a point is outside its face planes; the distance to the leaf can be up to 4.6 times that, at a sharp
 * vertex.
 * <ul>
 * <li><b>no hit is made up</b>: the point the reader reports is in a leaf grown by {@code LOOSE} on every face, and the
 * leaf it names has that point, on the face it names, to within {@code LOOSE};</li>
 * <li><b>no leaf is passed through</b>: the reader's distance is not beyond the first contact with a leaf shrunk by
 * {@code REACH} on every face.</li>
 * </ul>
 * A ray inside those bounds that still differs is counted, and each count per scene is bounded:
 * <ul>
 * <li><b>early</b>: the reader reports a hit before the ray meets a leaf, at a point within {@code REACH} of one: the
 * readers' barycentric slack (a direction aimed at a vertex misses it by its own rounding);</li>
 * <li><b>loose</b>: the reported point is farther than {@code REACH} and within {@code LOOSE} of a leaf: a face met at a
 * slant from a distance, where the float error of the barycentric coordinates and of {@code t} is that large. The
 * reader at e5d32c8b8 does this too, on fewer rays (scatter d8: 7 against 13);</li>
 * <li><b>late</b>: the reader reports a farther leaf or none, and no leaf it passed is entered more than {@code REACH}
 * deep. The contact it drops is at a vertex, along an edge or in a face; its length is not measured.</li>
 * </ul>
 */
class ESVTAxisRayTest {

    private static final Logger log = LoggerFactory.getLogger(ESVTAxisRayTest.class);

    private static final int    RAYS  = 6000;
    /** Two distances that agree: the distances are about 2, where a float step is 2.4e-7. */
    private static final double SAME  = 2e-6;
    private static final double REACH = 1e-6;
    private static final double LOOSE = 4e-5;

    private record Scene(String name, ESVTData data, BruteForceOracle oracle) {
    }

    private static final List<Scene> SCENES = new ArrayList<>();

    @BeforeAll
    static void buildScenes() {
        scene("spheres d5", "spheres", 11, 32, 5, 4);
        scene("scatter d5", "scatter", 11, 32, 5, 2000);
        scene("scatter d8", "scatter", 5, 256, 8, 3000);
    }

    private static void scene(String name, String type, long seed, int grid, int depth, int count) {
        var data = new ESVTBuilder(ESVTBuilder.NO_CONTOURS)
        .buildFromVoxels(SeededScene.voxels(type, seed, grid, count), depth, grid);
        SCENES.add(new Scene(name, data, BruteForceOracle.of(data)));
    }

    private final ESVTTraversal traversal = new ESVTTraversal();

    private ESVTResult cast(ESVTData data, float[] ray) {
        return traversal.castRay(new ESVTRay(ray[0], ray[1], ray[2], ray[3], ray[4], ray[5]), data.nodes(), null,
                                 data.hasFarPointers() ? data.farPointers() : null, 0);
    }

    private static boolean same(double reader, double oracle) {
        return Double.isInfinite(oracle) ? Double.isInfinite(reader) : Math.abs(reader - oracle) <= SAME;
    }

    private static final class Tally {
        int rays, hits, early, loose, late;
        final List<String> wrong = new ArrayList<>();
    }

    private void compare(Scene scene, float[] ray, Tally tally) {
        var result = cast(scene.data(), ray);
        double reader = result.hit ? result.t : Double.POSITIVE_INFINITY;
        // the leaf and the face, not only the distance; a hit at 0 is from inside the leaf, on no face of it
        if (result.hit) {
            assertEquals(scene.data().maxDepth() + 1, ESVTTraversal.MAX_DEPTH - result.scale, scene.name() + ": level");
            int face = result.t == 0f ? -1 : result.entryFace;
            assertTrue(scene.oracle().leafHolds(ray, reader, result.nodeIndex, result.childIndex, face, LOOSE),
                       () -> scene.name() + ": the leaf " + result.nodeIndex + "/" + result.childIndex + " face "
                             + result.entryFace + " does not hold the hit of ray " + java.util.Arrays.toString(ray));
        }
        double exact = scene.oracle().first(ray, 0, -1);
        tally.rays++;
        tally.hits += Double.isInfinite(exact) ? 0 : 1;
        if (same(reader, exact)) {
            return;
        }
        boolean close = Double.isInfinite(reader) || scene.oracle().holds(ray, reader, REACH);
        boolean real = close || scene.oracle().holds(ray, reader, LOOSE);
        boolean complete = reader <= scene.oracle().first(ray, -REACH, -1) + SAME;
        if (!real || !complete) {
            tally.wrong.add("origin (" + ray[0] + ", " + ray[1] + ", " + ray[2] + ") direction (" + ray[3] + ", "
                            + ray[4] + ", " + ray[5] + "): exact " + exact + ", reader " + reader
                            + (real ? "" : ", no leaf there") + (complete ? "" : ", a leaf passed through"));
        } else if (!close) {
            tally.loose++;
        } else if (reader < exact) {
            tally.early++;
        } else {
            tally.late++;
        }
    }

    /**
     * @param most the residual each scene may show, as measured with the fix: the rays and the reader are deterministic
     */
    private void check(String rays, java.util.function.Function<Scene, float[]> source, Map<String, int[]> most) {
        var failures = new ArrayList<String>();
        for (var scene : SCENES) {
            var all = source.apply(scene);
            var tally = new Tally();
            for (int i = 0; i < all.length / 6; i++) {
                compare(scene, java.util.Arrays.copyOfRange(all, 6 * i, 6 * i + 6), tally);
            }
            var line = rays + " on " + scene.name() + ": " + tally.rays + " rays, " + tally.hits + " exact hits, early "
                       + tally.early + ", loose " + tally.loose + ", late " + tally.late
                       + ", wrong " + tally.wrong.size();
            log.info("ORACLE {}", line);
            assertTrue(tally.hits > tally.rays / 100, "too few hits to say anything: " + line);
            var bound = most.getOrDefault(scene.name(), new int[] { 0, 0, 0 });
            if (!tally.wrong.isEmpty() || tally.early > bound[0] || tally.loose > bound[1] || tally.late > bound[2]) {
                failures.add(line + (tally.wrong.isEmpty() ? "" : " first: " + tally.wrong.get(0)));
            }
        }
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }

    /**
     * The residual per scene: early, loose, late. Each bound equals the count this reader measured; the rays and the
     * reader are deterministic, and a change that raises a count fails here.
     */
    private static final Map<String, int[]> GRAZING_MOST = Map.of("spheres d5", new int[] { 0, 0, 40 }, "scatter d5",
                                                                  new int[] { 0, 0, 218 }, "scatter d8",
                                                                  new int[] { 0, 0, 357 });
    private static final Map<String, int[]> LATTICE_MOST = Map.of("scatter d5", new int[] { 0, 0, 71 }, "scatter d8",
                                                                  new int[] { 0, 0, 111 });
    private static final Map<String, int[]> FREE_MOST    = Map.of();
    private static final Map<String, int[]> PLANE_MOST   = Map.of("scatter d5", new int[] { 0, 0, 76 }, "scatter d8",
                                                                  new int[] { 0, 0, 45 });
    private static final Map<String, int[]> VERTEX_MOST  = Map.of("spheres d5", new int[] { 58, 2, 2 }, "scatter d5",
                                                                  new int[] { 96, 1, 18 }, "scatter d8",
                                                                  new int[] { 1064, 13, 42 });

    @Test
    @DisplayName("grazing rays: in grid planes, along an axis or a diagonal")
    void grazingRays() {
        check("grazing", scene -> InspectionRays.grazing(1, RAYS), GRAZING_MOST);
    }

    /** Along an axis through points of the leaf grid, so along the edges and through the vertices of the leaves. */
    @Test
    @DisplayName("axis-parallel rays along leaf edges")
    void axisRaysOnTheLattice() {
        check("axis on the lattice", scene -> AxisRays.alongAxes(2, RAYS, 1 << Math.min(6, scene.data().maxDepth())), LATTICE_MOST);
    }

    @Test
    @DisplayName("axis-parallel rays off the grid planes")
    void axisRaysOffTheLattice() {
        check("axis", scene -> AxisRays.alongAxes(3, RAYS, 0), FREE_MOST);
    }

    @Test
    @DisplayName("rays in a grid plane at any angle")
    void slopedRaysInGridPlanes() {
        check("sloped in plane", scene -> AxisRays.inGridPlanes(4, RAYS), PLANE_MOST);
    }

    @Test
    @DisplayName("rays at leaf vertices")
    void vertexAimedRays() {
        check("vertex aimed", scene -> OracleScenes.vertexRays(scene.oracle()), VERTEX_MOST);
    }

    /**
     * Some vertex-aimed rays that main answered as the oracle does are answered differently here. Without the second test
     * of a tie (two faces at one distance) the three counts are 0, 1 and 6.
     */
    @Test
    @DisplayName("vertex-aimed rays main had right and the reader does not: 4, 8 and 162 of 6000")
    void vertexAimedRaysThatChanged() throws IOException {
        // per scene: right on main and not here, and of those the reported points over REACH outside every leaf
        var most = Map.of("spheres d5", new int[] { 4, 0 }, "scatter d5", new int[] { 8, 0 }, "scatter d8",
                          new int[] { 162, 2 });
        var mainWrong = OracleScenes.mainWrong();
        var failures = new ArrayList<String>();
        for (var scene : SCENES) {
            var rays = OracleScenes.vertexRays(scene.oracle());
            var wrongOnMain = mainWrong.get("vertex, " + scene.name());
            int newly = 0, away = 0, unsupported = 0;
            for (int i = 0; i < rays.length / 6; i++) {
                var one = java.util.Arrays.copyOfRange(rays, 6 * i, 6 * i + 6);
                double reader = OracleScenes.cast(scene.data(), one.clone(), 0);
                if (wrongOnMain.get(i) || same(reader, scene.oracle().first(one, 0, -1))) {
                    continue;
                }
                newly++;
                if (Double.isFinite(reader) && !scene.oracle().holds(one, reader, REACH)) {
                    away++;
                    if (!scene.oracle().holds(one, reader, LOOSE)) {
                        unsupported++;
                    }
                }
            }
            var line = scene.name() + ": " + rays.length / 6 + " rays, main wrong on " + wrongOnMain.cardinality()
                       + ", right on main and not here " + newly + " (of them over 1e-6 outside every leaf " + away
                       + ", over 4e-5 " + unsupported + ")";
            log.info("VERTEX_CHANGED {}", line);
            var bound = most.get(scene.name());
            if (newly > bound[0] || away > bound[1] || unsupported != 0) {
                failures.add(line);
            }
        }
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }

    /** The sign of a zero component says nothing about the line, so it must not say anything about the hit. */
    @Test
    @DisplayName("a negative zero component is a zero component")
    void theSignOfAZeroDoesNotDecide() {
        var rays = InspectionRays.grazing(6, RAYS);
        for (var scene : SCENES) {
            int different = 0;
            for (int i = 0; i < RAYS; i++) {
                var plus = java.util.Arrays.copyOfRange(rays, 6 * i, 6 * i + 6);
                var minus = plus.clone();
                for (int a = 3; a < 6; a++) {
                    if (plus[a] == 0f) {
                        plus[a] = 0f;
                        minus[a] = -0f;
                    }
                }
                var one = cast(scene.data(), plus);
                var other = cast(scene.data(), minus);
                if (one.hit != other.hit || one.t != other.t) {
                    different++;
                }
            }
            assertEquals(0, different, scene.name() + ": rays whose answer depends on the sign of a zero");
        }
    }

    @Test
    @DisplayName("a cast leaves the caller's ray as given")
    void theRayIsNotRewritten() {
        var ray = new ESVTRay(-1f, 0.5f, 0.5f, 1f, 0f, -0f);
        traversal.castRay(ray, SCENES.get(0).data().nodes(), 0);
        assertEquals(Float.floatToIntBits(0f), Float.floatToIntBits(ray.directionY));
        assertEquals(Float.floatToIntBits(-0f), Float.floatToIntBits(ray.directionZ));
    }

    @Test
    @DisplayName("a ray with no direction hits nothing")
    void noDirectionHitsNothing() {
        for (var scene : SCENES) {
            assertFalse(cast(scene.data(), new float[] { 0.5f, 0.5f, 0.5f, 0, 0, 0 }).hit, scene.name());
        }
    }

    /** The root test: a ray parallel to a pair of faces is between them or outside them for its whole length. */
    @Test
    @DisplayName("the unit cube test takes a zero component exactly")
    void theCubeTestTakesAZeroComponentExactly() {
        var intersector = MollerTrumboreIntersection.create();
        var result = new MollerTrumboreIntersection.AABBResult();
        var along = new javax.vecmath.Vector3f(1, 0, 0);
        for (float y : new float[] { 0f, 0.5f, 1f }) {
            assertTrue(intersector.intersectUnitCube(new javax.vecmath.Point3f(-1, y, 0.5f), along, result), "y " + y);
            assertEquals(1f, result.tEntry, 0f);
            assertEquals(2f, result.tExit, 0f);
        }
        for (float y : new float[] { Math.nextDown(0f), Math.nextUp(1f), -1f, 2f }) {
            assertFalse(intersector.intersectUnitCube(new javax.vecmath.Point3f(-1, y, 0.5f), along, result), "y " + y);
        }
    }

    /**
     * A ray from inside a tetrahedron that leaves through an edge gets one distance from two faces, and no entry. With no
     * clamp to tilt it off the edge, an in-plane ray does this; the origin being inside is what makes it a hit.
     */
    @Test
    @DisplayName("a ray from inside that leaves through an edge hits at 0")
    void aRayFromInsideThatLeavesThroughAnEdgeHits() {
        var v0 = new javax.vecmath.Point3f(0, 0, 0);
        var v1 = new javax.vecmath.Point3f(1, 0, 0);
        var v2 = new javax.vecmath.Point3f(1, 1, 0);
        var v3 = new javax.vecmath.Point3f(1, 1, 1);
        var result = new MollerTrumboreIntersection.TetrahedronResult();
        var intersector = MollerTrumboreIntersection.create();
        var toTheEdge = new javax.vecmath.Vector3f(0.25f, 0.5f, 0);
        assertTrue(intersector.intersectTetrahedron(new javax.vecmath.Point3f(0.75f, 0.5f, 0.25f), toTheEdge, v0, v1, v2,
                                                    v3, result));
        assertEquals(0f, result.tEntry, 0f);
        assertEquals(1f, result.tExit, 0f);
        // the same edge reached from outside is a touch, not a hit
        assertFalse(intersector.intersectTetrahedron(new javax.vecmath.Point3f(1.25f, 0.5f, 0.25f),
                                                     new javax.vecmath.Vector3f(-0.25f, 0.5f, 0), v0, v1, v2, v3,
                                                     result));
    }

    /**
     * An origin inside a leaf has one answer, 0, whatever the ray aims at. Aimed at an edge, the ray crosses the two
     * faces of that edge at distances that differ by rounding, which reads as an entry and an exit unless the origin is
     * asked about first.
     */
    @Test
    @DisplayName("a ray from inside a leaf aimed at one of its edges hits at 0")
    void aRayFromInsideALeafAimedAtItsEdgeHitsAtZero() {
        for (var scene : SCENES) {
            var rays = AxisRays.fromInsideAtEdges(scene.oracle(), 9, RAYS);
            int notZero = 0;
            for (int i = 0; i < RAYS; i++) {
                var result = cast(scene.data(), java.util.Arrays.copyOfRange(rays, 6 * i, 6 * i + 6));
                notZero += result.hit && result.t == 0f ? 0 : 1;
            }
            assertEquals(0, notZero, scene.name() + ": rays from inside a leaf that do not answer 0");
        }
    }
}
