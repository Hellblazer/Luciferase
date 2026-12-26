// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.zbench;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.util.Arrays;
import java.util.Random;
import java.util.function.IntFunction;

/** Temporary timing; not committed. */
@Timeout(3600)
class GeometryBenchHarness {

    private static final float  LOW    = 1000;
    private static final float  SPAN   = 60_000;
    private static final float  WORLD  = 65_536;
    private static final int    WARM   = 3;
    private static final int    ROUNDS = 9;
    private static final String LABEL  = System.getProperty("bench.label", "?");

    private static Point3f point(Random random) {
        return new Point3f(LOW + random.nextFloat() * SPAN, LOW + random.nextFloat() * SPAN,
                           LOW + random.nextFloat() * SPAN);
    }

    private static AbstractSpatialIndex<?, LongEntityID, String> create(String kind) {
        var ids = new SequentialLongIDGenerator();
        return switch (kind) {
            case "OCTREE" -> new Octree<LongEntityID, String>(ids);
            case "TETREE" -> new Tetree<LongEntityID, String>(ids);
            case "SFC" -> new SFCArrayIndex<LongEntityID, String>(ids);
            case "PYRAMID" -> new PyramidIndex<LongEntityID, String>(ids);
            default -> new Prism<LongEntityID, String>(ids, WORLD, 21);
        };
    }

    private static AbstractSpatialIndex<?, LongEntityID, String> fill(String kind, int n, int boundedEvery) {
        var index = create(kind);
        var level = (byte) (kind.equals("PRISM") ? 5 : 10);
        var random = new Random(42);
        for (int i = 0; i < n; i++) {
            var p = point(random);
            if (boundedEvery > 0 && i % boundedEvery == 0) {
                var half = 1 + random.nextFloat() * 1000;
                var bounds = new EntityBounds(new Point3f(p.x - half, p.y - half, p.z - half),
                                              new Point3f(p.x + half, p.y + half, p.z + half));
                index.insert(new LongEntityID(i), p, level, "e", bounds);
            } else {
                index.insert(new LongEntityID(i), p, level, "e");
            }
        }
        return index;
    }

    /** Median, min and max microseconds per operation over the rounds, and the results per operation. */
    private static void time(PrintWriter out, String row, int operations, IntFunction<Integer> round) {
        for (int r = 0; r < WARM; r++) {
            round.apply(r);
        }
        var times = new double[ROUNDS];
        long found = 0;
        for (int r = 0; r < ROUNDS; r++) {
            var start = System.nanoTime();
            found += round.apply(r);
            times[r] = (System.nanoTime() - start) / 1000.0 / operations;
        }
        Arrays.sort(times);
        out.printf("ROW %s %s median=%.4f min=%.4f max=%.4f results=%.2f%n", LABEL, row, times[ROUNDS / 2], times[0],
                   times[ROUNDS - 1], found / (double) (ROUNDS * operations));
    }

    private static PrintWriter out() throws Exception {
        return new PrintWriter(new FileWriter("bench.txt", true), true);
    }

    @Test
    void ray() throws Exception {
        try (var out = out()) {
            for (var n : new int[] { 10_000, 100_000 }) {
                for (var boxed : new int[] { 0, 10 }) {
                    for (var kind : new String[] { "OCTREE", "TETREE", "PRISM" }) {
                        var index = fill(kind, n, boxed);
                        time(out, "ray " + kind + " n=" + n + " boxed=" + boxed, 100, r -> {
                            var random = new Random(1000 + r);
                            var found = 0;
                            for (int i = 0; i < 100; i++) {
                                var origin = point(random);
                                origin.z = 0;
                                var direction = new Vector3f(point(random));
                                direction.sub(origin);
                                found += index.rayIntersectAll(new Ray3D(origin, direction)).size();
                            }
                            return found;
                        });
                    }
                }
            }
        }
    }

    @Test
    void region() throws Exception {
        try (var out = out()) {
            for (var n : new int[] { 10_000, 100_000 }) {
                for (var boxed : new int[] { 0, 10 }) {
                    for (var kind : new String[] { "OCTREE", "TETREE", "SFC", "PYRAMID", "PRISM" }) {
                        var index = fill(kind, n, boxed);
                        for (var query : new String[] { "entitiesInRegion", "bounding", "cull" }) {
                            time(out, query + " " + kind + " n=" + n + " boxed=" + boxed, 20, r -> {
                                var random = new Random(2000 + r);
                                var found = 0;
                                for (int i = 0; i < 20; i++) {
                                    var p = point(random);
                                    var cube = new Spatial.Cube(p.x, p.y, p.z, 3000);
                                    found += switch (query) {
                                        case "entitiesInRegion" -> index.entitiesInRegion(cube).size();
                                        case "bounding" -> (int) index.bounding(cube).count();
                                        default -> {
                                            var eye = new Point3f(p.x, p.y, p.z + 30_000);
                                            yield index.frustumCullVisible(
                                            Frustum3D.createPerspective(eye, p, new Vector3f(0, 1, 0),
                                                                        (float) Math.toRadians(12), 1, 10,
                                                                        100_000), eye).size();
                                        }
                                    };
                                }
                                return found;
                            });
                        }
                    }
                }
            }
        }
    }

    @Test
    void insert() throws Exception {
        try (var out = out()) {
            for (var n : new int[] { 10_000, 100_000 }) {
                for (var boxed : new int[] { 1, 10 }) {
                    time(out, "insert PRISM n=" + n + " boxed=" + boxed, n,
                         r -> (int) fill("PRISM", n, boxed).nodeCount());
                }
            }
        }
    }

    /** Boxes the sizes of the DSOC test scene: a world of 1, level 10, half-widths 0.003 to 0.01. */
    @Test
    void smallWorld() throws Exception {
        try (var out = out()) {
            var index = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), 1, 21);
            var random = new Random(3);
            for (int i = 0; i < 400; i++) {
                float x = 0.05f + random.nextFloat() * 0.4f, y = 0.05f + random.nextFloat() * 0.4f,
                      z = 0.05f + random.nextFloat() * 0.9f;
                var h = 0.003f + random.nextFloat() * 0.007f;
                var p = new Point3f(x, y, z);
                index.insert(new LongEntityID(i), p, (byte) 10, "e", new EntityBounds(p, h, h, h));
            }
            var eye = new Point3f(0.25f, 0.25f, 3);
            var frustum = Frustum3D.createPerspective(eye, new Point3f(0.25f, 0.25f, 0.5f), new Vector3f(0, 1, 0),
                                                      (float) Math.toRadians(30), 1, 0.01f, 10);
            time(out, "cull PRISM dsocsizes n=400 boxed=1", 20, r -> {
                var found = 0;
                for (int i = 0; i < 20; i++) {
                    found += index.frustumCullVisible(frustum, eye).size();
                }
                return found;
            });
            var cube = new Spatial.Cube(0.1f, 0.1f, 0.1f, 0.2f);
            time(out, "entitiesInRegion PRISM dsocsizes n=400 boxed=1", 20, r -> {
                var found = 0;
                for (int i = 0; i < 20; i++) {
                    found += index.entitiesInRegion(cube).size();
                }
                return found;
            });
        }
    }
}
