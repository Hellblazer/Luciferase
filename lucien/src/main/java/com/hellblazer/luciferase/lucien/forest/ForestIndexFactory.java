// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.forest;

import com.hellblazer.luciferase.lucien.AbstractSpatialIndex;
import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.entity.EntityIDGenerator;

import java.util.Objects;

/**
 * Makes the indexes of the trees an {@link AdaptiveForest} creates: the children of a split and the tree of a merge.
 * Give one to the forest's constructor for trees whose index is a class of your own, a subclass of a stock index
 * included, so that they split and merge into trees of that class. The stock {@code Octree}, {@code Tetree},
 * {@code SFCArrayIndex}, {@code PyramidIndex} and {@code Prism} need none: {@link #stock} is the default.
 * <p>
 * A factory is asked for every index the forest makes, stock ones included, so one that knows only its own classes
 * hands the rest to {@link #stock}:
 *
 * <pre>{@code
 * var stock = ForestIndexFactory.<LongEntityID, String>stock(idGenerator);
 * var factory = new ForestIndexFactory<LongEntityID, String>() {
 *     public AbstractSpatialIndex<?, LongEntityID, String> create(AbstractSpatialIndex<?, LongEntityID, String> source,
 *                                                                 Kind kind) {
 *         if (kind == Kind.SAME_AS_SOURCE && source instanceof MyOctree mine) {
 *             return new MyOctree(idGenerator, mine.getMaxEntitiesPerNode(), mine.getMaxDepth(),
 *                                 mine.getSpanningPolicy(), mine.myOwnSetting());
 *         }
 *         return stock.create(source, kind);
 *     }
 *
 *     public boolean supports(AbstractSpatialIndex<?, LongEntityID, String> source) {
 *         return source instanceof MyOctree || stock.supports(source);
 *     }
 * };
 * }</pre>
 * <p>
 * The index returned must be new, empty and in no forest, of the kind asked for, with the node capacity, maximum depth
 * and spanning policy of the source and, for a {@code Prism}, its world size. The forest then gives it the source's
 * other settings ({@link AbstractSpatialIndex#adoptSettings}) and checks that
 * {@link AbstractSpatialIndex#differingSetting} reports none. A class with settings of its own sets them here, and
 * overrides {@code differingSetting} so that trees which differ in them are not merged. An index that does not meet
 * this is not used: the split is undone, or the merge is not made, and the reason is logged.
 * <p>
 * Both methods are called on the forest's adaptation thread, and {@link #supports} also on the threads that call
 * {@link AdaptiveForest#checkAndAdapt}, {@link AdaptiveForest#trackEntityInsertion} or a
 * {@link DynamicForestManager}.
 *
 * @param <ID>      the entity ID type of the forest
 * @param <Content> the content type of the forest
 */
@FunctionalInterface
public interface ForestIndexFactory<ID extends EntityID, Content> {

    /** Which index the forest asks for. */
    enum Kind {
        /** One of the source's own class: a child or a merged tree. */
        SAME_AS_SOURCE,
        /**
         * A {@code Tetree}, or a subclass of it, for one of the six tetrahedra of a cube whose index, the source, is not
         * a Tetree. Its keys differ from the source's, so it cannot be of the source's class.
         */
        TETREE
    }

    /**
     * @param source the index of the tree being split, or of the first of the two being merged
     * @param kind   which index is wanted
     * @return a new, empty index
     */
    AbstractSpatialIndex<?, ID, Content> create(AbstractSpatialIndex<?, ID, Content> source, Kind kind);

    /**
     * Whether this factory can make indexes for a split or a merge of trees with this one. A tree with an index it
     * does not support is refused, as before anything is changed; a factory that says yes and then fails has its split
     * undone each time the split is tried.
     */
    default boolean supports(AbstractSpatialIndex<?, ID, Content> source) {
        return true;
    }

    /**
     * The factory a forest uses when it is given none. It supports the stock {@code Octree}, {@code Tetree},
     * {@code SFCArrayIndex}, {@code PyramidIndex} and {@code Prism} classes themselves, not their subclasses, and makes
     * the {@code Tetree} of a cube's tetrahedron for any source.
     *
     * @param idGenerator the ID generator of the indexes it makes
     */
    static <ID extends EntityID, Content> ForestIndexFactory<ID, Content> stock(EntityIDGenerator<ID> idGenerator) {
        return new StockForestIndexFactory<>(Objects.requireNonNull(idGenerator));
    }
}
