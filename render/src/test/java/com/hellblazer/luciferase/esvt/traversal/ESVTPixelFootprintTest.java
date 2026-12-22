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

import com.hellblazer.luciferase.esvt.builder.ContourScenes;
import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The reader's level-of-detail stop (Luciferase-r8jrw), which the shader shares behind FLAG_LOD_STOP: a node smaller than
 * the footprint of a pixel where the ray meets it is drawn as a leaf. It is off unless a footprint is set.
 */
public class ESVTPixelFootprintTest {

    private static final int SIZE = 32;

    /** A pinhole camera 3 from the centre looking at it, the field of view that fills the frame with the sphere; the angle of one pixel. */
    private static ESVTRay ray(int x, int y, float[] angleOut) {
        float[] eye = { 0.5f + 1.7f, 0.5f + 1.5f, 0.5f + 1.9f };
        double len = Math.sqrt(1.7 * 1.7 + 1.5 * 1.5 + 1.9 * 1.9);
        double[] f = { -1.7 / len, -1.5 / len, -1.9 / len };
        double[] right = { -f[2], 0, f[0] };            // forward x up (0,1,0) = (-f.z, 0, f.x)
        double rl = Math.hypot(right[0], right[2]);
        right = new double[] { right[0] / rl, 0, right[2] / rl };
        double[] up = { right[1] * f[2] - right[2] * f[1], right[2] * f[0] - right[0] * f[2], right[0] * f[1] - right[1] * f[0] };
        double tanHalf = 0.7 / len;
        double[] a = direction(f, right, up, tanHalf, x, y);
        double[] b = direction(f, right, up, tanHalf, x + 1, y);
        angleOut[0] = (float) Math.sqrt((a[0] - b[0]) * (a[0] - b[0]) + (a[1] - b[1]) * (a[1] - b[1]) + (a[2] - b[2]) * (a[2] - b[2]));
        return new ESVTRay(eye[0], eye[1], eye[2], (float) a[0], (float) a[1], (float) a[2]);
    }

