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
import java.util.ArrayList;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RDR-024 step 3a: the ghost rule (RDR lines "Ghost rule"): send e to B iff B is not empty, dist(e, leaf(B)) is
 * at most R(B) + tol and dist(e, entityBox(B)) is at most R(B) + tol.
 * <p>
 * The fixture leaf is the type-0 tetrahedron at the origin, level 12 (edge 512), vertices (0,0,0), (512,0,0),
 * (512,0,512), (512,512,512). Its face v1 v2 v3 lies in the plane x = 512, so the point (512 + d, 128, 256) is
 * at distance exactly d from the leaf, with its nearest leaf point (512, 128, 256).
 */
@Timeout(60)
class GhostRuleTest {

    private static final Tet LEAF = new Tet(0, 0, 0, (byte) 12, (byte) 0);

    /** A box that holds the leaf's nearest point to the probes below, so the box distance equals the leaf's. */
    private static EntityBox boxAtFoot() {
        var foot = new Point3f(512, 128, 256);
        return EntityBox.of(foot, foot);
    }

    @Test
    void toleranceIsStated() {
        assertEquals(1.0e-3, GhostRule.TOLERANCE, 0.0);
        assertTrue(GhostRule.TOLERANCE > 10 * Math.ulp(Math.nextDown(1024f)), "tolerance should clear float spacing at 1024");
    }

    @Test
    void entityExactlyAtRadiusIsSent_evenWithZeroTolerance() {
        // Distance to leaf and to box are both exactly 100; R = 100.
        assertTrue(GhostRule.shouldSend(612f, 128f, 256f, LEAF, boxAtFoot(), 100f, 0.0));
        assertTrue(GhostRule.shouldSend(612f, 128f, 256f, LEAF, boxAtFoot(), 100f));
    }

    @Test
    void entityBeyondRadiusPlusToleranceIsNotSent() {
        // 100.01 from both; R + tol = 100.001.
        assertFalse(GhostRule.shouldSend(612.01f, 128f, 256f, LEAF, boxAtFoot(), 100f));
        // One float step past R is beyond R but inside R + tol: sent.
        assertTrue(GhostRule.shouldSend(Math.nextUp(612f), 128f, 256f, LEAF, boxAtFoot(), 100f));
        // With zero tolerance the same step is refused, so the tolerance is what keeps it.
        assertFalse(GhostRule.shouldSend(Math.nextUp(612f), 128f, 256f, LEAF, boxAtFoot(), 100f, 0.0));
        // Half the tolerance beyond R passes; twice the tolerance beyond fails.
        assertTrue(GhostRule.shouldSend(612.0005f, 128f, 256f, LEAF, boxAtFoot(), 100f));
        assertFalse(GhostRule.shouldSend(612.002f, 128f, 256f, LEAF, boxAtFoot(), 100f));
    }

    @Test
    void emptyBubbleNeverReceives() {
        // Inside the leaf, enormous radius: still refused.
        assertFalse(GhostRule.shouldSend(300f, 100f, 200f, LEAF, EntityBox.EMPTY, 1.0e9f));
        assertFalse(GhostRule.shouldSend(300f, 100f, 200f, LEAF, EntityBox.EMPTY, 0f, 0.0));
    }

    @Test
    void entityInsideTheLeafButFarFromTheBoxIsNotSent() {
        // Entity and box are both inside the leaf (type 0: x >= z >= y), more than 400 apart.
        var entity = new Point3f(500, 100, 300);
        assertTrue(LEAF.contains12DOP(entity.x, entity.y, entity.z));
        var box = EntityBox.of(new Point3f(10, 1, 5), new Point3f(14, 3, 9));
        assertTrue(LEAF.contains12DOP(10, 1, 5) && LEAF.contains12DOP(14, 3, 9));
        assertEquals(0.0, TetDistance.distance(LEAF, entity.x, entity.y, entity.z));
        assertTrue(box.distance(entity.x, entity.y, entity.z) > 400);
        assertFalse(GhostRule.shouldSend(entity.x, entity.y, entity.z, LEAF, box, 45f));
        // The same entity is sent once R reaches the box.
        assertTrue(GhostRule.shouldSend(entity.x, entity.y, entity.z, LEAF, box,
                                        (float) box.distance(entity.x, entity.y, entity.z) + 1f));
    }

