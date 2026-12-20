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

import com.hellblazer.luciferase.lucien.tetree.Tet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-024 step 3b (Luciferase-rfxk9.7): the ghost rule's leaf test is widened by the distance an entity of B lies outside B's
 * leaf. {@code BubbleSplitter} gives an entity no child accepts to the nearest child, so the never-miss argument
 * (every entity of B is inside B's leaf) is not guaranteed; the slack makes the rule never drop a ghost for it.
 * <p>
 * Fixture as in {@link GhostRuleTest}: the face of the leaf in the plane x = 512; the point (512 + d, 128, 256) is at
 * distance d from the leaf.
 */
@Timeout(60)
class GhostRuleLeafSlackTest {

    private static final Tet LEAF = new Tet(0, 0, 0, (byte) 12, (byte) 0);
    private static final float R = 42f;

    /** B's one entity, 3 units outside the leaf (x = 515); the box is that point. */
    private static final EntityBox BOX = EntityBox.of(new Point3f(515, 128, 256), new Point3f(515, 128, 256));

    @Test
    void anEntityNearBsEntityButFartherThanRFromTheLeafIsSentOnlyWithTheSlack() {
        // 40 beyond B's entity: 40 from the box (within R), 43 from the leaf (beyond R).
        float x = 555f;
        var tol = GhostRule.tolerance(R);
        assertFalse(GhostRule.shouldSend(x, 128, 256, LEAF, BOX, R, 0.0, tol), "without the slack the entity is dropped");
        assertTrue(GhostRule.shouldSend(x, 128, 256, LEAF, BOX, R, 3.0, tol), "with B's slack of 3 it is sent");
        assertFalse(GhostRule.shouldSend(x, 128, 256, LEAF, BOX, R, 0.9, tol), "a slack too small to reach the leaf (43 > 42.001 + 0.9) does not send it");
    }

    @Test
    void theSlackWidensTheLeafTestOnlyNotTheBoxTest() {
        // 43 from the box: beyond R however large the slack is.
        assertFalse(GhostRule.shouldSend(558f, 128, 256, LEAF, BOX, R, 100.0, GhostRule.tolerance(R)));
    }

    @Test
    void aZeroSlackIsTheRuleOfStep3a() {
        var tol = GhostRule.tolerance(R);
        for (float x : new float[] { 512f, 530f, 553f, 554f, 556f, 600f }) {
            assertTrue(GhostRule.shouldSend(x, 128, 256, LEAF, BOX, R, tol)
                       == GhostRule.shouldSend(x, 128, 256, LEAF, BOX, R, 0.0, tol), "x = " + x);
        }
    }

    @Test
    void aNegativeOrNaNSlackIsRefused() {
        var tol = GhostRule.tolerance(R);
        assertThrows(IllegalArgumentException.class, () -> GhostRule.shouldSend(555f, 128, 256, LEAF, BOX, R, -1.0, tol));
        assertThrows(IllegalArgumentException.class, () -> GhostRule.shouldSend(555f, 128, 256, LEAF, BOX, R, Double.NaN, tol));
    }
}
