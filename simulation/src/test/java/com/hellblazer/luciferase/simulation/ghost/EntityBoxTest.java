/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.simulation.ghost;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RDR-024 step 3a: the entity box value type.
 */
@Timeout(60)
class EntityBoxTest {

    private static EntityBox box() {
        return EntityBox.of(new Point3f(10, 20, 30), new Point3f(14, 26, 38));
    }

    @Test
    void emptyBoxContainsNothingAndIsInfinitelyFar() {
        var e = EntityBox.EMPTY;
        assertTrue(e.empty());
        assertFalse(e.contains(0, 0, 0));
        assertFalse(e.contains(Float.MAX_VALUE, 0, 0));
        assertEquals(Double.POSITIVE_INFINITY, e.distance(0, 0, 0));
        assertEquals(Double.POSITIVE_INFINITY, e.distanceSquared(1e6f, 1e6f, 1e6f));
        // Any empty box normalises to the same value, whatever corners it was built with.
        assertEquals(e, new EntityBox(new Point3f(1, 2, 3), new Point3f(0, 0, 0), true));
    }

    @Test
    void containsIsClosedOnEveryFace() {
        var b = box();
        assertTrue(b.contains(10, 20, 30));
        assertTrue(b.contains(14, 26, 38));
        assertTrue(b.contains(12, 23, 34));
        assertFalse(b.contains(Math.nextDown(10f), 23, 34));
        assertFalse(b.contains(Math.nextUp(14f), 23, 34));
        assertFalse(b.contains(12, Math.nextDown(20f), 34));
        assertFalse(b.contains(12, Math.nextUp(26f), 34));
        assertFalse(b.contains(12, 23, Math.nextDown(30f)));
        assertFalse(b.contains(12, 23, Math.nextUp(38f)));
    }

    @Test
    void distanceInFaceEdgeAndCornerRegions() {
        var b = box();
        assertEquals(0.0, b.distance(12, 23, 34));
        assertEquals(0.0, b.distance(14, 26, 38));                        // on the corner
        assertEquals(3.0, b.distance(17, 23, 34));                        // face region: one axis
        assertEquals(5.0, b.distance(17, 30, 34));                        // edge region: (3, 4, 0)
        assertEquals(13.0, b.distance(17, 30, 50), 1e-12);                // corner region: (3, 4, 12)
        assertEquals(13.0, b.distance(7, 16, 18), 1e-12);                 // low corner: (3, 4, 12)
        assertEquals(25.0, b.distanceSquared(17, 30, 34), 0.0);
    }

    @Test
    void distanceMatchesAClampedPointOracle() {
        var rnd = new Random(24_0320L);
        var b = box();
        for (int i = 0; i < 2000; i++) {
            float x = rnd.nextFloat() * 60 - 10, y = rnd.nextFloat() * 60 - 10, z = rnd.nextFloat() * 60 - 10;
            // Oracle: clamp the point into the box, then take the plain Euclidean distance to the clamp.
            double cx = Math.max(10, Math.min(14, x)), cy = Math.max(20, Math.min(26, y)),
            cz = Math.max(30, Math.min(38, z));
            double expected = Math.sqrt((x - cx) * (x - cx) + (y - cy) * (y - cy) + (z - cz) * (z - cz));
            assertEquals(expected, b.distance(x, y, z), 1e-9);
            assertEquals(b.contains(x, y, z), expected == 0.0);
        }
    }

    @Test
    void cornersAreCopiedIn_andCopiedOut() {
        var lo = new Point3f(1, 2, 3);
        var hi = new Point3f(4, 5, 6);
        var b = EntityBox.of(lo, hi);
        lo.x = 100;                                                         // caller mutates its own point
        hi.y = -100;
        assertEquals(new Point3f(1, 2, 3), b.min());
        assertEquals(new Point3f(4, 5, 6), b.max());
        b.min().x = 99;                                                     // caller mutates a returned point
        assertEquals(new Point3f(1, 2, 3), b.min());
        assertEquals(EntityBox.of(new Point3f(1, 2, 3), new Point3f(4, 5, 6)), b);
    }

    @Test
    void degenerateBoxIsAPoint() {
        var b = EntityBox.of(new Point3f(5, 5, 5), new Point3f(5, 5, 5));
        assertFalse(b.empty());
        assertTrue(b.contains(5, 5, 5));
        assertEquals(1.0, b.distance(6, 5, 5));
    }

    @Test
    void invalidCornersAreRefused() {
        assertThrows(IllegalArgumentException.class,
                     () -> EntityBox.of(new Point3f(2, 0, 0), new Point3f(1, 1, 1)));
        assertThrows(IllegalArgumentException.class,
                     () -> EntityBox.of(new Point3f(Float.NaN, 0, 0), new Point3f(1, 1, 1)));
        assertThrows(IllegalArgumentException.class,
                     () -> EntityBox.of(new Point3f(0, 0, 0), new Point3f(Float.POSITIVE_INFINITY, 1, 1)));
        assertThrows(IllegalArgumentException.class, () -> EntityBox.of(null, new Point3f()));
    }

    @Test
    void nonFinitePointIsRefused_evenForTheEmptyBox() {
        for (var b : new EntityBox[] { box(), EntityBox.EMPTY }) {
            for (float bad : new float[] { Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY }) {
                var e = assertThrows(IllegalArgumentException.class, () -> b.distance(bad, 0f, 0f));
                assertTrue(e.getMessage().contains(String.valueOf(bad)), e.getMessage());
                assertThrows(IllegalArgumentException.class, () -> b.distanceSquared(0f, bad, 0f));
                assertThrows(IllegalArgumentException.class, () -> b.contains(0f, 0f, bad));
            }
        }
    }
}
