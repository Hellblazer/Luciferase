// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.prism;

import com.hellblazer.luciferase.lucien.Plane3D;
import com.hellblazer.luciferase.lucien.Spatial;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code Prism.enclosing(Spatial)} and {@code Prism.getPlaneTraversalOrder} against a scan of the occupied prisms. The
 * oracle takes a prism from its vertices and places points in the triangle by their barycentric coordinates.
 *
 * @author hal.hildebrand
 */
@Timeout(120)
class PrismEnclosingAndPlaneOrderTest {

    private static final float WORLD = 16;

    @Test
    void enclosingIsTheSmallestOccupiedPrismThatHoldsTheBox() {
        var random = new Random(0x5eed);
        var index = filled(random);
        var nodes = index.nodes().toList();
        var found = 0;
        var wrong = new ArrayList<String>();
        for (int i = 0; i < 2000; i++) {
            var extent = 0.05f + random.nextFloat() * (i % 4 == 0 ? 6 : 1);
            var x = random.nextFloat() * (WORLD - extent);
            var y = random.nextFloat() * (WORLD - extent);
            var z = random.nextFloat() * (WORLD - extent);
            var box = new Spatial.aabb(x, y, z, x + extent, y + extent, z + extent);

            PrismKey expected = null;
            for (var node : nodes) {
                if (holds(node.sfcIndex(), box)
                    && (expected == null || node.sfcIndex().getLevel() > expected.getLevel())) {
                    expected = node.sfcIndex();
                }
            }
            var enclosing = index.enclosing(box);
            var actual = enclosing == null ? null : enclosing.sfcIndex();
            if (expected == null ? actual != null : !expected.equals(actual)) {
                wrong.add(box + ": " + actual + " not " + expected);
            }
            if (expected != null) {
                found++;
            }
        }
        assertEquals(List.of(), wrong.stream().limit(5).toList(), wrong.size() + " boxes differ");
        assertTrue(found > 200, "boxes with an enclosing prism: " + found);
    }

    @Test
    void noPrismEnclosesABoxAcrossTheDiagonalOrOutOfTheWorld() {
        var index = filled(new Random(1));

        assertNull(index.enclosing(new Spatial.aabb(7, 7, 7, 9, 9, 9)), "across the diagonal of the world cube");
        assertNull(index.enclosing(new Spatial.aabb(15, 1, 1, 17, 2, 2)), "reaching out of the world");
    }

    @Test
    void thePlaneOrderIsEveryOccupiedPrismNearestCentroidFirst() {
        var random = new Random(0x5eed);
        var index = filled(random);
        var occupied = index.nodes().map(node -> node.sfcIndex()).toList();
        for (int i = 0; i < 20; i++) {
            var normal = new Vector3f(random.nextFloat() - 0.5f, random.nextFloat() - 0.5f, random.nextFloat() - 0.5f);
            normal.normalize();
            var plane = Plane3D.fromPointAndNormal(new Point3f(random.nextFloat() * WORLD, random.nextFloat() * WORLD,
                                                               random.nextFloat() * WORLD), normal);

            var order = index.getPlaneTraversalOrder(plane).toList();

            assertEquals(occupied.size(), order.size(), "every occupied prism once");
            assertEquals(new java.util.HashSet<>(occupied), new java.util.HashSet<>(order));
            var last = 0.0;
            for (var key : order) {
                double x = 0, y = 0, z = 0;
                for (var vertex : PrismGeometry.getVertices(key)) {
                    x += vertex.x * WORLD / 6;
                    y += vertex.y * WORLD / 6;
                    z += vertex.z * WORLD / 6;
                }
                var distance = Math.abs(plane.a() * x + plane.b() * y + plane.c() * z + plane.d());
                assertTrue(distance >= last - 1e-4, "nearest first: " + distance + " after " + last);
                last = distance;
            }
        }
    }

    /** Points filed at levels 1 to 5. */
    private static Prism<LongEntityID, String> filled(Random random) {
        var index = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), WORLD, 21);
        for (int i = 0; i < 1500; i++) {
            var position = new Point3f(random.nextFloat() * WORLD * 0.999f, random.nextFloat() * WORLD * 0.999f,
                                       random.nextFloat() * WORLD * 0.999f);
            index.insert(position, (byte) (1 + i % 5), "e" + i);
        }
        return index;
    }

    private static boolean holds(PrismKey key, Spatial.aabb box) {
        var v = PrismGeometry.getVertices(key);
        if (box.originZ() < v.get(0).z * WORLD || box.extentZ() > v.get(3).z * WORLD) {
            return false;
        }
        double ax = v.get(0).x * WORLD, ay = v.get(0).y * WORLD;
        double bx = v.get(1).x * WORLD - ax, by = v.get(1).y * WORLD - ay;
        double cx = v.get(2).x * WORLD - ax, cy = v.get(2).y * WORLD - ay;
        var det = bx * cy - by * cx;
        for (var x : new double[] { box.originX(), box.extentX() }) {
            for (var y : new double[] { box.originY(), box.extentY() }) {
                var s = ((x - ax) * cy - (y - ay) * cx) / det;
                var t = (bx * (y - ay) - by * (x - ax)) / det;
                if (s < -1e-6 || t < -1e-6 || s + t > 1 + 1e-6) {
                    return false;
                }
            }
        }
        return true;
    }
}
