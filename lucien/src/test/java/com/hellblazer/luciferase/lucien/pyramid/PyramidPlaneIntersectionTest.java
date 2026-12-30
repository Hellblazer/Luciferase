/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.lucien.pyramid;

import com.hellblazer.luciferase.lucien.Constants;
import com.hellblazer.luciferase.lucien.Plane3D;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import javax.vecmath.Point3i;
import javax.vecmath.Vector3f;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RDR-010 pi1.3 Phase D: TDD tests for {@link PyramidIndex#doesPlaneIntersectNode}.
 *
 * <p>Uses the 5-vertex sign-classification model: a plane intersects a pyramid iff
 * its 5 vertices are not all on the same side of the plane (strict; coplanar vertices
 * with sign==0 do not prevent intersection detection).
 *
 * @author hal.hildebrand
 */
class PyramidPlaneIntersectionTest {

    private PyramidIndex<LongEntityID, String> index;

    @BeforeEach
    void setUp() {
        index = new PyramidIndex<>(new SequentialLongIDGenerator());
    }

    /** Locate the first type-6 child of the type-6 root and return both key and pyramid. */
    private Pyramid firstType6Child() {
        var root = new Pyramid(0, 0, 0, (byte) 0, Pyramid.TYPE_6);
        for (int i = 0; i < 10; i++) {
            var c = root.child(i);
            if (c instanceof Pyramid pc && pc.type() == Pyramid.TYPE_6) {
                return pc;
            }
        }
        throw new AssertionError("No type-6 child found");
    }

    private PyramidKey keyFor(Pyramid p) {
        return index.calculateSpatialIndex(p.centroid(), p.level());
    }

    // --- plane on a face of the cell's cube ---

    /**
     * The node test is on the cell's cube, which positions are filed by, so a plane on a face of the cube meets the
     * node, the apex's face as well as the base's.
     */
    @Test
    void planeOnTheApexFace_meetsTheCell() {
        var child = firstType6Child();
        var key   = keyFor(child);
        Point3i[] c = child.coordinates();
        // For TYPE-6: base corners at z = c[0].z, apex at z = c[4].z = c[0].z + h.
        float apexZ = c[4].z;
        var plane = new Plane3D(0f, 0f, 1f, -apexZ);

        assertTrue(index.doesPlaneIntersectNode(key, plane), "Plane on the cube's top face meets the cell");
    }

    // --- plane parallel to base (z = constant) ---

    /**
     * Plane parallel to the base, slicing through mid-height: intersects.
     */
    @Test
    void planeMidHeight_intersects() {
        var child = firstType6Child();
        var key   = keyFor(child);
        Point3i[] c = child.coordinates();
        // For TYPE-6: base at z=c[0].z, apex at z=c[4].z
        float baseZ = c[0].z;
        float apexZ = c[4].z;
        float midZ  = (baseZ + apexZ) / 2f;
        var plane = new Plane3D(0f, 0f, 1f, -midZ);

        assertTrue(index.doesPlaneIntersectNode(key, plane),
                   "Plane at mid-height must intersect pyramid");
    }

    /**
     * Plane well above the apex: does not intersect.
     */
    @Test
    void planeAboveApex_doesNotIntersect() {
        var child = firstType6Child();
        var key   = keyFor(child);
        Point3i[] c = child.coordinates();
        float apexZ = c[4].z;
        var plane = new Plane3D(0f, 0f, 1f, -(apexZ + 1000f));

        assertFalse(index.doesPlaneIntersectNode(key, plane),
                    "Plane well above apex must not intersect pyramid");
    }

    /**
     * Plane well below the base: does not intersect.
     */
    @Test
    void planeBelowBase_doesNotIntersect() {
        var child = firstType6Child();
        var key   = keyFor(child);
        Point3i[] c = child.coordinates();
        float baseZ = c[0].z;
        var plane = new Plane3D(0f, 0f, 1f, -(baseZ - 1000f));

        assertFalse(index.doesPlaneIntersectNode(key, plane),
                    "Plane well below base must not intersect pyramid");
    }

    // --- plane on the base ---

    /** Positions on the base face are filed in this cell, so a plane on the base must reach it. */
    @Test
    void planeOnTheBaseFace_meetsTheCell() {
        var child = firstType6Child();
        var key   = keyFor(child);
        Point3i[] c = child.coordinates();
        var plane = new Plane3D(0f, 0f, 1f, -(float) c[0].z);

        assertTrue(index.doesPlaneIntersectNode(key, plane), "Plane on the cube's base face meets the cell");
    }

    /** A plane that touches the cube at one corner meets the cell: that corner is a position the cell files. */
    @Test
    void planeTouchingOneCorner_meetsTheCell() {
        var child = firstType6Child();
        var key   = keyFor(child);
        Point3i[] c = child.coordinates();
        var plane = new Plane3D(1f, 1f, 1f, -(float) (c[0].x + c[0].y + c[0].z));

        assertTrue(index.doesPlaneIntersectNode(key, plane), "Plane touching the cube's low corner meets the cell");
    }

    /**
     * Plane cutting diagonally through the pyramid (4 base corners on opposite sides + apex).
     * Must intersect.
     */
    @Test
    void planeCuttingDiagonally_intersects() {
        var child = firstType6Child();
        var key   = keyFor(child);
        Point3i[] c = child.coordinates();
        // Diagonal plane: x - y = 0 (i.e., a=1, b=-1, c=0, d=0).
        // For type-6: c[0]=(x,y,z), c[1]=(x+h,y,z), c[2]=(x,y+h,z), c[3]=(x+h,y+h,z), c[4]=(x+h,y+h,z+h)
        // Signed distances: c[0]=x-y, c[1]=(x+h)-y, c[2]=x-(y+h), c[3]=(x+h)-(y+h) = x-y
        // If x==y (e.g. x=y=0): c[0]=0, c[1]=h>0, c[2]=-h<0, c[3]=0, c[4]=0
        // Mixed positive and negative → intersects.
        var plane = new Plane3D(1f, -1f, 0f, 0f);
        assertTrue(index.doesPlaneIntersectNode(key, plane),
                   "Diagonal plane (x=y) cutting through pyramid must intersect");
    }
}
