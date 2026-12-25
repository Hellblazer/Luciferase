// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.BulkOperationConfig;
import com.hellblazer.luciferase.lucien.FineGrainedLockingStrategy;
import com.hellblazer.luciferase.lucien.ParallelBulkOperations;
import com.hellblazer.luciferase.lucien.StackBasedTreeBuilder;
import com.hellblazer.luciferase.lucien.balancing.DefaultBalancingStrategy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostAlgorithm;
import com.hellblazer.luciferase.lucien.forest.ghost.GhostType;
import com.hellblazer.luciferase.lucien.occlusion.DSOCConfiguration;
import com.hellblazer.luciferase.lucien.octree.MortonKey;

import java.util.function.Consumer;

/** Each setting of an index that a split or a merge carries to the index it builds, set away from its default. */
enum IndexSetting {
    BULK("bulk operation configuration",
         index -> index.configureBulkOperations(new BulkOperationConfig().withBatchSize(17))),
    LOCKING("locking configuration", index -> index.configureFineGrainedLocking(
    new FineGrainedLockingStrategy.LockingConfig().withMaxRetries(9))),
    PARALLEL("parallel operation configuration", index -> index.configureParallelOperations(
    new ParallelBulkOperations.ParallelConfig().withThreadCount(2).withBatchSize(33))),
    TREE_BUILDER("tree builder configuration", index -> index.configureTreeBuilder(
    StackBasedTreeBuilder.defaultConfig().withMaxStackDepth(1234))),
    BALANCING("balancing strategy", index -> index.setBalancingStrategy(
    new DefaultBalancingStrategy<>(0.1, 0.8, 0.2, 5, index.getMaxEntitiesPerNode()))),
    AUTO_BALANCING("automatic balancing", index -> index.setAutoBalancingEnabled(true)),
    GHOST_TYPE("ghost type", index -> index.setGhostType(GhostType.FACES)),
    GHOST_ALGORITHM("ghost creation algorithm",
                    index -> index.setGhostCreationAlgorithm(GhostAlgorithm.AGGRESSIVE)),
    DSOC("DSOC", index -> index.enableDSOC(DSOCConfiguration.defaultConfig().withEnabled(true), 256, 128));

    final String name;
    private final Consumer<AbstractSpatialIndex<MortonKey, LongEntityID, String>> apply;

    IndexSetting(String name, Consumer<AbstractSpatialIndex<MortonKey, LongEntityID, String>> apply) {
        this.name = name;
        this.apply = apply;
    }

    void apply(AbstractSpatialIndex<MortonKey, LongEntityID, String> index) {
        apply.accept(index);
    }
}
