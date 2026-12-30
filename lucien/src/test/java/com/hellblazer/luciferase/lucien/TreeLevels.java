// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import javax.vecmath.Point3f;

/** Lets tests of other packages ask where the walk from an index's root ends. */
public final class TreeLevels {
    private TreeLevels() {
    }

    public static byte levelFromRoot(AbstractSpatialIndex<?, ?, ?> index, Point3f position, byte deepest) {
        return index.levelFromRoot(position, deepest);
    }
}
