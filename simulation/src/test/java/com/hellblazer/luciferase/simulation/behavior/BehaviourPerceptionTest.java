/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.behavior;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * RDR-024 step 1c (Luciferase-rfxk9.3): each behaviour senses through a perception, so the declared radius bounds
 * what it can sense; the neighbour sums do not depend on store order; a draw depends on (seed, id, tick) only.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class BehaviourPerceptionTest {

    private static final WorldBounds WORLD = new WorldBounds(0f, 512f);
    private static final Point3f AT = new Point3f(250f, 250f, 250f);

    private static EnhancedBubble bubble() {
        return new EnhancedBubble(UUID.randomUUID(), (byte) 10, 16);
    }

    private static PreyBehavior prey() {
        return new PreyBehavior(35.0f, 18.0f, 25.0f, 0.6f, 1.5f, 1.0f, 1.0f, 3.0f, WORLD, new Random(1));
    }

    private static PackHuntingBehavior pack() {
        return new PackHuntingBehavior(45.0f, 13.0f, 18.0f, 0.8f, WORLD, new Random(2));
    }

    // ---- Enforcement covers every behaviour that queries -------------------------------------------------

    @Test
    void preySenseOutToTheirDeclaredRadiusAndAPerceptionNarrowerThanThatRefusesThem() {
        var prey = prey();
        var ok = Perception.of(bubble(), "e", AT, prey.sensingRadius(), 1L, 1L);
        assertDoesNotThrow(() -> prey.computeVelocity(ok, new Vector3f(1, 0, 0), 0.05f));

        var narrow = Perception.of(bubble(), "e", AT, 30f, 1L, 1L);
        var refused = assertThrows(IllegalArgumentException.class, () -> prey.computeVelocity(narrow, new Vector3f(1, 0, 0), 0.05f));
        assertTrue(refused.getMessage().contains("42.0") && refused.getMessage().contains("30.0"), refused.getMessage());
    }

    @Test
    void packHuntersSenseOutToTheirDeclaredRadiusAndANarrowerPerceptionRefusesThem() {
        var pack = pack();
        var ok = Perception.of(bubble(), "e", AT, pack.sensingRadius(), 1L, 1L);
        assertDoesNotThrow(() -> pack.computeVelocity(ok, new Vector3f(1, 0, 0), 0.05f));

        var narrow = Perception.of(bubble(), "e", AT, 30f, 1L, 1L);
        var refused = assertThrows(IllegalArgumentException.class, () -> pack.computeVelocity(narrow, new Vector3f(1, 0, 0), 0.05f));
        assertTrue(refused.getMessage().contains("45.0") && refused.getMessage().contains("30.0"), refused.getMessage());
    }

    /**
     * Flocking and predators declare zero, which is the own-bubble default: they ask for their area of interest
     * and are answered from the bubble's own entities. Given a perception with a radius they are refused beyond it,
     * so nothing they query can reach past what the entity declares.
     */
    @Test
    void flockingAndPredatorsQueryThroughThePerceptionToo() {
        var flocking = new FlockingBehavior(50f, 15f, 0.5f, 1.5f, 1.0f, 1.0f, WORLD, new Random(3));
        var predator = new PredatorBehavior(40f, 12f, 16f, 0.8f, WORLD, new Random(4));
        assertEquals(0f, flocking.sensingRadius());
        assertEquals(0f, predator.sensingRadius());

        var bubble = bubble();
        bubble.addEntity("n", new Point3f(255f, 250f, 250f), EntityType.PREY);

        assertDoesNotThrow(() -> flocking.computeVelocity(Perception.of(bubble, "e", AT, 0f, 1L, 1L), new Vector3f(1, 0, 0), 0.05f));
        assertDoesNotThrow(() -> predator.computeVelocity(Perception.of(bubble, "e", AT, 0f, 1L, 1L), new Vector3f(1, 0, 0), 0.05f));

        var f = assertThrows(IllegalArgumentException.class,
                             () -> flocking.computeVelocity(Perception.of(bubble, "e", AT, 20f, 1L, 1L), new Vector3f(1, 0, 0), 0.05f));
        assertTrue(f.getMessage().contains("50.0") && f.getMessage().contains("20.0"), f.getMessage());
        var p = assertThrows(IllegalArgumentException.class,
                             () -> predator.computeVelocity(Perception.of(bubble, "e", AT, 20f, 1L, 1L), new Vector3f(1, 0, 0), 0.05f));
        assertTrue(p.getMessage().contains("40.0") && p.getMessage().contains("20.0"), p.getMessage());
    }

    /** The five-argument path is the same perception over the bubble's own entities: it enforces the radius too. */
    @Test
    void theFiveArgumentPathGoesThroughThePerception() {
        var bubble = bubble();
        bubble.addEntity("p", new Point3f(255f, 250f, 250f), EntityType.PREDATOR);
        var viaFive = prey().computeVelocity("e", AT, new Vector3f(1, 0, 0), bubble, 0.05f);
        var viaPerception = prey().computeVelocity(Perception.ownBubble(bubble, "e", AT, 42f, new Random(1)),
                                                   new Vector3f(1, 0, 0), 0.05f);
        assertEquals(viaPerception, viaFive);
        assertTrue(viaFive.length() > 0f);
    }

    // ---- Sums do not depend on store order ----------------------------------------------------------------------

    @Test
    void preyVelocityDoesNotDependOnTheOrderTheStoreHoldsNeighbours() {
        var rng = new Random(9);
        var neighbours = new ArrayList<EnhancedBubble.EntityRecord>();
        for (int i = 0; i < 25; i++) {
            neighbours.add(new EnhancedBubble.EntityRecord("n" + i, new Point3f(250f + rng.nextFloat() * 30f - 15f,
                                                                                  250f + rng.nextFloat() * 30f - 15f,
                                                                                  250f + rng.nextFloat() * 30f - 15f),
                                                           i % 6 == 0 ? EntityType.PREDATOR : EntityType.PREY, 0L));
        }
        var results = new ArrayList<Vector3f>();
        for (int shuffle = 0; shuffle < 4; shuffle++) {
            var order = new ArrayList<>(neighbours);
            Collections.shuffle(order, new Random(shuffle));
            var bubble = bubble();
            for (var n : order) {
                bubble.addEntity(n.id(), n.position(), n.content());
            }
            results.add(prey().computeVelocity(Perception.of(bubble, "self", AT, 42f, 3L, 5L), new Vector3f(2, 0, 1), 0.05f));
        }
        for (var r : results) {
            assertEquals(results.get(0), r, "bit-identical whichever order the neighbours were inserted in");
        }
    }

    // ---- Random draws ---------------------------------------------------------------------------------------------

    /** An empty bubble makes a hunter wander, so its velocity is its stream: the same in any bubble, new on a new tick. */
    @Test
    void aDrawDependsOnSeedIdAndTickOnly() {
        var pack = pack();
        var velocity = new Vector3f(1, 0, 0);
        var here = pack.computeVelocity(Perception.of(bubble(), "hunter-1", AT, 45f, 10L, 99L), velocity, 0.05f);
        var elsewhere = pack.computeVelocity(Perception.of(bubble(), "hunter-1", new Point3f(300f, 300f, 300f), 45f, 10L, 99L),
                                             velocity, 0.05f);
        var again = pack().computeVelocity(Perception.of(bubble(), "hunter-1", AT, 45f, 10L, 99L), velocity, 0.05f);
        var nextTick = pack.computeVelocity(Perception.of(bubble(), "hunter-1", AT, 45f, 11L, 99L), velocity, 0.05f);
        var otherId = pack.computeVelocity(Perception.of(bubble(), "hunter-2", AT, 45f, 10L, 99L), velocity, 0.05f);

        assertEquals(here, elsewhere, "a different position and bubble, the same draws");
        assertEquals(here, again, "a different behaviour instance (its own Random is not used), the same draws");
        assertNotEquals(here, nextTick);
        assertNotEquals(here, otherId);
    }

    // ---- The two defaults of EntityBehavior ----------------------------------------------------------------------------

    @Test
    void aBehaviourImplementingNeitherMethodFailsLoudlyAndDoesNotRecurse() {
        EntityBehavior neither = new EntityBehavior() {
            @Override
            public float getAoiRadius() {
                return 1f;
            }

            @Override
            public float getMaxSpeed() {
                return 1f;
            }
        };

        var viaFive = assertThrows(UnsupportedOperationException.class,
                                   () -> neither.computeVelocity("e", AT, new Vector3f(), bubble(), 0.05f));
        assertTrue(viaFive.getMessage().contains("has no perception overload"), viaFive.getMessage());
        assertThrows(UnsupportedOperationException.class,
                     () -> neither.computeVelocity(Perception.ownBubble(bubble(), "e", AT, 0f), new Vector3f(), 0.05f));
    }

    @Test
    void aBehaviourImplementingOnlyThePerceptionOverloadIsCalledThroughTheFiveArgumentMethod() {
        EntityBehavior onlyPerception = new EntityBehavior() {
            @Override
            public Vector3f computeVelocity(Perception perception, Vector3f velocity, float deltaTime) {
                return new Vector3f(perception.withinRadius(100f).size(), 0, 0);
            }

            @Override
            public float getAoiRadius() {
                return 1f;
            }

            @Override
            public float getMaxSpeed() {
                return 1f;
            }
        };
        var bubble = bubble();
        bubble.addEntity("a", new Point3f(255f, 250f, 250f), EntityType.PREY);
        bubble.addEntity("b", new Point3f(256f, 250f, 250f), EntityType.PREY);

        assertEquals(new Vector3f(2, 0, 0), onlyPerception.computeVelocity("e", AT, new Vector3f(), bubble, 0.05f));
    }

    // ---- The five-argument path refuses too ----------------------------------------------------------------------------

    /** The default adapter passes the behaviour's declared radius on: asking for 50 when it declares 42 is refused. */
    @Test
    void theDefaultFiveArgumentAdapterEnforcesTheDeclaredRadius() {
        EntityBehavior asksFifty = new EntityBehavior() {
            @Override
            public Vector3f computeVelocity(Perception perception, Vector3f velocity, float deltaTime) {
                perception.withinRadius(50f);
                return velocity;
            }

            @Override
            public float sensingRadius() {
                return 42f;
            }

            @Override
            public float getAoiRadius() {
                return 35f;
            }

            @Override
            public float getMaxSpeed() {
                return 1f;
            }
        };

        var refused = assertThrows(IllegalArgumentException.class,
                                   () -> asksFifty.computeVelocity("e", AT, new Vector3f(), bubble(), 0.05f));
        assertTrue(refused.getMessage().contains("50.0") && refused.getMessage().contains("42.0"), refused.getMessage());
    }

    /**
     * Prey and pack hunters build their own five-argument perception from {@code sensingRadius()}. A subclass that
     * declares less than they query with is refused through that path, naming both numbers.
     */
    @Test
    void preyAndPackHuntersFiveArgumentPathsEnforceTheirDeclaredRadius() {
        var narrowPrey = new PreyBehavior(35.0f, 18.0f, 25.0f, 0.6f, 1.5f, 1.0f, 1.0f, 3.0f, WORLD, new Random(1)) {
            @Override
            public float sensingRadius() {
                return 30f;
            }
        };
        var preyRefusal = assertThrows(IllegalArgumentException.class,
                                       () -> narrowPrey.computeVelocity("e", AT, new Vector3f(1, 0, 0), bubble(), 0.05f));
        assertTrue(preyRefusal.getMessage().contains("42.0") && preyRefusal.getMessage().contains("30.0"), preyRefusal.getMessage());

        var narrowPack = new PackHuntingBehavior(45.0f, 13.0f, 18.0f, 0.8f, WORLD, new Random(2)) {
            @Override
            public float sensingRadius() {
                return 30f;
            }
        };
        var packRefusal = assertThrows(IllegalArgumentException.class,
                                       () -> narrowPack.computeVelocity("e", AT, new Vector3f(1, 0, 0), bubble(), 0.05f));
        assertTrue(packRefusal.getMessage().contains("45.0") && packRefusal.getMessage().contains("30.0"), packRefusal.getMessage());
    }

    /** A composite has no perception overload: it dispatches by entity type through the five-argument method. */
    @Test
    void aCompositeHasNoPerceptionOverload() {
        var composite = new CompositeEntityBehavior(prey());

        var thrown = assertThrows(UnsupportedOperationException.class,
                                  () -> composite.computeVelocity(Perception.ownBubble(bubble(), "e", AT, 0f), new Vector3f(), 0.05f));
        assertTrue(thrown.getMessage().contains("has no perception overload"), thrown.getMessage());
        assertTrue(thrown.getMessage().contains(CompositeEntityBehavior.class.getName()), thrown.getMessage());
        assertDoesNotThrow(() -> composite.computeVelocity("e", AT, new Vector3f(1, 0, 0), bubble(), 0.05f),
                           "its five-argument method still works");
    }

    // ---- Pack roles ---------------------------------------------------------------------------------------------------

    /**
     * Two hunters at exactly the same distance from the prey: the lower id leads. Alone with the prey a hunter
     * pursues directly, which is what a leader does, so the leader's velocity equals its velocity without the
     * other hunter and the follower's does not. Before the tie-break each ranked the other first, so neither led.
     */
    @Test
    void hunterAtTheSameDistanceFromPreyAsAnotherLeadsOnTheLowerId() {
        var prey = new Point3f(250f, 250f, 250f);
        var a = new Point3f(242.5f, 250f, 270f);
        var b = new Point3f(257.5f, 250f, 270f);
        var heading = new Vector3f(0f, 0f, -10f);

        var both = bubble();
        both.addEntity("prey", prey, EntityType.PREY);
        both.addEntity("a", a, EntityType.PREDATOR);
        both.addEntity("b", b, EntityType.PREDATOR);
        var aAlone = bubble();
        aAlone.addEntity("prey", prey, EntityType.PREY);
        aAlone.addEntity("a", a, EntityType.PREDATOR);
        var bAlone = bubble();
        bAlone.addEntity("prey", prey, EntityType.PREY);
        bAlone.addEntity("b", b, EntityType.PREDATOR);

        var pack = pack();
        var lead = pack.computeVelocity(Perception.of(both, "a", a, 45f, 1L, 1L), new Vector3f(heading), 0.05f);
        var follow = pack.computeVelocity(Perception.of(both, "b", b, 45f, 1L, 1L), new Vector3f(heading), 0.05f);
        var leadAlone = pack.computeVelocity(Perception.of(aAlone, "a", a, 45f, 1L, 1L), new Vector3f(heading), 0.05f);
        var followAlone = pack.computeVelocity(Perception.of(bAlone, "b", b, 45f, 1L, 1L), new Vector3f(heading), 0.05f);

        assertEquals(leadAlone, lead, "the lower id leads: it pursues the prey directly");
        assertNotEquals(followAlone, follow, "the higher id flanks: it does not pursue directly");
    }
}
