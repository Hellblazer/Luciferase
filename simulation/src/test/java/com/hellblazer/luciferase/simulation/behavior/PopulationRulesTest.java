/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.behavior;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Luciferase-rfxk9: what one animal decides about its own life: what its energy comes to, when it has a young one, and
 * what a young one is born with. What the run does with those decisions is tested on the grid
 * ({@code PredatorPreyGridPopulationTest}).
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
class PopulationRulesTest {

    private static final float       DT    = 0.05f;
    private static final long        SEED  = 11L;
    private static final WorldBounds WORLD = new WorldBounds(0f, 1024f);
    private static final Point3f     HERE  = new Point3f(512f, 512f, 512f);

    private static PackHuntingBehavior hunter(Ecology ecology) {
        return new PackHuntingBehavior(DemoScale.HUNTER_SENSING, DemoScale.HUNTER_CRUISE, DemoScale.HUNTER_BURST,
                                       DemoScale.HUNTER_THRUST, WORLD, new Random(2L), ecology);
    }

    private static PreyBehavior prey(Ecology ecology) {
        return new PreyBehavior(DemoScale.PREY_SENSING / 1.2f, DemoScale.PREY_CRUISE, DemoScale.PREY_BURST,
                                DemoScale.PREY_THRUST, 1f, 1f, 1f, 1f, WORLD, new Random(1L), ecology);
    }

    private static EntityRecord at(String id, EntityType type, float dx, float dy, float dz) {
        return new EntityRecord(id, new Point3f(HERE.x + dx, HERE.y + dy, HERE.z + dz), type, 0L, new Vector3f(), type, 0f);
    }

    private static Perception sense(String id, List<EntityRecord> others, float radius, BehaviourMemory memory) {
        return Perception.of((center, r) -> others, id, HERE, radius, 1L, SEED, memory);
    }

    private record Decided(Vector3f velocity, BehaviourMemory memory, Intent intent) {}

    private static Decided decide(EntityBehavior behavior, Perception perception) {
        var velocity = behavior.computeVelocity(perception, new Vector3f(36f, 0f, 0f), DT);
        return new Decided(velocity, perception.remembered(), perception.intent());
    }

    private static BehaviourMemory energy(int energy) {
        return new BehaviourMemory(null, 0, 0, 0, 0, energy);
    }

    private static Decided hunting(Ecology ecology, BehaviourMemory memory, EntityRecord... others) {
        var behavior = hunter(ecology);
        return decide(behavior, sense("hunter", List.of(others), behavior.sensingRadius(), memory));
    }

    /**
     * The demo's rules as they were tuned over runs of 48,000 ticks and more (Luciferase-rfxk9). A run short enough for
     * every build does not tell them from rules a little off them (a crowd limit of 50 for 45, a drain of 110 s for
     * 150), so the values are pinned: change one only with a long run to go by
     * ({@code PredatorPreyGridOracleLongTest}).
     */
    @Test
    void theDemosRulesAreTheOnesTheLongRunsWereTunedWith() {
        assertEquals(new Ecology(150.0f, 0.5f, 600_000, 1_500_000, 2_000_000, 1_700_000, 0, 4.0e-5f, 45), Ecology.DEFAULT);
    }

    @Test
    void aMealFillsAHunterNoFurtherThanItsMost() {
        var rules = Ecology.DEFAULT;
        int room = rules.mealEnergy() / 2;
        assertEquals(rules.maxEnergy(), rules.fed(energy(rules.maxEnergy() - room)).energy(), "no further");
        assertEquals(100 + rules.mealEnergy(), rules.fed(energy(100)).energy(), "a whole meal when there is room");
    }

    @Test
    void energyGoesNoLowerThanNothing() {
        var decided = hunting(Ecology.DEFAULT, energy(1));
        assertEquals(0, decided.memory().energy());
    }

    @Test
    void aHunterWithNoEnergyCountedStartsWithAHuntersStartingEnergy() {
        var decided = hunting(Ecology.DEFAULT, BehaviourMemory.NONE);
        int half = Math.round(Ecology.DEFAULT.drain(DT) * Ecology.DEFAULT.torporDrain());
        assertEquals(PackHuntingBehavior.initialEnergy("hunter") - half, decided.memory().energy());
    }

    @Test
    void aWellFedHunterWithNoOtherInSightHasAYoungOne() {
        int enough = Ecology.DEFAULT.birthEnergy() + Ecology.DEFAULT.drain(DT);
        assertInstanceOf(Intent.Birth.class, hunting(Ecology.DEFAULT, energy(enough)).intent());
        assertNull(hunting(Ecology.DEFAULT, energy(Ecology.DEFAULT.birthEnergy() - 1)).intent(), "not fed enough");
        var other = at("other", EntityType.PREDATOR, 100f, 0f, 0f);
        assertNull(hunting(Ecology.DEFAULT, energy(enough), other).intent(), "another hunter in sight");
        var tolerant = new Ecology(150f, 0.5f, 800_000, 1_500_000, 2_000_000, 1_700_000, 1, 4e-5f, 50);
        assertInstanceOf(Intent.Birth.class, hunting(tolerant, energy(enough), other).intent(), "one other is allowed");
    }

