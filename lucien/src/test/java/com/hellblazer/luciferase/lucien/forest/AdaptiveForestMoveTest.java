// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.collision.SphereShape;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The move of an entity from one tree of an adaptive forest to another: a query of the forest made while the entity is
 * in neither tree waits and finds it once, and what the entity carries goes with it.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class AdaptiveForestMoveTest {

    private static final float SIDE = 1024;

    @ParameterizedTest
    @EnumSource(MidMove.Query.class)
    void aQueryMadeDuringAMoveFindsTheEntityOnce(MidMove.Query query) throws Exception {
        var forest = forest();
        // one tree at a time on the calling thread, so that the query's thread waits only for the move
        var queries = MidMove.oneThread(forest);
        try {
            var index = new MidMove.Hooked();
            var root = root(forest, index);
            var positions = fill(forest, index, root);
            MidMove.foundOnce(index, forest::checkAndAdapt,
                              id -> query.ask(forest, queries, positions.get((int) id.getValue())));
        } finally {
            queries.shutdown();
            forest.shutdown();
        }
    }

    /**
     * An entity given a box after its collision shape keeps that box, and the tree it goes to grows to the box, so that
     * a query at the far end of the box is routed there.
     */
    @Test
    void aMoveKeepsTheGivenBoxAndGrowsTheTargetToIt() throws Exception {
        var forest = forest();
        try {
            var index = new Octree<LongEntityID, String>(new SequentialLongIDGenerator());
            var root = root(forest, index);
            fill(forest, index, root);
            var id = new LongEntityID(1000);
            var position = new Point3f(100, 100, 100);
            index.insert(id, position, (byte) 10, "boxed");
            forest.trackEntityInsertion(root.getTreeId(), id, position);
            index.setCollisionShape(id, new SphereShape(position, 20));
            // it reaches into the octant past the one that holds its position
            var box = new EntityBounds(new Point3f(97, 97, 97), new Point3f(900, 103, 103));
            index.getEntityManager().setEntityBounds(id, box);

            forest.checkAndAdapt();

            assertFalse(index.containsEntity(id), "the entity moved");
            var holder = forest.getLeaves()
                               .stream()
                               .filter(tree -> tree.getSpatialIndex().containsEntity(id))
                               .findFirst()
                               .orElseThrow();
            var held = holder.getSpatialIndex().getEntityBounds(id);
            assertEquals(box.getMin(), held.getMin());
            assertEquals(box.getMax(), held.getMax());
            var farEnd = new Point3f(899, 100, 100);
            assertTrue(forest.routeQuery(new EntityBounds(farEnd, farEnd)).anyMatch(tree -> tree == holder),
                       "a query at the far end of the box is routed to the tree that holds it");
        } finally {
            forest.shutdown();
        }
    }

    /** A forest whose adaptations run on the calling thread. */
    static AdaptiveForest<MortonKey, LongEntityID, String> forest() throws ReflectiveOperationException {
        var config = AdaptiveForest.AdaptationConfig.builder()
                                                    .subdivisionStrategy(
                                                    AdaptiveForest.AdaptationConfig.SubdivisionStrategy.OCTANT)
                                                    .maxEntitiesPerTree(10)
                                                    .minEntitiesPerTree(1000)
                                                    .densityThreshold(Float.MAX_VALUE)
                                                    .minTreeVolume(1.0f)
                                                    .enableAutoSubdivision(false)
                                                    .enableAutoMerging(false)
                                                    .build();
        var forest = new AdaptiveForest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig(), config,
                                                                        new SequentialLongIDGenerator(), "move");
        var field = AdaptiveForest.class.getDeclaredField("adaptationExecutor");
        field.setAccessible(true);
        ((ScheduledExecutorService) field.get(forest)).shutdownNow();
        field.set(forest, new ScheduledThreadPoolExecutor(1) {
            @Override
            public void execute(Runnable command) {
                command.run();
            }
        });
        return forest;
    }

    static TreeNode<MortonKey, LongEntityID, String> root(
    AdaptiveForest<MortonKey, LongEntityID, String> forest, Octree<LongEntityID, String> index) {
        var metadata = TreeMetadata.builder()
                                   .name("root")
                                   .treeType(TreeMetadata.TreeType.OCTREE)
                                   .property("initialBounds", new CubicBounds(
                                   new EntityBounds(new Point3f(0, 0, 0), new Point3f(SIDE, SIDE, SIDE))))
                                   .build();
        return forest.getTree(forest.addTree(index, metadata));
    }

    /** Thirty points, ids 0 to 29: enough for the root to split. */
    static List<Point3f> fill(AdaptiveForest<MortonKey, LongEntityID, String> forest,
                                      Octree<LongEntityID, String> index,
                                      TreeNode<MortonKey, LongEntityID, String> root) {
        var random = new Random(53);
        var positions = new ArrayList<Point3f>();
        for (var i = 0; i < 30; i++) {
            var p = new Point3f(1 + random.nextFloat() * (SIDE - 2), 1 + random.nextFloat() * (SIDE - 2),
                                1 + random.nextFloat() * (SIDE - 2));
            var id = new LongEntityID(i);
            index.insert(id, p, (byte) 10, "e");
            forest.trackEntityInsertion(root.getTreeId(), id, p);
            positions.add(p);
        }
        return positions;
    }
}
