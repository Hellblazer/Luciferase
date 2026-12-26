// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.entity;

import javax.vecmath.Point3f;

/**
 * What a move of an entity with a collision shape keeps of the entity's box. The shape gives the entity its box, and the
 * box may have been written since: another box given, which moves with the entity, or null, after which the entity has
 * none wherever it is moved.
 *
 * @param given the box given after the shape, null when the box is the shape's own or there is none
 * @param none  whether the entity has no box
 * @author hal.hildebrand
 */
public record KeptBox(EntityBounds given, boolean none) {

    /** The box is the shape's own, which the shape gives again where it is. */
    public static final KeptBox SHAPES = new KeptBox(null, false);
    /** The entity has no box. */
    public static final KeptBox NONE   = new KeptBox(null, true);

    /** Whether the box is to be written after the shape, being other than the shape's own. */
    public boolean replacesTheShapes() {
        return none || given != null;
    }

    /** The same, for an entity moved from {@code from} to {@code to} ({@link EntityBounds#movedWith}). */
    public KeptBox movedWith(Point3f from, Point3f to) {
        return given == null ? this : new KeptBox(given.movedWith(from, to), false);
    }
}