    private static double[] direction(double[] f, double[] right, double[] up, double tanHalf, int x, int y) {
        double nx = (x + 0.5) / SIZE * 2 - 1, ny = (y + 0.5) / SIZE * 2 - 1;
        double[] d = new double[3];
        for (int k = 0; k < 3; k++) {
            d[k] = f[k] + nx * tanHalf * right[k] + ny * tanHalf * up[k];
        }
        double l = Math.sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2]);
        return new double[] { d[0] / l, d[1] / l, d[2] / l };
    }

    /**
     * The tree with a contour on every face of every interior node: four consecutive contours of the tree's own table, all
     * non-zero, are the slots of every interior node, which is clip-stamped, so that a reader which refines an interior
     * node's hit would find a slab on whatever face the ray enters by.
     */
    public static ESVTData withContoursOnInteriorNodes(ESVTData data) {
        int[] contours = data.contours();
        int slot = -1;
        for (int i = 0; i + 4 <= contours.length && slot < 0; i++) {
            if (contours[i] != 0 && contours[i + 1] != 0 && contours[i + 2] != 0 && contours[i + 3] != 0) {
                slot = i;
            }
        }
        assertTrue(slot >= 0, "the table holds four non-zero contours in a row");
        var nodes = new ESVTNodeUnified[data.nodes().length];
        int poisoned = 0;
        for (int i = 0; i < nodes.length; i++) {
            var node = data.nodes()[i];
            var copy = new ESVTNodeUnified(node.getChildDescriptor(), node.getContourDescriptor());
            if (node.getChildMask() != 0) {
                copy.setContourMask(0xF);
                copy.setContourPtr(slot);
                copy.setContourClip(true);
                poisoned++;
            }
            nodes[i] = copy;
        }
        assertTrue(poisoned > 10, "interior nodes with a contour: " + poisoned);
        return new ESVTData(nodes, data.contours(), data.farPointers(), data.rootType(), data.maxDepth(), data.leafCount(),
                            data.internalCount(), data.gridResolution(), data.leafVoxelCoords());
    }

    @Test
    void aFootprintStopVisitsFewerNodesAndNeverMovesAHitAwayAndTheDefaultIsNoStop() throws Exception {
        var scene = ContourScenes.sphereMesh(40);
        var data = new ESVTBuilder().buildFromVoxels(scene.voxels(), 6, scene.grid(), null, scene.triangles());
        var untouched = new ESVTTraversal();            // setPixelFootprint never called
        var zero = new ESVTTraversal();
        zero.setPixelFootprint(0, 0);
        var stop = new ESVTTraversal();
        var other = new ESVTTraversal();                // the same footprint on another instance, to see it is the setting that acts
        long untouchedVisits = 0, stopVisits = 0;
        int hits = 0, drawnEarlier = 0, differsFromUntouched = 0;
        var angle = new float[1];
        for (int y = 0; y < SIZE; y++) {
            for (int x = 0; x < SIZE; x++) {
                var r = ray(x, y, angle);
                var a = untouched.castRay(r, data.nodes(), data.contours(), data.farPointers(), 0);
                var b = zero.castRay(r, data.nodes(), data.contours(), data.farPointers(), 0);
                assertEquals(a.hit, b.hit, "a zero footprint is no stop");
                assertEquals(a.t, b.t, 0f, "a zero footprint is no stop");
                assertEquals(a.iterations, b.iterations, "a zero footprint is no stop");
                stop.setPixelFootprint(0, angle[0]);
                var c = stop.castRay(r, data.nodes(), data.contours(), data.farPointers(), 0);
                other.setPixelFootprint(0, angle[0]);
                assertEquals(c.t, other.castRay(r, data.nodes(), data.contours(), data.farPointers(), 0).t, 0f, "the stop is deterministic");
                untouchedVisits += a.iterations;
                stopVisits += c.iterations;
                if (c.hit != a.hit || c.iterations != a.iterations || (a.hit && c.t != a.t)) {
                    differsFromUntouched++;
                }
                if (a.hit && c.hit) {
                    hits++;
                    assertTrue(c.t <= a.t * (1 + 1e-5f), "a node is drawn at its entry, no later than the first leaf in it: " + c.t + " against " + a.t);
                    if (c.t < a.t - 1e-6f) {
                        drawnEarlier++;
                    }
                }
            }
        }
        System.out.printf("FOOTPRINT 32 px: visits %d against %d (%.1f%%), %d hits in both, %d drawn at a node's entry, %d rays differ%n",
                          stopVisits, untouchedVisits, 100.0 * stopVisits / untouchedVisits, hits, drawnEarlier, differsFromUntouched);
        assertTrue(hits > 100, "the view meets the sphere: " + hits);
        assertTrue(drawnEarlier > 20, "the stop is in play: " + drawnEarlier);
        assertTrue(differsFromUntouched > 100, "a positive footprint changes the traversal: " + differsFromUntouched);
        assertTrue(stopVisits < 0.8 * untouchedVisits, "the stop saves visits: " + stopVisits + " against " + untouchedVisits);
    }

    @Test
    void aNodeTheStopDrawsIsTheWholeTetrahedronWhateverItsDescriptorHolds() throws Exception {
        var scene = ContourScenes.sphereMesh(40);
        var data = new ESVTBuilder().buildFromVoxels(scene.voxels(), 6, scene.grid(), null, scene.triangles());
        var poisoned = withContoursOnInteriorNodes(data);
        var plain = new ESVTTraversal();
        var other = new ESVTTraversal();
        var angle = new float[1];
        int compared = 0, drawn = 0;
        for (int y = 0; y < SIZE; y++) {
            for (int x = 0; x < SIZE; x++) {
                var r = ray(x, y, angle);
                plain.setPixelFootprint(0, angle[0]);
                other.setPixelFootprint(0, angle[0]);
                var a = plain.castRay(r, data.nodes(), data.contours(), data.farPointers(), 0);
                var b = other.castRay(r, poisoned.nodes(), poisoned.contours(), poisoned.farPointers(), 0);
                assertEquals(a.hit, b.hit, "a contour on an interior node does not change the hit at " + x + "," + y);
                assertEquals(a.t, b.t, 0f, "a contour on an interior node does not change the distance at " + x + "," + y);
                compared++;
                drawn += a.hit ? 1 : 0;
            }
        }
        // without the stop the interior nodes are descended into and their descriptors are not read
        var full = new ESVTTraversal();
        for (int y = 0; y < SIZE; y++) {
            for (int x = 0; x < SIZE; x++) {
                var r = ray(x, y, angle);
                var a = full.castRay(r, data.nodes(), data.contours(), data.farPointers(), 0);
                var b = full.castRay(r, poisoned.nodes(), poisoned.contours(), poisoned.farPointers(), 0);
                assertEquals(a.hit, b.hit);
                assertEquals(a.t, b.t, 0f);
            }
        }
        assertEquals(SIZE * SIZE, compared);
        assertTrue(drawn > 100, "the view meets the sphere: " + drawn);
    }

    @Test
    void aNegativeFootprintIsRefused() {
        var reader = new ESVTTraversal();
        assertThrows(IllegalArgumentException.class, () -> reader.setPixelFootprint(-1, 0));
        assertThrows(IllegalArgumentException.class, () -> reader.setPixelFootprint(0, -1));
    }
}
