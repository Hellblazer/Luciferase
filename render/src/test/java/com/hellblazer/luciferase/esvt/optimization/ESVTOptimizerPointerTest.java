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
package com.hellblazer.luciferase.esvt.optimization;

import com.hellblazer.luciferase.esvt.app.ESVTCommandLine;
import com.hellblazer.luciferase.esvt.app.ESVTOptimizeMode;
import com.hellblazer.luciferase.esvt.builder.ContourFixtures;
import com.hellblazer.luciferase.esvt.builder.ESVTBuilder;
import com.hellblazer.luciferase.esvt.core.ESVTData;
import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;
import com.hellblazer.luciferase.esvt.io.ESVTDeserializer;
import com.hellblazer.luciferase.esvt.io.ESVTSerializer;
import com.hellblazer.luciferase.esvt.traversal.ESVTChildGeometry;
import com.hellblazer.luciferase.esvt.traversal.ESVTRay;
import com.hellblazer.luciferase.esvt.traversal.ESVTTraversal;
import com.hellblazer.luciferase.esvt.validation.ESVTStructureValidator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.TreeMap;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A tree that has been through an optimizer casts the rays it cast before, with every side array on the right node
 * (Luciferase-r8jrw). The memory and coalescing optimizers reorder nodes; before this they did not rewrite child
 * pointers, so a reordered tree could not be traversed (944 hits of a 48 x 48 grid on a 2032-node block became 0).
 *
 * <p>Each optimizer, and the whole pipeline, runs on three voxel-built trees (a sphere, a block and a block big enough
 * to need far pointers) and its output is held to: the CPU reader's hit, t, point, tetrahedron type, child slot,
 * entry and exit face, depth and normal on every ray of a grid from four cameras; a strict
 * {@link ESVTStructureValidator} pass; the set of leaf tetrahedra rebuilt from node 0, each with its contour and its
 * voxel; and the same rays after a serialization round trip. The ray grids have a floor of hits, so a tree that
 * everything misses cannot pass.
 */
@Timeout(300)
class ESVTOptimizerPointerTest {

    private static final int RAYS_ACROSS = 48;
    private static final float FOV_DEGREES = 40.0f;
    private static final float[][] CAMERAS = { { 1.25f, 1.15f, 1.05f }, { -0.8f, 0.45f, 0.9f },
                                               { 0.55f, -0.8f, 0.35f }, { 0.3f, 0.7f, -0.9f } };

    /** A scene: a name and its tree. */
    private record Scene(String name, ESVTData data) {}

    private static Scene sphere;
    private static Scene block;
    private static Scene large;

    @TempDir
    Path dir;

    @BeforeAll
    static void buildScenes() {
        sphere = new Scene("sphere", new ESVTBuilder().buildFromVoxels(ContourFixtures.sphere(32, 32, 32, 14f), 5, 64));
        block = new Scene("block", new ESVTBuilder().buildFromVoxels(ContourFixtures.block(16, 48, 16, 48, 12, 30), 5, 64));
        // a solid sphere of radius 20 voxels (33,000 voxels): a tree of this size needs far pointers (ESVTBuilderLargeModelTest)
        large = new Scene("large", new ESVTBuilder(ESVTBuilder.NO_CONTOURS).buildFromVoxels(
            ContourFixtures.sphere(32, 32, 32, 20f), 6, 64));
    }

    private static List<Scene> scenes() {
        return List.of(sphere, block, large);
    }

    /** The optimizers under test, by name, each as a function of the tree. */
    private static Map<String, UnaryOperator<ESVTData>> optimizers() {
        var memory = new ESVTMemoryOptimizer();
        var coalescing = new ESVTCoalescingOptimizer();
        var bandwidth = new ESVTBandwidthOptimizer();
        var traversal = new ESVTTraversalOptimizer();
        var pipeline = ESVTOptimizationPipeline.createDefaultPipeline();
        var map = new LinkedHashMap<String, UnaryOperator<ESVTData>>();
        map.put("memory", memory::optimizeMemoryLayout);
        map.put("memory breadth-first", memory::optimizeBreadthFirst);
        map.put("coalescing", coalescing::optimizeForCoalescing);
        map.put("bandwidth", bandwidth::optimize);
        map.put("traversal", traversal::optimize);
        map.put("pipeline", d -> pipeline.optimize(d).optimizedData());
        return map;
    }

    // ---------------------------------------------------------------- rays

