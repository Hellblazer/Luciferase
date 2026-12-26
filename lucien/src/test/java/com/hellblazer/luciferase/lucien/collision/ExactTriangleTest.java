// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision;

import com.hellblazer.luciferase.lucien.Ray3D;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rays and points against the triangles of a mesh: an edge is part of its triangle and nothing outside it is, a point
 * close to the surface is on one side of it however small the mesh, and a containment cast that runs through a corner is
 * given up for another.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class ExactTriangleTest {

    /** The first way {@link TriangleMeshData#containsPoint} casts from a point. */
    private static final Vector3f FIRST_CAST = new Vector3f(0.5411f, 0.6143f, 0.5741f);

    private static final int[][] BOX_FACES = { { 0, 1, 3, 2 }, { 4, 5, 7, 6 }, { 0, 1, 5, 4 }, { 2, 3, 7, 6 },
                                               { 0, 2, 6, 4 }, { 1, 3, 7, 5 } };

    /** A box from {@code min} to {@code max} on every axis, two triangles a face. */
    private static TriangleMeshData box(float min, float max) {
        var mesh = new TriangleMeshData();
        for (var x : new float[] { min, max }) {
            for (var y : new float[] { min, max }) {
                for (var z : new float[] { min, max }) {
                    mesh.addVertex(new Point3f(x, y, z));
                }
            }
        }
        for (var face : BOX_FACES) {
            mesh.addTriangle(face[0], face[1], face[2]);
            mesh.addTriangle(face[0], face[2], face[3]);
        }
        return mesh;
    }

    private static boolean between(float min, float max, Point3f p) {
        return p.x > min && p.x < max && p.y > min && p.y < max && p.z > min && p.z < max;
    }

    /** Points whose first cast runs through, or a rounding away from, an edge two triangles share. */
    @Test
    void pointsWhoseCastRunsThroughASharedEdgeAreOnTheRightSide() {
        var mesh = box(1.3f, 3.7f);
        var random = new Random(5);
        var wrong = 0;
        var asked = 0;
        for (var face : BOX_FACES) {
            // the four sides of the face and the diagonal its two triangles share
            var edges = new int[][] { { face[0], face[1] }, { face[1], face[2] }, { face[2], face[3] },
                                      { face[3], face[0] }, { face[0], face[2] } };
            for (var edge : edges) {
                for (var i = 0; i < 400; i++) {
                    var on = new Point3f();
                    on.interpolate(mesh.getVertex(edge[0]), mesh.getVertex(edge[1]), 0.02f + 0.96f * random.nextFloat());
                    var back = 0.01f + 4 * random.nextFloat();
                    var point = new Point3f(on.x - back * FIRST_CAST.x, on.y - back * FIRST_CAST.y,
                                            on.z - back * FIRST_CAST.z);
                    asked++;
                    if (mesh.containsPoint(point) != between(1.3f, 3.7f, point)) {
                        wrong++;
                    }
                }
            }
        }
        assertEquals(0, wrong, "of " + asked);
    }

    /**
     * An octahedron with one corner exactly on the first cast from its centre: four triangles meet there, and counting
     * them all would leave the centre outside.
     */
    @Test
    void aCastThroughACornerIsGivenUp() {
        var along = new Point3f(4 * FIRST_CAST.x, 4 * FIRST_CAST.y, 4 * FIRST_CAST.z);
        var corners = new Point3f[] { along, new Point3f(-along.x, -along.y, -along.z), new Point3f(3, -3, 0),
                                      new Point3f(-3, 3, 0), new Point3f(2, 2, -4), new Point3f(-2, -2, 4) };
        var mesh = new TriangleMeshData();
        for (var corner : corners) {
            mesh.addVertex(corner);
        }
        for (var apex = 0; apex < 2; apex++) {
            for (var b = 2; b < 4; b++) {
                for (var c = 4; c < 6; c++) {
                    mesh.addTriangle(apex, b, c);
                }
            }
        }

        assertTrue(mesh.containsPoint(new Point3f()), "the centre");
    }

    /** A face, an edge and a corner are in the mesh, and a ray that starts on one hits it at nothing. */
    @Test
    void theSurfaceIsInside() {
        var mesh = box(1.3f, 3.7f);
        var shape = new MeshShape(new Point3f(), mesh);
        for (var on : new Point3f[] { new Point3f(1.3f, 2, 3), new Point3f(2, 3.7f, 2), new Point3f(1.3f, 1.3f, 2),
                                      new Point3f(3.7f, 3.7f, 3.7f) }) {
            assertTrue(mesh.containsPoint(on), () -> "in the mesh: " + on);
            var hit = shape.intersectRay(new Ray3D(on, FIRST_CAST));
            assertTrue(hit.intersects, () -> "a ray from " + on);
            assertEquals(0, hit.distance, () -> "a ray from " + on);
        }
    }

    /**
     * Points that lie exactly on slanted triangles, their coordinates long enough that the determinant of the point and
     * the corners rounds in double precision: only the exact arithmetic reads it as nothing.
     */
    @Test
    void aPointOnASlantedTriangleIsOnIt() {
        var random = new Random(11);
        var direction = new Vector3f(FIRST_CAST);
        var missed = 0;
        var outside = 0;
        var samples = 20_000;
        for (var i = 0; i < samples; i++) {
            // corners at multiples of 64 steps, so that the points 1/64 apart between them are floats too
            var corners = new int[3][3];
            for (var corner : corners) {
                for (var axis = 0; axis < 3; axis++) {
                    corner[axis] = 64 * random.nextInt(1 << 17);
                }
            }
            var mesh = new TriangleMeshData();
            for (var corner : corners) {
                mesh.addVertex(onGrid(corner[0], corner[1], corner[2]));
            }
            mesh.addTriangle(0, 1, 2);
            var u = 1 + random.nextInt(62);
            var v = 1 + random.nextInt(63 - u);
            var at = new int[3];
            for (var axis = 0; axis < 3; axis++) {
                at[axis] = corners[0][axis] + u * ((corners[1][axis] - corners[0][axis]) / 64)
                + v * ((corners[2][axis] - corners[0][axis]) / 64);
            }
            var on = onGrid(at[0], at[1], at[2]);

            var hit = new MeshShape(new Point3f(), mesh).intersectRay(new Ray3D(on, direction));
            if (!hit.intersects || hit.distance != 0) {
                missed++;
            }
            if (!mesh.containsPoint(on)) {
                outside++;
            }
        }
        assertEquals(0, missed, "rays of " + samples + " that did not hit the triangle they started on");
        assertEquals(0, outside, "points of " + samples + " on their triangle read as outside");
    }

    /** A point of a grid of 2^-20, every step of which below 8 is a float. */
    private static Point3f onGrid(int x, int y, int z) {
        var step = 0x1p-20f;
        return new Point3f(x * step, y * step, z * step);
    }

    /** A ray past the outside of an edge misses, however near; one through the edge hits. */
    @Test
    void aSilhouetteIsExact() {
        var mesh = new TriangleMeshData();
        mesh.addVertex(new Point3f(0, 0, 8));
        mesh.addVertex(new Point3f(64, 0, 8));
        mesh.addVertex(new Point3f(0, 64, 8));
        mesh.addTriangle(0, 1, 2);
        var shape = new MeshShape(new Point3f(), mesh);
        var up = new Vector3f(0, 0, 1);

        for (var x : new float[] { 1, 16, 33.5f, 63 }) {
            assertTrue(shape.intersectRay(new Ray3D(new Point3f(x, 0, 0), up)).intersects, "on the edge at " + x);
            var slant = 64 - x;
            assertTrue(shape.intersectRay(new Ray3D(new Point3f(x, slant, 0), up)).intersects,
                       "on the slanting edge at " + x);
            assertFalse(shape.intersectRay(new Ray3D(new Point3f(x, Math.nextUp(slant), 0), up)).intersects,
                        "outside the slanting edge at " + x);
        }
        // the ray's origin may not be negative, so the straight edge is crossed from outside along y = 0
        var lifted = new TriangleMeshData();
        lifted.addVertex(new Point3f(0, 1, 8));
        lifted.addVertex(new Point3f(64, 1, 8));
        lifted.addVertex(new Point3f(0, 65, 8));
        lifted.addTriangle(0, 1, 2);
        var above = new MeshShape(new Point3f(), lifted);
        for (var x : new float[] { 1, 16, 33.5f, 63 }) {
            assertTrue(above.intersectRay(new Ray3D(new Point3f(x, 1, 0), up)).intersects, "on the edge at " + x);
            assertFalse(above.intersectRay(new Ray3D(new Point3f(x, Math.nextDown(1.0f), 0), up)).intersects,
                        "outside the edge at " + x);
        }
    }

    /**
     * A box a thousandth of a unit across, and points a ten-millionth outside its faces: the ray at a face hits that
     * face, and the point is outside.
     */
    @Test
    void aPointCloseToASmallMeshIsOnItsOwnSide() {
        var half = 5e-4f;
        var centre = 1e-2f;
        var mesh = box(centre - half, centre + half);
        var shape = new MeshShape(new Point3f(), mesh);
        var random = new Random(9);
        var farFace = 0;
        var inside = 0;
        var samples = 3000;
        for (var i = 0; i < samples; i++) {
            var axis = i % 3;
            var side = i % 2 == 0 ? 1 : -1;
            var at = new float[3];
            for (var a = 0; a < 3; a++) {
                at[a] = centre + half * (1.6f * random.nextFloat() - 0.8f);
            }
            at[axis] = centre + side * (half + 5e-7f);
            var origin = new Point3f(at);
            var toward = new float[3];
            toward[axis] = -side;
            var hit = shape.intersectRay(new Ray3D(origin, new Vector3f(toward)));
            if (!hit.intersects || hit.distance > half) {
                farFace++;
            }
            if (mesh.containsPoint(origin)) {
                inside++;
            }
        }
        assertEquals(0, farFace, "rays of " + samples + " that did not hit the face they were at");
        assertEquals(0, inside, "points of " + samples + " outside read as inside");
    }
}
