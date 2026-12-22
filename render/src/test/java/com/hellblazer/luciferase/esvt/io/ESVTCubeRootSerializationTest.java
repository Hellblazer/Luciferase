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
package com.hellblazer.luciferase.esvt.io;

import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;
import com.hellblazer.luciferase.esvt.traversal.ESVTRay;
import com.hellblazer.luciferase.esvt.traversal.ESVTTraversal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A tree with a cube root (node 0 of type 6) survives both file formats, and a file of the older single-root form
 * still loads and reads as before (Luciferase-r8jrw). The header already stores {@code rootType}, so the format
 * needs no version change: a reader that sees 6 there and at node 0 reads the cube-root form, any other value the
 * single-root form.
 *
 * @author hal.hildebrand
 */
class ESVTCubeRootSerializationTest {

    @TempDir
    Path tempDir;

    /** Rays through the cube on a grid, from three sides; the hit flags and distances are the reader's result. */
    private static float[] castGrid(ESVTData data) {
        var tr = new ESVTTraversal();
        var out = new float[3 * 24 * 24];
        int n = 0;
        float[][] dirs = { { 0, 0, 1 }, { 1, 0, 0 }, { 0.3f, 0.8f, 0.5f } };
        for (var d : dirs) {
            float len = (float) Math.sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2]);
            for (int i = 0; i < 24; i++) {
                for (int j = 0; j < 24; j++) {
                    float a = (i + 0.5f) / 24, b = (j + 0.5f) / 24;
                    float ox = d[0] != 0 && d[1] == 0 ? -1 : a, oy = d[1] != 0 && d[0] != 0 ? a - 1 : b,
                          oz = d[2] != 0 && d[0] == 0 ? -1 : b;
                    var r = tr.castRay(new ESVTRay(ox, oy, oz, d[0] / len, d[1] / len, d[2] / len), data.nodes(),
                                       data.contours(), data.farPointers(), 0);
                    out[n++] = r.hit ? r.t : -1f;
                }
            }
        }
        return out;
    }

    private static ESVTData sphereTree() {
        return new ESVTBuilder().buildFromVoxels(ContourFixtures.sphere(32, 32, 32, 14f), 5, 64);
    }

    private void assertSame(ESVTData expected, ESVTData actual) {
        assertEquals(expected.rootType(), actual.rootType());
        assertEquals(expected.nodeCount(), actual.nodeCount());
        assertEquals(expected.maxDepth(), actual.maxDepth());
        assertEquals(expected.leafCount(), actual.leafCount());
        assertArrayEquals(expected.contours(), actual.contours());
        for (int i = 0; i < expected.nodeCount(); i++) {
            assertEquals(expected.nodes()[i].getTetType(), actual.nodes()[i].getTetType(), "type of node " + i);
            assertEquals(expected.nodes()[i].getChildMask(), actual.nodes()[i].getChildMask(), "child mask of node " + i);
            assertEquals(expected.nodes()[i].getLeafMask(), actual.nodes()[i].getLeafMask(), "leaf mask of node " + i);
        }
        assertArrayEquals(castGrid(expected), castGrid(actual), 0.0f, "the reader sees the same tree");
    }

    @Test
    void aCubeRootedTreeRoundTripsThroughTheFile() throws IOException {
        var data = sphereTree();
        assertEquals(ESVTNodeUnified.CUBE_ROOT_TYPE, data.rootType());
        var file = tempDir.resolve("cube.esvt");
        try (var ser = new ESVTSerializer()) {
            ser.serialize(data, file);
        }
        ESVTData loaded;
        try (var des = new ESVTDeserializer()) {
            loaded = des.deserialize(file);
        }
        assertEquals(ESVTNodeUnified.CUBE_ROOT_TYPE, loaded.root().getTetType());
        assertSame(data, loaded);
        // the grid has hits, or the comparison above proves nothing
        int hits = 0;
        for (float t : castGrid(loaded)) {
            if (t >= 0) {
                hits++;
            }
        }
        assertTrue(hits > 100, "hits in the grid: " + hits);
    }

    @Test
    void aCubeRootedTreeRoundTripsThroughTheCompressedFile() throws IOException {
        var data = sphereTree();
        var file = tempDir.resolve("cube.esvtz");
        try (var ser = new ESVTCompressedSerializer()) {
            ser.serialize(data, file);
        }
        ESVTData loaded;
        try (var des = new ESVTCompressedDeserializer()) {
            loaded = des.deserialize(file);
        }
        assertSame(data, loaded);
    }

    @Test
    void aSingleRootFileIsRefusedNotReadAsBefore() throws IOException {
        // The older form: node 0 is the type-0 root tetrahedron, rootType 0 in the header. Since the owner's decision of
        // 2026-12-22 the readers refuse it (it drew one sixth of the cube); ESVTOldLayoutRefusalTest covers every reader
        var data = ContourFixtures.leafWithContour(5, 0);
        assertEquals(0, data.rootType());
        var file = tempDir.resolve("single.esvt");
        try (var ser = new ESVTSerializer()) {
            ser.serialize(data, file);
        }
        try (var des = new ESVTDeserializer()) {
            var e = assertThrows(IOException.class, () -> des.deserialize(file));
            assertTrue(e.getMessage().contains("esvt build"), e.getMessage());
        }
    }
}