    /** Rays of a perspective camera at {@code camera} looking at the centre of the cube, as a grid. */
    private static List<float[]> rays(float[] camera) {
        float fx = 0.5f - camera[0], fy = 0.5f - camera[1], fz = 0.5f - camera[2];
        float fl = (float) Math.sqrt(fx * fx + fy * fy + fz * fz);
        fx /= fl;
        fy /= fl;
        fz /= fl;
        // right = forward x up, with up = +y
        float rx = fy * 0 - fz * 1, ry = fz * 0 - fx * 0, rz = fx * 1 - fy * 0;
        float rl = (float) Math.sqrt(rx * rx + ry * ry + rz * rz);
        rx /= rl;
        ry /= rl;
        rz /= rl;
        float ux = ry * fz - rz * fy, uy = rz * fx - rx * fz, uz = rx * fy - ry * fx;
        float half = (float) Math.tan(Math.toRadians(FOV_DEGREES / 2));
        var rays = new ArrayList<float[]>();
        for (int j = 0; j < RAYS_ACROSS; j++) {
            for (int i = 0; i < RAYS_ACROSS; i++) {
                float a = ((i + 0.5f) / RAYS_ACROSS * 2 - 1) * half;
                float b = ((j + 0.5f) / RAYS_ACROSS * 2 - 1) * half;
                float dx = fx + a * rx + b * ux, dy = fy + a * ry + b * uy, dz = fz + a * rz + b * uz;
                float dl = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
                rays.add(new float[] { camera[0], camera[1], camera[2], dx / dl, dy / dl, dz / dl });
            }
        }
        return rays;
    }

    /** What comparing a tree's rays against another's found. */
    private record RayComparison(int rays, int hits, int differing) {}

    private static com.hellblazer.luciferase.esvt.traversal.ESVTResult cast(ESVTTraversal traversal, ESVTData data,
                                                                            float[] r) {
        return traversal.castRay(new ESVTRay(r[0], r[1], r[2], r[3], r[4], r[5]), data.nodes(),
                                 data.hasContours() ? data.contours() : null, data.farPointers(), 0);
    }

    /**
     * Cast the rays of every camera at both trees and count the rays on which they differ: the hit flag, t, the hit
     * point, the type of the tetrahedron, the child slot, both faces, the depth and the normal. Node indices are left
     * out: a reordered tree has other indices.
     */
    private static RayComparison compare(ESVTData expected, ESVTData actual) {
        var a = new ESVTTraversal();
        var b = new ESVTTraversal();
        int rays = 0, hits = 0, differing = 0;
        for (var camera : CAMERAS) {
            for (var r : rays(camera)) {
                var x = cast(a, expected, r);
                var y = cast(b, actual, r);
                rays++;
                if (x.hit) {
                    hits++;
                }
                boolean same = x.hit == y.hit;
                if (same && x.hit) {
                    same = Float.compare(x.t, y.t) == 0 && Float.compare(x.x, y.x) == 0
                           && Float.compare(x.y, y.y) == 0 && Float.compare(x.z, y.z) == 0
                           && x.tetType == y.tetType && x.childIndex == y.childIndex && x.entryFace == y.entryFace
                           && x.exitFace == y.exitFace && x.scale == y.scale && Objects.equals(x.normal, y.normal);
                }
                if (!same) {
                    differing++;
                }
            }
        }
        return new RayComparison(rays, hits, differing);
    }

    /** Hits of one camera, to hold a floor under each. */
    private static int hits(ESVTData data, float[] camera) {
        var t = new ESVTTraversal();
        int hits = 0;
        for (var r : rays(camera)) {
            if (cast(t, data, r).hit) {
                hits++;
            }
        }
        return hits;
    }

    // ---------------------------------------------------------------- structure

    private static void assertValid(String what, ESVTData data) {
        var result = new ESVTStructureValidator(ESVTStructureValidator.Config.strictConfig()).validate(data);
        assertTrue(result.valid() && result.errors().isEmpty(), what + ": validator found " + result.errors());
        assertEquals(0, result.invalidNodes() + result.pointerErrors() + result.typeErrors()
                        + result.countMismatches() + result.farPointerErrors() + result.contourErrors(), what);
    }

