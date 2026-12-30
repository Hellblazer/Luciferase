// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.tetree.BeySubdivision;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3d;
import javax.vecmath.Point3f;
import javax.vecmath.Point3i;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * The six tetrahedra of a box, and their Bey children, partition it: each point of the closed box is held by exactly one,
 * faces, edges, vertices and the box's own boundary included. The oracles are the order of the point's coordinates in
 * the box, barycentric signs, and {@link BeySubdivision} on a cell of the tetrahedral grid.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class TetrahedralBoundsPartitionTest {

    private static final List<EntityBounds> BOXES = List.of(box(0, 0, 0, 1000, 1000, 1000),
                                                            box(100, 200, 300, 1100, 700, 556),
                                                            box(10.1f, 0, 3.3f, 987.6f, 0.7f, 100000.9f),
                                                            box(-500, -20, -1, 500, 20, 1));

    @Test
    void everyPointOfABoxIsHeldByExactlyOneTetrahedronAtEachLevel() {
        var wrong = new ArrayList<String>();
        for (var box : BOXES) {
            var six = TetrahedralBounds.ofBox(box);
            assertEquals(6, six.size());
            for (var p : points(box)) {
                var holders = six.stream().filter(t -> t.containsPoint(p.x, p.y, p.z)).toList();
                if (holders.size() != 1) {
                    wrong.add(p + " is held by " + holders.size() + " of the six of " + box);
                    continue;
                }
                for (var tet : six) {
                    var children = tet.subdivide();
                    var expected = tet == holders.getFirst() ? 1 : 0;
                    var held = children.stream().filter(t -> t.containsPoint(p.x, p.y, p.z)).toList();
                    if (held.size() != expected) {
                        wrong.add(p + " is held by " + held.size() + " children, not " + expected);
                        continue;
                    }
                    for (var child : children) {
                        var grand = child.subdivide().stream().filter(t -> t.containsPoint(p.x, p.y, p.z)).count();
                        if (grand != (held.contains(child) ? 1 : 0)) {
                            wrong.add(p + " is held by " + grand + " grandchildren");
                        }
                    }
                }
                if (!holdsClosed(holders.getFirst(), p)) {
                    wrong.add(p + " is outside " + holders.getFirst() + " which holds it");
                }
            }
        }
        assertEquals(List.of(), wrong.stream().limit(5).toList(), wrong.size() + " points are wrong");
    }

    /**
     * The type of a point's tetrahedron is the order of its coordinates within the box, as in the tetrahedral grid.
     */
    @Test
    void theSixAreInTheOrderOfTheTetrahedronTypes() {
        var random = new Random(61);
        for (var box : BOXES) {
            var six = TetrahedralBounds.ofBox(box);
            for (int i = 0; i < 300; i++) {
                double x = random.nextDouble(), y = random.nextDouble(), z = random.nextDouble();
                var type = x > y ? (y > z ? 1 : x > z ? 0 : 5) : (x > z ? 2 : y > z ? 3 : 4);
                var p = new Point3f((float) (box.getMinX() + x * (box.getMaxX() - box.getMinX())),
                                    (float) (box.getMinY() + y * (box.getMaxY() - box.getMinY())),
                                    (float) (box.getMinZ() + z * (box.getMaxZ() - box.getMinZ())));
                assertEquals(true, six.get(type).containsPoint(p.x, p.y, p.z), p + " is of type " + type);
            }
        }
    }

    @Test
    void aPointOutsideTheBoxIsHeldByNone() {
        for (var box : BOXES) {
            var six = TetrahedralBounds.ofBox(box);
            var outside = new ArrayList<Point3f>();
            var centre = box.getCenter();
            outside.add(new Point3f(Math.nextDown(box.getMinX()), centre.y, centre.z));
            outside.add(new Point3f(Math.nextUp(box.getMaxX()), centre.y, centre.z));
            outside.add(new Point3f(centre.x, Math.nextDown(box.getMinY()), centre.z));
            outside.add(new Point3f(centre.x, centre.y, Math.nextUp(box.getMaxZ())));
            outside.add(new Point3f(box.getMaxX() + 1, box.getMaxY() + 1, box.getMaxZ() + 1));
            for (var p : outside) {
                assertFalse(six.stream().anyMatch(t -> t.containsPoint(p.x, p.y, p.z)), p + " is outside " + box);
            }
        }
    }

    /**
     * On a cell of the tetrahedral grid the six are the cell's six Tets and their children are the Bey children.
     */
    @Test
    void onAGridCellTheTetrahedraAndTheirChildrenAreTheGridsOwn() {
        var level = (byte) 10;
        var h = 1 << (21 - level);
        var six = TetrahedralBounds.ofBox(box(h, 2 * h, 3 * h, 2 * h, 3 * h, 4 * h));
        for (byte type = 0; type < 6; type++) {
            var tet = new Tet(h, 2 * h, 3 * h, level, type);
            assertEquals(Arrays.stream(tet.coordinates()).map(TetrahedralBoundsPartitionTest::doubles).toList(),
                         Arrays.asList(six.get(type).vertices()));
            var expected = new HashSet<List<Point3d>>();
            for (var child : BeySubdivision.subdivide(tet)) {
                expected.add(Arrays.stream(child.coordinates()).map(TetrahedralBoundsPartitionTest::doubles).toList());
            }
            var children = new HashSet<List<Point3d>>();
            for (var child : six.get(type).subdivide()) {
                children.add(Arrays.asList(child.vertices()));
            }
            assertEquals(expected, children);
        }
    }

    private static Point3d doubles(Point3i p) {
        return new Point3d(p.x, p.y, p.z);
    }

    private static EntityBounds box(float x0, float y0, float z0, float x1, float y1, float z1) {
        return new EntityBounds(new Point3f(x0, y0, z0), new Point3f(x1, y1, z1));
    }

    /**
     * Lattice points of eighths of each side, which cover the vertices, edges and faces of two levels of subdivision, and
     * random points.
     */
    private static List<Point3f> points(EntityBounds box) {
        var points = new ArrayList<Point3f>();
        for (int i = 0; i <= 8; i++) {
            for (int j = 0; j <= 8; j++) {
                for (int k = 0; k <= 8; k++) {
                    points.add(new Point3f(between(box.getMinX(), box.getMaxX(), i / 8.0f),
                                           between(box.getMinY(), box.getMaxY(), j / 8.0f),
                                           between(box.getMinZ(), box.getMaxZ(), k / 8.0f)));
                }
            }
        }
        var random = new Random(67);
        for (int i = 0; i < 200; i++) {
            points.add(new Point3f(between(box.getMinX(), box.getMaxX(), random.nextFloat()),
                                   between(box.getMinY(), box.getMaxY(), random.nextFloat()),
                                   between(box.getMinZ(), box.getMaxZ(), random.nextFloat())));
        }
        return points;
    }

    private static float between(float min, float max, float u) {
        return u == 1 ? max : Math.min(max, min + u * (max - min));
    }

    /** Barycentric coordinates of p are all at least zero, to rounding. */
    private static boolean holdsClosed(TetrahedralBounds tet, Point3f p) {
        var v = tet.vertices();
        var whole = volume(v[0], v[1], v[2], v[3]);
        var q = new Point3d(p);
        for (int i = 0; i < 4; i++) {
            var w = v.clone();
            w[i] = q;
            if (volume(w[0], w[1], w[2], w[3]) / whole < -1e-9) {
                return false;
            }
        }
        return true;
    }

    private static double volume(Point3d a, Point3d b, Point3d c, Point3d d) {
        double ux = b.x - a.x, uy = b.y - a.y, uz = b.z - a.z;
        double vx = c.x - a.x, vy = c.y - a.y, vz = c.z - a.z;
        double wx = d.x - a.x, wy = d.y - a.y, wz = d.z - a.z;
        return ux * (vy * wz - vz * wy) - uy * (vx * wz - vz * wx) + uz * (vx * wy - vy * wx);
    }
}
