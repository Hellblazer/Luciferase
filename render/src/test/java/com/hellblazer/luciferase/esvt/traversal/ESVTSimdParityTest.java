// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.esvt.traversal;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link MollerTrumboreSIMD} against {@link MollerTrumboreIntersection}, one tetrahedron at a time, through both of its
 * entry points. Small cells and ties are handed to the scalar code by the SIMD class, so depth 13 and 16 check that it
 * hands them over.
 */
class ESVTSimdParityTest {

    private static final int[][] TETRAHEDRA = { { 0, 1, 3, 7 }, { 0, 2, 3, 7 }, { 0, 4, 5, 7 }, { 0, 4, 6, 7 },
                                                { 0, 1, 5, 7 }, { 0, 2, 6, 7 } };
    private static final int     GROUPS     = 5000;

    @Test
    @DisplayName("the SIMD intersector answers as the scalar one, one ray and four at a time")
    void agreesWithTheScalarIntersector() {
        var simd = MollerTrumboreSIMD.create();
        var scalar = MollerTrumboreIntersection.create();
        var failures = new ArrayList<String>();
        for (int depth : new int[] { 1, 5, 10, 13, 16 }) {
            for (var kind : new String[] { "random", "inside", "near", "edge-on" }) {
                var random = new Random(depth * 31 + kind.length());
                int hits = 0, hit = 0, distance = 0, four = 0;
                var lanes = new MollerTrumboreSIMD.TetrahedronResult[4];
                var singles = new MollerTrumboreSIMD.TetrahedronResult[4];
                for (int k = 0; k < 4; k++) {
                    lanes[k] = new MollerTrumboreSIMD.TetrahedronResult();
                    singles[k] = new MollerTrumboreSIMD.TetrahedronResult();
                }
                for (int group = 0; group < GROUPS; group++) {
                    float h = (float) Math.scalb(1.0, -depth);
                    var v = new Point3f[4];
                    var corners = TETRAHEDRA[random.nextInt(6)];
                    for (int k = 0; k < 4; k++) {
                        v[k] = new Point3f(0.5f + ((corners[k] & 1) != 0 ? h : 0), 0.25f + ((corners[k] & 2) != 0 ? h : 0),
                                           0.375f + ((corners[k] & 4) != 0 ? h : 0));
                    }
                    // four different rays at one tetrahedron, so that a lane cannot be answered by its neighbour
                    var o = new float[3][4];
                    var d = new float[3][4];
                    for (int lane = 0; lane < 4; lane++) {
                        var origin = new Point3f();
                        var direction = new Vector3f();
                        ray(kind, v, h, random, origin, direction);
                        o[0][lane] = origin.x;
                        o[1][lane] = origin.y;
                        o[2][lane] = origin.z;
                        d[0][lane] = direction.x;
                        d[1][lane] = direction.y;
                        d[2][lane] = direction.z;

                        var expected = new MollerTrumboreIntersection.TetrahedronResult();
                        boolean inScalar = scalar.intersectTetrahedron(origin, direction, v[0], v[1], v[2], v[3], expected);
                        var one = singles[lane];
                        boolean inSimd = simd.intersectTetrahedron(origin.x, origin.y, origin.z, direction.x, direction.y,
                                                                   direction.z, v[0].x, v[0].y, v[0].z, v[1].x, v[1].y,
                                                                   v[1].z, v[2].x, v[2].y, v[2].z, v[3].x, v[3].y,
                                                                   v[3].z, one);
                        hits += inScalar ? 1 : 0;
                        if (inScalar != inSimd) {
                            hit++;
                        } else if (inScalar && (Math.abs(expected.tEntry - one.tEntry) > 2e-6f
                                                || Math.abs(expected.tExit - one.tExit) > 2e-6f)) {
                            distance++;
                        }
                    }
                    simd.intersect4RaysTet(o[0], o[1], o[2], d[0], d[1], d[2], v[0].x, v[0].y, v[0].z, v[1].x, v[1].y,
                                           v[1].z, v[2].x, v[2].y, v[2].z, v[3].x, v[3].y, v[3].z, lanes);
                    for (int lane = 0; lane < 4; lane++) {
                        var one = singles[lane];
                        var other = lanes[lane];
                        if (one.hit != other.hit
                            || one.hit && (one.tEntry != other.tEntry || one.tExit != other.tExit
                                           || one.entryFace != other.entryFace || one.exitFace != other.exitFace)) {
                            four++;
                        }
                    }
                }
                var line = "depth " + depth + " " + kind + ": " + 4 * GROUPS + " rays, scalar hits " + hits
                           + ", hit or miss differs " + hit + ", a distance differs " + distance
                           + ", four at a time differs from one " + four;
                System.out.println("SIMD " + line);
                // not vacuous: the sets aimed into the tetrahedron mostly hit it, the edge-on ones often
                assertTrue(hits > (kind.equals("edge-on") ? GROUPS / 4 : 2 * GROUPS), line);
                if (hit + distance + four != 0) {
                    failures.add(line);
                }
            }
        }
        assertTrue(failures.isEmpty(), String.join("; ", failures));
    }

    /**
     * A ray through a point of the tetrahedron: from 1 away, from that point, from 3 cell sides back, or nearly in the
     * plane of a face.
     */
    private static void ray(String kind, Point3f[] v, float h, Random random, Point3f origin, Vector3f direction) {
        var weights = new float[4];
        float sum = 0;
        for (int k = 0; k < 4; k++) {
            weights[k] = 0.05f + random.nextFloat();
            sum += weights[k];
        }
        var through = new Point3f();
        for (int k = 0; k < 4; k++) {
            through.x += weights[k] / sum * v[k].x;
            through.y += weights[k] / sum * v[k].y;
            through.z += weights[k] / sum * v[k].z;
        }
        direction.set((float) random.nextGaussian(), (float) random.nextGaussian(), (float) random.nextGaussian());
        if (kind.equals("edge-on")) {
            var a = new Vector3f();
            a.sub(v[1], v[0]);
            var b = new Vector3f();
            b.sub(v[2], v[0]);
            var normal = new Vector3f();
            normal.cross(a, b);
            normal.normalize();
            float s = random.nextFloat(), t = random.nextFloat() - 0.5f;
            direction.set(a.x * s + b.x * t, a.y * s + b.y * t, a.z * s + b.z * t);
            direction.normalize();
            direction.scaleAdd(random.nextBoolean() ? 1e-5f : -1e-5f, normal, direction);
            float u1 = random.nextFloat(), u2 = random.nextFloat() * (1 - u1);
            through.set(v[0].x + u1 * a.x + u2 * b.x, v[0].y + u1 * a.y + u2 * b.y, v[0].z + u1 * a.z + u2 * b.z);
        }
        direction.normalize();
        float back = kind.equals("inside") ? 0 : kind.equals("near") ? 3 * h : 1;
        origin.set(through.x - back * direction.x, through.y - back * direction.y, through.z - back * direction.z);
    }
}
