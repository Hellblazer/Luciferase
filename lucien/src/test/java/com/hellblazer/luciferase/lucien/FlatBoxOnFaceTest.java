// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A box of no thickness lying exactly on a cell face, filed with and without spanning: {@code enclosing}, ray, plane
 * and region queries all find it where insert put it, from either side of the face.
 *
 * @author hal.hildebrand
 */
@Timeout(120)
class FlatBoxOnFaceTest {

    /** Faces of cells 2048 wide: one that is no coarser cell's face, and one that is. */
    private static final float[] FACES = { 5 * 2048, 16 * 2048 };

    enum Index {
        OCTREE(10), SFC_ARRAY(10), TETREE(10), PYRAMID(10), PRISM(5);

        private final byte level;

        Index(int level) {
            this.level = (byte) level;
        }

        AbstractSpatialIndex<?, LongEntityID, String> create(boolean spanning) {
            var ids = new SequentialLongIDGenerator();
            var policy = spanning ? EntitySpanningPolicy.withSpanning() : new EntitySpanningPolicy();
            return switch (this) {
                case OCTREE -> new Octree<LongEntityID, String>(ids, 100, (byte) 21, policy);
                case SFC_ARRAY -> new SFCArrayIndex<LongEntityID, String>(ids, 100, (byte) 21, policy);
                case TETREE -> new Tetree<LongEntityID, String>(ids, 100, (byte) 21, policy);
                case PYRAMID -> new PyramidIndex<LongEntityID, String>(ids, 100, (byte) 21, policy);
                case PRISM -> new Prism<LongEntityID, String>(ids, 65_536, 21); // it has spanning on either way
            };
        }
    }

    @ParameterizedTest
    @EnumSource(Index.class)
    void everyQueryFindsAFlatBoxOnACellFace(Index kind) {
        var missed = new ArrayList<String>();
        for (var spanning : new boolean[] { false, true }) {
            var mode = spanning ? "spanning " : "";
            for (var face : FACES) {
                for (var axis = 0; axis < 3; axis++) {
                    // away from the face the box is inside one cell, on one side of its diagonals
                    var low = new float[] { 2 * 2048 + 1500, 7 * 2048 + 200, 3 * 2048 + 900 };
                    var high = new float[] { low[0] + 300, low[1] + 200, low[2] + 200 };
                    low[axis] = face;
                    high[axis] = face;
                    check(kind, spanning, low, high, mode + "axis " + axis + " face " + face + ": ", missed);
                }
                // a point box on a corner of cells
                check(kind, spanning, new float[] { face, face, face }, new float[] { face, face, face },
                      mode + "corner " + face + ": ", missed);
            }
            // a line on a diagonal face of a tetrahedron, and for x = y of a prism: two offsets equal
            for (var pair : new int[][] { { 0, 1 }, { 0, 2 }, { 1, 2 } }) {
                var cell = new float[] { 2 * 2048, 7 * 2048, 3 * 2048 };
                var low = new float[] { cell[0] + 700, cell[1] + 700, cell[2] + 700 };
                var high = low.clone();
                var free = 3 - pair[0] - pair[1];
                low[free] = cell[free] + 100;
                high[free] = cell[free] + 300;
                check(kind, spanning, low, high, mode + "diagonal " + pair[0] + "=" + pair[1] + ": ", missed);
            }
        }
        assertEquals(List.of(), missed.stream().limit(12).toList(), missed.size() + " queries missed the box");
    }

    /**
     * {@code enclosing} of a flat query box on a face whose only occupied cell is the one below it: the box is on that
     * cell's far face, and its centre is filed in the cell above.
     */
    @ParameterizedTest
    @EnumSource(Index.class)
    void enclosingFindsTheOccupiedCellBelowAFlatQuery(Index kind) {
        var missed = new ArrayList<String>();
        for (var face : FACES) {
            for (var axis = 0; axis < 3; axis++) {
                var low = new float[] { 2 * 2048 + 1500, 7 * 2048 + 100, 3 * 2048 + 500 };
                var high = new float[] { low[0] + 100, low[1] + 100, low[2] + 100 };
                low[axis] = face;
                high[axis] = face;
                var below = new float[] { (low[0] + high[0]) / 2, (low[1] + high[1]) / 2, (low[2] + high[2]) / 2 };
                below[axis] -= 10;

                var index = kind.create(false);
                var id = new LongEntityID(1);
                index.insert(id, point(below), kind.level, "below");

                var enclosing = index.enclosing(new Spatial.aabb(low[0], low[1], low[2], high[0], high[1], high[2]));
                if (enclosing == null || !enclosing.entityIds().contains(id)) {
                    missed.add("axis " + axis + " face " + face);
                }
            }
        }
        assertEquals(List.of(), missed);
    }

    private static void check(Index kind, boolean spanning, float[] low, float[] high, String what,
                              List<String> missed) {
        var index = kind.create(spanning);
        var min = point(low);
        var max = point(high);
        var centre = new Point3f((min.x + max.x) / 2, (min.y + max.y) / 2, (min.z + max.z) / 2);
        var id = new LongEntityID(1);
        index.insert(id, centre, kind.level, "flat", new EntityBounds(min, max));

        var enclosing = index.enclosing(new Spatial.aabb(min.x, min.y, min.z, max.x, max.y, max.z));
        if (enclosing == null || !enclosing.entityIds().contains(id)) {
            missed.add(what + "enclosing");
        }

        // at the box along each axis, from each end
        for (var axis = 0; axis < 3; axis++) {
            for (var side : new int[] { -1, 1 }) {
                var from = new float[] { centre.x, centre.y, centre.z };
                from[axis] += side * 900;
                ray(index, id, point(from), centre, what + "ray along " + axis + " from " + side, missed);
            }
        }

        for (var axis = 0; axis < 3; axis++) {
            if (low[axis] != high[axis]) {
                continue;
            }
            var plane = switch (axis) {
                case 0 -> Plane3D.parallelToYZ(low[axis]);
                case 1 -> Plane3D.parallelToXZ(low[axis]);
                default -> Plane3D.parallelToXY(low[axis]);
            };
            if (index.planeIntersectAll(plane).stream().noneMatch(i -> i.entityId().equals(id))) {
                missed.add(what + "plane across " + axis);
            }
            // cubes that reach the box from below it, from above it, and across it
            for (var reach : new float[] { 1024, 0, 512 }) {
                var origin = new float[] { low[0] - 100, low[1] - 100, low[2] - 100 };
                origin[axis] = low[axis] - reach;
                var cube = new Spatial.Cube(origin[0], origin[1], origin[2], 1024);
                if (!index.entitiesInRegion(cube).contains(id)) {
                    missed.add(what + "region " + reach + " below on " + axis);
                }
                if (index.bounding(cube).noneMatch(n -> n.entityIds().contains(id))) {
                    missed.add(what + "bounding " + reach + " below on " + axis);
                }
            }
        }
    }

    private static void ray(AbstractSpatialIndex<?, LongEntityID, String> index, LongEntityID id, Point3f from,
                            Point3f to, String what, List<String> missed) {
        var direction = new Vector3f();
        direction.sub(to, from);
        var ray = new Ray3D(from, direction);
        if (index.rayIntersectAll(ray).stream().noneMatch(h -> h.entityId().equals(id))) {
            missed.add(what);
        }
        if (index.rayIntersectFirst(ray).isEmpty()) {
            missed.add(what + " (first)");
        }
    }

    private static Point3f point(float[] c) {
        return new Point3f(c[0], c[1], c[2]);
    }
}
