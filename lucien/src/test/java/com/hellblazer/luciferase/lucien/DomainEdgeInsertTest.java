// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * An insert that is refused leaves no record, and a box centred below zero is stored the same way by every spanning
 * path.
 */
class DomainEdgeInsertTest {

    private static final byte         LEVEL  = 15; // cells 64 wide
    private static final float        EDGE   = 1 << 21;
    private static final LongEntityID ID     = new LongEntityID(1);
    private static final LongEntityID LOAD   = new LongEntityID(99);
    private static final Point3f      INSIDE = new Point3f(5, 5, 5);

    private static EntityBounds cube(float min, float max) {
        return new EntityBounds(new Point3f(min, min, min), new Point3f(max, max, max));
    }

    private static EntityBounds centredBelowZero() {
        return cube(-300, 40);
    }

    private static Object cellsOfSingleSpanningInsert(DomainIndexKind kind, EntityBounds bounds) {
        var reference = kind.create(EntitySpanningPolicy.withSpanning());
        reference.insert(ID, INSIDE, LEVEL, "a", bounds);
        return reference.getEntityLocations(ID);
    }

    private static void assertNothingStored(AbstractSpatialIndex<?, LongEntityID, String> index) {
        assertFalse(index.containsEntity(ID), "no record");
        assertEquals(0, index.entityCount());
        assertEquals(0, index.nodeCount());
    }

