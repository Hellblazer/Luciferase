/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.esvt.builder;

import com.hellblazer.luciferase.esvt.core.ESVTNodeUnified;
import com.hellblazer.luciferase.geometry.Point3i;
import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeConnectivity;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The root of a built tree (Luciferase-r8jrw, replacing the S0-root invariant of Luciferase-7wzml.167).
 *
 * <p>The six tetrahedra of types 0-5 tile the unit cube, so a tree has six roots, held as the child slots of a cube
 * root at node 0 (type 6). The old invariant, that the root is one type-0 tetrahedron, made the readers draw only one
 * sixth of the cube; 7wzml.167 had guarded it against a silent retype. What it guarded now reads: a node's own
 * type must be the type its parent derives for its slot, and the builder fails loud when it is not.
 *
 * @author hal.hildebrand
 */
class ESVTBuilderRootTypeTest {

    @Test
    void tetreeBuild_rootIsTheCubeRoot() {
        var tetree = new Tetree<>(new SequentialLongIDGenerator());
        tetree.insert(new javax.vecmath.Point3f(10, 10, 10), (byte) 5, "v1");
        tetree.insert(new javax.vecmath.Point3f(12, 10, 10), (byte) 5, "v2");
        tetree.insert(new javax.vecmath.Point3f(10, 12, 10), (byte) 5, "v3");

        var data = new ESVTBuilder().build(tetree);

        assertEquals(ESVTNodeUnified.CUBE_ROOT_TYPE, data.rootType(), "rootType is the cube root");
        assertEquals(ESVTNodeUnified.CUBE_ROOT_TYPE, data.root().getTetType(), "node 0 is the cube root");
        assertEquals(0, data.root().getChildMask() & ~0x3F, "a cube root has child slots 0-5 only");
        assertTrue(data.nodeCount() > 3, "the tree reaches level 5");
    }

    @Test
    void voxelBuild_rootIsTheCubeRootAndEveryRootSlotHoldsItsOwnType() {
        var voxels = List.of(new Point3i(5, 5, 5), new Point3i(6, 5, 5), new Point3i(5, 6, 5),
                             new Point3i(50, 9, 40), new Point3i(9, 50, 3));
        var data = new ESVTBuilder().buildFromVoxels(voxels, 6, 64);

        assertEquals(ESVTNodeUnified.CUBE_ROOT_TYPE, data.rootType());
        assertEquals(ESVTNodeUnified.CUBE_ROOT_TYPE, data.root().getTetType());
        int slots = data.root().getChildMask();
        assertNotEquals(0, slots, "at least one of the six roots holds voxels");
        int childBase = data.root().getChildPtr();
        int seen = 0;
        for (int type = 0; type < 6; type++) {
            if ((slots & (1 << type)) == 0) {
                continue;
            }
            var child = data.nodes()[childBase + seen++];
            assertEquals(type, child.getTetType(), "slot " + type + " holds the type-" + type + " root");
        }
    }

    @Test
    void checkDerivedType_acceptsTheDerivedTypeAndRejectsAnother() {
        // Under the cube root the derived type is the slot index
        assertDoesNotThrow(() -> ESVTBuilder.checkDerivedType(ESVTNodeUnified.CUBE_ROOT_TYPE, 3, 3));
        // Under a tetrahedron it is the Morton-indexed child type of the parent's type
        int derived = Constants.TYPE_TO_TYPE_OF_CHILD_MORTON[2][5];
        assertDoesNotThrow(() -> ESVTBuilder.checkDerivedType(2, 5, derived));

        var wrongRoot = assertThrows(IllegalStateException.class,
                                     () -> ESVTBuilder.checkDerivedType(ESVTNodeUnified.CUBE_ROOT_TYPE, 3, 1));
        assertTrue(wrongRoot.getMessage().contains("Luciferase-r8jrw"), wrongRoot.getMessage());
        assertThrows(IllegalStateException.class, () -> ESVTBuilder.checkDerivedType(2, 5, (derived + 1) % 6));
    }

    @Test
    void mortonChildIndex_isUniqueWithinOneParentForAllTypes() {
        // The 48 level-1 tetrahedra (8 cells x 6 types) split into six families of eight, one per parent type, by the
        // upward-walk table. Within a family the eight Morton indices 0-7 occur once each, and the child-type table
        // gives each member its own type: the slot and the type the builder derives agree for every parent type.
        // (Level 0 holds one lucien Tet, type 0; the other five parents are ids only, so the children are built
        // directly.)
        var builder = new ESVTBuilder();
        int h = Constants.lengthAtLevel((byte) 1);
        for (int parentType = 0; parentType < 6; parentType++) {
            int mask = 0;
            for (int cubeId = 0; cubeId < 8; cubeId++) {
                for (int type = 0; type < 6; type++) {
                    if (TetreeConnectivity.CID_TYPE_TO_PARENTTYPE[cubeId][type] != parentType) {
                        continue;
                    }
                    var child = new Tet((cubeId & 1) * h, ((cubeId >> 1) & 1) * h, ((cubeId >> 2) & 1) * h, (byte) 1,
                                        (byte) type);
                    int slot = builder.computeMortonChildIndex(child);
                    assertEquals(type, Constants.TYPE_TO_TYPE_OF_CHILD_MORTON[parentType][slot],
                                 "cell " + cubeId + " type " + type + " under a type-" + parentType + " parent");
                    mask |= 1 << slot;
                }
            }
            assertEquals(0xFF, mask, "type-" + parentType + " parent: eight children in eight distinct slots");
        }
    }

    @Test
    void maxDepthBelowOneIsRefused() {
        // At level 0 the located tetrahedron is the type-0 root for every voxel, which holds a voxel only in one sixth
        // of the cube; the builder says so instead of drawing it
        var voxels = List.of(new Point3i(1, 2, 3));
        assertThrows(IllegalArgumentException.class, () -> new ESVTBuilder().buildFromVoxels(voxels, 0, 8));
        assertThrows(IllegalArgumentException.class, () -> new ESVTBuilder().buildFromVoxels(voxels, -1, 8));
        assertDoesNotThrow(() -> new ESVTBuilder().buildFromVoxels(voxels, 1, 8));
    }
}