    /**
     * The leaf tetrahedra of the tree rebuilt from node 0 by Bey subdivision, as the readers do, each with the
     * contour values on its faces and its voxel. The key is the type and the four vertices.
     */
    private static Map<String, String> leafTetrahedra(ESVTData data) {
        var nodes = data.nodes();
        // The voxel of a leaf is indexed by the leaf's ordinal among the nodes that have no children, in node order
        var ordinal = new int[nodes.length];
        int next = 0;
        for (int i = 0; i < nodes.length; i++) {
            ordinal[i] = nodes[i].getChildMask() == 0 ? next++ : -1;
        }
        var leaves = new TreeMap<String, String>();
        var stack = new ArrayDeque<Object[]>();
        stack.push(new Object[] { 0, new float[12], (int) nodes[0].getTetType() });
        while (!stack.isEmpty()) {
            var item = stack.pop();
            int idx = (Integer) item[0];
            var verts = (float[]) item[1];
            int type = (Integer) item[2];
            var node = nodes[idx];
            for (int slot = 0; slot < 8; slot++) {
                if (!node.hasChild(slot)) {
                    continue;
                }
                int child = node.getChildIndex(slot, idx, data.farPointers());
                var childVerts = new float[12];
                ESVTChildGeometry.childVertices(verts, slot, type, childVerts);
                int childType = ESVTChildGeometry.childType(type, slot);
                if (node.isChildLeaf(slot)) {
                    var cn = nodes[child];
                    assertEquals(childType, cn.getTetType(), "a leaf's stored type is the one its parent derives");
                    var value = new StringBuilder("mask=" + cn.getContourMask() + " normal=" + cn.getNormalMask());
                    int ptr = cn.getContourPtr();
                    for (int face = 0; face < 4; face++) {
                        if (cn.hasContour(face)) {
                            value.append(" c").append(face).append('=')
                                 .append(data.contours()[ptr + Integer.bitCount(cn.getContourMask() & ((1 << face) - 1))]);
                        }
                    }
                    if (data.hasVoxelCoords()) {
                        int o = ordinal[child];
                        value.append(" voxel=").append(data.getLeafVoxelX(o)).append(',').append(data.getLeafVoxelY(o))
                             .append(',').append(data.getLeafVoxelZ(o));
                    }
                    var key = childType + java.util.Arrays.toString(childVerts);
                    assertNull(leaves.put(key, value.toString()), "two leaves at one tetrahedron: " + key);
                } else {
                    stack.push(new Object[] { child, childVerts, childType });
                }
            }
        }
        return leaves;
    }

    /**
     * The two arrays are one tree: walking both from node 0 in step, every pair of nodes agrees on everything but the
     * pointer, and every node is visited once.
     */
    private static void assertSameTree(ESVTData a, ESVTData b) {
        assertEquals(a.nodeCount(), b.nodeCount());
        var seen = new boolean[b.nodeCount()];
        var stack = new ArrayDeque<int[]>();
        stack.push(new int[] { 0, 0 });
        int visited = 0;
        while (!stack.isEmpty()) {
            var pair = stack.pop();
            var x = a.nodes()[pair[0]];
            var y = b.nodes()[pair[1]];
            assertFalse(seen[pair[1]], "node " + pair[1] + " reached twice");
            seen[pair[1]] = true;
            visited++;
            assertEquals(x.getChildMask(), y.getChildMask());
            assertEquals(x.getLeafMask(), y.getLeafMask());
            assertEquals(x.getContourDescriptor(), y.getContourDescriptor());
            for (int slot = 0; slot < 8; slot++) {
                if (x.hasChild(slot)) {
                    stack.push(new int[] { x.getChildIndex(slot, pair[0], a.farPointers()),
                                           y.getChildIndex(slot, pair[1], b.farPointers()) });
                }
            }
        }
        assertEquals(b.nodeCount(), visited, "every node is reached from node 0");
    }

    private static int movedNodes(ESVTData before, ESVTData after) {
        int moved = 0;
        for (int i = 0; i < before.nodeCount(); i++) {
            if (before.nodes()[i].getChildDescriptor() != after.nodes()[i].getChildDescriptor()
                || before.nodes()[i].getContourDescriptor() != after.nodes()[i].getContourDescriptor()) {
                moved++;
            }
        }
        return moved;
    }

    // ---------------------------------------------------------------- the scenes

    @Test
    void theScenesAreWhatTheTestsClaim() {
        for (var scene : scenes()) {
            var data = scene.data;
            assertEquals(ESVTNodeUnified.CUBE_ROOT_TYPE, data.nodes()[0].getTetType(), scene.name);
            assertValid(scene.name + " input", data);
            assertTrue(ESVTLayout.isTree(data), scene.name);
            assertTrue(data.hasVoxelCoords(), scene.name);
            for (var camera : CAMERAS) {
                int hits = hits(data, camera);
                assertTrue(hits >= 150, scene.name + " camera " + camera[0] + "," + camera[1] + "," + camera[2]
                                        + " has " + hits + " hits");
            }
        }
        assertTrue(sphere.data.hasContours() && block.data.hasContours(), "sphere and block carry contours");
        assertTrue(large.data.hasFarPointers(), "the large tree needs far pointers: " + large.data);
        System.out.printf("SCENES sphere %d nodes, block %d nodes, large %d nodes with %d far pointers%n",
                          sphere.data.nodeCount(), block.data.nodeCount(), large.data.nodeCount(),
                          large.data.farPointerCount());
    }

