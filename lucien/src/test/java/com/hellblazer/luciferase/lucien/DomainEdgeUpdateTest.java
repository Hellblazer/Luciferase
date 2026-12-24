// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;

import static org.junit.jupiter.api.Assertions.*;

/** A refused update leaves the entity where it was, and an update spans as an insert does. */
class DomainEdgeUpdateTest {

    private static final byte         LEVEL = 15; // cells 64 wide
    private static final float        EDGE  = 1 << 21;
    private static final LongEntityID ID    = new LongEntityID(1);

    private static EntityBounds cube(float min, float max) {
        return new EntityBounds(new Point3f(min, min, min), new Point3f(max, max, max));
    }

    private static Point3f at(float v) {
        return new Point3f(v, v, v);
    }

    private static void assertRefusedAndUnmoved(AbstractSpatialIndex<?, LongEntityID, String> index, Point3f held,
                                                Point3f target, byte level, Class<? extends Throwable> failure) {
        var cells = index.getEntityLocations(ID);
        var bounds = index.getEntityBounds(ID);

        assertThrows(failure, () -> index.updateEntity(ID, target, level), target.toString());

        assertEquals(held, index.getEntityPosition(ID), "position");
        assertEquals(cells, index.getEntityLocations(ID), "cells");
        assertEquals(bounds.getMin(), index.getEntityBounds(ID).getMin(), "bounds");
        assertTrue(index.lookup(held, LEVEL).contains(ID), "found where it was");
    }

    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "SFC", "TETREE" })
    void anUpdateOutsideTheDomainLeavesTheEntityWhereItWas(DomainIndexKind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());
        index.insert(ID, at(100), LEVEL, "a", cube(90, 200));

        assertRefusedAndUnmoved(index, at(100), new Point3f(-1, 100, 100), LEVEL, IllegalArgumentException.class);
        assertRefusedAndUnmoved(index, at(100), new Point3f(EDGE, 100, 100), LEVEL, IllegalArgumentException.class);
    }

    @ParameterizedTest
    @EnumSource(names = { "PRISM" })
    void anUpdateOutsideThePrismWorldLeavesTheEntityWhereItWas(DomainIndexKind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());
        var held = at(0.25f);
        index.insert(ID, held, LEVEL, "a", cube(0.2f, 0.3f));

        assertRefusedAndUnmoved(index, held, new Point3f(-0.1f, 0.5f, 0.5f), LEVEL, IllegalArgumentException.class);
        assertRefusedAndUnmoved(index, held, new Point3f(0.5f, 0.5f, 1.0f), LEVEL, IllegalArgumentException.class);
    }

    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "SFC", "TETREE", "PYRAMID" })
    void anUpdateAtALevelThatDoesNotExistLeavesTheEntityWhereItWas(DomainIndexKind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());
        index.insert(ID, at(100), LEVEL, "a", cube(90, 200));

        assertRefusedAndUnmoved(index, at(100), at(300), (byte) 22, Throwable.class);
    }

    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "SFC", "TETREE", "PYRAMID" })
    void anUpdateSpansTheMovedBoxAsAnInsertDoes(DomainIndexKind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());
        index.insert(ID, at(500), LEVEL, "a", cube(400, 600));
        assertFound(index, 590, "far corner before");

        index.updateEntity(ID, at(2000), LEVEL);

        assertFound(index, 1910, "near corner after");
        assertFound(index, 2090, "far corner after");
        assertFalse(index.lookup(at(590), LEVEL).contains(ID), "gone from the old box");
        assertFalse(index.entitiesInRegion(new Spatial.Cube(580, 580, 580, 10)).contains(ID), "gone from the old box");
        var reference = kind.create(EntitySpanningPolicy.withSpanning());
        reference.insert(ID, at(2000), LEVEL, "a", cube(1900, 2100));
        assertEquals((Object) reference.getEntityLocations(ID), index.getEntityLocations(ID));
    }

    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "SFC", "TETREE" })
    void anUpdateThatPushesTheBoxPastTheHighEdgeFilesTheCellsThereAre(DomainIndexKind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());
        index.insert(ID, at(500), LEVEL, "a", cube(400, 600));

        index.updateEntity(ID, at(EDGE - 20), LEVEL);

        assertTrue(index.getEntitySpanCount(ID) > 1, "spans");
        assertFound(index, EDGE - 100, "near corner");
        assertFound(index, EDGE - 5, "far corner inside the domain");
    }

    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "SFC", "TETREE", "PYRAMID" })
    void anUpdateWithSpanningOffFilesOneNode(DomainIndexKind kind) {
        var index = kind.create(new EntitySpanningPolicy());
        index.insert(ID, at(500), LEVEL, "a", cube(400, 600));

        index.updateEntity(ID, at(2000), LEVEL);

        assertEquals(1, index.getEntitySpanCount(ID));
    }

    private static void assertFound(AbstractSpatialIndex<?, LongEntityID, String> index, float v, String what) {
        assertTrue(index.lookup(at(v), LEVEL).contains(ID), what + ": point lookup");
        assertTrue(index.entitiesInRegion(new Spatial.Cube(v - 1, v - 1, v - 1, 2)).contains(ID),
                   what + ": region query");
    }
}
