// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.lucien.tetree.Tetree;

class TetreeForestReachabilityTest extends ForestReachabilityContract<TetreeKey<? extends TetreeKey<?>>> {

    @Override
    AbstractSpatialIndex<TetreeKey<? extends TetreeKey<?>>, LongEntityID, String> index(int maxEntitiesPerNode, byte maxDepth,
                                                      EntitySpanningPolicy policy) {
        return new Tetree<>(new SequentialLongIDGenerator(), maxEntitiesPerNode, maxDepth, policy);
    }

    @Override
    TreeMetadata.TreeType type() {
        return TreeMetadata.TreeType.TETREE;
    }
}
