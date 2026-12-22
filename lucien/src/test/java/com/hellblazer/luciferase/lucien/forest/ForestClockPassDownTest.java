/**
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with this program. If not, see
 * <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.common.time.TestClock;
import com.hellblazer.luciferase.lucien.SpatialIndex;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.forest.AdaptiveForest.AdaptationConfig;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.lang.reflect.Method;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * The tree metadata and load metrics that forests build read the forest's clock (Luciferase-mt7hi).
 *
 * @author hal.hildebrand
 */
class ForestClockPassDownTest {

    private static final long NOW = 42_000;

    private static Octree<LongEntityID, String> octree() {
        return new Octree<>(new SequentialLongIDGenerator());
    }

    private static AdaptiveForest<MortonKey, LongEntityID, String> adaptive(
    AdaptationConfig.SubdivisionStrategy strategy) {
        var config = AdaptationConfig.builder().subdivisionStrategy(strategy).build();
        var forest = new AdaptiveForest<MortonKey, LongEntityID, String>(ForestConfig.defaultConfig(), config,
                                                                         new SequentialLongIDGenerator());
        forest.setClock(new TestClock(NOW));
        return forest;
    }

    /** The adaptation steps run on the forest's executor; run one here instead. */
    private static void run(AdaptiveForest<?, ?, ?> forest, String method, Class<?> type, Object... arguments)
    throws Exception {
        var types = new Class<?>[arguments.length];
        java.util.Arrays.fill(types, type);
        Method step = AdaptiveForest.class.getDeclaredMethod(method, types);
        step.setAccessible(true);
        step.invoke(forest, arguments);
    }

    private static List<Instant> creationTimesBesides(Forest<MortonKey, LongEntityID, String> forest,
                                                      String... known) {
        var skip = List.of(known);
        return forest.getAllTrees()
                     .stream()
                     .filter(tree -> !skip.contains(tree.getTreeId()))
                     .map(tree -> ((TreeMetadata) tree.getMetadata("metadata")).getCreationTimestamp())
                     .toList();
    }

    private static void subdivisionStampsChildrenOnTheForestClock(AdaptationConfig.SubdivisionStrategy strategy,
                                                                  int children) throws Exception {
        var forest = adaptive(strategy);
        try {
            var bounds = new CubicBounds(new EntityBounds(new Point3f(0, 0, 0), new Point3f(64, 64, 64)));
            var parent = forest.addTree(octree(), TreeMetadata.builder()
                                                            .name("bounded")
                                                            .treeType(TreeMetadata.TreeType.OCTREE)
                                                            .property("initialBounds", bounds)
                                                            .build());

            run(forest, "considerSubdivision", String.class, parent);

            assertEquals(java.util.Collections.nCopies(children, Instant.ofEpochMilli(NOW)),
                         creationTimesBesides(forest, parent));
        } finally {
            forest.shutdown();
        }
    }

    @Test
    void octantChildrenAreStampedByTheForestClock() throws Exception {
        subdivisionStampsChildrenOnTheForestClock(AdaptationConfig.SubdivisionStrategy.OCTANT, 8);
    }

    @Test
    void tetrahedralChildrenAreStampedByTheForestClock() throws Exception {
        subdivisionStampsChildrenOnTheForestClock(AdaptationConfig.SubdivisionStrategy.TETRAHEDRAL, 6);
    }

    @Test
    void aMergedTreeIsStampedByTheForestClock() throws Exception {
        var forest = adaptive(AdaptationConfig.SubdivisionStrategy.OCTANT);
        try {
            var first = forest.getTree(forest.addTree(octree()));
            var second = forest.getTree(forest.addTree(octree()));

            run(forest, "mergeTrees", TreeNode.class, first, second);

            assertEquals(List.of(Instant.ofEpochMilli(NOW)), creationTimesBesides(forest));
        } finally {
            forest.shutdown();
        }
    }

