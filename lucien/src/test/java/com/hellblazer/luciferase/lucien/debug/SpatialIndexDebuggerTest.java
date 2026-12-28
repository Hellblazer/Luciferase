// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.debug;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.vecmath.Point3f;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The OBJ export of {@link SpatialIndexDebugger}: a vertex at each node's cell, an edge to each of its children and the
 * cell's box.
 */
class SpatialIndexDebuggerTest {

    @TempDir
    Path dir;

    @Test
    void exportJoinsEachNodeToItsOwnChildren() throws IOException {
        var octree = new Octree<LongEntityID, String>(new SequentialLongIDGenerator(), 1000, (byte) 21);
        // two cells of level 10 (2048 wide), two children of the first and one of the second
        octree.insert(new Point3f(1, 1, 1), (byte) 10, "first");
        octree.insert(new Point3f(3000, 1, 1), (byte) 10, "second");
        octree.insert(new Point3f(1500, 1, 1), (byte) 11, "first, +x");
        octree.insert(new Point3f(1, 1500, 1), (byte) 11, "first, +y");
        octree.insert(new Point3f(2100, 1, 1), (byte) 11, "second, origin");

        var file = dir.resolve("octree.obj");
        new SpatialIndexDebugger<>(octree).exportToObj(file.toString());
        var lines = Files.readAllLines(file);

        assertEquals(Set.of("1024 1024 1024 -> 1536 512 512", "1024 1024 1024 -> 512 1536 512",
                            "3072 1024 1024 -> 2560 512 512"), edges(lines));
        assertEquals(5 + 5 * 8, lines.stream().filter(line -> line.startsWith("v ")).count(), "centres and boxes");
        assertEquals(3 + 5 * 12, lines.stream().filter(line -> line.startsWith("l ")).count(), "children and boxes");
    }

    @Test
    void exportPlacesATetrahedronAtItsCentroid() throws IOException {
        var tetree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator(), 1000, (byte) 21);
        // the six tetrahedra of the level-10 cube at the origin, one entity at each one's centroid
        var expected = new HashSet<String>();
        for (var type = 0; type < 6; type++) {
            var cell = new Tet(0, 0, 0, (byte) 10, (byte) type);
            var centroid = new Point3f();
            for (var vertex : cell.coordinates()) {
                centroid.add(new Point3f(vertex.x, vertex.y, vertex.z));
            }
            centroid.scale(0.25f);
            tetree.insert(centroid, (byte) 10, "type " + type);
            expected.add(String.format("v %.6f %.6f %.6f", centroid.x, centroid.y, centroid.z));
        }
        assertEquals(6, tetree.nodeCount());
        assertEquals(6, expected.size(), "six distinct centroids");

        var file = dir.resolve("tetree.obj");
        new SpatialIndexDebugger<>(tetree).exportToObj(file.toString());
        var vertices = Files.readAllLines(file).stream().filter(line -> line.startsWith("v ")).limit(6).toList();

        assertEquals(expected, new HashSet<>(vertices));
    }

    @Test
    void exportOfKeysItCannotPlaceFailsAndWritesNothing() {
        var prism = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), 100.0f, 10);
        prism.insert(new Point3f(10, 5, 10), (byte) 3, "one");
        var file = dir.resolve("prism.obj");

        assertThrows(UnsupportedOperationException.class,
                     () -> new SpatialIndexDebugger<>(prism).exportToObj(file.toString()));
        assertFalse(Files.exists(file));
    }

    /** The parent-to-child lines, each as the two points it joins. */
    private static Set<String> edges(java.util.List<String> lines) {
        var points = new ArrayList<String>();
        for (var line : lines) {
            if (line.startsWith("v ")) {
                var parts = line.split(" ");
                points.add("%d %d %d".formatted(Math.round(Float.parseFloat(parts[1])),
                                                Math.round(Float.parseFloat(parts[2])),
                                                Math.round(Float.parseFloat(parts[3]))));
            }
        }
        var start = lines.indexOf("# Edges (Parent-Child Relationships)");
        var end = lines.indexOf("# Node Bounds (Wireframe Cubes)");
        return lines.subList(start + 1, Math.max(start + 1, end))
                    .stream()
                    .filter(line -> line.startsWith("l "))
                    .map(line -> line.split(" "))
                    .map(parts -> points.get(Integer.parseInt(parts[1]) - 1) + " -> "
                    + points.get(Integer.parseInt(parts[2]) - 1))
                    .collect(Collectors.toSet());
    }
}