    @Test
    void everyOptimizerCastsTheSameRaysAsTheTreeItWasGiven() {
        for (var scene : scenes()) {
            for (var optimizer : optimizers().entrySet()) {
                var optimized = optimizer.getValue().apply(scene.data);
                var label = scene.name + " / " + optimizer.getKey();
                assertEquals(scene.data.nodeCount(), optimized.nodeCount(), label + ": node count");
                var result = compare(scene.data, optimized);
                System.out.printf("RAYS %s: %d rays, %d hits, %d differ; %d nodes changed of %d, %d far pointers (was %d)%n",
                                  label, result.rays, result.hits, result.differing, movedNodes(scene.data, optimized),
                                  scene.data.nodeCount(), optimized.farPointerCount(), scene.data.farPointerCount());
                assertEquals(0, result.differing, label + ": rays that differ");
                assertTrue(result.hits >= 4 * 150, label + ": only " + result.hits + " hits, the check would be vacuous");
                assertEquals(scene.data.leafCount(), optimized.leafCount(), label);
                assertEquals(scene.data.internalCount(), optimized.internalCount(), label);
            }
        }
    }

    @Test
    void everyOptimizerLeavesAValidTreeWithTheSameLeavesContoursAndVoxels() {
        for (var scene : scenes()) {
            var before = leafTetrahedra(scene.data);
            assertEquals(scene.data.leafCount(), before.size(), scene.name + ": leaves found from node 0");
            for (var optimizer : optimizers().entrySet()) {
                var optimized = optimizer.getValue().apply(scene.data);
                var label = scene.name + " / " + optimizer.getKey();
                assertValid(label, optimized);
                assertTrue(ESVTLayout.isTree(optimized), label);
                assertSameTree(scene.data, optimized);
                assertEquals(before, leafTetrahedra(optimized), label + ": leaf tetrahedra, contours and voxels");
                assertEquals(scene.data.contours().length, optimized.contours().length, label);
                assertEquals(scene.data.rootType(), optimized.rootType(), label);
                assertEquals(scene.data.nodes()[0].getTetType(), optimized.nodes()[0].getTetType(), label);
            }
        }
    }

    @Test
    void everyOptimizerSurvivesASerializationRoundTrip() throws Exception {
        for (var scene : scenes()) {
            for (var optimizer : optimizers().entrySet()) {
                var optimized = optimizer.getValue().apply(scene.data);
                var label = scene.name + " / " + optimizer.getKey();
                var file = dir.resolve(scene.name + "-" + optimizer.getKey().replace(' ', '-') + ".esvt");
                try (var serializer = new ESVTSerializer()) {
                    serializer.serialize(optimized, file);
                }
                ESVTData loaded;
                try (var deserializer = new ESVTDeserializer()) {
                    loaded = deserializer.deserialize(file);
                }
                assertEquals(0, compare(scene.data, loaded).differing, label + ": rays after the round trip");
                assertEquals(leafTetrahedra(optimized), leafTetrahedra(loaded), label + ": leaves after the round trip");
            }
        }
    }

    // ---------------------------------------------------------------- what the optimizers claim

    /** Blocks across a 64 byte line in the builder's layout: 793 of 1,003, 1,330 of 2,129, 15,147 of 18,679. */
    private static final Map<String, Integer> LINE_STRADDLE_BEFORE = Map.of("sphere", 793, "block", 1330, "large", 15147);
    /** The most the memory and the coalescing layout may leave across a line: observed 164/124, 0/30, 7,783/84. */
    private static final Map<String, int[]> LINE_STRADDLE_BOUND = Map.of("sphere", new int[] { 181, 137 },
                                                                         "block", new int[] { 5, 33 },
                                                                         "large", new int[] { 8560, 93 });