    @Test
    void bothTestsAreNeeded_leafFarAndBoxNear() {
        // A box that is not inside the leaf (the predicate takes any box): the entity touches the box but is
        // 1000 from the leaf, so the leaf test alone refuses it.
        var box = EntityBox.of(new Point3f(1500, 0, 0), new Point3f(1600, 10, 10));
        assertEquals(0.0, box.distance(1550, 5, 5));
        assertEquals(1038.0, TetDistance.distance(LEAF, 1550f, 5f, 5f), 1e-9, "x offset beyond x=512");
        assertFalse(GhostRule.shouldSend(1550f, 5f, 5f, LEAF, box, 45f));
    }

    @Test
    void zeroRadiusSendsOnlyEntitiesInBoth() {
        var box = EntityBox.of(new Point3f(300, 100, 200), new Point3f(300, 100, 200));
        assertTrue(GhostRule.shouldSend(300f, 100f, 200f, LEAF, box, 0f));
        assertFalse(GhostRule.shouldSend(301f, 100f, 200f, LEAF, box, 0f));
    }

    @Test
    void negativeOrNanRadiusIsRefused() {
        assertThrows(IllegalArgumentException.class,
                     () -> GhostRule.shouldSend(0f, 0f, 0f, LEAF, boxAtFoot(), -1f));
        assertThrows(IllegalArgumentException.class,
                     () -> GhostRule.shouldSend(0f, 0f, 0f, LEAF, boxAtFoot(), Float.NaN));
        assertThrows(IllegalArgumentException.class,
                     () -> GhostRule.shouldSend(0f, 0f, 0f, LEAF, boxAtFoot(), 1f, -1.0));
    }

    /**
     * The point of the rule: whatever an entity of B can sense is sent. B owns random points of its leaf; R is
     * a random radius; any probe within R of one of B's entities (brute force over B's entities) must pass.
     */
    @Test
    void everyEntityWithinRadiusOfAnOwnedEntityIsSent() {
        var rnd = new Random(24_0321L);
        int sensed = 0, sentButNotSensed = 0, refused = 0;
        for (int scenario = 0; scenario < 40; scenario++) {
            var owned = new ArrayList<Point3f>();
            while (owned.size() < 12) {
                float x = rnd.nextFloat() * 512, y = rnd.nextFloat() * 512, z = rnd.nextFloat() * 512;
                if (LEAF.contains12DOP(x, y, z)) {
                    owned.add(new Point3f(x, y, z));
                }
            }
            var lo = new Point3f(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE);
            var hi = new Point3f(-Float.MAX_VALUE, -Float.MAX_VALUE, -Float.MAX_VALUE);
            for (var p : owned) {
                lo.x = Math.min(lo.x, p.x); lo.y = Math.min(lo.y, p.y); lo.z = Math.min(lo.z, p.z);
                hi.x = Math.max(hi.x, p.x); hi.y = Math.max(hi.y, p.y); hi.z = Math.max(hi.z, p.z);
            }
            var box = EntityBox.of(lo, hi);
            float radius = 10 + rnd.nextFloat() * 90;
            for (int i = 0; i < 400; i++) {
                float x = -150 + rnd.nextFloat() * 812, y = -150 + rnd.nextFloat() * 812,
                z = -150 + rnd.nextFloat() * 812;
                boolean senses = false;
                for (var p : owned) {
                    double dx = x - p.x, dy = y - p.y, dz = z - p.z;
                    if (dx * dx + dy * dy + dz * dz <= (double) radius * radius) {
                        senses = true;
                        break;
                    }
                }
                boolean sent = GhostRule.shouldSend(x, y, z, LEAF, box, radius);
                if (senses) {
                    assertTrue(sent, "an entity within R of an owned entity must be sent: scenario " + scenario);
                    sensed++;
                } else if (sent) {
                    sentButNotSensed++;                              // allowed: the rule is sufficient only
                } else {
                    refused++;
                }
            }
        }
        // Non-vacuity: the rule both sent and refused, and the oracle found sensing cases.
        assertTrue(sensed > 200, "sensing cases: " + sensed);
        assertTrue(refused > 2000, "refused cases: " + refused);
        assertTrue(sentButNotSensed > 0, "the rule is sufficient, not exact, so it also sends some entities nothing senses");
    }
}
