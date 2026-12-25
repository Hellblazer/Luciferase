// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.traversal;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rays almost in the plane of a leaf face, and rays in grid planes, against {@link BruteForceOracle}, and against what
 * the reader before these changes answered on the same rays.
 * <p>
 * The determinant test now admits faces that main's absolute threshold dropped, and divided by a determinant that small
 * the barycentric coordinates are noise: without the second look ({@link MollerTrumboreIntersection#GRAZING_TOLERANCE})
 * the reader reports points before any leaf. A ray main answered as the oracle does and this reader does not
 * is counted on its own, and so is what is true of every such ray.
 */
class ESVTEdgeOnRayTest {

    private static final Logger log = LoggerFactory.getLogger(ESVTEdgeOnRayTest.class);

    /** How far outside every leaf a reported point may be on these rays, and how deep a skipped leaf is a fault. */
    private static final double LOOSE = 4e-5;
    private static final double REACH = 1e-6;

    /**
     * The measured counts per scene, as bounds: rays that differ from the oracle, and of those the rays main had right.
     * Each bound equals what this run of the reader measured; the rays and the reader are deterministic.
     */
    private static final Map<String, int[]> EDGE_MOST = Map.of("spheres d5", new int[] { 391, 0 }, "scatter d5",
                                                               new int[] { 468, 3 }, "scatter d8",
                                                               new int[] { 2467, 19 });

    /** As {@link #EDGE_MOST}, for the grid-plane rays main had right, by kind and scene; each bound is the measured count. */
    private static final Map<String, Integer> GRID_MOST = Map.of("grazing, spheres d5", 16, "grazing, scatter d5", 114,
                                                                 "lattice, scatter d5", 24, "sloped, scatter d5", 34,
                                                                 "grazing, scatter d8", 128, "lattice, scatter d8", 10,
                                                                 "sloped, scatter d8", 6);

    @Test
    @DisplayName("a ray 1e-5 rad off a face does not report a hit before the face")
    void theReproducerIsHitWhereTheFaceIs() {
        var scene = OracleScenes.scenes().get(0);
        var ray = new float[] { 1.1070004f, 1.1695216f, -0.93344307f, -0.46946958f, -0.46948373f, 0.7477856f };
        double exact = scene.oracle().first(ray, 0, -1);
        assertEquals(1.4965584, exact, 1e-6, "the oracle");
        assertEquals(exact, OracleScenes.cast(scene.data(), ray.clone(), 0), 2e-6, "the reader");
    }

    @Test
    @DisplayName("rays 1e-3 to 3e-6 rad off a face hit no point away from a leaf and skip no leaf")
    void nearEdgeOnRays() throws IOException {
        var mainWrong = OracleScenes.mainWrong();
        var failures = new ArrayList<String>();
        for (var scene : OracleScenes.scenes()) {
            var rays = OracleScenes.edgeOnRays(scene);
            var wrongOnMain = mainWrong.get("edge-on, " + scene.name());
            int differ = 0, noLeaf = 0, passed = 0, newlyWrong = 0, newlyWrongAway = 0;
            var first = new ArrayList<String>();
            for (int i = 0; i < rays.length / 6; i++) {
                var one = Arrays.copyOfRange(rays, 6 * i, 6 * i + 6);
                double reader = OracleScenes.cast(scene.data(), one.clone(), 0);
                if (OracleScenes.same(reader, scene.oracle().first(one, 0, -1))) {
                    continue;
                }
                differ++;
                boolean close = Double.isInfinite(reader) || scene.oracle().holds(one, reader, REACH);
                if (!close && !scene.oracle().holds(one, reader, LOOSE)) {
                    noLeaf++;
                    first.add("no leaf at " + reader + " on ray " + i);
                }
                if (reader > scene.oracle().first(one, -REACH, -1) + 2e-6) {
                    passed++;
                    first.add("a leaf passed through before " + reader + " on ray " + i);
                }
                if (!wrongOnMain.get(i)) {
                    newlyWrong++;
                    if (Double.isInfinite(reader) || !close) {
                        newlyWrongAway++;
                        first.add("main right, now " + reader + " on ray " + i);
                    }
                }
            }
            var line = scene.name() + ": " + rays.length / 6 + " rays, main wrong on " + wrongOnMain.cardinality()
                       + ", differ " + differ + ", no leaf there " + noLeaf + ", a leaf passed " + passed
                       + ", right on main and not here " + newlyWrong + " (of them over 1e-6 from a leaf "
                       + newlyWrongAway + ")";
            log.info("EDGE_ON {}", line);
            var bound = EDGE_MOST.get(scene.name());
            if (noLeaf + passed + newlyWrongAway != 0 || differ > bound[0] || newlyWrong > bound[1]) {
                failures.add(line + (first.isEmpty() ? "" : "; " + first.get(0)));
            }
        }
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }

    /**
     * A ray in a grid plane can touch a leaf along a face or an edge without going into it, and whether the reader reports
     * such a touch is decided by rounding, so either answer is taken. On every ray main answered as the oracle does and
     * this reader does not, the contact main reported goes when the leaf's faces are moved in by 1e-6: a touch, or a run
     * along a face or an edge. The reader passes no leaf that is entered that deep.
     */
    @Test
    @DisplayName("grid-plane rays main had right and the reader does not are touches within 1e-6")
    void gridPlaneRaysThatChangedAreTouches() throws IOException {
        var mainWrong = OracleScenes.mainWrong();
        var failures = new ArrayList<String>();
        for (var scene : OracleScenes.scenes()) {
            for (var kind : new String[] { "grazing", "lattice", "sloped" }) {
                var key = kind + ", " + scene.name();
                var rays = OracleScenes.gridRays(kind, scene);
                var wrongOnMain = mainWrong.get(key);
                int differ = 0, newlyWrong = 0, notATouch = 0;
                var first = "";
                for (int i = 0; i < rays.length / 6; i++) {
                    var one = Arrays.copyOfRange(rays, 6 * i, 6 * i + 6);
                    double reader = OracleScenes.cast(scene.data(), one.clone(), 0);
                    double exact = scene.oracle().first(one, 0, -1);
                    if (OracleScenes.same(reader, exact)) {
                        continue;
                    }
                    differ++;
                    if (wrongOnMain.get(i)) {
                        continue;
                    }
                    newlyWrong++;
                    double deep = scene.oracle().first(one, -REACH, -1);
                    boolean touch = deep > exact + 2e-6 && reader <= deep + 2e-6
                                    && (Double.isInfinite(reader) || scene.oracle().holds(one, reader, REACH));
                    if (!touch) {
                        notATouch++;
                        first = "; ray " + i + ": exact " + exact + ", reader " + reader;
                    }
                }
                var line = key + ": " + rays.length / 6 + " rays, main wrong on " + wrongOnMain.cardinality() + ", differ "
                           + differ + ", right on main and not here " + newlyWrong + ", not a touch " + notATouch;
                log.info("GRID_PLANE {}", line);
                if (notATouch != 0 || newlyWrong > GRID_MOST.getOrDefault(key, 0)) {
                    failures.add(line + first);
                }
            }
        }
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }
}
