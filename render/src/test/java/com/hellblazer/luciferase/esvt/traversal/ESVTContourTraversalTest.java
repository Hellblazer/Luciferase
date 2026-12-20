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
package com.hellblazer.luciferase.esvt.traversal;

import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTContour;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.vecmath.Vector3f;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The CPU reader against contours in the anchor frame (Luciferase-r8jrw).
 *
 * <p>The frame tests use a hand-built two-node structure so the leaf's geometry is exactly what the traversal
 * rebuilds: a type-0 root with one leaf child at a chosen Morton index. The plane has an oblique normal, (1,2,3),
 * and passes through the leaf's centroid; the expected hit comes from the plane written in world terms, from the
 * leaf's own vertices ({@link ContourFixtures#planeThroughCentroid}). The eight children have anchors that differ
 * on every axis, so a reader that leaves out the anchor on any one axis, or scales by the parent's size, puts the
 * plane in the wrong place for some child.
 */
class ESVTContourTraversalTest {

    /** Position quantum 0.75 normal units, normal length about 39, leaf 0.5 across: 0.005 world units, plus tilt. */
    private static final float TOLERANCE = 0.012f;

    private static final Vector3f OBLIQUE = new Vector3f(1, 2, 3);

    @ParameterizedTest(name = "leaf at Morton index {0}")
    @ValueSource(ints = { 0, 1, 2, 3, 4, 5, 6, 7 })
    void obliquePlaneIsMeasuredFromTheLeafAnchorInLeafSizeUnits(int morton) {
        var leaf = ContourFixtures.planeThroughCentroid(morton, OBLIQUE);
        assertEquals(0.5f, leaf.size(), 1e-6f, "a child of the root spans half the unit cube");
        var stats = ContourFixtures.assertRaysMeetPlane(leaf.contoured(), leaf.plain(), leaf.verts(), leaf.anchor(),
                                                        leaf.unitNormal(), leaf.offset(), TOLERANCE, true,
                                                        1000 + morton, 600);
        assertTrue(stats.refined() >= 40, "the test must exercise refinement, got " + stats.refined());
        assertTrue(stats.kept() >= 3, "the test must exercise crossings outside the leaf, got " + stats.kept());
    }

    @Test
    void theEightLeavesBetweenThemHaveANonZeroAnchorOnEveryAxis() {
        // Without this the frame test above could pass for a reader that drops one axis
        for (int axis = 0; axis < 3; axis++) {
            boolean nonZero = false;
            for (int morton = 0; morton < 8; morton++) {
                nonZero |= ContourFixtures.anchor(ContourFixtures.leafVertices(morton))[axis] > 0.1f;
            }
            assertTrue(nonZero, "no tested leaf has a non-zero anchor on axis " + axis);
        }
    }

    @Test
    void contourNormalOnTheHitFacesTheRayFromEitherSide() {
        var leaf = ContourFixtures.planeThroughCentroid(5, OBLIQUE);
        var stats = ContourFixtures.assertRaysMeetPlane(leaf.contoured(), leaf.plain(), leaf.verts(), leaf.anchor(),
                                                        leaf.unitNormal(), leaf.offset(), TOLERANCE, true, 7, 800);
        // The helper checks hit.normal . dir < 0 on every refined ray: both signs of n . dir must occur, or the
        // flip branch of the reader never runs
        assertTrue(stats.facingUp() >= 20, "rays from the normal's side: " + stats.facingUp());
        assertTrue(stats.facingDown() >= 20, "rays from the far side: " + stats.facingDown());
    }

