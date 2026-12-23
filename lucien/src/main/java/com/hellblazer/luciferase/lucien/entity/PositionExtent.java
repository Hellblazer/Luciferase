// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.entity;

import javax.vecmath.Point3f;

/**
 * A box that holds every position written to the entities of an {@link EntityManager}. It only grows: a removal or a
 * move leaves it as large as it was. A position is covered before it is written, so no reader sees one outside it. A
 * NaN coordinate does not grow it, and no query by position matches such an entity.
 *
 * @author hal.hildebrand
 */
final class PositionExtent {

    private record Box(float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
        private static final Box NONE = new Box(Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY,
                                                Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY,
                                                Float.NEGATIVE_INFINITY, Float.NEGATIVE_INFINITY);

        private boolean holds(Point3f p) {
            return p.x >= minX && p.x <= maxX && p.y >= minY && p.y <= maxY && p.z >= minZ && p.z <= maxZ;
        }

        private Box with(Point3f p) {
            // comparisons, not Math.min: a NaN then leaves the side as it is
            return new Box(p.x < minX ? p.x : minX, p.y < minY ? p.y : minY, p.z < minZ ? p.z : minZ,
                           p.x > maxX ? p.x : maxX, p.y > maxY ? p.y : maxY, p.z > maxZ ? p.z : maxZ);
        }
    }

    private volatile Box box = Box.NONE;

    void cover(Point3f position) {
        if (box.holds(position)) {
            return;
        }
        synchronized (this) {
            box = box.with(position);
        }
    }

    /** The box, or null when no position has been covered. */
    EntityBounds bounds() {
        var seen = box;
        return seen == Box.NONE ? null : new EntityBounds(new Point3f(seen.minX, seen.minY, seen.minZ),
                                                          new Point3f(seen.maxX, seen.maxY, seen.maxZ));
    }
}
