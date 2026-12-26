/*
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.entity.*;
import com.hellblazer.luciferase.lucien.tetree.Tet;

import javax.vecmath.Point3d;
import javax.vecmath.Point3f;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/**
 * Utility methods for forest tests
 */
public class ForestTestUtil {

    /**
     * Run one adaptation check on {@code forest} and wait until everything it queued has finished.
     */
    public static void adapt(AdaptiveForest<?, ?, ?> forest) {
        forest.checkAndAdapt();
        awaitAdaptation(forest);
    }

    /**
     * Wait until every adaptation asked for so far has finished. The timeout only guards against a hang.
     */
    public static void awaitAdaptation(AdaptiveForest<?, ?, ?> forest) {
        forest.whenAdaptationQuiescent().orTimeout(60, TimeUnit.SECONDS).join();
    }
    
    /**
     * Add a tree with bounds to the forest
     */
    public static <ID extends EntityID, Content> String addTreeWithBounds(
            Forest<MortonKey, ID, Content> forest,
            Octree<ID, Content> tree,
            EntityBounds bounds,
            String name) {
        
        var metadata = TreeMetadata.builder()
            .name(name)
            .treeType(TreeMetadata.TreeType.OCTREE)
            .property("bounds", bounds)
            .build();
        
        var treeId = forest.addTree(tree, metadata);
        
        // Store bounds in tree node metadata and expand global bounds
        var treeNode = forest.getTree(treeId);
        if (treeNode != null && bounds != null) {
            treeNode.setMetadata("bounds", bounds);
            // Initialize the tree's global bounds
            treeNode.expandGlobalBounds(bounds);
        }
        
        return treeId;
    }
    
    /**
     * Get bounds from tree metadata
     */
    public static EntityBounds getTreeBounds(TreeNode<?, ?, ?> treeNode) {
        var bounds = treeNode.getMetadata("bounds");
        if (bounds instanceof EntityBounds) {
            return (EntityBounds) bounds;
        }
        
        // Check if stored in TreeMetadata
        var metadata = treeNode.getMetadata("metadata");
        if (metadata instanceof TreeMetadata) {
            var treeMeta = (TreeMetadata) metadata;
            var boundsObj = treeMeta.getProperty("bounds");
            if (boundsObj instanceof EntityBounds) {
                return (EntityBounds) boundsObj;
            }
        }
        
        return null;
    }

    /**
     * Take every entity but those at the kept places of the map out of the forest, and out of the map. A test does this
     * to leave the children of a split few enough to merge: a set merges only as a whole, and only while it holds no
     * more than half the split threshold.
     */
    @SuppressWarnings({ "unchecked", "rawtypes" })
    public static void keepOnly(AdaptiveForest forest, java.util.Map<LongEntityID, ?> entities,
                                java.util.function.IntPredicate kept) {
        int at = 0;
        for (var ids = entities.keySet().iterator(); ids.hasNext(); at++) {
            var id = ids.next();
            if (kept.test(at)) {
                continue;
            }
            for (var tree : (java.util.List<TreeNode>) forest.getAllTrees()) {
                // a split tree holds nothing and refuses writes
                if (tree.getSpatialIndex().containsEntity(id)) {
                    tree.getSpatialIndex().removeEntity(id);
                    forest.trackEntityRemoval(tree.getTreeId(), id);
                }
            }
            ids.remove();
        }
    }

    /** The tree bounds of a grid tetrahedron: the one of the six of its cell's box that has its type. */
    public static TetrahedralBounds boundsOf(Tet tet) {
        var h = 1 << (21 - tet.l());
        var cell = new EntityBounds(new Point3f(tet.x(), tet.y(), tet.z()),
                                    new Point3f(tet.x() + h, tet.y() + h, tet.z() + h));
        return TetrahedralBounds.ofBox(cell).get(tet.type());
    }

    /** Assert that the tree bounds are the grid tetrahedron {@code tet}: the same four vertices, in order. */
    public static void assertIsTet(Tet tet, TreeBounds bounds, String message) {
        var expected = java.util.Arrays.stream(tet.coordinates())
                                       .map(p -> new Point3d(p.x, p.y, p.z))
                                       .toArray(Point3d[]::new);
        assertArrayEquals(expected, assertInstanceOf(TetrahedralBounds.class, bounds, message).vertices(), message);
    }

    /** Which of the grid tetrahedra the tree bounds are, by their vertices; it is an error if they are none of them. */
    public static int indexOfTet(Tet[] tets, TreeBounds bounds) {
        var vertices = assertInstanceOf(TetrahedralBounds.class, bounds).vertices();
        for (int i = 0; i < tets.length; i++) {
            if (java.util.Arrays.equals(boundsOf(tets[i]).vertices(), vertices)) {
                return i;
            }
        }
        throw new AssertionError(bounds + " is none of the tetrahedra");
    }

    /** The tetrahedron type of a grid tetrahedron: which axes its first two edges run along. */
    public static int typeOf(TetrahedralBounds tetrahedron) {
        var types = new int[][] { { -1, 1, 0 }, { 2, -1, 3 }, { 5, 4, -1 } };
        return types[axis(tetrahedron.v0(), tetrahedron.v1())][axis(tetrahedron.v1(), tetrahedron.v2())];
    }

    private static int axis(Point3d from, Point3d to) {
        return from.x != to.x ? 0 : from.y != to.y ? 1 : 2;
    }
}