    @Test
    void aHierarchicalLevelTreeIsStampedByTheForestClock() {
        var forest = new HierarchicalForest<MortonKey, LongEntityID, String>(new SequentialLongIDGenerator());
        forest.setClock(new TestClock(NOW));

        forest.createLevelTree(1, new EntityBounds(new Point3f(0, 0, 0), new Point3f(64, 64, 64)), "level");

        assertEquals(List.of(Instant.ofEpochMilli(NOW)), creationTimesBesides(forest));
    }

    @Test
    void theLoadBalancersQueryRateRunsOnItsClock() {
        var clock = new TestClock(1_000);
        var balancer = new ForestLoadBalancer<MortonKey, LongEntityID, String>();
        balancer.setClock(clock);
        Map<Integer, SpatialIndex<MortonKey, LongEntityID, String>> trees = Map.of(0, octree());
        balancer.collectMetrics(trees);
        for (int i = 0; i < 10; i++) {
            balancer.recordQuery(0, 5);
        }

        clock.advance(2_000);

        assertEquals(5.0, balancer.getMetrics(0).getQueryRate(), 0.0);
    }

    private static Instant stampOf(Forest<MortonKey, LongEntityID, String> forest, TreeMetadata metadata) {
        var id = forest.addTree(octree(), metadata);
        return ((TreeMetadata) forest.getTree(id).getMetadata("metadata")).getCreationTimestamp();
    }

    private static TreeMetadata.Builder metadata() {
        return TreeMetadata.builder().name("tree").treeType(TreeMetadata.TreeType.OCTREE);
    }

    @Test
    void aClockedForestStampsMetadataBuiltWithoutATimestampOrAClock() {
        var forest = new Forest<MortonKey, LongEntityID, String>();
        forest.setClock(new TestClock(NOW));

        assertEquals(Instant.ofEpochMilli(NOW), stampOf(forest, metadata().build()));
    }

    /** A default stamp a forest has already stored is a real creation time, and moving the tree keeps it. */
    @Test
    void metadataCarriedFromAnUnclockedForestKeepsItsTime() {
        var unclocked = new Forest<MortonKey, LongEntityID, String>();
        var id = unclocked.addTree(octree(), metadata().build());
        var carried = (TreeMetadata) unclocked.getTree(id).getMetadata("metadata");
        var clocked = new Forest<MortonKey, LongEntityID, String>();
        clocked.setClock(new TestClock(NOW));

        assertEquals(carried.getCreationTimestamp(), stampOf(clocked, carried));
        assertNotEquals(Instant.ofEpochMilli(NOW), stampOf(clocked, carried));
    }

    /** A clocked forest stores a stamped copy, so the instance it was given is still nobody's record. */
    @Test
    void oneBuiltInstanceGivenToAClockedForestTwiceIsStampedByItsClockTwice() {
        var forest = new Forest<MortonKey, LongEntityID, String>();
        forest.setClock(new TestClock(NOW));
        var template = metadata().build();

        assertEquals(Instant.ofEpochMilli(NOW), stampOf(forest, template));
        assertEquals(Instant.ofEpochMilli(NOW), stampOf(forest, template));
    }

    @Test
    void aClockedForestKeepsATimestampOrAClockTheMetadataWasGiven() {
        var forest = new Forest<MortonKey, LongEntityID, String>();
        forest.setClock(new TestClock(NOW));

        assertEquals(Instant.ofEpochMilli(5), stampOf(forest, metadata().creationTimestamp(Instant.ofEpochMilli(5))
                                                                        .build()));
        assertEquals(Instant.ofEpochMilli(7), stampOf(forest, metadata().clock(new TestClock(7)).build()));
    }

    @Test
    void aForestWithoutAClockStoresTheMetadataItWasGiven() {
        var forest = new Forest<MortonKey, LongEntityID, String>();
        var built = metadata().build();

        var id = forest.addTree(octree(), built);

        assertSame(built, forest.getTree(id).getMetadata("metadata"));
    }
}
