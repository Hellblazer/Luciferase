// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import com.hellblazer.luciferase.lucien.entity.EntityID;
import com.hellblazer.luciferase.lucien.entity.EntitySpanningPolicy;

/**
 * For the oracles' variant with a small spanning limit, under which a box is filed in cells coarser than the level
 * asked for.
 *
 * @author hal.hildebrand
 */
public final class SmallSpanLimit {

    /** The cells one entity may span. */
    public static final int CELLS = 4;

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

    /** Whether every cell that holds {@code id} is coarser than {@code asked}, the level it was inserted at. */
    public static <ID extends EntityID> boolean filedCoarser(AbstractSpatialIndex<?, ID, ?> index, ID id, byte asked) {
        var cells = index.getEntityLocations(id);
        return !cells.isEmpty() && cells.stream().allMatch(key -> key.getLevel() < asked);
    }
}
