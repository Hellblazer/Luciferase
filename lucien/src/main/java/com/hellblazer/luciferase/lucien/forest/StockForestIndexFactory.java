// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.entity.EntityIDGenerator;
import com.hellblazer.luciferase.lucien.octree.Octree;
import com.hellblazer.luciferase.lucien.prism.Prism;
import com.hellblazer.luciferase.lucien.prism.PrismSubdivisionStrategy;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;
import com.hellblazer.luciferase.lucien.sfc.SFCArrayIndex;
import com.hellblazer.luciferase.lucien.tetree.Tetree;

import java.util.Set;

/** {@link ForestIndexFactory#stock}: builds an empty index of a stock class with the source's constructor settings. */
record StockForestIndexFactory<ID extends EntityID, Content>(EntityIDGenerator<ID> idGenerator)
implements ForestIndexFactory<ID, Content> {

    /** The classes it can build an empty one of: these themselves, since it cannot know what a subclass adds. */
    private static final Set<Class<?>> CLASSES = Set.of(Octree.class, Tetree.class, SFCArrayIndex.class,
                                                        PyramidIndex.class, Prism.class);

    @Override
    public boolean supports(AbstractSpatialIndex<?, ID, Content> source) {
        return CLASSES.contains(source.getClass());
    }

    @Override
    @SuppressWarnings("unchecked")
    public AbstractSpatialIndex<?, ID, Content> create(AbstractSpatialIndex<?, ID, Content> source, Kind kind) {
        var capacity = source.getMaxEntitiesPerNode();
        var depth = source.getMaxDepth();
        var spanning = source.getSpanningPolicy();
        if (kind == Kind.TETREE) {
            return new Tetree<ID, Content>(idGenerator, capacity, depth, spanning);
        }
        if (!supports(source)) {
            throw new IllegalStateException("Unknown spatial index type: " + source.getClass()
                                            + ": handle it in the ForestIndexFactory's create and supports");
        }
        if (source instanceof Prism<?, ?> prism) {
            // A Prism has a fixed capacity and spanning policy, and takes its strategy when it is built
            var strategy = (PrismSubdivisionStrategy<ID, Content>) (Object) source.getSubdivisionStrategy().copy();
            return new Prism<ID, Content>(idGenerator, prism.getWorldSize(), depth, strategy);
        }
        if (source instanceof Octree) {
            return new Octree<ID, Content>(idGenerator, capacity, depth, spanning);
        }
        if (source instanceof Tetree) {
            return new Tetree<ID, Content>(idGenerator, capacity, depth, spanning);
        }
        if (source instanceof SFCArrayIndex) {
            return new SFCArrayIndex<ID, Content>(idGenerator, capacity, depth, spanning);
        }
        return new PyramidIndex<ID, Content>(idGenerator, capacity, depth, spanning);
    }
}
