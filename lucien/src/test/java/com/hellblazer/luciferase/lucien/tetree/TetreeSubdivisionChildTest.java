/*
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code Tetree.subdivisionChildOf} must name the child that {@code doSubdivision} puts an entity in: the first child
 * whose tetrahedron contains the point. A point on a face shared by two children is contained by both, and the child
 * {@code locate} returns for it can be the other one.
 */
@Timeout(60)
class TetreeSubdivisionChildTest {

    private static final byte LEVEL = 10;

    /** The vertices of the children of a parent, their edge midpoints and their face centroids: points on shared faces. */
    private static List<Point3f> faceAndEdgePoints(Tet[] children) {
        var points = new ArrayList<Point3f>();
        for (var child : children) {
            var v = child.coordinates();
            for (var i = 0; i < 4; i++) {
                points.add(new Point3f(v[i].x, v[i].y, v[i].z));
                for (var j = i + 1; j < 4; j++) {
                    points.add(new Point3f((v[i].x + v[j].x) / 2f, (v[i].y + v[j].y) / 2f, (v[i].z + v[j].z) / 2f));
                    for (var k = j + 1; k < 4; k++) {
                        points.add(new Point3f((v[i].x + v[j].x + v[k].x) / 3f, (v[i].y + v[j].y + v[k].y) / 3f,
                                               (v[i].z + v[j].z + v[k].z) / 3f));
                    }
                }
            }
        }
        return points;
    }

    @Test
    void aPointOnASharedFaceGoesToTheFirstContainingChildNotToTheLocatedOne() {
        var tetree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator(), 10, (byte) 20);
        var childLevel = (byte) (LEVEL + 1);
        var checked = 0;
        var onSharedFace = 0;
        var locateDiffers = 0;

        for (var seed : List.of(new Point3f(30f, 10f, 5f), new Point3f(3000f, 1000f, 500f),
                                new Point3f(100_000f, 40_000f, 70_000f), new Point3f(5f, 30f, 10f))) {
            var parentKey = tetree.calculateSpatialIndex(seed, LEVEL);
            var parent = Tet.tetrahedron(parentKey);
            var children = new Tet[8];
            for (var i = 0; i < 8; i++) {
                children[i] = parent.child(i);
            }
            for (var p : faceAndEdgePoints(children)) {
                var first = -1;
                var containing = 0;
                for (var i = 0; i < 8; i++) {
                    if (children[i].contains(p)) {
                        containing++;
                        if (first < 0) {
                            first = i;
                        }
                    }
                }
                if (first < 0) {
                    continue; // a centroid or midpoint outside every child is not a point of the parent
                }
                checked++;
                var expected = children[first].tmIndex();
                assertEquals(expected, tetree.subdivisionChildOf(parentKey, LEVEL, p),
                             "the first child containing " + p + " is child " + first);
                if (containing > 1) {
                    onSharedFace++;
                    if (!tetree.calculateSpatialIndex(p, childLevel).equals(expected)) {
                        locateDiffers++;
                    }
                }
            }
        }

        assertTrue(checked > 100, "the fixture checks many points, got " + checked);
        assertTrue(onSharedFace > 0, "some point lies in more than one child");
        assertTrue(locateDiffers > 0,
                   "some shared-face point is located in a different child than the first containing one: without "
                   + "such a point this test cannot tell containment-first from locate");
    }
}
