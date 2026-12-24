// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The domain is [0, 2^21) on each axis. A spanning entity whose box reaches past the high edge is filed in the cells of
 * its box that exist.
 */
class SpanningHighEdgeTest {

    private static final byte         LEVEL = 15; // cells 64 wide
    private static final float        EDGE  = 1 << 21;
    private static final LongEntityID ID    = new LongEntityID(1);

    private static EntityBounds cube(float min, float max) {
        return new EntityBounds(new Point3f(min, min, min), new Point3f(max, max, max));
    }

    private static Point3f at(float v) {
        return new Point3f(v, v, v);
    }

    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "SFC", "TETREE" })
    void aBoxPastTheHighEdgeIsFiledInTheCellsThatExist(DomainIndexKind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());

        index.insert(ID, at(EDGE - 100), LEVEL, "a", cube(EDGE - 100, EDGE + 200));

        assertTrue(index.getEntitySpanCount(ID) > 1, "spans");
        assertTrue(index.lookup(at(EDGE - 5), LEVEL).contains(ID), "far corner inside the domain");
        assertFalse(index.lookup(at(10), LEVEL).contains(ID), "nothing wraps to the far side");
    }

    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "SFC", "TETREE" })
    void aBoxWhollyPastTheHighEdgeIsFiledAtThePosition(DomainIndexKind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());

        index.insert(ID, at(500), LEVEL, "a", cube(EDGE + 100, EDGE + 300));

        assertEquals(1, index.getEntitySpanCount(ID));
        assertTrue(index.lookup(at(500), LEVEL).contains(ID));
    }

    /** Cell numbers far past the edge must not overflow on the way to being clamped. */
    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "SFC", "TETREE" })
    void aBoxFarLargerThanTheDomainSpansAllOfIt(DomainIndexKind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());
        byte coarse = 2; // four cells to an axis

        index.insert(ID, at(500), coarse, "a", cube(-1e30f, 1e30f));

        assertEquals(kind == DomainIndexKind.TETREE ? 6 * 64 : 64, index.getEntitySpanCount(ID));
        assertTrue(index.lookup(at(EDGE - 5), coarse).contains(ID));
    }

    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "SFC", "TETREE" })
    void aBatchStoresABoxPastTheHighEdge(DomainIndexKind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());

        var ids = index.insertBatchWithSpanning(List.of(cube(EDGE - 100, EDGE + 200), cube(EDGE + 100, EDGE + 300)),
                                                List.of("a", "b"), LEVEL);

        assertTrue(index.lookup(at(EDGE - 5), LEVEL).contains(ids.get(0)));
        assertEquals(at(Constants.MAX_COORD), index.getEntityPosition(ids.get(1)), "the nearest point with a cell");
        assertTrue(index.lookup(at(Constants.MAX_COORD), LEVEL).contains(ids.get(1)));
    }

    /** The clamped arithmetic on its own, so that it is held with assertions off as well. */
    @Test
    void theCellRangeIsClampedToTheCellsThatExist() {
        int cell = 64;
        int last = (1 << 21) / cell - 1;
        assertEquals(0, Constants.firstCell(-130, cell));
        assertEquals(2, Constants.firstCell(130, cell));
        assertEquals(2, Constants.lastCell(130, cell));
        assertEquals(last, Constants.lastCell(EDGE, cell));
        assertEquals(last, Constants.lastCell(1e30f, cell));
        assertEquals(-1, Constants.lastCell(-1, cell));
        assertTrue(Constants.firstCell(EDGE + 100, cell) > Constants.lastCell(EDGE + 300, cell), "none past the edge");
        assertEquals(0, Constants.lastCell(1e30f, 1 << 21), "one cell at level 0");
    }

    @Test
    void theNearestPositionWithACellIsThePositionItselfInsideTheDomain() {
        var inside = new Point3f(0, 5, EDGE - 0.5f);
        assertSame(inside, Constants.nearestPositionWithCell(inside));
        assertEquals(new Point3f(0, 5, Constants.MAX_COORD),
                     Constants.nearestPositionWithCell(new Point3f(-3, 5, EDGE)));
        assertEquals(new Point3f(5, 5, Constants.MAX_COORD),
                     Constants.nearestPositionWithCell(new Point3f(5, 5, EDGE)), "the high edge alone");
    }
}