    @Test
    void memoryAndCoalescingMoveNodesAndLeaveFewerBlocksAcrossALineThanTheObservedBound() {
        var memory = new ESVTMemoryOptimizer();
        var coalescing = new ESVTCoalescingOptimizer();
        for (var scene : List.of(sphere, block, large)) {
            int before = memory.blocksSplitAcrossCacheLines(scene.data);
            var m = memory.optimizeMemoryLayout(scene.data);
            var c = coalescing.optimizeForCoalescing(scene.data);
            int afterMemory = memory.blocksSplitAcrossCacheLines(m);
            int afterCoalescing = memory.blocksSplitAcrossCacheLines(c);
            int blocks = scene.data.internalCount();
            System.out.printf("LINES %s: %d internal nodes (blocks); blocks across a 64 byte line: input %d, memory %d, "
                              + "coalescing %d; nodes whose descriptor changed: memory %d, coalescing %d; "
                              + "lines per warp of 32 level neighbours (64 byte): input %.3f, coalescing %.3f, memory %.3f%n",
                              scene.name,
                              blocks, before, afterMemory, afterCoalescing, movedNodes(scene.data, m),
                              movedNodes(scene.data, c), coalescing.meanWarpLines(scene.data),
                              coalescing.meanWarpLines(c), coalescing.meanWarpLines(m));
            assertTrue(before > 0, scene.name + ": the input has blocks across a line, or the property is vacuous");
            assertTrue(movedNodes(scene.data, m) > 0 && movedNodes(scene.data, c) > 0, scene.name + ": nodes moved");
            // A block no ready block can replace is placed across a line. Observed (2026-12-20) and the most each
            // layout may leave, the observed figure plus a margin of about a tenth: a change that leaves more
            // blocks across a line than this is a change to the layout, not noise.
            int[] bound = LINE_STRADDLE_BOUND.get(scene.name);
            assertEquals(LINE_STRADDLE_BEFORE.get(scene.name), before, scene.name + ": the builder's layout");
            assertTrue(afterMemory <= bound[0], scene.name + ": memory left " + afterMemory + " of " + blocks
                                                + ", most allowed " + bound[0]);
            assertTrue(afterCoalescing <= bound[1], scene.name + ": coalescing left " + afterCoalescing + " of "
                                                    + blocks + ", most allowed " + bound[1]);
        }
    }

    /**
     * A count over the array, not a ray measurement (that is {@link ESVTLineMeasureTest}): how many 64 byte lines 32
     * neighbouring nodes of a level lie in. Breadth-first order lowers it on a tree whose levels span many lines
     * (5.878 to 5.254 on the large sphere, 5.611 for depth first) and lowers it less on the small scenes
     * (6.059 to 5.393 and 6.030 to 5.854).
     */
    @Test
    void coalescingKeepsAWarpOfLevelNeighboursInFewerLinesOnAWideTree() {
        var coalescing = new ESVTCoalescingOptimizer();
        double input = coalescing.meanWarpLines(large.data);
        double breadthFirst = coalescing.meanWarpLines(coalescing.optimizeForCoalescing(large.data));
        double depthFirst = coalescing.meanWarpLines(new ESVTMemoryOptimizer().optimizeMemoryLayout(large.data));
        System.out.printf("WARP large: input %.3f, breadth-first %.3f, depth-first %.3f (least possible 4)%n", input,
                          breadthFirst, depthFirst);
        assertTrue(breadthFirst < input * 0.92, "breadth-first " + breadthFirst + " lines per warp, input " + input);
        assertTrue(breadthFirst < depthFirst * 0.96, "breadth-first " + breadthFirst + ", depth-first " + depthFirst);
        for (var scene : List.of(sphere, block)) {
            double before = coalescing.meanWarpLines(scene.data);
            double after = coalescing.meanWarpLines(coalescing.optimizeForCoalescing(scene.data));
            assertTrue(after <= before, scene.name + ": " + after + " lines per warp from " + before);
        }
    }

    @Test
    void theBandwidthAndTraversalOptimizersLeaveTheNodesAlone() {
        for (var scene : scenes()) {
            assertSame(scene.data, new ESVTBandwidthOptimizer().optimizeForStreaming(scene.data, 1024));
            assertSame(scene.data, new ESVTTraversalOptimizer().optimize(scene.data));
        }
        // Their compression round-trips the node array
        var bandwidth = new ESVTBandwidthOptimizer();
        var restored = bandwidth.decompressNodeData(bandwidth.compressNodeData(sphere.data), sphere.data);
        assertEquals(0, movedNodes(sphere.data, restored));
        assertEquals(sphere.data.nodeCount(), restored.nodeCount());
    }

    // ---------------------------------------------------------------- the check can fail

    /**
     * What the old memory optimizer did: group the nodes by type behind node 0 and leave every pointer as it was. The
     * comparison must see that, or it could not see a missing rewrite.
     */
    @Test
    void theRayComparisonSeesAReorderThatLeavesThePointersAlone() {
        var data = block.data;
        var nodes = data.nodes();
        var reordered = new ESVTNodeUnified[nodes.length];
        reordered[0] = nodes[0];
        int k = 1;
        for (int type = 0; type < 6; type++) {
            for (int i = 1; i < nodes.length; i++) {
                if (nodes[i].getTetType() == type) {
                    reordered[k++] = nodes[i];
                }
            }
        }
        assertEquals(nodes.length, k);
        var broken = ESVTData.builder(data).nodes(reordered).build();
        var result = compare(data, broken);
        System.out.printf("CONTROL naive reorder of the block: %d of %d rays differ, %d hits before%n", result.differing,
                          result.rays, result.hits);
        assertTrue(result.differing * 2 > result.hits, "a reorder without the pointer rewrite changes most hits, but "
                                                       + "only " + result.differing + " of " + result.hits + " changed");
    }

