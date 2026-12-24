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

import com.hellblazer.luciferase.esvt.core.ESVTData;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What a build keeps while it runs (Luciferase-r8jrw). The contour of a leaf is computed as the leaf is found and only
 * its value is kept; a build carries no state in the builder between calls, so one builder serves concurrent builds.
 */
@Timeout(600)
class ESVTBuilderBuildStateTest {

    @TempDir
    Path dir;

    private static boolean same(ESVTData a, ESVTData b) {
        if (a.nodeCount() != b.nodeCount() || !Arrays.equals(a.contours(), b.contours())) {
            return false;
        }
        for (int i = 0; i < a.nodeCount(); i++) {
            if (a.nodes()[i].getChildDescriptor() != b.nodes()[i].getChildDescriptor()
                || a.nodes()[i].getContourDescriptor() != b.nodes()[i].getContourDescriptor()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Two meshes built at once on one builder give what each gives alone. The triangles of the build in progress were
     * an instance field of the builder, so the second build's leaves took triangle indices of the first.
     */
    @Test
    void oneBuilderServesConcurrentBuildsOfDifferentMeshes() throws Exception {
        var a = ContourScenes.sphereMesh(40);
        var b = ContourScenes.tiltedCubeMesh(40);
        var alone = new ESVTBuilder();
        var expectA = alone.buildFromVoxels(a.voxels(), 5, a.grid(), null, a.triangles());
        var expectB = alone.buildFromVoxels(b.voxels(), 5, b.grid(), null, b.triangles());
        var shared = new ESVTBuilder();
        var pool = Executors.newFixedThreadPool(4);
        try {
            for (int round = 0; round < 3; round++) {
                var futures = new java.util.ArrayList<java.util.concurrent.Future<ESVTData>>();
                for (int i = 0; i < 4; i++) {
                    var scene = i % 2 == 0 ? a : b;
                    Callable<ESVTData> job = () -> shared.buildFromVoxels(scene.voxels(), 5, scene.grid(), null,
                                                                          scene.triangles());
                    futures.add(pool.submit(job));
                }
                for (int i = 0; i < 4; i++) {
                    assertTrue(same(i % 2 == 0 ? expectA : expectB, futures.get(i).get(120, TimeUnit.SECONDS)),
                               "round " + round + " build " + i + " differs from the same build alone");
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    /** A UV sphere as an OBJ: about 2,200 triangles, the size of the mesh the 256-grid build is measured on. */
    private Path sphereObj() throws Exception {
        int lat = 24, lon = 47;
        var sb = new StringBuilder();
        sb.append("v 0 1 0\n");
        for (int i = 1; i < lat; i++) {
            double phi = Math.PI * i / lat;
            for (int j = 0; j < lon; j++) {
                double theta = 2 * Math.PI * j / lon;
                sb.append(String.format(java.util.Locale.ROOT, "v %.6f %.6f %.6f%n", Math.sin(phi) * Math.cos(theta),
                                        Math.cos(phi), Math.sin(phi) * Math.sin(theta)));
            }
        }
        sb.append("v 0 -1 0\n");
        int south = 2 + (lat - 1) * lon;
        for (int j = 0; j < lon; j++) {
            sb.append("f 1 ").append(2 + j).append(' ').append(2 + (j + 1) % lon).append('\n');
        }
        for (int i = 0; i < lat - 2; i++) {
            for (int j = 0; j < lon; j++) {
                int p = 2 + i * lon + j, q = 2 + i * lon + (j + 1) % lon, r = p + lon, s = q + lon;
                sb.append("f ").append(p).append(' ').append(r).append(' ').append(q).append('\n');
                sb.append("f ").append(q).append(' ').append(r).append(' ').append(s).append('\n');
            }
        }
        for (int j = 0; j < lon; j++) {
            sb.append("f ").append(south).append(' ').append(2 + (lat - 2) * lon + (j + 1) % lon).append(' ')
              .append(2 + (lat - 2) * lon + j).append('\n');
        }
        var file = dir.resolve("sphere.obj");
        Files.writeString(file, sb.toString());
        return file;
    }

    /**
     * {@code esvt build --grid 256} of a 2,200-triangle sphere in a 1 GB heap. The build held a triangle list and a map
     * entry for every one of its 1.9 million leaves and allocated a polygon per triangle per leaf, which took the heap
     * past 1 GB. Assembling then kept several hash maps with an entry per node, about 1 GB live at 2.4 million nodes,
     * and the build ran out of memory once in 14 runs; the tree is now linked by reference, about 0.5 GB live
     * (Luciferase-8znoq.71). Tagged performance: a resource bound.
     */
    @Test
    @Tag("performance")
    void aGrid256SphereBuildsInAOneGigabyteHeap() throws Exception {
        var obj = sphereObj();
        var out = dir.resolve("sphere.esvt");
        var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var process = new ProcessBuilder(java, "-Xmx1g", "--enable-preview", "--add-modules", "jdk.incubator.vector",
                                         "-cp", System.getProperty("java.class.path"),
                                         "com.hellblazer.luciferase.esvt.app.ESVTCommandLine", "build", "--input",
                                         obj.toString(), "--output", out.toString(), "--grid", "256")
            .redirectErrorStream(true).redirectOutput(dir.resolve("build.log").toFile()).start();
        assertTrue(process.waitFor(300, TimeUnit.SECONDS), "the build did not finish in 300 seconds");
        var log = Files.readString(dir.resolve("build.log"));
        assertEquals(0, process.exitValue(), "the build failed in a 1 GB heap: " + log.substring(Math.max(0, log.length() - 2000)));
        assertTrue(Files.size(out) > 1_000_000, "the file holds the tree");
    }

    /**
     * A leaf the readers draw as another tetrahedron than the one its contour was computed against has the contour in
     * the wrong frame: the clip would drop rays that hit the surface. Such a leaf gets no contour and no clip stamp,
     * so the readers draw it as they draw a leaf with none. The rebuild of a builder tree agrees with the descent, so
     * the drawn geometry of every seventh voxel leaf is moved through the builder's test seam.
     */
    @Test
    void aLeafDrawnAsAnotherTetrahedronGetsNoContourAndNoStamp() throws Exception {
        var scene = ContourScenes.sphereMesh(40);
        var plain = new ESVTBuilder();
        var baseline = plain.buildFromVoxels(scene.voxels(), 5, scene.grid(), null, scene.triangles());
        assertEquals(0, plain.leavesDrawnElsewhere());
        var moved = new java.util.ArrayList<Integer>();
        var builder = new ESVTBuilder();
        builder.renderedGeometryHook = (rendered, voxelLeaf) -> {
            int seen = 0;
            for (int i = 0; i < rendered.length; i++) {
                if (voxelLeaf[i] && seen++ % 7 == 3) {
                    for (int v = 0; v < 12; v++) {
                        rendered[i][v] += 0.01f;
                    }
                    moved.add(i);
                }
            }
        };
        var data = builder.buildFromVoxels(scene.voxels(), 5, scene.grid(), null, scene.triangles());
        assertFalse(moved.isEmpty());
        assertEquals(moved.size(), builder.leavesDrawnElsewhere(), "the seam moved these leaves");
        assertEquals(baseline.nodeCount(), data.nodeCount());
        var movedSet = new java.util.HashSet<>(moved);
        int stampedBaseline = 0, movedAndStampedInBaseline = 0, stampedNow = 0;
        for (int i = 0; i < data.nodeCount(); i++) {
            boolean was = baseline.nodes()[i].hasContourClip();
            if (was) {
                stampedBaseline++;
            }
            if (movedSet.contains(i)) {
                if (was) {
                    movedAndStampedInBaseline++;
                }
                assertEquals(0, data.nodes()[i].getContourMask(), "node " + i + " is drawn elsewhere and has no contour");
                assertFalse(data.nodes()[i].hasContourClip(), "node " + i + " is drawn elsewhere and has no stamp");
            } else {
                assertEquals(baseline.nodes()[i].getContourMask(), data.nodes()[i].getContourMask(), "node " + i);
                assertEquals(was, data.nodes()[i].hasContourClip(), "node " + i);
            }
            if (data.nodes()[i].hasContourClip()) {
                stampedNow++;
            }
        }
        assertTrue(movedAndStampedInBaseline > 0, "the moved leaves include contoured ones");
        assertEquals(stampedBaseline - movedAndStampedInBaseline, stampedNow);
    }
}
