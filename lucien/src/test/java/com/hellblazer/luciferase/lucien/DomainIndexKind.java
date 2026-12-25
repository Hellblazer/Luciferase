// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;

/** The indexes the domain-edge tests run over. The prism's world is its default unit cube. */
enum DomainIndexKind {
    OCTREE, SFC, TETREE, PRISM, PYRAMID;

    AbstractSpatialIndex<?, LongEntityID, String> create(EntitySpanningPolicy policy) {
        var ids = new SequentialLongIDGenerator();
        return switch (this) {
            case OCTREE -> new Octree<>(ids, 10, (byte) 21, policy);
            case SFC -> new SFCArrayIndex<>(ids, 10, (byte) 21, policy);
            case TETREE -> new Tetree<>(ids, 10, (byte) 21, policy);
            case PRISM -> new Prism<>(ids);
            case PYRAMID -> new PyramidIndex<>(ids, 10, (byte) 21, policy);
        };
    }
}
