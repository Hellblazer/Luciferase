// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.SmallSpanLimit;
import com.hellblazer.luciferase.lucien.SpatialKey;
import com.hellblazer.luciferase.lucien.collision.BoxShape;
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
import java.util.ArrayList;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A move within a tree by a forest entity manager files an entity for the level it was asked for, not for the level of
 * the cells that hold it: those can be coarser, for a box or a pyramid index's tetrahedron, and each move would go on
 * from them.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class ForestMoveLevelTest {

    private static final byte LEVEL = 10;

    enum Index {
        OCTREE(1 << 20, 5000), TETREE(1 << 20, 5000), SFC_ARRAY(1 << 20, 5000), PYRAMID(1 << 20, 5000),
        PRISM(1 << 14, 200);

        /** Positions lie within this of the origin on each axis. */
        private final int   side;
        /** The half width of a box that takes more cells of level 10 than the small spanning limit. */
        private final float half;

        Index(int side, float half) {
            this.side = side;
            this.half = half;
        }

        private Point3f somewhere(Random random) {
            return new Point3f(side / 8f + random.nextFloat() * side / 2f, side / 8f + random.nextFloat() * side / 2f,
                               side / 8f + random.nextFloat() * side / 2f);
        }
    }

    /** A forest of one tree of a kind, its entity manager and the tree. */
    private record One<K extends SpatialKey<K>>(ForestEntityManager<K, LongEntityID, String> manager,
                                                AbstractSpatialIndex<K, LongEntityID, String> tree, String treeId) {
        static <K extends SpatialKey<K>> One<K> of(AbstractSpatialIndex<K, LongEntityID, String> tree) {
            var forest = new Forest<K, LongEntityID, String>();
            var treeId = forest.addTree(tree);
            return new One<>(new ForestEntityManager<>(forest, new SequentialLongIDGenerator()), tree, treeId);
        }

        /** Held by the manager, and asked of the tree at level 10. */
        void insert(LongEntityID id, Point3f at) {
            manager.insertInto(treeId, id, "a", at, null);
            tree.updateEntity(id, at, LEVEL);
        }
    }

    private static One<?> one(Index kind) {
        var ids = new SequentialLongIDGenerator();
        var spanning = EntitySpanningPolicy.withSpanning();
        return switch (kind) {
            case OCTREE -> One.of(new Octree<LongEntityID, String>(ids, 100, (byte) 21, spanning));
            case TETREE -> One.of(new Tetree<LongEntityID, String>(ids, 100, (byte) 21, spanning));
            case SFC_ARRAY -> One.of(new SFCArrayIndex<LongEntityID, String>(ids, 100, (byte) 21, spanning));
            case PYRAMID -> One.of(new PyramidIndex<LongEntityID, String>(ids, 100, (byte) 21, spanning));
            case PRISM -> One.of(new Prism<LongEntityID, String>(ids, 65_536, 21));
        };
    }

    @ParameterizedTest
    @EnumSource(Index.class)
    void pointsMovedAgainAndAgainStayFoundAtTheLevelAsked(Index kind) {
        var one = one(kind);
        var random = new Random(496);
        var at = new ArrayList<Point3f>();
        for (var i = 0; i < 50; i++) {
            at.add(kind.somewhere(random));
            one.insert(new LongEntityID(i), at.get(i));
        }

        for (var move = 0; move < 500; move++) {
            var i = move % 50;
            at.set(i, kind.somewhere(random));
            assertTrue(one.manager().updatePosition(new LongEntityID(i), at.get(i)));
        }

        var lost = new ArrayList<Integer>();
        for (var i = 0; i < 50; i++) {
            var id = new LongEntityID(i);
            if (!one.tree().lookup(at.get(i), LEVEL).contains(id)) {
                lost.add(i);
            }
            assertEquals(LEVEL, one.tree().getEntityManager().getInsertLevel(id), "the level asked of " + i);
        }
        assertEquals(java.util.List.of(), lost, "not found at their own position");
    }

    /** Where no node splits, a point is held in the cell a fresh insert at the level asked would put it in. */
    @ParameterizedTest
    @EnumSource(value = Index.class, names = { "SFC_ARRAY", "PYRAMID", "PRISM" })
    void aMovedPointIsHeldWhereAnInsertWouldPutIt(Index kind) {
        var one = one(kind);
        var random = new Random(497);
        var id = new LongEntityID(1);
        one.insert(id, kind.somewhere(random));
        for (var move = 0; move < 20; move++) {
            var to = kind.somewhere(random);
            var fresh = one(kind);
            fresh.tree().insert(id, to, LEVEL, "a");

            assertTrue(one.manager().updatePosition(id, to));

            assertEquals(fresh.tree().getEntityLocations(id), one.tree().getEntityLocations(id), "move " + move);
        }
    }

    /** A box that takes more cells than the limit is filed in coarser ones, and each move starts from the level asked. */
    @ParameterizedTest
    @EnumSource(Index.class)
    void aBoxFiledCoarserIsFoundAtTheLevelAskedAfterAMove(Index kind) {
        var one = one(kind);
        SmallSpanLimit.apply(one.tree());
        var random = new Random(498);
        var id = new LongEntityID(1);
        var at = kind.somewhere(random);
        one.insert(id, at);
        one.tree().setCollisionShape(id, new BoxShape(new Point3f(at), kind.half, kind.half, kind.half));
        assertTrue(SmallSpanLimit.filedCoarser(one.tree(), id, LEVEL), "filed coarser");

        for (var move = 0; move < 10; move++) {
            var to = kind.somewhere(random);
            assertTrue(one.manager().updatePosition(id, to));
            assertTrue(one.tree().lookup(to, LEVEL).contains(id), "found after move " + move);
        }
        assertEquals(LEVEL, one.tree().getEntityManager().getInsertLevel(id), "the level asked");
    }
}
