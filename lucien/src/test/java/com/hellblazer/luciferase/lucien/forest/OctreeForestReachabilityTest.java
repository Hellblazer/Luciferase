// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.MortonKey;
import com.hellblazer.luciferase.lucien.octree.Octree;

class OctreeForestReachabilityTest extends ForestReachabilityContract<MortonKey> {

    @Override
    AbstractSpatialIndex<MortonKey, LongEntityID, String> index(int maxEntitiesPerNode, byte maxDepth,
                                                      EntitySpanningPolicy policy) {
        return new Octree<>(new SequentialLongIDGenerator(), maxEntitiesPerNode, maxDepth, policy);
    }

    @Override
    TreeMetadata.TreeType type() {
        return TreeMetadata.TreeType.OCTREE;
    }
}
