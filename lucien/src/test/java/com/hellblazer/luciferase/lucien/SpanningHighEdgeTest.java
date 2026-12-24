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

    /** A flat box of {@code cells} by {@code cells} cells of level 21, reaching past the high edge of x. */
    private static EntityBounds slabPastTheEdge(int cells) {
        return new EntityBounds(new Point3f(EDGE - cells, 100, 100),
                                new Point3f(EDGE + 10, 100 + cells - 0.5f, 100.5f));
    }

    /** Just past the cap; a cube holds six tetrahedra. */
    private static int pastTheCap(DomainIndexKind kind) {
        return kind == DomainIndexKind.TETREE ? 500 : 1001;
    }

    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "SFC", "TETREE" })
    void aBoxPastTheEdgeWithMoreCellsThanTheCapIsFiledAtThePositionAlone(DomainIndexKind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());
        var position = new Point3f(EDGE - 5, 105, 100);

        index.insert(ID, position, (byte) 21, "a", slabPastTheEdge(pastTheCap(kind)));

        assertEquals(1, index.getEntitySpanCount(ID));
        assertTrue(index.lookup(position, (byte) 21).contains(ID));
    }

    /** The memory-efficient strategy files the box's centre before it spans; the position is filed with it. */
    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "SFC", "TETREE" })
    void anEntityOverTheCapAndAlreadyFiledAtItsCentreIsFoundAtItsPosition(DomainIndexKind kind) {
        var index = kind.create(EntitySpanningPolicy.memoryOptimized());
        var position = new Point3f(EDGE - 5, 105, 100);

        index.insert(ID, position, (byte) 21, "a", slabPastTheEdge(pastTheCap(kind)));

        assertEquals(2, index.getEntitySpanCount(ID), "the centre and the position");
        assertTrue(index.lookup(position, (byte) 21).contains(ID));
    }

    /** The queries that go by an entity's box find one over the cap far from the one cell that holds it. */
    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "SFC", "TETREE" })
    void aRegionQueryAndAFrustumCullFindABoxOverTheCap(DomainIndexKind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());
        index.insert(ID, new Point3f(EDGE - 5, 105, 100), (byte) 21, "a", slabPastTheEdge(pastTheCap(kind)));
        var x = EDGE - 400;
        var camera = new Point3f(x, 300, 600);
        var frustum = Frustum3D.createOrthographic(camera, new Point3f(x, 300, 100),
                                                   new javax.vecmath.Vector3f(0, 1, 0), x - 5, x + 5, 295, 305, 1, 1000);

        assertTrue(index.entitiesInRegion(new Spatial.Cube(x, 300, 98, 5)).contains(ID), "region");
        assertTrue(index.frustumCullVisible(frustum, camera).stream().anyMatch(seen -> ID.equals(seen.entityId())),
                   "frustum cull");
    }

    @Test
    void theCapIsOnBoxesThatReachPastTheDomainOnly() {
        assertFalse(AbstractSpatialIndex.exceedsSpanningCap(cube(10, EDGE - 10), (byte) 21, 1), "inside");
        assertTrue(AbstractSpatialIndex.exceedsSpanningCap(cube(10, EDGE + 10), (byte) 21, 1), "past the high edge");
        assertTrue(AbstractSpatialIndex.exceedsSpanningCap(cube(-1e30f, 1e30f), (byte) 21, 6), "no overflow");
        assertFalse(AbstractSpatialIndex.exceedsSpanningCap(cube(-1e30f, 1e30f), (byte) 2, 6), "few cells");
    }
}