    private static Point3f[] outside(DomainIndexKind kind) {
        if (kind == DomainIndexKind.PRISM) {
            return new Point3f[] { new Point3f(-0.1f, 0.5f, 0.5f), new Point3f(0.5f, 0.5f, 1.0f) };
        }
        return new Point3f[] { new Point3f(-1, 5, 5), new Point3f(EDGE, 5, 5) };
    }

    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "SFC", "TETREE", "PRISM" })
    void anInsertOutsideTheDomainIsRefusedBeforeAnythingIsWritten(DomainIndexKind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());
        for (var position : outside(kind)) {
            assertThrows(IllegalArgumentException.class, () -> index.insert(ID, position, LEVEL, "a"),
                         position.toString());
            assertNothingStored(index);
            assertThrows(IllegalArgumentException.class,
                         () -> index.insert(ID, position, LEVEL, "a", centredBelowZero()), position.toString());
            assertNothingStored(index);
        }
    }

    @ParameterizedTest
    @EnumSource
    void anInsertAtALevelThatDoesNotExistLeavesNoRecord(DomainIndexKind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());
        var position = kind == DomainIndexKind.PRISM ? new Point3f(0.5f, 0.5f, 0.5f) : INSIDE;

        assertThrows(Throwable.class, () -> index.insert(ID, position, (byte) 22, "a"));

        assertNothingStored(index);
    }

    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "SFC", "TETREE" })
    void aPositionBatchWithAPositionPastTheEdgeStoresNothing(DomainIndexKind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());

        assertThrows(IllegalArgumentException.class,
                     () -> index.insertBatch(List.of(INSIDE, new Point3f(EDGE, 5, 5)), List.of("a", "b"), LEVEL));

        assertNothingStored(index);
    }

    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "SFC", "TETREE", "PYRAMID" })
    void memoryOptimizedSpanningStoresABoxCentredBelowZeroInTheCellsThereAre(DomainIndexKind kind) {
        var index = kind.create(EntitySpanningPolicy.memoryOptimized());

        index.insert(ID, INSIDE, LEVEL, "a", centredBelowZero());

        assertEquals(cellsOfSingleSpanningInsert(kind, centredBelowZero()), index.getEntityLocations(ID));
    }

    /** Under load the adaptive policy takes the memory-efficient path. */
    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "SFC", "TETREE", "PYRAMID" })
    void adaptiveSpanningUnderLoadStoresABoxCentredBelowZeroInTheCellsThereAre(DomainIndexKind kind) {
        var index = kind.create(EntitySpanningPolicy.adaptive());
        index.insert(LOAD, new Point3f(5000, 5000, 5000), LEVEL, "load", cube(5000, 5600));
        assertTrue(index.nodeCount() > 200, "loaded past 100 nodes to an entity");

        index.insert(ID, INSIDE, LEVEL, "a", centredBelowZero());

        assertEquals(cellsOfSingleSpanningInsert(kind, centredBelowZero()), index.getEntityLocations(ID));
    }

    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "SFC", "TETREE", "PYRAMID" })
    void aSpanningBatchStoresABoxCentredBelowZeroInTheCellsThereAre(DomainIndexKind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());

        var id = index.insertBatchWithSpanning(List.of(centredBelowZero()), List.of("a"), LEVEL).get(0);

        assertEquals(cellsOfSingleSpanningInsert(kind, centredBelowZero()), index.getEntityLocations(id));
        assertEquals(new Point3f(0, 0, 0), index.getEntityPosition(id), "the nearest point to the centre with a cell");
    }

    /** A box too small to span takes the batch's single-node branch. */
    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "SFC", "TETREE", "PYRAMID" })
    void aSpanningBatchStoresASmallBoxCentredBelowZero(DomainIndexKind kind) {
        var index = kind.create(EntitySpanningPolicy.memoryOptimized());

        var id = index.insertBatchWithSpanning(List.of(cube(-3, 1)), List.of("a"), LEVEL).get(0);

        assertEquals(1, index.getEntitySpanCount(id));
        assertTrue(index.lookup(new Point3f(0, 0, 0), LEVEL).contains(id));
    }

    @ParameterizedTest
    @EnumSource(names = { "PRISM" })
    void aPrismBatchStoresABoxCentredOutsideTheWorld(DomainIndexKind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());

        var ids = index.insertBatchWithSpanning(List.of(cube(-0.5f, 0.1f), cube(0.9f, 1.5f)), List.of("a", "b"), LEVEL);

        assertEquals(new Point3f(0, 0, 0), index.getEntityPosition(ids.get(0)));
        var last = Math.nextDown(1.0f);
        assertEquals(new Point3f(last, last, last), index.getEntityPosition(ids.get(1)));
        // both boxes reach into the world, and each is spanned over what of it is there: the two prisms of the finest
        // square that holds that part, since any finer level gives it 16, more than the prisms one box may take
        assertEquals(2, index.getEntitySpanCount(ids.get(0)));
        assertEquals(2, index.getEntitySpanCount(ids.get(1)));

        // and one long in x, whose part in the world is in two squares at level 3 and four at level 4: the limit of
        // four prisms files it at level 3, where a limit of two would take two and one of eight would take eight
        var longBox = new EntityBounds(new Point3f(-0.6f, 0.01f, 0.01f), new Point3f(0.2f, 0.05f, 0.05f));
        var third = index.insertBatchWithSpanning(List.of(longBox), List.of("c"), LEVEL).get(0);
        assertEquals(4, index.getEntitySpanCount(third));
    }

    /** A pyramid index files a position outside the domain under a reserved cell, and keeps doing so. */
    @ParameterizedTest
    @EnumSource(names = { "PYRAMID" })
    void aPyramidIndexRefusesNoPosition(DomainIndexKind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());

        index.insert(ID, new Point3f(-1, 5, 5), LEVEL, "a");
        index.updateEntity(ID, new Point3f(EDGE, 5, 5), LEVEL);

        assertEquals(new Point3f(EDGE, 5, 5), index.getEntityPosition(ID));
        assertEquals(1, index.getEntitySpanCount(ID));
    }

    /** A position written straight to the entity manager is read by the next subdivision of its node. */
    @ParameterizedTest
    @EnumSource(names = { "OCTREE", "SFC", "TETREE", "PRISM" })
    void aDirectWriteOutsideTheDomainIsRefused(DomainIndexKind kind) {
        var index = kind.create(EntitySpanningPolicy.withSpanning());
        var at = kind == DomainIndexKind.PRISM ? new Point3f(0.1f, 0.1f, 0.1f) : new Point3f(100, 100, 100);
        index.insert(ID, at, (byte) 10, "a");
        var manager = index.getEntityManager();

        for (var bad : outside(kind)) {
            assertThrows(IllegalArgumentException.class, () -> manager.updateEntityPosition(ID, bad), "" + bad);
            assertThrows(IllegalArgumentException.class,
                         () -> manager.createOrUpdateEntity(ID, "b", bad, null), "" + bad);
        }

        assertEquals(at, index.getEntityPosition(ID));
        assertEquals("a", index.getEntity(ID));
    }
}
