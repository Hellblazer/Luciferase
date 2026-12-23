/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.ghost.Advert;
import com.hellblazer.luciferase.simulation.ghost.BubbleExchange;
import com.hellblazer.luciferase.simulation.ghost.EntityBox;
import com.hellblazer.luciferase.simulation.ghost.GhostBatch;
import com.hellblazer.luciferase.simulation.ghost.InProcessBubbleExchange;
import com.hellblazer.luciferase.simulation.ghost.TetPointDistance;
import com.hellblazer.luciferase.simulation.topology.Clearance;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation.Phase;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation.PhaseListener;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RDR-024 step 3b review follow-ups (Luciferase-rfxk9.7): the guards around the exchange. A ghost of an id the receiver owns is
 * refused (the duplicate-id state), a slack at or past the clearance bound is counted, an advert from a leaf that is not a
 * candidate is counted, and the tolerance at the call site is what lets an entity at exactly R in float be sent.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PredatorPreyGridGhostGuardTest {

    private static final float R = GhostWorld.PREY_RADIUS;

    // ---------------------------------------------------------------------------------------------
    // An id held by two bubbles
    // ---------------------------------------------------------------------------------------------

    /**
     * One id owned by A and by B, which a bug can cause. A sends B a ghost of it and B sends A one. Neither bubble keeps the ghost
     * of an id it owns, after any phase.
     */
    @Test
    void aGhostOfAnIdTheReceiverOwnsIsRefusedWhenTheBatchIsStored() {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            var sensing = new GhostWorld.Sensing(R);
            sim.bindBehavior(EntityType.PREY, sensing);
            var face = GhostWorld.firstFace(sim);
            var a = sim.grid().getBubble(face.a());
            var b = sim.grid().getBubble(face.b());
            var twice = "00000000-0000-face-0000-0000000000aa";
            GhostWorld.placeWithId(a, twice, face.inA(2.5), EntityType.PREY, R, new Vector3f());
            GhostWorld.placeWithId(b, twice, face.inB(2.5), EntityType.PREY, R, new Vector3f());
            // A second, ordinary entity in each bubble, so each has something besides the duplicate to send.
            var inA = GhostWorld.place(sim, face.inA(6.0), EntityType.PREY, R, new Vector3f());
            var inB = GhostWorld.place(sim, face.inB(6.0), EntityType.PREY, R, new Vector3f());

            var phases = new ArrayList<Phase>();
            sim.setPhaseListener(new PhaseListener() {
                @Override
                public void finished(Phase phase) {
                    phases.add(phase);
                    GhostWorld.assertNoIdOwnedAndGhost(sim, "after " + phase);
                }
            });
            sim.tick();

            assertEquals(Phase.values().length, phases.size(), "every phase ran and kept the invariant");
            assertFalse(a.ghostStore().holds(twice), "A owns the id and holds no ghost of it");
            assertFalse(b.ghostStore().holds(twice), "nor does B");
            assertTrue(a.ghostStore().holds(inB), "the ordinary ghosts still arrive");
            assertTrue(b.ghostStore().holds(inA));
            for (var seen : List.of(sensing.sensedBy(1, inA), sensing.sensedBy(1, inB))) {
                assertEquals(seen.size(), seen.stream().distinct().count(), "a perception returns each id once: " + seen);
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // The slack bound
    // ---------------------------------------------------------------------------------------------

    /** The smallest world the demo's behaviours allow: clearance 73.9, so a slack of 28.9 or more is past the bound. */
    private static final PredatorPreyGridSimulation.Config WORLD_128 =
        new PredatorPreyGridSimulation.Config(1L, 128f, 0, 0, 0.05f, 0, 0, 100_000, 10, 10, 20, 1);

    @Test
    void aBubbleWhoseEntityLiesPastTheClearanceBoundIsCountedAndTheRunGoesOn() {
        try (var sim = new PredatorPreyGridSimulation(WORLD_128)) {
            sim.bindBehavior(EntityType.PREY, new GhostWorld.Sensing(R));
            var keys = GhostWorld.leafKeys(sim);
            var b = sim.grid().getBubble(keys.get(0));
            var leaf = GhostWorld.tet(keys.get(0));
            // A point of the world, 40 from B's leaf: more than clearance 73.9 less R_max 45 = 28.9.
            Point3f far = null;
            for (int i = 1; i < 16 && far == null; i++) {
                for (int j = 1; j < 16 && far == null; j++) {
                    for (int k = 1; k < 16 && far == null; k++) {
                        var p = new Point3f(i * 8f, j * 8f, k * 8f);
                        if (TetPointDistance.distance(leaf, p.x, p.y, p.z) >= 40.0) {
                            far = p;
                        }
                    }
                }
            }
            assertNotNull(far, "the world holds a point 40 from the leaf");
            GhostWorld.placeIn(sim, b, far, EntityType.PREY, R, new Vector3f());
            assertEquals(0, sim.slackBeyondClearance());

            sim.tick();
            assertEquals(1, sim.slackBeyondClearance(), "the bubble is counted");
            // The apply phase moved the entity to the leaf that owns it, so it is inside its leaf and the bubble is not counted again.
            sim.tick();
            assertEquals(1, sim.slackBeyondClearance());
        }
    }

    /**
     * The counter's test is {@code >=}: a sum equal to the clearance is past the bound, a hair (1e-9) below it is not. The
     * clearance is a float and the slacks are doubles, so slacks of {@code 10} and {@code clearance - R_max - 10} give a sum equal
     * to it exactly. Changing {@code >=} to {@code >} fails this test.
     */
    @Test
    void aSumOfSlacksThatEqualsTheClearanceIsPastTheBound() {
        float rMax = 45f;
        for (var clearance : new float[] {Clearance.ofLevel((byte) 12), Clearance.ofLevel((byte) 13), 73.9f}) {
            double slackA = 10.0;
            double slackB = (double) clearance - rMax - slackA;
            assertEquals((double) clearance, rMax + slackA + slackB, "the case is an exact equality: " + clearance);
            assertTrue(PredatorPreyGridSimulation.slackPastClearance(rMax, slackA, slackB, clearance), "equal is past the bound");
            assertFalse(PredatorPreyGridSimulation.slackPastClearance(rMax, slackA, slackB - 1e-9, clearance), "a hair below is not");
            assertTrue(PredatorPreyGridSimulation.slackPastClearance(rMax, slackA, slackB + 1e-9, clearance), "a hair above is");
        }
    }

    /** Each slack alone is under the bound and the two together are past it: the test adds them. */
    @Test
    void twoSlacksThatAreEachUnderTheBoundAndTogetherPastItArePast() {
        float rMax = 45f;
        float clearance = Clearance.ofEdge(128f);   // 73.9
        assertFalse(PredatorPreyGridSimulation.slackPastClearance(rMax, 20.0, 0.0, clearance));
        assertFalse(PredatorPreyGridSimulation.slackPastClearance(rMax, 0.0, 20.0, clearance));
        assertTrue(PredatorPreyGridSimulation.slackPastClearance(rMax, 20.0, 20.0, clearance));
    }

    /**
     * The bound is the clearance of the smaller leaf of the pair. A level-12 bubble B (clearance 295.6 in a world of 512) whose
     * slack makes {@code R_max + slack} fall between 147.8 and 295.6 is counted when it has a level-13 candidate (clearance 147.8),
     * which every level-12 leaf has once one leaf is split. With R_max 45 the slack here is 110 to 250.
     */
    @Test
    void theBoundIsTheClearanceOfTheSmallerLeafOfThePair() {
        var config = new PredatorPreyGridSimulation.Config(1L, 512f, 0, 0, 0.05f, 0, 0, 5, 2, 10, 20, 1);
        try (var sim = new PredatorPreyGridSimulation(config)) {
            sim.bindBehavior(EntityType.PREY, new GhostWorld.Sensing(R));
            var crowded = GhostWorld.leafKeys(sim).get(0);
            var middle = GhostWorld.centroid(crowded);
            for (int i = 0; i < 6; i++) {
                GhostWorld.place(sim, new Point3f(middle.x + 0.01f * i, middle.y, middle.z), EntityType.PREY, R, new Vector3f());
            }
            for (int t = 0; t < 10; t++) {
                sim.tick();
            }
            assertEquals(1, sim.splitsSucceeded(), "the crowded leaf split at the first check");
            assertEquals(13, Clearance.smallestLeafLevel(sim.grid()), "the grid holds a level-13 leaf");
            assertEquals(0, sim.slackBeyondClearance());

            TetreeKey<?> wide = null;
            for (var key : GhostWorld.leafKeys(sim)) {
                if (key.getLevel() == 12) {
                    wide = key;
                    break;
                }
            }
            assertNotNull(wide, "a level-12 leaf remains");
            var leaf = GhostWorld.tet(wide);
            Point3f far = null;
            for (int i = 1; i < 32 && far == null; i++) {
                for (int j = 1; j < 32 && far == null; j++) {
                    for (int k = 1; k < 32 && far == null; k++) {
                        var p = new Point3f(i * 16f, j * 16f, k * 16f);
                        double d = TetPointDistance.distance(leaf, p.x, p.y, p.z);
                        if (d >= 110.0 && d <= 250.0) {
                            far = p;
                        }
                    }
                }
            }
            assertNotNull(far, "the world holds a point 110 to 250 from the level-12 leaf");
            GhostWorld.placeIn(sim, sim.grid().getBubble(wide), far, EntityType.PREY, R, new Vector3f());
            sim.tick();
            // B, and the two level-13 children that hold entities and have B as a candidate: each of those pairs is past 147.8 too.
            assertEquals(3, sim.slackBeyondClearance(), "past the clearance of the level-13 candidate, below that of the sender's");
        }
    }

    /**
     * A small leaf elsewhere in the grid does not count. After two splits the grid holds level-14 leaves (clearance 73.9), but a
     * leaf with no level-14 candidate has a pair bound of at least 147.8. With R_max 45 and a slack of 35 to 90, {@code R_max + slack}
     * is past the smallest leaf's clearance (the rule before Luciferase-dfwrc counted it) and under the pair's: not counted.
     */
    @Test
    void aSmallLeafThatIsNotACandidateDoesNotSetTheBound() {
        var config = new PredatorPreyGridSimulation.Config(1L, 512f, 0, 0, 0.05f, 0, 0, 5, 2, 10, 20, 2);
        try (var sim = new PredatorPreyGridSimulation(config)) {
            sim.bindBehavior(EntityType.PREY, new GhostWorld.Sensing(R));
            var middle = GhostWorld.centroid(GhostWorld.leafKeys(sim).get(0));
            for (int i = 0; i < 6; i++) {
                GhostWorld.place(sim, new Point3f(middle.x + 0.01f * i, middle.y, middle.z), EntityType.PREY, R, new Vector3f());
            }
            for (int t = 0; t < 20; t++) {
                sim.tick();
            }
            assertEquals(2, sim.splitsSucceeded(), "the base leaf split, then its crowded child");
            assertEquals(14, Clearance.smallestLeafLevel(sim.grid()), "the grid holds a level-14 leaf");
            assertEquals(0, sim.slackBeyondClearance());

            TetreeKey<?> chosen = null;
            for (var key : GhostWorld.leafKeys(sim)) {
                if (key.getLevel() > 13) {
                    continue;
                }
                boolean smallNeighbour = false;
                for (var candidate : sim.grid().resolveAdjacentLeafKeys(key)) {
                    smallNeighbour |= candidate.getLevel() > 13;
                }
                if (!smallNeighbour) {
                    chosen = key;
                    break;
                }
            }
            assertNotNull(chosen, "a leaf above level 14 has no level-14 candidate");
            var leaf = GhostWorld.tet(chosen);
            Point3f far = null;
            double slack = 0.0;
            for (int i = 1; i < 32 && far == null; i++) {
                for (int j = 1; j < 32 && far == null; j++) {
                    for (int k = 1; k < 32 && far == null; k++) {
                        var p = new Point3f(i * 16f, j * 16f, k * 16f);
                        double d = TetPointDistance.distance(leaf, p.x, p.y, p.z);
                        if (d >= 35.0 && d <= 90.0) {
                            far = p;
                            slack = d;
                        }
                    }
                }
            }
            assertNotNull(far, "the world holds a point 35 to 90 from the leaf");
            assertTrue(45f + slack >= Clearance.ofSmallestLeaf(sim.grid()), "the smallest leaf's bound would be passed");
            assertTrue(45f + slack < Clearance.ofLevel((byte) 13), "the pair's bound is not");
            GhostWorld.placeIn(sim, sim.grid().getBubble(chosen), far, EntityType.PREY, R, new Vector3f());
            sim.tick();
            assertEquals(0, sim.slackBeyondClearance());
        }
    }

    /**
     * Each bubble's slack alone is under the bound and the two together are past it. World 128: clearance 73.9, R_max 45, so a
     * slack under 28.9 alone passes; two entities 18 to 26 outside their leaves, in two leaves that touch, do not. Both bubbles
     * are counted, once each.
     */
    @Test
    void twoBubblesWhoseSlacksAreEachUnderTheBoundButSumPastItAreCounted() {
        try (var sim = new PredatorPreyGridSimulation(WORLD_128)) {
            sim.bindBehavior(EntityType.PREY, new GhostWorld.Sensing(R));
            var keys = GhostWorld.leafKeys(sim);
            double[] slacks = new double[2];
            for (int n = 0; n < 2; n++) {
                var bubble = sim.grid().getBubble(keys.get(n));
                var leaf = GhostWorld.tet(keys.get(n));
                Point3f far = null;
                for (int i = 1; i < 16 && far == null; i++) {
                    for (int j = 1; j < 16 && far == null; j++) {
                        for (int k = 1; k < 16 && far == null; k++) {
                            var p = new Point3f(i * 8f, j * 8f, k * 8f);
                            double d = TetPointDistance.distance(leaf, p.x, p.y, p.z);
                            if (d >= 18.0 && d <= 26.0) {
                                far = p;
                                slacks[n] = d;
                            }
                        }
                    }
                }
                assertNotNull(far, "a point 18 to 26 from leaf " + n);
                GhostWorld.placeIn(sim, bubble, far, EntityType.PREY, R, new Vector3f());
            }
            float clearance = Clearance.ofEdge(128f);
            assertEquals(clearance, Clearance.ofSmallestLeaf(sim.grid()));
            assertTrue(45f + slacks[0] < clearance && 45f + slacks[1] < clearance, "each slack alone is under the bound");
            assertTrue(45f + slacks[0] + slacks[1] >= clearance, "the two together are past it");
            assertTrue(sim.grid().resolveAdjacentLeafKeys(keys.get(0)).contains(keys.get(1)), "the two leaves touch");
            sim.tick();
            assertEquals(2, sim.slackBeyondClearance());
        }
    }

    /** {@code hasEntity} answers as {@code getEntities().contains} does, for an owned id and a missing one. */
    @Test
    void hasEntityAgreesWithTheEntitySet() {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            var bubble = sim.grid().getBubble(GhostWorld.leafKeys(sim).get(0));
            var other = sim.grid().getBubble(GhostWorld.leafKeys(sim).get(1));
            var id = GhostWorld.placeIn(sim, bubble, GhostWorld.centroid(GhostWorld.leafKeys(sim).get(0)), EntityType.PREY, R,
                                        new Vector3f());
            assertTrue(bubble.hasEntity(id));
            assertTrue(bubble.getEntities().contains(id));
            assertFalse(other.hasEntity(id));
            assertFalse(bubble.hasEntity("no-such-entity"));
        }
    }

    @Test
    void ordinaryRunsNeverGoPastTheBoundOrSeeAnAdvertFromANonCandidate() {
        for (var config : List.of(PredatorPreyGridSimulationTest.SMALL, PredatorPreyGridSimulation.Config.defaults())) {
            try (var sim = new PredatorPreyGridSimulation(config)) {
                int ticks = config == PredatorPreyGridSimulationTest.SMALL ? 260 : 60;
                for (int t = 0; t < ticks; t++) {
                    sim.tick();
                }
                if (config == PredatorPreyGridSimulationTest.SMALL) {
                    assertTrue(sim.splitsSucceeded() > 0 && sim.collapsesSucceeded() > 0, "the run split and collapsed");
                }
                assertEquals(0, sim.slackBeyondClearance(), "slack past the bound, " + config);
                assertEquals(0, sim.advertsFromNonCandidates(), "adverts from non-candidates, " + config);
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // An advert from a leaf that is not a candidate
    // ---------------------------------------------------------------------------------------------

    /** Delivers like the in-process exchange, and adds one advert to the mailbox of {@code victim}. Notes the batches sent. */
    private static final class Injecting implements BubbleExchange {
        private final InProcessBubbleExchange inner = new InProcessBubbleExchange();
        private final TetreeKey<?> victim;
        private final Advert injected;
        final List<GhostBatch> batchesSent = new ArrayList<>();
        final List<TetreeKey<?>> batchRecipients = new ArrayList<>();

        Injecting(TetreeKey<?> victim, Advert injected) {
            this.victim = victim;
            this.injected = injected;
        }

        @Override
        public void send(TetreeKey<?> to, Advert advert) {
            inner.send(to, advert);
        }

        @Override
        public void send(TetreeKey<?> to, GhostBatch batch) {
            batchesSent.add(batch);
            batchRecipients.add(to);
            inner.send(to, batch);
        }

        @Override
        public List<Advert> adverts(TetreeKey<?> to) {
            var all = new ArrayList<>(inner.adverts(to));
            if (to.equals(victim)) {
                all.add(injected);
            }
            return all;
        }

        @Override
        public List<GhostBatch> batches(TetreeKey<?> to) {
            return inner.batches(to);
        }

        @Override
        public void clear() {
            inner.clear();
        }
    }

    @Test
    void anAdvertFromALeafThatDoesNotTouchTheReceiverIsCountedAndAnsweredWithNothing() {
        try (var sim = new PredatorPreyGridSimulation(PredatorPreyGridSimulationTest.SMALL)) {
            while (sim.splitsSucceeded() == 0) {
                sim.tick();
            }
            // After the first split the grid has leaves that do not touch each other.
            TetreeKey<?> receiver = null;
            TetreeKey<?> stranger = null;
            for (var k : GhostWorld.leafKeys(sim)) {
                for (var j : GhostWorld.leafKeys(sim)) {
                    if (receiver == null && !k.equals(j) && !sim.grid().resolveAdjacentLeafKeys(k).contains(j)
                    && !sim.grid().getBubble(k).getEntities().isEmpty()) {
                        receiver = k;
                        stranger = j;
                    }
                }
            }
            assertNotNull(receiver, "a leaf that has a non-neighbour");
            assertEquals(0, sim.advertsFromNonCandidates());
            var injected = new Advert(stranger, EntityBox.of(new Point3f(1, 1, 1), new Point3f(2, 2, 2)), R, 0.0, sim.currentTick() + 1);
            var exchange = new Injecting(receiver, injected);
            sim.setExchange(exchange);

            sim.tick();

            assertEquals(1, sim.advertsFromNonCandidates(), "the injected advert was counted");
            for (int i = 0; i < exchange.batchesSent.size(); i++) {
                assertFalse(exchange.batchRecipients.get(i).equals(stranger) && exchange.batchesSent.get(i).leafKey().equals(receiver),
                            "the receiver answered the stranger");
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // The tolerance at the call site
    // ---------------------------------------------------------------------------------------------

    /**
     * Prey f owns B and is B's only entity, so B's entity box is the point f. An entity e of A is within R of f as the receiver
     * measures it, in float, and a hair beyond R as the sender measures the box distance, in double. Only the tolerance the sender
     * adds to R lets e through. e is found by moving its coordinates a few float steps at a time, in a fixed order, from the
     * point 42 from f, 18 degrees off the face's normal, until the two measures disagree that way.
     */
    @Test
    void anEntityAtExactlyRInFloatIsSentBecauseOfTheToleranceTheSenderAdds() {
        try (var sim = new PredatorPreyGridSimulation(GhostWorld.EMPTY)) {
            var sensing = new GhostWorld.Sensing(R);
            sim.bindBehavior(EntityType.PREY, sensing);
            var face = GhostWorld.firstFace(sim);
            var f = face.inB(2.5);
            var n = face.normalIntoA();
            // A direction 18 degrees off the normal along a tangent of the face, so that all three coordinates of e move.
            double tx = n.y * 3 - n.z * 2, ty = n.z * 1 - n.x * 3, tz = n.x * 2 - n.y * 1;
            double tl = Math.sqrt(tx * tx + ty * ty + tz * tz);
            float bx = (float) (f.x + R * (0.95 * n.x + 0.3122 * tx / tl));
            float by = (float) (f.y + R * (0.95 * n.y + 0.3122 * ty / tl));
            float bz = (float) (f.z + R * (0.95 * n.z + 0.3122 * tz / tl));
            Point3f found = null;
            double foundDouble = 0;
            float limit = R * R;
            search:
            for (int i = -40; i <= 40; i++) {
                for (int j = -40; j <= 40; j++) {
                    for (int k = -40; k <= 40; k++) {
                        var e = new Point3f(step(bx, i), step(by, j), step(bz, k));
                        float dx = e.x - f.x, dy = e.y - f.y, dz = e.z - f.z;
                        float inFloat = dx * dx + dy * dy + dz * dz;
                        double ddx = (double) e.x - f.x, ddy = (double) e.y - f.y, ddz = (double) e.z - f.z;
                        double inDouble = ddx * ddx + ddy * ddy + ddz * ddz;
                        if (inFloat <= limit && inDouble > (double) R * R) {
                            found = e;
                            foundDouble = inDouble;
                            break search;
                        }
                    }
                }
            }
            assertNotNull(found, "an entity within R in float and beyond R in double exists near the face");
            assertEquals(face.a(), sim.grid().resolveLeafKey(sim.grid().getSpatialIndex(), found));
            var fid = GhostWorld.place(sim, f, EntityType.PREY, R, new Vector3f());
            var eid = GhostWorld.place(sim, found, EntityType.PREY, R, new Vector3f());
            assertTrue(foundDouble > (double) R * R && foundDouble < (double) R * R + 1e-3, "beyond R by less than the tolerance: " + foundDouble);

            sim.tick();

            assertTrue(sensing.sensedBy(1, fid).contains(eid), "f senses e: the receiver's float distance is within R");
        }
    }

    private static float step(float v, int ulps) {
        for (int i = 0; i < Math.abs(ulps); i++) {
            v = ulps > 0 ? Math.nextUp(v) : Math.nextDown(v);
        }
        return v;
    }
}
