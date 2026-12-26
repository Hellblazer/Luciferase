// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.collision.BoxShape;
import com.hellblazer.luciferase.lucien.collision.CollisionShape;
import com.hellblazer.luciferase.lucien.collision.SphereShape;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An entity filed again for a change of its box is filed for the level it was asked for, whatever cells held it before:
 * one whose box took it to the root cell goes back down.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class RefileLevelTest {

    enum Index {
        OCTREE(10, 1 << 20), TETREE(10, 1 << 20), SFC_ARRAY(10, 1 << 20), PYRAMID(10, 1 << 20), PRISM(5, 1 << 15);

        /** The level of cells 2048 wide. */
        private final byte    level;
        /**
         * Inside one cell of that level, clear of its faces and of the faces of the tetrahedra and prisms in it, and
         * just below the middle of the world: a box that reaches over the middle meets too many cells at every level
         * but the root's.
         */
        private final Point3f at;

        Index(int level, int middle) {
            this.level = (byte) level;
            this.at = new Point3f(middle - 1000, middle - 1100, middle - 1200);
        }

        AbstractSpatialIndex<?, LongEntityID, String> create() {
            var ids = new SequentialLongIDGenerator();
            var spanning = EntitySpanningPolicy.withSpanning();
            return SmallSpanLimit.apply(switch (this) {
                case OCTREE -> new Octree<>(ids, 100, (byte) 21, spanning);
                case TETREE -> new Tetree<>(ids, 100, (byte) 21, spanning);
                case SFC_ARRAY -> new SFCArrayIndex<>(ids, 100, (byte) 21, spanning);
                case PYRAMID -> new PyramidIndex<>(ids, 100, (byte) 21, spanning);
                case PRISM -> new Prism<>(ids, 65_536, 21);
            });
        }
    }

    private final LongEntityID id = new LongEntityID(1);

    /** A box over the middle of the world: it is filed in the root cell. */
    private static CollisionShape huge(Index kind) {
        return box(kind, 2000);
    }

    private static CollisionShape small(Index kind) {
        return box(kind, 40);
    }

    private static CollisionShape box(Index kind, float half) {
        return new BoxShape(new Point3f(kind.at), half, half, half);
    }

    /** The cells a fresh insert at the kind's level files the entity in, with {@code box} or as a point. */
    private Object freshCells(Index kind, EntityBounds box) {
        var fresh = kind.create();
        if (box == null) {
            fresh.insert(id, kind.at, kind.level, "a");
        } else {
            fresh.insert(id, kind.at, kind.level, "a", box);
        }
        return fresh.getEntityLocations(id);
    }

    private AbstractSpatialIndex<?, LongEntityID, String> holdingHuge(Index kind) {
        var index = kind.create();
        index.insert(id, kind.at, kind.level, "a", huge(kind).getAABB());
        assertTrue(index.getEntityLocations(id).stream().anyMatch(key -> key.getLevel() == 0),
                   "the huge box is filed in the root cell: " + index.getEntityLocations(id));
        return index;
    }

    private void assertFiledAsFresh(Index kind, AbstractSpatialIndex<?, LongEntityID, String> index, EntityBounds box) {
        assertEquals(freshCells(kind, box), index.getEntityLocations(id), "cells");
        assertTrue(index.lookup(kind.at, kind.level).contains(id), "found at its position at the level asked");
    }

    @ParameterizedTest
    @EnumSource(Index.class)
    void aBoxFiledCoarserAndReshapedSmallGoesBackToTheLevelAsked(Index kind) {
        var index = holdingHuge(kind);

        index.setCollisionShape(id, small(kind));

        assertFiledAsFresh(kind, index, small(kind).getAABB());
    }

    @ParameterizedTest
    @EnumSource(Index.class)
    void aBoxFiledCoarserAndTakenAwayLeavesAPointAtTheLevelAsked(Index kind) {
        var index = holdingHuge(kind);
        index.setCollisionShape(id, small(kind));
        index.setCollisionShape(id, huge(kind));

        index.setCollisionShape(id, null);

        assertFiledAsFresh(kind, index, null);
    }

    @ParameterizedTest
    @EnumSource(Index.class)
    void aBoxFiledCoarserAndReshapedLargerIsStillFoundAtTheLevelAsked(Index kind) {
        var index = holdingHuge(kind);
        var larger = box(kind, 4000);

        index.setCollisionShape(id, larger);

        assertTrue(index.lookup(kind.at, kind.level).contains(id), "found at its position at the level asked");
        assertEquals(freshCells(kind, larger.getAABB()), index.getEntityLocations(id), "cells");
    }

    @ParameterizedTest
    @EnumSource(Index.class)
    void shapesSetAndRemovedOverAndOverLeaveTheLevelAsItWas(Index kind) {
        var index = kind.create();
        index.insert(id, kind.at, kind.level, "a");

        for (var round = 0; round < 3; round++) {
            index.setCollisionShape(id, huge(kind));
            index.setCollisionShape(id, null);
            assertFiledAsFresh(kind, index, null);
            index.setCollisionShape(id, small(kind));
            index.setCollisionShape(id, null);
            assertFiledAsFresh(kind, index, null);
        }
    }

    @ParameterizedTest
    @EnumSource(Index.class)
    void aMoveToAnotherLevelIsTheLevelAShapeIsFiledFor(Index kind) {
        var index = holdingHuge(kind);
        var finer = (byte) (kind.level + 1);

        index.updateEntity(id, kind.at, finer);
        index.setCollisionShape(id, huge(kind));
        index.setCollisionShape(id, null);

        assertTrue(index.lookup(kind.at, finer).contains(id), "found at its position at the level moved at");
        assertTrue(index.getEntityLocations(id).stream().allMatch(key -> key.getLevel() == finer),
                   "filed at the level moved at: " + index.getEntityLocations(id));
    }

    @Test
    void aPrismBoxAtTheRootReshapedSmallIsFoundAtItsOwnPosition() {
        var prism = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), 1024, 21);
        var centre = new Point3f(512, 512, 512);
        prism.insert(id, centre, (byte) 3, "a", new BoxShape(new Point3f(centre), 300, 300, 300).getAABB());

        prism.setCollisionShape(id, new BoxShape(new Point3f(centre), 40, 40, 40));

        assertTrue(prism.lookup(centre, (byte) 3).contains(id));
    }

    @Test
    void aPrismEntityGivenAHugeShapeAndThenNoneIsBackAtItsLevel() {
        var prism = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), 65_536, 21);
        var centre = new Point3f(32_768, 32_768, 32_768);
        prism.insert(id, centre, (byte) 5, "a");

        prism.setCollisionShape(id, new SphereShape(new Point3f(centre), 5000));
        prism.setCollisionShape(id, null);

        assertTrue(prism.lookup(centre, (byte) 5).contains(id));
        assertTrue(prism.getEntityLocations(id).stream().allMatch(key -> key.getLevel() == 5));
    }

    @Test
    void manyPrismPointsGivenHugeShapesAndThenNoneAreBackAtTheirLevel() {
        var prism = new Prism<LongEntityID, String>(new SequentialLongIDGenerator(), 65_536, 21);
        var random = new Random(494);
        var positions = new ArrayList<Point3f>();
        for (var i = 0; i < 200; i++) {
            var position = new Point3f(1 + random.nextFloat() * 30_000, 1 + random.nextFloat() * 30_000,
                                       1 + random.nextFloat() * 60_000);
            positions.add(position);
            prism.insert(new LongEntityID(i), position, (byte) 5, "p");
        }

        for (var i = 0; i < positions.size(); i++) {
            var entity = new LongEntityID(i);
            prism.setCollisionShape(entity, new SphereShape(new Point3f(positions.get(i)), 1_000_000));
            prism.setCollisionShape(entity, null);
        }

        for (var i = 0; i < positions.size(); i++) {
            var entity = new LongEntityID(i);
            assertTrue(prism.lookup(positions.get(i), (byte) 5).contains(entity), "entity " + i);
            assertTrue(prism.getEntityLocations(entity).stream().allMatch(key -> key.getLevel() == 5), "entity " + i);
        }
    }
}
