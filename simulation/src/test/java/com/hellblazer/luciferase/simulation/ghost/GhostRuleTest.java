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

    /** One leaf of each type, level 1: the cube [0, 2^20]^3 cut in six. */
    private static final Tet[] LEAVES = {
    new Tet(0, 0, 0, (byte) 1, (byte) 0), new Tet(0, 0, 0, (byte) 1, (byte) 1), new Tet(0, 0, 0, (byte) 1, (byte) 2),
    new Tet(0, 0, 0, (byte) 1, (byte) 3), new Tet(0, 0, 0, (byte) 1, (byte) 4), new Tet(0, 0, 0, (byte) 1, (byte) 5) };

    /** A box that holds the leaf's nearest point to the probes below, so the box distance equals the leaf's. */
    private static EntityBox boxAtFoot() {
        var foot = new Point3f(512, 128, 256);
        return EntityBox.of(foot, foot);
    }

    @Test
    void toleranceIsTheLargerOfAFloorAndAFractionOfR() {
        assertEquals(1.0e-3, GhostRule.tolerance(0f), 0.0);
        assertEquals(1.0e-3, GhostRule.tolerance(45f), 0.0);
        assertEquals(1.0e-3, GhostRule.tolerance(1000f), 0.0);          // 1e-6 * 1000 = 1e-3, the crossover
        assertEquals(0.01, GhostRule.tolerance(1.0e4f), 1e-12);
        assertEquals(0.1, GhostRule.tolerance(1.0e5f), 1e-9);
        assertEquals(0.5, GhostRule.tolerance(5.0e5f), 1e-9);
        assertThrows(IllegalArgumentException.class, () -> GhostRule.tolerance(-1f));
        assertThrows(IllegalArgumentException.class, () -> GhostRule.tolerance(Float.NaN));
        // The floor clears the float spacing of a coordinate just below 1024 by a wide margin.
        assertTrue(GhostRule.MIN_TOLERANCE > 10 * Math.ulp(Math.nextDown(1024f)));
    }

    /**
     * The reason for the relative term. The receiver decides what an entity senses by measuring the distance
     * between two entities, and it may do that in float. Here the world is 2^20 wide, B owns one entity q
     * (its entity box is the point q), A's entity p lies about R from q, and the receiver's float test says
     * "within R". Whenever it does, the sender must have sent p. Cases are packed around R so that many land
     * within one float step of it.
     */
    @Test
    void everyEntityAFloatReceiverSensesIsSent_atWorldScale() {
        final float[] radii = { 45f, 1.0e3f, 1.0e4f, 1.0e5f, 5.0e5f };
        final float world = 1 << 20;
        var rnd = new Random(24_0322L);
        double worstRelative = 0.0;
        for (float radius : radii) {
            int accepted = 0, sensed = 0, nearR = 0, sensedBeyondExactR = 0;
            for (int attempt = 0; attempt < 400_000 && accepted < 1500; attempt++) {
                var leaf = LEAVES[attempt % 6];
                // Half the entities anywhere in the world, half within 4R of the origin corner, where the
                // float spacing is fine enough for many distances to land next to R.
                float extent = attempt % 2 == 0 ? world : Math.min(world, 4 * radius);
                float qx = rnd.nextFloat() * extent, qy = rnd.nextFloat() * extent, qz = rnd.nextFloat() * extent;
                if (!leaf.contains12DOP(qx, qy, qz)) {
                    continue;
                }
                // A random direction and a distance within 1e-6 (relative) of R.
                double ux = rnd.nextGaussian(), uy = rnd.nextGaussian(), uz = rnd.nextGaussian();
                double norm = Math.sqrt(ux * ux + uy * uy + uz * uz);
                double dist = radius * (1.0 + (rnd.nextDouble() * 2 - 1) * 1.0e-6);
                float px = (float) (qx + ux / norm * dist);
                float py = (float) (qy + uy / norm * dist);
                float pz = (float) (qz + uz / norm * dist);
                if (px < 0 || py < 0 || pz < 0 || px > world || py > world || pz > world) {
                    continue;
                }
                accepted++;
                // The receiver, in float.
                float dx = px - qx, dy = py - qy, dz = pz - qz;
                float squared = dx * dx + dy * dy + dz * dz;
                float measured = (float) Math.sqrt(squared);
                boolean receiverSenses = measured <= radius || squared <= radius * radius;
                double exact = Math.sqrt(((double) px - qx) * ((double) px - qx)
                                         + ((double) py - qy) * ((double) py - qy)
                                         + ((double) pz - qz) * ((double) pz - qz));
                if (Math.abs(measured - radius) <= Math.ulp(radius)) {
                    nearR++;
                }
                if (!receiverSenses) {
                    continue;
                }
                sensed++;
                if (exact > radius) {
                    sensedBeyondExactR++;
                    worstRelative = Math.max(worstRelative, (exact - radius) / radius);
                }
                var box = EntityBox.of(new Point3f(qx, qy, qz), new Point3f(qx, qy, qz));
                assertTrue(GhostRule.shouldSend(px, py, pz, leaf, box, radius),
                           "float receiver senses p at R=" + radius + " (exact " + exact + ") but it was not sent");
            }
            // Non-vacuity, per radius: the case count, cases within one float step of R, and cases the
            // receiver senses although the exact distance is beyond R (a rule without slack drops these).
            assertEquals(1500, accepted, "accepted at R=" + radius);
            assertTrue(sensed > 300, "R=" + radius + " sensed " + sensed);
            assertTrue(nearR > 50, "R=" + radius + " within one float step of R: " + nearR);
            assertTrue(sensedBeyondExactR > 0, "R=" + radius + " sensed beyond exact R: " + sensedBeyondExactR);
        }
        assertTrue(worstRelative <= GhostRule.RELATIVE_TOLERANCE / 2,
                   "worst relative excess " + worstRelative + " leaves under a factor of 2 to the tolerance");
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
        // Without the explicit guard an empty box (infinitely far) and R = +infinity would compare equal.
        assertFalse(GhostRule.shouldSend(300f, 100f, 200f, LEAF, EntityBox.EMPTY, Float.POSITIVE_INFINITY));
        assertFalse(GhostRule.shouldSend(300f, 100f, 200f, LEAF, EntityBox.EMPTY, Float.POSITIVE_INFINITY, 0.0));
        // A non-empty box and R = +infinity does receive, so the empty guard is what refuses above.
        assertTrue(GhostRule.shouldSend(300f, 100f, 200f, LEAF, boxAtFoot(), Float.POSITIVE_INFINITY));
    }

    @Test
    void entityInsideTheLeafButFarFromTheBoxIsNotSent() {
        // Entity and box are both inside the leaf (type 0: x >= z >= y), more than 400 apart.
        var entity = new Point3f(500, 100, 300);
        assertTrue(LEAF.contains12DOP(entity.x, entity.y, entity.z));
        var box = EntityBox.of(new Point3f(10, 1, 5), new Point3f(14, 3, 9));
        assertTrue(LEAF.contains12DOP(10, 1, 5) && LEAF.contains12DOP(14, 3, 9));
        assertEquals(0.0, TetPointDistance.distance(LEAF, entity.x, entity.y, entity.z));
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
        assertEquals(1038.0, TetPointDistance.distance(LEAF, 1550f, 5f, 5f), 1e-9, "x offset beyond x=512");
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

    @Test
    void argumentsAreValidatedBeforeTheEmptyBoxTest() {
        // A bad radius is an error whether or not the box is empty.
        assertThrows(IllegalArgumentException.class,
                     () -> GhostRule.shouldSend(1f, 1f, 1f, LEAF, EntityBox.EMPTY, -1f));
        assertThrows(IllegalArgumentException.class,
                     () -> GhostRule.shouldSend(1f, 1f, 1f, LEAF, EntityBox.EMPTY, Float.NaN));
        assertThrows(IllegalArgumentException.class,
                     () -> GhostRule.shouldSend(1f, 1f, 1f, LEAF, EntityBox.EMPTY, 1f, -1.0));
        assertThrows(IllegalArgumentException.class,
                     () -> GhostRule.shouldSend(1f, 1f, 1f, LEAF, EntityBox.EMPTY, 1f, Double.NaN));
        var noLeaf = assertThrows(IllegalArgumentException.class,
                                  () -> GhostRule.shouldSend(1f, 1f, 1f, null, boxAtFoot(), 1f));
        assertTrue(noLeaf.getMessage().contains("leafOfB"), noLeaf.getMessage());
        var noBox = assertThrows(IllegalArgumentException.class,
                                 () -> GhostRule.shouldSend(1f, 1f, 1f, LEAF, null, 1f));
        assertTrue(noBox.getMessage().contains("boxOfB"), noBox.getMessage());
    }

    @Test
    void nonFinitePointIsRefused_evenForAnEmptyBox() {
        for (float bad : new float[] { Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY }) {
            var e = assertThrows(IllegalArgumentException.class,
                                 () -> GhostRule.shouldSend(bad, 1f, 1f, LEAF, boxAtFoot(), 10f));
            assertTrue(e.getMessage().contains(String.valueOf(bad)), e.getMessage());
            assertThrows(IllegalArgumentException.class,
                         () -> GhostRule.shouldSend(1f, bad, 1f, LEAF, boxAtFoot(), 10f));
            assertThrows(IllegalArgumentException.class,
                         () -> GhostRule.shouldSend(1f, 1f, bad, LEAF, EntityBox.EMPTY, 10f));
        }
    }

    /**
     * The point of the rule: whatever an entity of B can sense is sent. B owns random points of its leaf; R is
     * a random radius; any probe within R of one of B's entities (brute force over B's entities) must pass.
     */
    @Test
    void everyEntityWithinRadiusOfAnOwnedEntityIsSent_forAllSixLeafTypes() {
        var rnd = new Random(24_0321L);
        for (byte type = 0; type < 6; type++) {
            var leaf = new Tet(0, 0, 0, (byte) 12, type);
            int sensed = 0, sentButNotSensed = 0, refused = 0;
            for (int scenario = 0; scenario < 30; scenario++) {
                var owned = new ArrayList<Point3f>();
                while (owned.size() < 12) {
                    float x = rnd.nextFloat() * 512, y = rnd.nextFloat() * 512, z = rnd.nextFloat() * 512;
                    if (leaf.contains12DOP(x, y, z)) {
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
                    boolean sent = GhostRule.shouldSend(x, y, z, leaf, box, radius);
                    if (senses) {
                        assertTrue(sent, "an entity within R of an owned entity must be sent: type " + type
                                         + " scenario " + scenario);
                        sensed++;
                    } else if (sent) {
                        sentButNotSensed++;                          // allowed: the rule is sufficient only
                    } else {
                        refused++;
                    }
                }
            }
            // Non-vacuity, per type: the oracle found sensing cases, the rule refused many, and it also sent
            // some that nothing senses (it is sufficient, not exact).
            assertTrue(sensed > 100, "type " + type + " sensing cases: " + sensed);
            assertTrue(refused > 1000, "type " + type + " refused cases: " + refused);
            assertTrue(sentButNotSensed > 0, "type " + type + " sent-but-not-sensed: " + sentButNotSensed);
        }
    }
}
