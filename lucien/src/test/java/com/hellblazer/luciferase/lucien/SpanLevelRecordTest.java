// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.CubicBounds;
import com.hellblazer.luciferase.lucien.forest.DynamicForestManager;
import com.hellblazer.luciferase.lucien.forest.Forest;
import com.hellblazer.luciferase.lucien.forest.ForestEntityManager;
import com.hellblazer.luciferase.lucien.forest.ForestLoadBalancer;
import com.hellblazer.luciferase.lucien.forest.TreeMetadata;
import com.hellblazer.luciferase.lucien.tetree.Tetree;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.HashMap;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** When the level an entity was spanned at is recorded, and what a later move does with it. */
class SpanLevelRecordTest {
    /** Cells 1024 wide. */
    private static final byte         LEVEL = 11;
    private static final LongEntityID ID    = new LongEntityID(1_000);
    private static final Point3f      AT    = new Point3f(1_000_001, 1_000_003, 1_000_007);

    private static Tetree<LongEntityID, String> tetree(EntitySpanningPolicy policy) {
        return new Tetree<>(new SequentialLongIDGenerator(), 4, (byte) 21, policy);
    }

    /** A small cube in the corner of a box centred on {@link #AT}. */
    private static Spatial.Cube corner(EntityBounds box) {
        return new Spatial.Cube(box.getMinX() + 10, box.getMinY() + 10, box.getMinZ() + 10, 5);
    }

    @Test
    void aBatchInsertRecordsTheLevelSoAForestCopySpansTheBox() {
        var forest = new Forest<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String>();
        var box = new EntityBounds(AT, 2_560);
        var domain = new EntityBounds(new Point3f(0, 0, 0),
                                      new Point3f(Constants.MAX_COORD, Constants.MAX_COORD, Constants.MAX_COORD));
        var trees = new String[2];
        for (int i = 0; i < trees.length; i++) {
            trees[i] = forest.addTree(tetree(EntitySpanningPolicy.withSpanning()), TreeMetadata.builder()
                                                                                               .name("t" + i)
                                                                                               .treeType(
                                                                                               TreeMetadata.TreeType.TETREE)
                                                                                               .property(
                                                                                               "initialBounds",
                                                                                               new CubicBounds(domain))
                                                                                               .build());
            forest.getTree(trees[i]).expandGlobalBounds(domain);
        }
        var manager = new DynamicForestManager<>(forest, new ForestEntityManager<>(forest, new SequentialLongIDGenerator()),
                                                 () -> tetree(EntitySpanningPolicy.withSpanning()));
        var id = forest.getTree(trees[0])
                       .getSpatialIndex()
                       .insertBatchWithSpanning(List.of(box), List.of("a"), LEVEL)
                       .get(0);

        assertTrue(manager.mergeTrees(new DynamicForestManager.MergeGroup(List.of(trees[1], trees[0]), trees[1])));

        var target = forest.getTree(trees[1]).getSpatialIndex();
        assertEquals(LEVEL, target.getEntityManager().getSpanLevel(id), "carried");
        assertTrue(target.entitiesInRegion(corner(box)).contains(id), "found in the far corner of its box");
    }

    @Test
    void anInsertUnderALiveIdForgetsTheLevelSpannedBefore() {
        var index = tetree(EntitySpanningPolicy.withSpanning());
        var box = new EntityBounds(AT, 1_536);
        index.insert(ID, AT, LEVEL, "a", box);
        assertEquals(LEVEL, index.getEntityManager().getSpanLevel(ID), "fixture: spanned");

        // Coarser than before: the box is taken up at the level of this insert, not the one spanned at before
        index.insert(ID, AT, (byte) 7, "b", box);
        assertEquals(7, index.getEntityManager().getSpanLevel(ID), "with a box");

        index.insert(ID, AT, (byte) 7, "c");
        assertEquals(-1, index.getEntityManager().getSpanLevel(ID), "without one");
    }

    /** The level is kept apart from the entity's record, and goes when the record does. */
    @Test
    void aRemovedOrClearedEntityHasNoSpanLevel() {
        var index = tetree(EntitySpanningPolicy.withSpanning());
        var box = new EntityBounds(AT, 1_536);
        index.insert(ID, AT, LEVEL, "a", box);
        index.removeEntity(ID);
        assertEquals(-1, index.getEntityManager().getSpanLevel(ID), "removed");

        index.insert(ID, AT, LEVEL, "a", box);
        index.clear();
        assertEquals(-1, index.getEntityManager().getSpanLevel(ID), "cleared");
    }

    /** The memory-efficient path files a box two cells wide or less at its centre alone, and records the level. */
    @Test
    void aBoxFiledAtItsCentreIsSpannedByAForestCopyAndASplit() {
        var source = tetree(EntitySpanningPolicy.memoryOptimized());
        var target = tetree(EntitySpanningPolicy.memoryOptimized());
        var box = new EntityBounds(AT, 768);
        splitAround(source);
        source.insert(ID, AT, LEVEL, "a", box);
        // The cell of its position and that of its centre
        assertTrue(source.getEntitySpanCount(ID) <= 2, "fixture: filed at its centre, not over its box");
        assertEquals(LEVEL, source.getEntityManager().getSpanLevel(ID), "fixture: recorded");

        var trees = new HashMap<Integer, SpatialIndex<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String>>();
        trees.put(0, source);
        trees.put(1, target);
        new ForestLoadBalancer<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String>().executeMigration(
        new ForestLoadBalancer.MigrationPlan<>(0, 1, Set.of(ID), 0.5), trees, (id, out) -> out.set(AT));
        splitAround(target);

        assertTrue(target.getEntitySpanCount(ID) > 2, "spread over the cells of its box: "
                                                       + target.getEntityLocations(ID));
        assertTrue(target.entitiesInRegion(corner(box)).contains(ID), "found in the far corner of its box");
    }

    /** Entities close around {@link #AT} at every scale, and one across the domain: the tree splits down to them. */
    private static void splitAround(Tetree<LongEntityID, String> tree) {
        long next = 1;
        for (int i = 0; i < 20; i++) {
            for (var sign : new int[] { 1, -1 }) {
                var offset = sign * (1 << i);
                for (var near : List.of(new Point3f(AT.x + offset, AT.y, AT.z), new Point3f(AT.x, AT.y + offset, AT.z),
                                        new Point3f(AT.x, AT.y, AT.z + offset))) {
                    if (near.x >= 0 && near.y >= 0 && near.z >= 0 && near.x < Constants.MAX_COORD
                    && near.y < Constants.MAX_COORD && near.z < Constants.MAX_COORD) {
                        tree.insert(new LongEntityID(next++), near, (byte) 0, "near");
                    }
                }
            }
        }
        tree.insert(new LongEntityID(next), new Point3f(2_000_000, 2_000_000, 2_000_000), (byte) 0, "across");
    }
}
