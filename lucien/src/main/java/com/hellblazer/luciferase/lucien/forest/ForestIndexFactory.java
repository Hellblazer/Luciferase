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
 *         if (kind == Kind.SAME_AS_SOURCE && source.getClass() == MyOctree.class) {
 *             var mine = (MyOctree) source;
 *             return new MyOctree(idGenerator, mine.getMaxEntitiesPerNode(), mine.getMaxDepth(),
 *                                 mine.getSpanningPolicy(), mine.myOwnSetting());
 *         }
 *         return stock.create(source, kind);
 *     }
 *
 *     public boolean supports(AbstractSpatialIndex<?, LongEntityID, String> source) {
 *         return source.getClass() == MyOctree.class || stock.supports(source);
 *     }
 * };
 * }</pre>
 * <p>
 * The index returned must be new, empty and in no forest, of the kind asked for, with the node capacity, maximum depth
 * and spanning policy of the source and, for a {@code Prism}, its world size. The forest then gives it the source's
 * other settings ({@link AbstractSpatialIndex#adoptSettings}) and checks that they agree:
 * {@link AbstractSpatialIndex#differingSetting} for an index of the source's class,
 * {@link AbstractSpatialIndex#differingBaseSetting} for the {@code Tetree} of a cube's tetrahedron. An index that does
 * not meet this, or a {@code create} that throws, leaves the tree unsplit or the two trees unmerged, and the reason is
 * logged once. Every index of a split is made and checked before the first child is added, so when a later one fails,
 * the indexes {@code create} has already returned for that split are discarded: it may be called for indexes the forest
 * never uses.
 * <p>
 * A class with settings of its own sets them here, and overrides {@code differingSetting} so that trees which differ in
 * them are not merged. Check the type of the other index before reading your settings from it:
 *
 * <pre>{@code
 * public String differingSetting(AbstractSpatialIndex<?, LongEntityID, String> other) {
 *     if (other instanceof MyOctree o && o.myOwnSetting() != myOwnSetting()) {
 *         return "my setting";
 *     }
 *     return super.differingSetting(other);
 * }
 * }</pre>
 * <p>
 * For {@link Kind#TETREE} the factory above gets a plain {@code Tetree} from {@code stock}, so the class of the cube's
 * index is not carried to its tetrahedra. To carry it, return a {@code Tetree} subclass of your own and handle that
 * class in both methods too: its trees are split with {@link Kind#SAME_AS_SOURCE}.
 * <p>
 * Both methods have to be thread safe. They are called on the forest's adaptation thread, and {@link #supports} also
 * on the threads that call {@link AdaptiveForest#checkAndAdapt}, {@link AdaptiveForest#trackEntityInsertion} or a
 * {@link DynamicForestManager}.
 *
 * @param <ID>      the entity ID type of the forest
 * @param <Content> the content type of the forest
 */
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
     * does not support is refused before anything is changed. An exception from here is taken as a no, and logged
     * once. There is no default: a factory that claimed every class would have none refused up front.
     */
    boolean supports(AbstractSpatialIndex<?, ID, Content> source);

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
