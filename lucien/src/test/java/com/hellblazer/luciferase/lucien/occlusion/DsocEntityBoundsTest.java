/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.occlusion;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.Frustum3D;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An entity whose position is in the index's positive domain can have a box that reaches below zero: the 0.1 box the
 * DSOC path puts around an entity with no explicit bounds, or explicit bounds that cross an axis. The frustum test on
 * that box used to throw {@code IllegalArgumentException: All coordinates must be positive}
 * ({@code Frustum3D.intersectsAABB}, called from {@code DsocController.frustumCullVisibleWithDSOC} and from
 * {@code Culler.frustumAABBIntersection}). Luciferase-8znoq.71.
 * <p>
 * The scene has one entity with a negative-minimum box and 60 others whose boxes are all positive, so the one entity
 * is the only thing that can throw.
 *
 * @author hal.hildebrand
 */
class DsocEntityBoundsTest {

    private static final LongEntityID NEAR_ORIGIN = new LongEntityID(1_000);

    /** One index type: how to build it, the scale of its domain, and the level to insert at. */
    private record Kind(String name, Supplier<AbstractSpatialIndex<?, LongEntityID, String>> factory, float scale,
                        byte level) {
    }

    private static final Kind[] KINDS = {
    new Kind("Octree", () -> new Octree<>(new SequentialLongIDGenerator()), 1000f, (byte) 14),
    new Kind("Tetree", () -> new Tetree<>(new SequentialLongIDGenerator()), 1000f, (byte) 14),
    new Kind("Prism", () -> new Prism<>(new SequentialLongIDGenerator(), 1.0f, 21), 1f, (byte) 10) };

    private static Frustum3D wideFrustum(float s) {
        return Frustum3D.createPerspective(new Point3f(0.5f * s, 0.5f * s, -1 * s),
                                           new Point3f(0.5f * s, 0.5f * s, 0.5f * s), new Vector3f(0, 1, 0),
                                           (float) Math.toRadians(90.0), 1.0f, 0.1f * s, 10.0f * s);
    }

    /** 60 entities with positive boxes, inside the Prism's y &lt;= x triangle. */
    private static void fillers(AbstractSpatialIndex<?, LongEntityID, String> index, Kind kind) {
        for (int i = 0; i < 60; i++) {
            float x = (0.4f + 0.05f * (i % 10)) * kind.scale;
            float y = (0.2f + 0.02f * (i / 10)) * kind.scale;
            float z = (0.3f + 0.05f * (i % 7)) * kind.scale;
            var pos = new Point3f(x, y, z);
            var half = 0.01f * kind.scale;
            index.insert(new LongEntityID(i), pos, kind.level, "f" + i, new EntityBounds(pos, half, half, half));
        }
    }

    /** The camera of {@link #wideFrustum} as the row-major matrices the Z-buffer reads. */
    private static void camera(AbstractSpatialIndex<?, LongEntityID, String> index, float s) {
        var eye = new Point3f(0.5f * s, 0.5f * s, -1 * s);
        index.updateCamera(DsocOcclusionScene.viewMatrix(eye, new Point3f(0.5f * s, 0.5f * s, 0.5f * s)),
                           DsocOcclusionScene.perspective(90f, 1f, 0.1f * s, 10f * s), eye);
    }

    private static DSOCConfiguration config() {
        return DSOCConfiguration.defaultConfig().withEnabled(true).withEnableHierarchicalOcclusion(true)
                                .withMinOccluderVolume(10.0f);
    }

