/*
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
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import javax.vecmath.Point3f;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The occlusion cull walks the index's nodes in the order {@code getFrustumTraversalOrder} gives and renders the
 * occluders it meets into its Z-buffer as it goes, so an entity can be culled only by occluders walked before it. The
 * walk must therefore go nearest node first, on every index type (Luciferase-8znoq.71: Prism's walk was in key order).
 *
 * @author hal.hildebrand
 */
class DsocTraversalOrderTest {

    static Stream<org.junit.jupiter.params.provider.Arguments> kindsAndProfiles() {
        return DsocOcclusionCorrectnessTest.kinds().flatMap(
        k -> Stream.of(DsocOcclusionScene.Profile.SLABS, DsocOcclusionScene.Profile.AROUND)
                   .map(p -> org.junit.jupiter.params.provider.Arguments.of(k, p)));
    }

    @SuppressWarnings({ "unchecked", "rawtypes" })
    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("kindsAndProfiles")
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void theWalkGoesNearestNodeFirst(DsocOcclusionScene.Kind kind, DsocOcclusionScene.Profile profile)
    throws Exception {
        var rig = profile == DsocOcclusionScene.Profile.AROUND ? DsocOcclusionScene.Rig.INSIDE
                                                               : DsocOcclusionScene.Rig.ORBIT;
        var scene = new DsocOcclusionScene(kind, 600, 14, 20_261_222L, profile, rig);
        for (float phase : new float[] { 0f, 7.5f, 15f }) {
            scene.setCamera(phase);
            AbstractSpatialIndex index = scene.index;
            Method order = AbstractSpatialIndex.class.getDeclaredMethod("getFrustumTraversalOrder",
                                                                       com.hellblazer.luciferase.lucien.Frustum3D.class,
                                                                       Point3f.class);
            Method distance = AbstractSpatialIndex.class.getDeclaredMethod("estimateNodeDistance",
                                                                          com.hellblazer.luciferase.lucien.SpatialKey.class,
                                                                          Point3f.class);
            order.setAccessible(true);
            distance.setAccessible(true);
            List<Object> walk = ((Stream<Object>) order.invoke(index, scene.frustum, scene.eye)).collect(Collectors.toList());
            assertTrue(walk.size() >= 5, kind + " phase " + phase + ": the walk has nodes: " + walk.size());
            float previous = -1f;
            int first = -1;
            for (int i = 0; i < walk.size(); i++) {
                float d = (Float) distance.invoke(index, walk.get(i), scene.eye);
                if (d < previous && first < 0) {
                    first = i;
                }
                previous = Math.max(previous, d);
            }
            assertTrue(first < 0, kind + " phase " + phase + ": the walk is nearest first; node " + first + " of "
                                  + walk.size() + " is nearer than one before it");
        }
    }
}