    // ---------------------------------------------------------------- far pointers and shapes

    /** A random tree of {@code size} nodes laid out in {@code order}, written without ESVTLayout. */
    private static ESVTData randomTree(long seed, int size, ESVTLayout.Order order) {
        var random = new Random(seed);
        // The shape: child counts, by logical id in creation order
        var childCount = new ArrayList<Integer>();
        var parentOf = new ArrayList<Integer>();
        childCount.add(0);
        parentOf.add(-1);
        var open = new ArrayDeque<Integer>();
        open.add(0);
        int created = 1;
        while (created < size && !open.isEmpty()) {
            int node = open.poll();
            int want = random.nextInt(100) < 15 ? 0 : 2 + random.nextInt(7);
            want = Math.min(want, size - created);
            childCount.set(node, want);
            for (int k = 0; k < want; k++) {
                childCount.add(0);
                parentOf.add(node);
                open.add(created++);
            }
        }
        int n = created;
        var kids = new ArrayList<List<Integer>>();
        for (int i = 0; i < n; i++) {
            kids.add(new ArrayList<>());
        }
        for (int i = 1; i < n; i++) {
            kids.get(parentOf.get(i)).add(i);
        }
        // Positions: blocks in the requested order
        var position = new int[n];
        var blockStart = new int[n];
        var queue = new ArrayDeque<Integer>();
        queue.add(0);
        int cursor = 1;
        while (!queue.isEmpty()) {
            int node = order == ESVTLayout.Order.BREADTH_FIRST ? queue.pollFirst() : queue.pollLast();
            var list = kids.get(node);
            if (list.isEmpty()) {
                continue;
            }
            blockStart[node] = cursor;
            for (int k = 0; k < list.size(); k++) {
                position[list.get(k)] = cursor + k;
            }
            cursor += list.size();
            if (order == ESVTLayout.Order.BREADTH_FIRST) {
                queue.addAll(list);
            } else {
                for (int k = list.size() - 1; k >= 0; k--) {
                    queue.addLast(list.get(k));
                }
            }
        }
        var nodes = new ESVTNodeUnified[n];
        var far = new ArrayList<Integer>();
        var random2 = new Random(seed + 1);
        for (int i = 0; i < n; i++) {
            var node = new ESVTNodeUnified((byte) random2.nextInt(6));
            var list = kids.get(i);
            if (!list.isEmpty()) {
                int mask = 0;
                // distinct slots 0..7, as many as the node has children
                var slots = new ArrayList<Integer>(List.of(0, 1, 2, 3, 4, 5, 6, 7));
                java.util.Collections.shuffle(slots, random2);
                for (int k = 0; k < list.size(); k++) {
                    mask |= 1 << slots.get(k);
                }
                node.setChildMask(mask);
                node.setLeafMask(0);
                int offset = blockStart[i] - position[i];
                if (offset <= ESVTLayout.MAX_DIRECT_OFFSET) {
                    node.setChildPtr(offset);
                } else {
                    node.setChildPtr(far.size());
                    node.setFar(true);
                    far.add(offset);
                }
                node.setContourMask(random2.nextInt(16));
                node.setContourPtr(random2.nextInt(1000));
            } else {
                node.setLeafMask(0xFF);
            }
            nodes[position[i]] = node;
        }
        int leaves = 0;
        for (var node : nodes) {
            if (node.getChildMask() == 0) {
                leaves++;
            }
        }
        var coords = new int[leaves * 3];
        for (int i = 0; i < coords.length; i++) {
            coords[i] = i;
        }
        return ESVTData.builder().nodes(nodes).farPointers(far.stream().mapToInt(Integer::intValue).toArray())
                       .contours(new int[1000]).rootType(0).maxDepth(10).leafCount(leaves)
                       .internalCount(n - leaves).gridResolution(64).leafVoxelCoords(coords).build();
    }