    /**
     * A ray exactly perpendicular to the plane's normal, outside the slab, used to lose its hit: the readers
     * treated it as outside the contour. It keeps the entry hit now. The normal here has no z component, so a
     * direction (ny, -nx, 0) is perpendicular to it in exact float arithmetic.
     */
    @ParameterizedTest(name = "leaf at Morton index {0}")
    @ValueSource(ints = { 1, 3, 5, 7 })
    void aRayParallelToThePlaneKeepsItsHit(int morton) {
        var leaf = ContourFixtures.planeThroughCentroid(morton, new Vector3f(1, 2, 0));
        var decoded = ESVTContour.decodeNormal(leaf.contour());
        assertEquals(0f, decoded.z, "the fixture needs a normal with no z component");
        var traversal = new ESVTTraversal();
        var random = new Random(500 + morton);
        float halfSlab = 0.05f * leaf.size();
        int checked = 0;
        for (int i = 0; i < 300; i++) {
            float a = random.nextFloat(), b = random.nextFloat(), c = random.nextFloat(), d = random.nextFloat();
            float sum = a + b + c + d;
            var v = leaf.verts();
            var p = new float[3];
            for (int k = 0; k < 3; k++) {
                p[k] = (a * v[k] + b * v[3 + k] + c * v[6 + k] + d * v[9 + k]) / sum;
            }
            // Outside the slab on the plane's near side or far side, by more than the slab's half width
            if (Math.abs(leaf.distanceToPlane(p)) < halfSlab + 0.02f) {
                continue;
            }
            // Not normalised: the dot with the decoded normal is exactly zero, as the readers' 1e-10 test needs
            float dx = decoded.y, dy = -decoded.x, dz = 0f;
            float k = 0.1f;
            var ray = new ESVTRay(p[0] - k * dx, p[1] - k * dy, p[2], dx, dy, dz);
            var plainHit = traversal.castRay(ray.copy(), leaf.plain().nodes(), null, null, 0);
            var hit = traversal.castRay(ray.copy(), leaf.contoured().nodes(), leaf.contoured().contours(), null, 0);
            assertTrue(plainHit.hit, "the ray crosses the plain leaf");
            assertTrue(hit.hit, "a contour must not remove the hit of a ray parallel to its plane");
            assertEquals(plainHit.t, hit.t, 1e-5f, "a parallel ray keeps the entry hit");
            checked++;
        }
        assertTrue(checked >= 30, "got " + checked);
    }

    /**
     * Over structures built from voxels, a contour never makes a ray miss that the plain structure hits. The
     * plain and contoured trees have the same nodes; only the contours differ. A contour cannot remove a hit by
     * construction (the reader refines to the plane or keeps the entry hit), so this is a check on the wiring.
     */
    @Test
    void contoursNeverTurnABuilderHitIntoAMiss() {
        var fx = new ContourFixtures(64);
        var scenes = new java.util.ArrayList<java.util.List<com.hellblazer.luciferase.geometry.Point3i>>();
        scenes.add(ContourFixtures.block(16, 48, 16, 48, 12, 30));
        scenes.add(ContourFixtures.sphere(32, 32, 32, 14f));
        var traversal = new ESVTTraversal();
        int hits = 0, moved = 0;
        for (var voxels : scenes) {
            var data = new ESVTBuilder().buildFromVoxels(voxels, 5, 64);
            assertTrue(data.hasContours());
            var random = new Random(2026);
            for (int i = 0; i < 3000; i++) {
                var origin = new float[] { 0.5f + 0.6f * (random.nextFloat() - 0.5f), 1.6f, 0.5f + 0.6f * (random.nextFloat() - 0.5f) };
                var target = new float[] { fx.unit(32) + (random.nextFloat() - 0.5f) * 0.3f, fx.unit(28) + (random.nextFloat() - 0.5f) * 0.2f,
                                           fx.unit(32) + (random.nextFloat() - 0.5f) * 0.3f };
                var dir = new Vector3f(target[0] - origin[0], target[1] - origin[1], target[2] - origin[2]);
                dir.normalize();
                var plain = traversal.castRay(new ESVTRay(origin[0], origin[1], origin[2], dir.x, dir.y, dir.z),
                                              data.nodes(), null, data.farPointers(), 0);
                var contoured = traversal.castRay(new ESVTRay(origin[0], origin[1], origin[2], dir.x, dir.y, dir.z),
                                                  data.nodes(), data.contours(), data.farPointers(), 0);
                if (plain.hit) {
                    hits++;
                    assertTrue(contoured.hit, "contour lost a hit at ray " + i);
                    if (Math.abs(contoured.t - plain.t) > 1e-5f) {
                        moved++;
                    }
                }
            }
        }
        assertTrue(hits > 100, "scene must be hit by many rays, got " + hits);
        assertTrue(moved > 0, "contours must change at least one hit, or this test checks nothing");
    }
}
