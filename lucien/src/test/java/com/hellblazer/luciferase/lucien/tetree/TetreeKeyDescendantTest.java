/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * Luciferase is free software: you can redistribute it and/or modify it under the terms of the GNU Affero General
 * Public License as published by the Free Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * Luciferase is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the GNU Affero General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Affero General Public License along with Luciferase.  If not, see
 * <https://www.gnu.org/licenses/>.
 */
package com.hellblazer.luciferase.lucien.tetree;

import com.hellblazer.luciferase.lucien.entity.LongEntityID;
import com.hellblazer.luciferase.lucien.entity.SequentialLongIDGenerator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import java.util.ArrayList;
import java.util.Random;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code firstDescendantAtLevel} and {@code lastDescendantAtLevel} bound the keys at one level that lie below a key.
 * The index walks sparse trees with them, so the bound must hold every descendant and nothing else. The oracle is the
 * key's own {@code parent()} chain.
 */
@Timeout(60)
class TetreeKeyDescendantTest {

    private static boolean hasAncestor(TetreeKey<? extends TetreeKey<?>> key, TetreeKey<? extends TetreeKey<?>> ancestor) {
        for (var p = key.parent(); p != null; p = p.parent()) {
            if (p.equals(ancestor)) {
                return true;
            }
        }
        return false;
    }

    @Test
    void rangeAtALevelHoldsExactlyTheDescendants() {
        var tetree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator(), 10, (byte) 21);
        var random = new Random(20261220L);
        // Chains of three levels above one point, so that keys have strict descendants; levels on both sides of the
        // compact/extended key boundary at level 10
        for (var i = 0; i < 400; i++) {
            var level = (byte) (1 + random.nextInt(17));
            var p = new Point3f(random.nextInt(2_000_000), random.nextInt(2_000_000), random.nextInt(2_000_000));
            tetree.insert(p, level, "e" + i);
            level += 1 + random.nextInt(2);
            tetree.insert(p, level, "f" + i);
            level += 1 + random.nextInt(2);
            tetree.insert(p, level, "g" + i);
        }
        var keys = new ArrayList<TetreeKey<? extends TetreeKey<?>>>(tetree.getSpatialKeys());
        var sorted = new TreeSet<TetreeKey<? extends TetreeKey<?>>>(keys);

        var checked = 0;
        var strictlyBelow = 0;
        for (var key : keys) {
            for (var level = key.getLevel(); level <= 21; level++) {
                var first = key.firstDescendantAtLevel((byte) level);
                var last = key.lastDescendantAtLevel((byte) level);
                assertEquals(level, first.getLevel());
                assertEquals(level, last.getLevel());
                assertTrue(first.compareTo(last) <= 0, "first must not follow last");
                var inRange = sorted.subSet(first, true, last, true);
                for (var other : keys) {
                    if (other.getLevel() != level) {
                        continue;
                    }
                    var below = level == key.getLevel() ? other.equals(key) : hasAncestor(other, key);
                    assertEquals(below, inRange.contains(other),
                                 "key " + other + " at level " + level + (below ? " is below " : " is not below ") + key
                                 + " and must " + (below ? "" : "not ") + "be in its range");
                    checked++;
                    if (below && level > key.getLevel()) {
                        strictlyBelow++;
                    }
                }
            }
        }
        // Self-membership at a key's own level does not count: each chain gives three strict key/descendant pairs
        assertTrue(strictlyBelow >= 1000, "the fixture must have many strict descendants, saw " + strictlyBelow);
        assertTrue(checked > 10_000, "the check must examine many key/level pairs, saw " + checked);
    }

    @Test
    void firstAndLastDescendantsAreBelowTheKey() {
        var tetree = new Tetree<LongEntityID, String>(new SequentialLongIDGenerator(), 10, (byte) 21);
        var p = new Point3f(123_456f, 654_321f, 222_222f);
        for (var level = 3; level <= 12; level += 3) {
            tetree.insert(p, (byte) level, "e" + level);
        }
        for (var key : tetree.getSpatialKeys()) {
            for (var level = key.getLevel() + 1; level <= 21; level++) {
                assertTrue(hasAncestor(key.firstDescendantAtLevel((byte) level), key));
                assertTrue(hasAncestor(key.lastDescendantAtLevel((byte) level), key));
            }
        }
        assertThrows(IllegalArgumentException.class, () -> TetreeKey.getRoot().firstDescendantAtLevel((byte) 22));
    }
}