    @Test
    void farPointersAreMadeWhereAnOffsetNoLongerFitsAndDroppedWhereItDoes() {
        // Breadth-first, a wide tree puts blocks more than 32767 nodes from their parents
        var wide = randomTree(7, 150_000, ESVTLayout.Order.BREADTH_FIRST);
        assertTrue(wide.farPointerCount() > 0, "precondition: the breadth-first input has far pointers");
        assertTrue(ESVTLayout.isTree(wide));

        var depthFirst = ESVTLayout.relayout(wide, ESVTLayout.Order.DEPTH_FIRST, 1);
        assertTrue(depthFirst != wide);
        assertTrue(depthFirst.farPointerCount() < wide.farPointerCount(),
                   "far pointers no longer needed are dropped: " + wide.farPointerCount() + " to "
                   + depthFirst.farPointerCount());
        assertSameTree(wide, depthFirst);
        assertTrue(ESVTLayout.isTree(depthFirst));

        // Back again: the offsets that no longer fit get far pointers; the tree is the same tree
        var again = ESVTLayout.relayout(depthFirst, ESVTLayout.Order.BREADTH_FIRST, 1);
        assertTrue(again.farPointerCount() > depthFirst.farPointerCount(),
                   "far pointers are made for offsets above 32767: " + depthFirst.farPointerCount() + " to "
                   + again.farPointerCount());
        assertSameTree(wide, again);
        for (var node : again.nodes()) {
            if (node.getChildMask() != 0 && !node.isFar()) {
                assertTrue(node.getChildPtr() <= ESVTLayout.MAX_DIRECT_OFFSET);
            }
        }
        // A far offset is never one that would have fit
        for (int offset : again.farPointers()) {
            assertTrue(offset > ESVTLayout.MAX_DIRECT_OFFSET, "far entry " + offset);
        }
        System.out.printf("FAR wide tree of %d nodes: breadth-first input %d far pointers, depth-first %d, back %d%n",
                          wide.nodeCount(), wide.farPointerCount(), depthFirst.farPointerCount(),
                          again.farPointerCount());
    }

    @Test
    void voxelCoordinatesStayWithTheirLeaves() {
        var tree = randomTree(11, 6000, ESVTLayout.Order.BREADTH_FIRST);
        var moved = ESVTLayout.relayout(tree, ESVTLayout.Order.DEPTH_FIRST, 8);
        // Each leaf's value is its ordinal*3 in the input; follow every leaf by its path from node 0
        var before = leafValuesByPath(tree);
        var after = leafValuesByPath(moved);
        assertEquals(before, after);
        assertTrue(before.size() > 1000);
        assertTrue(movedNodes(tree, moved) > 0, "the leaves moved, or this checks nothing");
    }

    /** For every leaf, the path of slots from node 0 to it and its voxel coordinates. */
    private static Map<String, String> leafValuesByPath(ESVTData data) {
        var nodes = data.nodes();
        var ordinal = new int[nodes.length];
        int next = 0;
        for (int i = 0; i < nodes.length; i++) {
            ordinal[i] = nodes[i].getChildMask() == 0 ? next++ : -1;
        }
        var out = new TreeMap<String, String>();
        var stack = new ArrayDeque<Object[]>();
        stack.push(new Object[] { 0, "" });
        while (!stack.isEmpty()) {
            var item = stack.pop();
            int idx = (Integer) item[0];
            var path = (String) item[1];
            var node = nodes[idx];
            if (node.getChildMask() == 0) {
                int o = ordinal[idx];
                out.put(path, data.getLeafVoxelX(o) + "," + data.getLeafVoxelY(o) + "," + data.getLeafVoxelZ(o));
                continue;
            }
            for (int slot = 0; slot < 8; slot++) {
                if (node.hasChild(slot)) {
                    stack.push(new Object[] { node.getChildIndex(slot, idx, data.farPointers()), path + slot + "/" });
                }
            }
        }
        return out;
    }

    @Test
    void dataThatIsNotATreeComesBackAsItWas() {
        // Two nodes name the same child block
        var nodes = new ESVTNodeUnified[3];
        for (int i = 0; i < 3; i++) {
            nodes[i] = new ESVTNodeUnified((byte) 0);
        }
        nodes[0].setChildMask(0b11);
        nodes[0].setChildPtr(1);
        nodes[1].setChildMask(0b01);
        nodes[1].setChildPtr(1);   // its block is node 2, which node 0's block already holds
        var data = new ESVTData(nodes, new int[0], new int[0], 0, 2, 1, 2, 0, null);
        assertFalse(ESVTLayout.isTree(data));
        assertSame(data, ESVTLayout.relayout(data, ESVTLayout.Order.DEPTH_FIRST, 8));
        assertSame(data, new ESVTMemoryOptimizer().optimizeMemoryLayout(data));
        var overlapping = randomNonTree();
        assertFalse(ESVTLayout.isTree(overlapping));
        assertSame(overlapping, new ESVTCoalescingOptimizer().optimizeForCoalescing(overlapping));
        assertSame(overlapping, ESVTOptimizationPipeline.createDefaultPipeline().optimize(overlapping).optimizedData());
    }

