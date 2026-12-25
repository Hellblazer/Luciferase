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

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.balancing.BalanceConfiguration;
import com.hellblazer.luciferase.lucien.balancing.BalanceResult;
import com.hellblazer.luciferase.lucien.balancing.DefaultParallelBalancer;
import com.hellblazer.luciferase.lucien.balancing.TreeBalancer;
import com.hellblazer.luciferase.lucien.entity.EntityBounds;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;
import org.junit.jupiter.api.Test;

import javax.vecmath.Point3f;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static com.hellblazer.luciferase.lucien.forest.ForestTestUtil.awaitAdaptation;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The balance phase writes to every tree of a forest that takes writes, and passes over one that does not. */
class ForestBalancePhaseTest extends ForestLockFixture {

    /** The indexes that have been asked to rebalance, and those that have done it. */
    private final Set<AbstractSpatialIndex<?, ?, ?>> asked      = ConcurrentHashMap.newKeySet();
    private final Set<AbstractSpatialIndex<?, ?, ?>> rebalanced = ConcurrentHashMap.newKeySet();

    private class Counted extends Octree<LongEntityID, String> {
        Counted() {
            super(idGenerator);
        }

        @Override
        public TreeBalancer.RebalancingResult rebalanceTree() {
            asked.add(this);
            var result = super.rebalanceTree();
            rebalanced.add(this);
            return result;
        }
    }

    @Test
    void aForestWithASplitTreeBalancesItsLeaves() {
        var adaptive = new AdaptiveForest<MortonKey, LongEntityID, String>(
        ForestConfig.defaultConfig(),
        AdaptiveForest.AdaptationConfig.builder()
                                       .subdivisionStrategy(
                                       AdaptiveForest.AdaptationConfig.SubdivisionStrategy.OCTANT)
                                       .maxEntitiesPerTree(5)
                                       .minEntitiesPerTree(1)
                                       .enableAutoSubdivision(true)
                                       .enableAutoMerging(false)
                                       .build(), idGenerator, new ForestIndexFactory<>() {
            @Override
            public AbstractSpatialIndex<?, LongEntityID, String> create(
            AbstractSpatialIndex<?, LongEntityID, String> source, Kind kind) {
                return new Counted();
            }

            @Override
            public boolean supports(AbstractSpatialIndex<?, LongEntityID, String> source) {
                return true;
            }
        });
        try {
            var root = tree(adaptive);
            var entities = new ForestEntityManager<>(adaptive, idGenerator);
            for (var i = 0; i < 8; i++) {
                entities.insert(idGenerator.generateID(), "m",
                                new Point3f((i & 1) * 512 + 100, ((i >> 1) & 1) * 512 + 100,
                                            ((i >> 2) & 1) * 512 + 100), null);
            }
            adaptive.performDensityAnalysis();
            awaitAdaptation(adaptive);
            assertTrue(adaptive.getTree(root).isSubdivided(), "split");

            var result = balance(adaptive);

            assertTrue(result.successful(), result.toString());
            var leaves = adaptive.getAllTrees()
                                 .stream()
                                 .filter(t -> !t.isSubdivided())
                                 .map(t -> (AbstractSpatialIndex<?, ?, ?>) t.getSpatialIndex())
                                 .collect(Collectors.toSet());
            assertEquals(8, leaves.size());
            assertEquals(leaves, new HashSet<>(rebalanced));
            assertEquals(leaves, new HashSet<>(asked), "the split tree is not asked");
        } finally {
            adaptive.shutdown();
        }
    }

    @Test
    void aTreeRemovedBetweenTheListingAndItsTurnIsPassedOver() {
        create(100, 1, false, false);
        var ids = new String[] { tree(forest), tree(forest), tree(forest) };
        var gone = forest.getTree(ids[1]).getSpatialIndex();
        var kept = Set.of(forest.getTree(ids[0]).getSpatialIndex(), forest.getTree(ids[2]).getSpatialIndex());
        forest.afterList(() -> forest.removeTree(ids[1]));

        var result = balance(forest);

        assertTrue(result.successful(), result.toString());
        assertFalse(rebalanced.contains(gone));
        assertEquals(kept, rebalanced);
    }

    /** Only a tree that has gone or been split is passed over: another failure of a tree still fails the phase. */
    @Test
    void aTreeThatFailsWhileItIsInTheForestFailsThePhase() {
        create(100, 1, false, false);
        forest.addTree(new Octree<LongEntityID, String>(idGenerator) {
            @Override
            public TreeBalancer.RebalancingResult rebalanceTree() {
                throw new IllegalStateException("broken");
            }
        }, metadata());

        assertFalse(balance(forest).successful());
    }

    private String tree(Forest<MortonKey, LongEntityID, String> in) {
        return in.addTree(new Counted(), metadata());
    }

    private static TreeMetadata metadata() {
        var bounds = new CubicBounds(new EntityBounds(new Point3f(0, 0, 0), new Point3f(1024, 1024, 1024)));
        return TreeMetadata.builder()
                           .name("t")
                           .treeType(TreeMetadata.TreeType.OCTREE)
                           .property("initialBounds", bounds)
                           .build();
    }

    private static BalanceResult balance(Forest<MortonKey, LongEntityID, String> in) {
        return new DefaultParallelBalancer<MortonKey, LongEntityID, String>(BalanceConfiguration.defaultConfig())
        .localBalance(in);
    }
}