    @Test
    void entityWithNoBoundsNearTheOriginIsCulledByTheDsocPath() {
        for (var kind : KINDS) {
            var index = kind.factory.get();
            fillers(index, kind);
            // 0.05 from the origin: the DSOC path's 0.1 box around it reaches x = -0.05 and y = -0.08.
            index.insert(NEAR_ORIGIN, new Point3f(0.05f, 0.02f, 0.5f * kind.scale), kind.level, "near-origin");
            index.enableDSOC(config(), 256, 256);
            index.forceZBufferActivation();
            camera(index, kind.scale);

            var frustum = wideFrustum(kind.scale);
            var camera = new Point3f(0.5f * kind.scale, 0.5f * kind.scale, -1 * kind.scale);
            var visible = index.frustumCullVisible(frustum, camera);
            assertTrue(((Number) index.getDSOCStatistics().get("dsocFrameCount")).longValue() > 0,
                       kind.name + ": the cull took the occlusion path");

            assertNotNull(visible, kind.name);
            assertTrue(visible.stream().anyMatch(v -> v.entityId().equals(NEAR_ORIGIN)),
                       kind.name + ": the entity near the origin is inside the frustum and must be in the result");
            assertTrue(visible.size() <= 61, kind.name);
        }
    }

    @Test
    void entityWithExplicitBoundsCrossingZeroIsCulledWithAndWithoutDsoc() {
        for (var kind : KINDS) {
            var index = kind.factory.get();
            fillers(index, kind);
            var pos = new Point3f(0.05f, 0.02f, 0.5f * kind.scale);
            // Explicit bounds, min = (-0.5, -0.5, ...): the same hazard on the standard path, with a box the entity
            // chose, not one the DSOC path made up.
            index.insert(NEAR_ORIGIN, pos, kind.level, "near-origin",
                         new EntityBounds(new Point3f(-0.5f, -0.5f, pos.z - 0.5f),
                                          new Point3f(0.6f, 0.6f, pos.z + 0.5f)));

            var frustum = wideFrustum(kind.scale);
            var camera = new Point3f(0.5f * kind.scale, 0.5f * kind.scale, -1 * kind.scale);

            var standard = index.frustumCullVisible(frustum, camera);
            assertTrue(standard.stream().anyMatch(v -> v.entityId().equals(NEAR_ORIGIN)),
                       kind.name + " standard path: the entity is inside the frustum");

            index.enableDSOC(config(), 256, 256);
            index.forceZBufferActivation();
            camera(index, kind.scale);
            var dsoc = index.frustumCullVisible(frustum, camera);
            assertTrue(((Number) index.getDSOCStatistics().get("dsocFrameCount")).longValue() > 0,
                       kind.name + ": the cull took the occlusion path");
            assertTrue(dsoc.stream().anyMatch(v -> v.entityId().equals(NEAR_ORIGIN)),
                       kind.name + " DSOC path: the entity is inside the frustum");
        }
    }

    @Test
    void frustumTestsOnEntityBoundsAcceptANegativeMinimumAndStillHonorTheFrustum() {
        var s = 1000f;
        var frustum = wideFrustum(s);
        var crossing = new EntityBounds(new Point3f(-5f, 495f, 495f), new Point3f(5f, 505f, 505f));
        assertTrue(frustum.intersects(crossing), "a box crossing x = 0 inside the frustum intersects it");
        // A box wholly behind the camera, still with a negative minimum, is rejected: negative is not accepted
        // for being negative.
        var behind = new EntityBounds(new Point3f(-5f, 495f, -9000f), new Point3f(5f, 505f, -8990f));
        assertTrue(!frustum.intersects(behind), "a box behind the camera is outside the frustum");
        assertTrue(!frustum.contains(behind));
        assertTrue(frustum.contains(crossing), "a box crossing x = 0 that lies wholly inside the frustum is contained");
        // Partly outside: reaches past the frustum's right side at the depth of the box (2000 at z = 500).
        var partly = new Point3f[] { new Point3f(1900f, 495f, 495f), new Point3f(2100f, 505f, 505f) };
        var half = new EntityBounds(partly[0], partly[1]);
        assertTrue(frustum.intersects(half), "a box that reaches past a side of the frustum still intersects it");
        assertTrue(!frustum.contains(half), "and is not contained");
    }
}
