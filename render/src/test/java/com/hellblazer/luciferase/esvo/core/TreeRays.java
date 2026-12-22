/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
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
package com.hellblazer.luciferase.esvo.core;

import com.hellblazer.luciferase.esvt.builder.ContourFixtures;

import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Test support: builder trees, and the rays of two trees compared one by one through {@link ESVOTraversal}. */
public final class TreeRays {

    private TreeRays() {}

    /** A block of voxels from lo to hi (in voxels) on every axis, built at {@code depth}. */
    public static ESVOOctreeData block(int lo, int hi, int depth) {
        try (var builder = new OctreeBuilder(depth)) {
            return builder.buildFromVoxels(ContourFixtures.block(lo, hi, lo, hi, lo, hi), depth);
        }
    }

    /**
     * Write {@code data} as a version-4 file whose node 0 is {@code root} instead: the writer refuses a tree that is not in
     * the unified layout, and a reader's handling of a file that is not is what a test of the readers needs. The nodes
     * are written in ascending index order, so node 0 is the first triple, after the 40-byte header.
     */
    public static void writeWithRoot(ESVOOctreeData data, ESVONodeUnified root, java.nio.file.Path file) throws java.io.IOException {
        try (var serializer = new com.hellblazer.luciferase.esvo.io.ESVOSerializer()) {
            serializer.serialize(data, file);
        }
        var bytes = java.nio.file.Files.readAllBytes(file);
        var buffer = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        assertEquals(0, buffer.getInt(com.hellblazer.luciferase.esvo.io.ESVOFileFormat.HEADER_SIZE), "node 0 comes first");
        buffer.putInt(com.hellblazer.luciferase.esvo.io.ESVOFileFormat.HEADER_SIZE + 4, root.getChildDescriptor());
        buffer.putInt(com.hellblazer.luciferase.esvo.io.ESVOFileFormat.HEADER_SIZE + 8, root.getContourDescriptor());
        java.nio.file.Files.write(file, bytes);
    }

    /** A sphere of {@code radius} voxels in the middle of a tree of {@code depth}. */
    public static ESVOOctreeData sphere(float radius, int depth) {
        int c = 1 << (depth - 1);
        try (var builder = new OctreeBuilder(depth)) {
            return builder.buildFromVoxels(ContourFixtures.sphere(c, c, c, radius), depth);
        }
    }

    /**
     * Cast the same {@code count} rays (a seeded mix: from outside the unit cube towards its middle, and from inside)
     * through both trees and require the same hit, distance, hit point and normal on every one.
     *
     * @return the number of rays that hit, so a caller can see the comparison was not over misses only
     */
    public static int assertSameRays(ESVOOctreeData expected, ESVOOctreeData actual, int count, long seed) {
        var a = ESVOTraversal.Tree.of(expected);
        var b = ESVOTraversal.Tree.of(actual);
        var random = new Random(seed);
        int hits = 0;
        for (int i = 0; i < count; i++) {
            float ox, oy, oz;
            if (i % 5 == 4) {
                ox = 0.05f + 0.9f * random.nextFloat();
                oy = 0.05f + 0.9f * random.nextFloat();
                oz = 0.05f + 0.9f * random.nextFloat();
            } else {
                double theta = random.nextDouble() * 2 * Math.PI, phi = Math.acos(2 * random.nextDouble() - 1);
                ox = (float) (0.5 + 2.0 * Math.sin(phi) * Math.cos(theta));
                oy = (float) (0.5 + 2.0 * Math.sin(phi) * Math.sin(theta));
                oz = (float) (0.5 + 2.0 * Math.cos(phi));
            }
            float tx = 0.05f + 0.9f * random.nextFloat(), ty = 0.05f + 0.9f * random.nextFloat(), tz = 0.05f + 0.9f * random.nextFloat();
            float dx = tx - ox, dy = ty - oy, dz = tz - oz;
            float length = (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
            float span = 6.0f / length;
            var ra = ESVOTraversal.castRay(new ESVORay(ox, oy, oz, dx * span, dy * span, dz * span), a);
            var rb = ESVOTraversal.castRay(new ESVORay(ox, oy, oz, dx * span, dy * span, dz * span), b);
            var where = "ray " + i + " from (" + ox + "," + oy + "," + oz + ") to (" + tx + "," + ty + "," + tz + ")";
            assertEquals(ra.hit, rb.hit, "hit: " + where);
            if (ra.hit) {
                hits++;
                assertEquals(ra.t, rb.t, 0.0f, "t: " + where);
                assertEquals(ra.x, rb.x, 0.0f, "x: " + where);
                assertEquals(ra.y, rb.y, 0.0f, "y: " + where);
                assertEquals(ra.z, rb.z, 0.0f, "z: " + where);
                assertEquals(ra.nx, rb.nx, 0.0f, "nx: " + where);
                assertEquals(ra.ny, rb.ny, 0.0f, "ny: " + where);
                assertEquals(ra.nz, rb.nz, 0.0f, "nz: " + where);
            }
        }
        return hits;
    }

    /** The voxels (x, y, z at the depth of the tree) a walk from the root finds, as x | y << 16 | z << 32. */
    public static java.util.Set<Long> voxels(ESVOOctreeData data) {
        var found = new java.util.HashSet<Long>();
        walk(data, 0, 0, 0, 0, found, ESVOTreeShape.of(data).depth());
        return found;
    }

    private static void walk(ESVOOctreeData data, int index, int x, int y, int z, java.util.Set<Long> found, int depth) {
        var node = data.getNode(index);
        for (int slot = 0; slot < 8; slot++) {
            if (!node.hasChild(slot)) {
                continue;
            }
            int cx = x * 2 + (slot & 1), cy = y * 2 + ((slot >> 1) & 1), cz = z * 2 + ((slot >> 2) & 1);
            int child = ESVOTreeShape.childIndex(data, node, index, slot);
            assertTrue(child >= 0, "node " + index + " slot " + slot + " names a node");
            if (node.isChildLeaf(slot)) {
                found.add((long) cx | ((long) cy << 16) | ((long) cz << 32));
            } else {
                walk(data, child, cx, cy, cz, found, depth);
            }
        }
    }

    /** The voxels of a list as x | y << 16 | z << 32. */
    public static java.util.Set<Long> encode(List<com.hellblazer.luciferase.geometry.Point3i> voxels) {
        var set = new java.util.HashSet<Long>();
        for (var v : voxels) {
            set.add((long) v.x | ((long) v.y << 16) | ((long) v.z << 32));
        }
        return set;
    }
}
