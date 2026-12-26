// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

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
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An entity's box and its collision shape, on each kind of index. The later of the two gives the box: a shape gives the
 * entity the shape's box, and a box given after it stands, moves with the entity, and outlasts the shape. The index
 * files the entity by the box it has.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class EntityShapeAndBoxTest {

    /** A point well inside the world of every index, a prism's included. */
    private static final Point3f      AT    = new Point3f(5000, 5000, 5000);
    private static final EntityBounds GIVEN = new EntityBounds(new Point3f(2000, 2000, 2000),
                                                               new Point3f(4000, 4000, 4000));

    enum Index {
        OCTREE(10), TETREE(10), SFC_ARRAY(10), PYRAMID(10), PRISM(5);

        /** The level of cells 2048 wide. */
        private final byte level;

        Index(int level) {
            this.level = (byte) level;
        }

        AbstractSpatialIndex<?, LongEntityID, String> create() {
            var ids = new SequentialLongIDGenerator();
            var spanning = EntitySpanningPolicy.withSpanning();
            return switch (this) {
                case OCTREE -> new Octree<>(ids, 100, (byte) 21, spanning);
                case TETREE -> new Tetree<>(ids, 100, (byte) 21, spanning);
                case SFC_ARRAY -> new SFCArrayIndex<>(ids, 100, (byte) 21, spanning);
                case PYRAMID -> new PyramidIndex<>(ids, 100, (byte) 21, spanning);
                case PRISM -> new Prism<>(ids, 65_536, 21);
            };
        }
    }

    private final LongEntityID id = new LongEntityID(1);

    private static EntityBounds shifted(EntityBounds bounds, float dx) {
        var min = bounds.getMin();
        var max = bounds.getMax();
        min.x += dx;
        max.x += dx;
        return new EntityBounds(min, max);
    }

    /**
     * A box of no thickness in z, through the entity's position: after a move it still passes through the position, so a
     * lookup there finds it. Adding the difference of the two positions to the corners left it off by a rounding.
     */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aBoxOfNoThicknessStillPassesThroughThePositionAfterAMove(Index kind) {
        var index = kind.create();
        var random = new Random(1);
        var lost = 0;
        for (var i = 0; i < 500; i++) {
            var entity = new LongEntityID(i);
            var from = somewhere(random);
            var half = 100 + random.nextFloat() * 5000;
            index.insert(entity, from, kind.level, "a",
                         new EntityBounds(new Point3f(from.x - half, from.y - half, from.z),
                                          new Point3f(from.x + half, from.y + half, from.z)));
            var to = somewhere(random);
            index.updateEntity(entity, to, kind.level);

            var box = index.getEntityBounds(entity);
            assertTrue(box.getMinZ() == to.z && box.getMaxZ() == to.z, "box " + i + " at z " + box.getMinZ() + " of "
                                                                       + to.z);
            if (!index.lookup(to, kind.level).contains(entity)) {
                lost++;
            }
        }
        assertEquals(0, lost, "entities not found at their own position");
    }

    private static Point3f somewhere(Random random) {
        return new Point3f(6000 + random.nextFloat() * 24_000, 6000 + random.nextFloat() * 24_000,
                           100 + random.nextFloat() * 60_000);
    }

    @ParameterizedTest
    @EnumSource(Index.class)
    void aMoveKeepsABoxGivenAfterTheShape(Index kind) {
        var index = kind.create();
        index.insert(id, AT, kind.level, "a");
        index.setCollisionShape(id, new SphereShape(new Point3f(AT), 5));
        index.getEntityManager().setEntityBounds(id, GIVEN);

        index.updateEntity(id, new Point3f(AT.x + 1, AT.y, AT.z), kind.level);

        assertEquals(shifted(GIVEN, 1), index.getEntityBounds(id));
        assertTrue(index.entitiesInRegion(new Spatial.Cube(3900, 3900, 3900, 50)).contains(id),
                   "a region at the far corner of the box finds it");
    }

    @ParameterizedTest
    @EnumSource(Index.class)
    void aMoveTakesTheShapesBoxWithTheShape(Index kind) {
        var index = kind.create();
        index.insert(id, AT, kind.level, "a");
        index.setCollisionShape(id, new SphereShape(new Point3f(AT), 5));

        index.updateEntity(id, new Point3f(AT.x + 1, AT.y, AT.z), kind.level);

        assertEquals(new EntityBounds(new Point3f(AT.x + 1, AT.y, AT.z), 5), index.getEntityBounds(id));
    }

    /** A shape set on an entity files it as an insert with the shape's box would. */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aShapeFilesTheEntityByItsBox(Index kind) {
        var inside = new Point3f(AT.x + 2500, AT.y, AT.z);
        var inserted = kind.create();
        inserted.insert(id, AT, kind.level, "a", new EntityBounds(AT, 3000));
        assertTrue(inserted.lookup(inside, kind.level).contains(id), "a box given to an insert is found there");

        var shaped = kind.create();
        shaped.insert(id, AT, kind.level, "a");
        shaped.setCollisionShape(id, new SphereShape(new Point3f(AT), 3000));

        assertAll(() -> assertTrue(shaped.lookup(inside, kind.level).contains(id), "found inside the shape's box"),
                  () -> assertEquals(inserted.getEntityManager().getEntityLocations(id),
                                     shaped.getEntityManager().getEntityLocations(id)));
    }

    /** And a shape taken away leaves the entity filed as a point. */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aShapeTakenAwayFilesTheEntityAsAPoint(Index kind) {
        var point = kind.create();
        point.insert(id, AT, kind.level, "a");

        var shaped = kind.create();
        shaped.insert(id, AT, kind.level, "a");
        shaped.setCollisionShape(id, new SphereShape(new Point3f(AT), 3000));
        shaped.setCollisionShape(id, null);

        assertNull(shaped.getEntityBounds(id));
        assertEquals(point.getEntityManager().getEntityLocations(id), shaped.getEntityManager().getEntityLocations(id));
    }

    /** Taking a shape away takes away the box the shape gave, not one the caller gave. */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aGivenBoxOutlastsTheShape(Index kind) {
        var index = kind.create();
        index.insert(id, AT, kind.level, "a", GIVEN);
        index.setCollisionShape(id, null);
        assertEquals(GIVEN, index.getEntityBounds(id), "there was no shape");

        index.setCollisionShape(id, new SphereShape(new Point3f(AT), 5));
        assertEquals(new EntityBounds(AT, 5), index.getEntityBounds(id), "a shape gives the entity its box");
        index.getEntityManager().setEntityBounds(id, GIVEN);
        index.setCollisionShape(id, null);
        assertEquals(GIVEN, index.getEntityBounds(id), "a box given after the shape");
    }
}
