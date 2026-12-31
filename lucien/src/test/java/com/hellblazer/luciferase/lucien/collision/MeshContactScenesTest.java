// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.collision.MeshContactScenes.Kind;
import com.hellblazer.luciferase.lucien.collision.MeshContactScenes.Model;
import com.hellblazer.luciferase.lucien.collision.MeshContactScenes.Scene;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Random;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** That the scenes are what the grader takes them for. */
@Timeout(60)
class MeshContactScenesTest {

    /** Every seed shift from 0 to 20000 in steps of 1000. */
    private static final int SHIFTS = 21;

    @Test
    void everySolidOfASceneHasEachEdgeInExactlyTwoTriangles() {
        var open = new ArrayList<String>();
        var solids = 0;
        for (var shift = 0; shift < SHIFTS; shift++) {
            for (var kind : MeshContactScenes.KINDS) {
                for (var index = 0; index < kind.count(); index++) {
                    var scene = kind.scene(shift * 1000, index);
                    for (var piece : pieces(scene)) {
                        if (!solid(piece)) {
                            continue;
                        }
                        solids++;
                        var wrong = edgesNotInTwo(piece);
                        if (wrong > 0) {
                            open.add(kind.name() + " seed " + kind.seed(shift * 1000, index) + ": " + wrong);
                        }
                    }
                }
            }
        }
        assertTrue(solids > 100_000, "solids looked at: " + solids);
        assertTrue(open.isEmpty(), open.size() + " solids are not closed: " + open.subList(0, Math.min(8, open.size())));
    }

    /**
     * The two seeds the hull of random points was found open on, four of its corners being near to one plane: the
     * numbers as they were then given to {@link Random}.
     */
    @Test
    void theHullsThatWereOpenAreClosed() {
        for (var seed : new long[][] { { 16_104_048_566L, 254 }, { 16_104_048_608L, 296 } }) {
            var scene = MeshContactScenes.solidShallow(new Random(seed[0]), (int) seed[1]);

            assertEquals(0, edgesNotInTwo(scene.bodyPieces().getFirst()), "seed " + seed[0]);
        }
    }

    /** For the recorded shifts, the way out the maker gives takes each body clear and to the side the maker states. */
    @Test
    void everySceneHasAClearPlacementOnItsSide() {
        var wrong = new ArrayList<String>();
        for (var kind : MeshContactScenes.KINDS) {
            for (var shift : new int[] { 0, 1000, 2000 }) {
                for (var index = 0; index < kind.count(); index++) {
                    var scene = kind.scene(shift, index);
                    var still = MeshContactGrader.parts(scene.obstaclePieces(), scene.offset());
                    var placed = MeshContactGrader.moved(MeshContactGrader.parts(scene.bodyPieces(), scene.offset()),
                                                         scene.way().get());
                    if (MeshContactOracle.overlap(placed, still, scene.tolerance())
                    || !MeshContactGrader.sided(scene, placed)) {
                        wrong.add(kind.name() + " seed " + kind.seed(shift, index));
                    }
                }
            }
        }

        assertTrue(wrong.isEmpty(), wrong.size() + ": " + wrong.stream().limit(8).toList());
    }

    /** The scenes of one shift are not all of one shape. */
    @Test
    void theScenesOfAShiftDiffer() {
        for (var name : List.of("past its middle", "shared faces", "ball on a floor", "floor")) {
            var kind = MeshContactScenes.KINDS.stream().filter(k -> k.name().equals(name)).findFirst().orElseThrow();
            for (var shift : new int[] { 0, 1000, 2000 }) {
                var shapes = IntStream.range(0, kind.count())
                                      .mapToObj(i -> kind.scene(shift, i))
                                      .map(s -> s.body().corners().size() + " on " + s.obstacle().corners().size())
                                      .distinct()
                                      .count();

                assertTrue(shapes >= 3, name + " shift " + shift + ": " + shapes + " shapes");
            }
        }
    }

    @Test
    void theMeshesThatAreNotConvexAreClosed() {
        assertEquals(0, edgesNotInTwo(MeshContactScenes.ell()), "L");
        assertEquals(0, edgesNotInTwo(MeshContactScenes.you()), "U");
        assertEquals(0, edgesNotInTwo(MeshContactScenes.ring(16, 8)), "ring");
    }

    private static List<Model> pieces(Scene scene) {
        var pieces = new ArrayList<>(scene.bodyPieces());
        pieces.addAll(scene.obstaclePieces());
        return pieces;
    }

    /** Whether the corners are not all in one plane. */
    private static boolean solid(Model model) {
        if (model.faces().size() < 4) {
            return false;
        }
        var part = MeshContactOracle.Part.of(model.corners(), model.faces(), new Vector3f());
        return !part.flat();
    }

    /**
     * The edges that are not in exactly two triangles, corners as near as the last places of the coordinates being one
     * corner and triangles of two such corners being none.
     */
    private static int edgesNotInTwo(Model model) {
        var corners = model.corners();
        var far = 0f;
        for (var c : corners) {
            far = Math.max(far, Math.max(Math.abs(c.x), Math.max(Math.abs(c.y), Math.abs(c.z))));
        }
        var near = Math.max(1e-6f, 2 * Math.ulp(far));
        var as = new int[corners.size()];
        var kept = new ArrayList<Point3f>();
        for (var i = 0; i < as.length; i++) {
            var at = 0;
            while (at < kept.size() && kept.get(at).distance(corners.get(i)) > near) {
                at++;
            }
            if (at == kept.size()) {
                kept.add(corners.get(i));
            }
            as[i] = at;
        }
        var edges = new HashMap<Long, Integer>();
        for (var face : model.faces()) {
            var a = as[face[0]];
            var b = as[face[1]];
            var c = as[face[2]];
            if (a == b || b == c || c == a) {
                continue;
            }
            for (var edge : new int[][] { { a, b }, { b, c }, { c, a } }) {
                edges.merge((long) Math.min(edge[0], edge[1]) << 32 | Math.max(edge[0], edge[1]), 1, Integer::sum);
            }
        }
        return (int) edges.values().stream().filter(n -> n != 2).count();
    }
}
