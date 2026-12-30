/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 */
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.SpatialIndex.RayIntersection;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The distance a ray query reports for an entity without bounds, which the index treats as a sphere of radius
 * {@code POINT_HIT_RADIUS}, 0.1, about its position.
 */
public class ImprovedRaySphereTest {

    private static final float   HIT_RADIUS = 0.1f;
    private static final Point3f ORIGIN     = new Point3f(50, 50, 50);

    private static Vector3f unit(float x, float y, float z) {
        var v = new Vector3f(x, y, z);
        v.normalize();
        return v;
    }

    /** The point {@code distance} along the diagonal ray from the origin, then {@code aside} of it. */
    private static Point3f along(float distance, float aside) {
        var p = new Point3f(unit(1, 1, 1));
        p.scaleAdd(distance, p, ORIGIN);
        p.scaleAdd(aside, unit(1, -1, 0), p);
        return p;
    }

    private static List<RayIntersection<LongEntityID, String>> cast(Point3f target) {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
        octree.insert(target, (byte) 10, "target");
        return octree.rayIntersectAll(new Ray3D(ORIGIN, unit(1, 1, 1)));
    }

    @Test
    void testMultipleDistances() {
        // the ray runs through the center, so it enters the sphere one radius short of it
        for (float distance : new float[] { 100, 200, 300, 400, 500, 590 }) {
            var hits = cast(along(distance, 0));
            assertEquals(1, hits.size(), "at " + distance);
            assertEquals(distance - HIT_RADIUS, hits.getFirst().distance(), 1e-3f, "at " + distance);
        }
    }

    @Test
    void testImprovedRaySphereIntersection() {
        // half a radius aside, the ray enters sqrt(r^2 - (r/2)^2) short of the closest approach
        var hits = cast(along(300, HIT_RADIUS / 2));
        assertEquals(1, hits.size());
        assertEquals(300 - (float) Math.sqrt(0.75) * HIT_RADIUS, hits.getFirst().distance(), 1e-3f);
        // two radii aside, it misses
        assertEquals(List.of(), cast(along(300, 2 * HIT_RADIUS)));
    }
}
