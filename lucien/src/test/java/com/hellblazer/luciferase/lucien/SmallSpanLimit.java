// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;
import com.hellblazer.luciferase.lucien.pyramid.PyramidIndex;

import java.util.Collection;

/**
 * For the oracles' variant with a small spanning limit, under which a box is filed in cells coarser than the level
 * asked for.
 *
 * @author hal.hildebrand
 */
public final class SmallSpanLimit {

    /** The cells one entity may span: fewer than a {@code Prism} takes of itself, so that the policy binds there too. */
    public static final int CELLS = 3;

    private SmallSpanLimit() {
    }

    /**
     * Give {@code index}, before its first insert, a policy that spans boxes over at most {@link #CELLS} cells. It is set
     * in place, since {@code Prism} has no constructor that takes a policy.
     */
    public static <I extends AbstractSpatialIndex<?, ?, ?>> I apply(I index) {
        var policy = new EntitySpanningPolicy(EntitySpanningPolicy.SpanningStrategy.SPAN_TO_OVERLAPPING, true, 0.0f,
                                              EntitySpanningPolicy.SpanningOptimization.BALANCED, CELLS, false, 0.8f);
        try {
            var field = AbstractSpatialIndex.class.getDeclaredField("spanningPolicy");
            field.setAccessible(true);
            field.set(index, policy);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        return index;
    }

    /**
     * Whether no box of {@code boxes} is in more cells than the limit allows. A test that wants the limit to have taken
     * effect needs this as well as {@link #filedCoarser}: with no limit a pyramid index already files a box in a
     * tetrahedron shallower than the level asked for.
     * <p>
     * A pyramid index also files a box in the cell of its position, which its {@link #CELLS} cells need not include, so
     * it is allowed one more; and there, where a box filed with no spanning at all can pass both checks, some box must
     * be in more than one cell.
     */
    public static <ID extends EntityID> boolean spansWithin(AbstractSpatialIndex<?, ID, ?> index, Collection<ID> boxes) {
        var pyramid = index instanceof PyramidIndex<?, ?>;
        var most = pyramid ? CELLS + 1 : CELLS;
        return boxes.stream().allMatch(id -> index.getEntityLocations(id).size() <= most)
        && (!pyramid || boxes.stream().anyMatch(id -> index.getEntityLocations(id).size() > 1));
    }

    /** Whether every cell that holds {@code id} is coarser than {@code asked}, the level it was inserted at. */
    public static <ID extends EntityID> boolean filedCoarser(AbstractSpatialIndex<?, ID, ?> index, ID id, byte asked) {
        var cells = index.getEntityLocations(id);
        return !cells.isEmpty() && cells.stream().allMatch(key -> key.getLevel() < asked);
    }
}
