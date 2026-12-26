// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.pyramid;

import com.hellblazer.luciferase.lucien.Plane3D;
import com.hellblazer.luciferase.lucien.Ray3D;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A ray or a plane through a stored position finds the entity there. A {@link PyramidIndex} files a position by cube, so
 * the pyramid or tetrahedron of a cell need not hold it. The oracle is the stored positions.
 *
 * @author hal.hildebrand
 */
class PyramidRayPlaneOracleTest {

    private static final float EXTENT = 2_097_000f;

    /**
     * Rays along the axes pass through a position exactly, anywhere in the domain. Oblique ones are aimed at positions
     * near the origin, where a ray in {@code float} passes within the entity radius of them.
     */
    @Test
    void aRayThroughAStoredPositionFindsItsEntity() {
        var missed = new ArrayList<String>();
        for (int seed = 0; seed < 8; seed++) {
            var random = new Random(seed);
            var index = new PyramidIndex<LongEntityID, String>(new SequentialLongIDGenerator());
            var axis = seed % 2 == 0;
            var extent = axis ? EXTENT : 100_000f;
            var entities = fill(index, random, extent);
            var ids = new ArrayList<>(entities.keySet());
            for (int q = 0; q < 150; q++) {
                var id = ids.get(random.nextInt(ids.size()));
                var p = entities.get(id);
                Point3f origin;
                var direction = new Vector3f();
                if (axis) {
                    // an exact unit direction: normalizing a long vector loses more than the entity radius
                    origin = new Point3f(q % 3 == 0 ? 0 : p.x, q % 3 == 1 ? 0 : p.y, q % 3 == 2 ? 0 : p.z);
                    direction.set(q % 3 == 0 ? 1 : 0, q % 3 == 1 ? 1 : 0, q % 3 == 2 ? 1 : 0);
                } else {
                    origin = point(random, extent);
                    direction.sub(p, origin);
                    if (direction.length() == 0 || Math.max(p.x, Math.max(p.y, p.z)) > extent) {
                        continue; // a position beyond the root cube is too far for an oblique ray in float
                    }
                }
                var ray = new Ray3D(origin, direction);

                var all = index.rayIntersectAll(ray).stream().anyMatch(h -> h.entityId().equals(id));
                var within = index.rayIntersectWithin(ray, 4_000_000).stream().anyMatch(h -> h.entityId().equals(id));

                if (!all || !within || index.rayIntersectFirst(ray).isEmpty()) {
                    missed.add(p + " from " + origin);
                }
            }
        }
        assertEquals(0, missed.size(), () -> missed.size() + " missed, first " + missed.getFirst());
    }

    @Test
    void aPlaneThroughAStoredPositionFindsItsEntity() {
        var missed = new ArrayList<String>();
        for (int seed = 0; seed < 4; seed++) {
            var random = new Random(100 + seed);
            var index = new PyramidIndex<LongEntityID, String>(new SequentialLongIDGenerator());
            var entities = fill(index, random, EXTENT);
            var ids = new ArrayList<>(entities.keySet());
            for (int q = 0; q < 60; q++) {
                var id = ids.get(random.nextInt(ids.size()));
                var p = entities.get(id);
                var normal = new Vector3f(random.nextFloat() - 0.5f, random.nextFloat() - 0.5f,
                                          random.nextFloat() - 0.5f);
                if (q % 3 == 0) {
                    normal.set(0, 0, 1);
                }
                var plane = Plane3D.fromPointAndNormal(p, normal);

                // the plane passes through p to float rounding, which at this scale is well under one unit
                if (index.planeIntersectAll(plane, 1).stream().noneMatch(h -> h.entityId().equals(id))) {
                    missed.add(p + " on " + plane);
                }
            }
        }
        assertEquals(0, missed.size(), () -> missed.size() + " missed, first " + missed.getFirst());
    }

    private static Map<LongEntityID, Point3f> fill(PyramidIndex<LongEntityID, String> index, Random random,
                                                   float extent) {
        var entities = new LinkedHashMap<LongEntityID, Point3f>();
        for (int i = 0; i < 150; i++) {
            var p = point(random, extent);
            entities.put(index.insert(p, (byte) (1 + random.nextInt(12)), "e"), p);
        }
        // beyond the root cube, and on a cell face
        for (var p : new Point3f[] { new Point3f(2_500_000, 1000, 1000), new Point3f(1 << 20, 1 << 19, 1 << 18) }) {
            entities.put(index.insert(p, (byte) 10, "e"), p);
        }
        return entities;
    }

    private static Point3f point(Random random, float extent) {
        return new Point3f(random.nextFloat() * extent, random.nextFloat() * extent, random.nextFloat() * extent);
    }
}