    /** Every prey with fewer than two near it has a young one for certain; with one near, half of them. */
    private static final Ecology BREEDING = new Ecology(150f, 0.5f, 800_000, 1_500_000, 2_000_000, 1_700_000, 0, 1f, 2);

    private static Intent breeding(String id, EntityRecord... others) {
        var behavior = prey(BREEDING);
        return decide(behavior, sense(id, List.of(others), behavior.sensingRadius(), BehaviourMemory.NONE)).intent();
    }

    @Test
    void aPreyHasAYoungOneByChanceThatFallsWithThePreyNearIt() {
        var near = at("near", EntityType.PREY, 40f, 0f, 0f);
        var other = at("other", EntityType.PREY, 0f, 40f, 0f);
        // Within what it senses, but further than four body lengths: not near.
        var far = at("far", EntityType.PREY, DemoScale.ATTRACTION + 5f, 0f, 0f);
        var shark = at("shark", EntityType.PREDATOR, 0f, 0f, 60f);
        int alone = 0, beside = 0, crowded = 0;
        for (int i = 0; i < 400; i++) {
            var id = new UUID(7L, i).toString();
            alone += breeding(id, far, shark) instanceof Intent.Birth ? 1 : 0;
            beside += breeding(id, near, far) instanceof Intent.Birth ? 1 : 0;
            crowded += breeding(id, near, other) instanceof Intent.Birth ? 1 : 0;
        }
        assertEquals(400, alone, "none near: certain");
        assertEquals(200, beside, 40, "one near: half");
        assertEquals(0, crowded, "two near: none");
    }

    @Test
    void withoutARunSeedNothingIsBorn() {
        var bubble = new com.hellblazer.luciferase.simulation.bubble.EnhancedBubble(UUID.randomUUID(), (byte) 10, 16L);
        var behavior = prey(BREEDING);
        var perception = Perception.ownBubble(bubble, "p", HERE, behavior.sensingRadius(), new Random(1L),
                                              BehaviourMemory.NONE);
        behavior.computeVelocity(perception, new Vector3f(31f, 0f, 0f), DT);
        assertNull(perception.intent());
        assertEquals(1.0, perception.chance(3L));
    }

    /** The tick it strikes, a hunter does not yet know whether the prey is its own: it swims as a hunter. */
    @Test
    void aHunterSwimsTheTickItStrikesAsOneStillHunting() {
        var quarry = at("quarry", EntityType.PREY, 8f, 6f, 0f);
        var struck = hunting(Ecology.DEFAULT, new BehaviourMemory("quarry", 1, 0, 0, 1, 500_000), quarry);
        var sated = hunting(Ecology.DEFAULT, new BehaviourMemory(null, 0, 0, 100, 0, 500_000), quarry);
        assertInstanceOf(Intent.Strike.class, struck.intent());
        assertNotEquals(sated.velocity(), struck.velocity(), "a sated hunter is not drawn to the prey; this one was");
    }

    @Test
    void aYoungOneIsAFunctionOfItsParentTheSeedAndTheTick() {
        var parent = new UUID(1L, 2L).toString();
        var velocity = new Vector3f(30f, 0f, 0f);
        var child = Offspring.of(5L, 7L, parent, HERE, velocity, 123, 0f, 1024f);
        assertEquals(child, Offspring.of(5L, 7L, parent, new Point3f(HERE), new Vector3f(velocity), 123, 0f, 1024f));
        var others = new ArrayList<String>();
        others.add(Offspring.of(6L, 7L, parent, HERE, velocity, 123, 0f, 1024f).id());
        others.add(Offspring.of(5L, 8L, parent, HERE, velocity, 123, 0f, 1024f).id());
        others.add(Offspring.of(5L, 7L, new UUID(1L, 3L).toString(), HERE, velocity, 123, 0f, 1024f).id());
        assertTrue(!others.contains(child.id()) && others.stream().distinct().count() == 3, child.id() + " " + others);
        assertEquals(123, child.memory().energy());
        assertEquals(30f, child.velocity().length(), 1e-3f, "its parent's speed");
        assertNotEquals(velocity, child.velocity(), "turned a little aside");
        assertTrue(child.velocity().dot(velocity) > 0, "a little");
        assertTrue(child.position().distance(HERE) > 0
                   && child.position().distance(HERE) <= Offspring.SPREAD * (float) Math.sqrt(3), "close by");
    }

    @Test
    void aYoungOneDoesNotStartAgainstAWall() {
        var corner = new Point3f(Offspring.SPREAD, Offspring.SPREAD, 1024f - Offspring.SPREAD);
        for (int i = 0; i < 100; i++) {
            var child = Offspring.of(5L, i, new UUID(1L, 2L).toString(), corner, new Vector3f(), -1, 0f, 1024f);
            var p = child.position();
            assertTrue(p.x >= corner.x && p.y >= corner.y && p.z <= corner.z, "turned away from the walls: " + p);
        }
    }
}