    /**
     * A far-pointer table that is full: the cap is lowered to reach the path with the large tree. The depth-first
     * layout needs {@code d} far entries and the breadth-first one {@code b} (more); with a cap of exactly {@code d}
     * the depth-first layout fits and with {@code d - 1} it does not, so the boundary is the one the code applies.
     */
    @Test
    void aFullFarTableMakesRelayoutReturnNullAndCoalescingFallBackToDepthFirst() {
        var data = large.data;
        var depth = ESVTLayout.relayoutOrNull(data, ESVTLayout.Order.DEPTH_FIRST, 8);
        var breadth = ESVTLayout.relayoutOrNull(data, ESVTLayout.Order.BREADTH_FIRST, 8);
        int d = depth.farPointers().length;
        int b = breadth.farPointers().length;
        System.out.println("FAR large: depth-first " + d + " entries, breadth-first " + b);
        assertTrue(d > 0 && d < b, "the scene needs fewer far entries depth first (" + d + ") than breadth first (" + b + ")");

        assertNotNull(ESVTLayout.relayoutOrNull(data, ESVTLayout.Order.DEPTH_FIRST, 8, d), "a table of exactly d fits");
        assertNull(ESVTLayout.relayoutOrNull(data, ESVTLayout.Order.DEPTH_FIRST, 8, d - 1), "d - 1 does not");
        assertNull(ESVTLayout.relayoutOrNull(data, ESVTLayout.Order.BREADTH_FIRST, 8, b - 1), "b - 1 does not");

        // Coalescing with a table that holds the depth-first layout but not the breadth-first one: the depth-first
        // layout, with the same rays
        var coalescing = new ESVTCoalescingOptimizer();
        var fallback = coalescing.optimizeForCoalescing(data, d);
        assertTrue(ESVTLayout.sameLayout(depth, fallback), "the depth-first layout, not the breadth-first one");
        assertFalse(ESVTLayout.sameLayout(breadth, fallback));
        assertEquals(0, compare(data, fallback).differing, "rays after the fallback");
        assertValid("coalescing fallback", fallback);

        // And with a table too small for either: the input, as it was
        assertSame(data, coalescing.optimizeForCoalescing(data, d - 1));
        // With the format's own cap, both fit
        assertTrue(ESVTLayout.sameLayout(breadth, coalescing.optimizeForCoalescing(data)));
    }

    private static ESVTData randomNonTree() {
        var nodes = new ESVTNodeUnified[10];
        for (int i = 0; i < nodes.length; i++) {
            nodes[i] = new ESVTNodeUnified((byte) (i % 6));
            nodes[i].setChildMask(0xFF);
            nodes[i].setChildPtr(1);
        }
        return new ESVTData(nodes, new int[0], new int[0], 0, 4, 5, 5, 0, null);
    }

    @Test
    void aSingleNodeTreeHasNothingToReorder() {
        var one = new ESVTData(new ESVTNodeUnified[] { new ESVTNodeUnified((byte) 0) }, 0, 1, 1, 0);
        assertSame(one, ESVTLayout.relayout(one, ESVTLayout.Order.BREADTH_FIRST, 8));
        assertNotNull(new ESVTMemoryOptimizer().optimizeMemoryLayout(one));
    }

    // ---------------------------------------------------------------- the optimize command

    @Test
    void theOptimizeCommandWritesATreeThatCastsTheSameRays() throws Exception {
        for (var scene : List.of(sphere, block)) {
            var input = dir.resolve(scene.name + "-in.esvt");
            var output = dir.resolve(scene.name + "-out.esvt");
            try (var serializer = new ESVTSerializer()) {
                serializer.serialize(scene.data, input);
            }
            var config = new ESVTCommandLine.Config();
            config.inputFile = input.toString();
            config.outputFile = output.toString();
            config.quiet = true;
            var out = new ByteArrayOutputStream();
            assertEquals(0, new ESVTOptimizeMode(config, new PrintStream(out)).execute(), out.toString());

            ESVTData loaded;
            try (var deserializer = new ESVTDeserializer()) {
                loaded = deserializer.deserialize(output);
            }
            var label = scene.name + " via the optimize command";
            assertEquals(scene.data.nodeCount(), loaded.nodeCount(), label);
            assertTrue(movedNodes(scene.data, loaded) > 0, label + ": the command left every node where it was");
            assertEquals(0, compare(scene.data, loaded).differing, label + ": rays");
            assertTrue(compare(scene.data, loaded).hits >= 4 * 150, label);
            assertValid(label, loaded);
            assertEquals(leafTetrahedra(scene.data), leafTetrahedra(loaded), label);
            assertTrue(loaded.hasContours(), label);
            assertTrue(loaded.hasVoxelCoords(), label);
        }
    }
}
