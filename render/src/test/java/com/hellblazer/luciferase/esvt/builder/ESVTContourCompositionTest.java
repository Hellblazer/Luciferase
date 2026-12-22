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
package com.hellblazer.luciferase.esvt.builder;

import com.hellblazer.luciferase.esvt.core.ESVTContour;
import com.hellblazer.luciferase.geometry.Point3i;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.vecmath.Vector3f;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The producer feeding a reader (Luciferase-r8jrw): on exact geometry, a contour the producer made from voxels of a
 * known slanted plane puts the reader's hits on that plane.
 *
 * <p>Each case is a root child whose cell is the cube the voxels fill: the leaf's rendered tetrahedron has the
 * cell's anchor and size, so the producer's cell frame and the reader's anchor frame are the same frame. The voxels
 * are a lattice of 0.02 spacing, every voxel centre on the lower side of the plane {@code (1,2,3) . (p - centroid) = 0}
 * through the centroid of the leaf, around the cell with a margin so that no voxel in the cell sits on the lattice
 * edge. The producer gets no caller normals, so the normal is its gradient estimate of a staircase surface. The
 * expected plane is the true one, not the producer's: the hits are judged against {@code (1,2,3)/sqrt(14)} and
 * the centroid, within a tolerance that covers the gradient's error and the encoding's.
 */
class ESVTContourCompositionTest {

    private static final float SPACING = 0.02f;
    private static final int POINTS = 35;
    private static final float RANGE = 1 << 21;

    /** Hits on the true plane: the staircase normal is within a few degrees, over a leaf 0.5 across. */
    private static final float TOLERANCE = 0.012f;

    @ParameterizedTest(name = "leaf at Morton index {0}")
    @ValueSource(ints = { 0, 1, 2, 3, 4, 5, 6, 7 })
    void producerContourPutsReaderHitsOnTheVoxelPlane(int morton) {
        var verts = ContourFixtures.leafVertices(morton);
        var anchor = ContourFixtures.anchor(verts);
        float size = ContourFixtures.size(verts);
        var centroid = ContourFixtures.centroid(verts);
        var trueNormal = new Vector3f(1, 2, 3);
        trueNormal.normalize();
        float offset = trueNormal.x * (centroid[0] - anchor[0]) + trueNormal.y * (centroid[1] - anchor[1])
                       + trueNormal.z * (centroid[2] - anchor[2]);

        // A lattice from 0.1 below the cell: voxel v is the box from origin + v * SPACING for one SPACING, so its centre
        // (the point the producer uses) is origin + (v + 0.5) * SPACING
        float scale = SPACING * RANGE;
        float[] origin = { anchor[0] - 0.1f, anchor[1] - 0.1f, anchor[2] - 0.1f };
        var voxels = new ArrayList<Point3i>();
        var inCell = new ArrayList<Integer>();
        for (int x = 0; x < POINTS; x++) {
            for (int y = 0; y < POINTS; y++) {
                for (int z = 0; z < POINTS; z++) {
                    float px = ((x + 0.5f) * scale + origin[0] * RANGE) / RANGE;
                    float py = ((y + 0.5f) * scale + origin[1] * RANGE) / RANGE;
                    float pz = ((z + 0.5f) * scale + origin[2] * RANGE) / RANGE;
                    float side = trueNormal.x * (px - centroid[0]) + trueNormal.y * (py - centroid[1])
                                 + trueNormal.z * (pz - centroid[2]);
                    if (side > 0) {
                        continue;
                    }
                    if (px >= anchor[0] - 1e-4f && px < anchor[0] + size - 1e-4f
                        && py >= anchor[1] - 1e-4f && py < anchor[1] + size - 1e-4f
                        && pz >= anchor[2] - 1e-4f && pz < anchor[2] + size - 1e-4f) {
                        inCell.add(voxels.size());
                    }
                    voxels.add(new Point3i(x, y, z));
                }
            }
        }
        var producer = new ESVTContourProducer(voxels, null, 0.1f, scale, origin[0] * RANGE, origin[1] * RANGE,
                                               origin[2] * RANGE);
        int contour = producer.contourFor(verts, anchor[0], anchor[1], anchor[2],
                                          inCell.stream().mapToInt(Integer::intValue).toArray());
        assertNotEquals(0, contour, "the plane crosses the leaf, so the producer must give it a contour");

        // The normal the producer chose is the plane's within a few degrees
        var chosen = ESVTContour.decodeNormal(contour);
        chosen.normalize();
        assertTrue(chosen.dot(trueNormal) > 0.995f, "producer normal " + chosen + " vs plane normal " + trueNormal);

        var stats = ContourFixtures.assertRaysMeetPlane(ContourFixtures.leafWithContour(morton, contour),
                                                        ContourFixtures.leafWithContour(morton, 0), verts, anchor,
                                                        trueNormal, offset, TOLERANCE, false, 3000 + morton, 600);
        assertTrue(stats.refined() >= 40, "the test must exercise refinement, got " + stats.refined());
    }
}
