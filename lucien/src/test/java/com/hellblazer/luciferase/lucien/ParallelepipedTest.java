// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The extents of a {@link Spatial.Parallelepiped} are its edge lengths, to its own methods as to
 * {@link VolumeBounds} (Luciferase-yzrg0).
 *
 * @author hal.hildebrand
 */
class ParallelepipedTest {

    /** From 1000 to 1500 on each axis. */
    private static final Spatial.Parallelepiped VOLUME = new Spatial.Parallelepiped(1_000, 1_000, 1_000, 500, 500, 500);

    @Test
    void intersectsReadsTheExtentsAsLengths() {
        assertTrue(VOLUME.intersects(1_400, 1_400, 1_400, 1_600, 1_600, 1_600), "a box over its far corner");
        assertTrue(VOLUME.intersects(1_500, 1_000, 1_000, 2_000, 2_000, 2_000), "a box touching its far face");
        assertFalse(VOLUME.intersects(1_501, 1_000, 1_000, 2_000, 2_000, 2_000), "a box past it");
        assertFalse(VOLUME.intersects(0, 0, 0, 999, 999, 999), "a box short of it");
        assertTrue(VOLUME.intersects(new Spatial.aabt.Box(1_200, 1_200, 1_200, 1_300, 1_300, 1_300)),
                   "a box inside it");
    }

    @Test
    void containedByReadsTheExtentsAsLengths() {
        assertTrue(VOLUME.containedBy(new Spatial.aabt.Box(1_000, 1_000, 1_000, 1_500, 1_500, 1_500)));
        assertFalse(VOLUME.containedBy(new Spatial.aabt.Box(1_000, 1_000, 1_000, 1_499, 1_500, 1_500)));
        assertFalse(VOLUME.containedBy(new Spatial.aabt.Box(400, 400, 400, 1_200, 1_200, 1_200)));
    }
}
