// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.pyramid;

import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The frustum cull of a {@link PyramidIndex} against a scan of every entity. The expected set is computed from the
 * camera (depth and the two half angles), not from the frustum's planes.
 *
 * @author hal.hildebrand
 */
class PyramidFrustumCullOracleTest {

    private static final Vector3f UP = new Vector3f(0, 1, 0);

    /** A camera as {@link Frustum3D#createPerspective} takes it, with its own inside test. */
    private record Camera(Point3f eye, Point3f target, float fovy, float near, float far) {
        Frustum3D frustum() {
            return Frustum3D.createPerspective(eye, target, UP, fovy, 1.0f, near, far);
        }

        /**
         * How far inside the frustum {@code p} is, in domain units, smallest over the six faces; negative when it is
         * outside.
         */
        double insideBy(Point3f p) {
            var forward = new Vector3f(target.x - eye.x, target.y - eye.y, target.z - eye.z);
            forward.normalize();
            var right = new Vector3f();
            right.cross(forward, UP);
            right.normalize();
            var up = new Vector3f();
            up.cross(right, forward);
            up.normalize();
            var d = new Vector3f(p.x - eye.x, p.y - eye.y, p.z - eye.z);
            double depth = d.dot(forward);
            double half = depth * Math.tan(fovy / 2);
            return Math.min(Math.min(depth - near, far - depth),
                            Math.min(half - Math.abs(d.dot(right)), half - Math.abs(d.dot(up))));
        }
    }

    @Test
    void aPointLookedAtIsVisible() {
        var index = new PyramidIndex<LongEntityID, String>(new SequentialLongIDGenerator());
        var point = new Point3f(1000, 1000, 1000);
        var id = index.insert(point, (byte) 10, "p");
        var camera = new Camera(new Point3f(1000, 1000, 100_000), point, (float) Math.toRadians(30), 10, 200_000);

        assertTrue(camera.insideBy(point) > 0, "the camera sees the point");
        assertEquals(Set.of(id), new TreeSet<>(index.frustumCullVisible(camera.frustum())));
        assertEquals(Set.of(id), index.frustumCullVisible(camera.frustum(), camera.eye())
                                      .stream()
                                      .map(hit -> hit.entityId())
                                      .collect(Collectors.toSet()));
    }

    /** Levels 1 to 12: level 1 and 2 positions include the tetrahedral cells the pyramid tree has there. */
    @Test
    void everyCullEqualsAScanOfTheEntities() {
        var wrong = new ArrayList<String>();
        var expectedInAll = 0;
        for (int seed = 0; seed < 8; seed++) {
            var random = new Random(seed);
            var index = new PyramidIndex<LongEntityID, String>(new SequentialLongIDGenerator());
            Map<LongEntityID, Point3f> entities = new LinkedHashMap<>();
            for (int i = 0; i < 200; i++) {
                var p = point(random, 2_097_000f);
                entities.put(index.insert(p, (byte) (1 + random.nextInt(12)), "e"), p);
            }
            for (int q = 0; q < 25; q++) {
                var camera = new Camera(point(random, 2_097_000f), point(random, 2_097_000f),
                                        (float) Math.toRadians(20 + random.nextInt(60)), 1, 5_000_000);
                var visible = new TreeSet<>(index.frustumCullVisible(camera.frustum()));
                var visibleWithCamera = index.frustumCullVisible(camera.frustum(), camera.eye())
                                             .stream()
                                             .map(hit -> hit.entityId())
                                             .collect(Collectors.toCollection(TreeSet::new));
                for (var entry : entities.entrySet()) {
                    var inside = camera.insideBy(entry.getValue());
                    if (Math.abs(inside) < 1) {
                        continue; // on a face, to within the planes' float arithmetic
                    }
                    var expected = inside > 0;
                    expectedInAll += expected ? 1 : 0;
                    if (visible.contains(entry.getKey()) != expected
                    || visibleWithCamera.contains(entry.getKey()) != expected) {
                        wrong.add("seed " + seed + " query " + q + " " + entry.getValue() + " expected " + expected);
                    }
                }
            }
        }
        assertTrue(expectedInAll > 500, "the frustums hold too few entities to show anything: " + expectedInAll);
        assertEquals(0, wrong.size(), () -> wrong.size() + " wrong, first " + wrong.getFirst());
    }

    private static Point3f point(Random random, float extent) {
        return new Point3f(random.nextFloat() * extent, random.nextFloat() * extent, random.nextFloat() * extent);
    }

    /** A position beyond the root cube is filed in a cell neither root pyramid owns, and is culled like any other. */
    @Test
    void aPointInACellNoRootPyramidOwnsIsVisible() {
        var index = new PyramidIndex<LongEntityID, String>(new SequentialLongIDGenerator());
        var point = new Point3f(2_500_000, 1000, 1000);
        var id = index.insert(point, (byte) 10, "p");
        var camera = new Camera(new Point3f(2_500_000, 1000, 100_000), point, (float) Math.toRadians(30), 10, 200_000);

        assertTrue(camera.insideBy(point) > 0, "the camera sees the point");
        assertEquals(Set.of(id), new TreeSet<>(index.frustumCullVisible(camera.frustum())));
    }
}
