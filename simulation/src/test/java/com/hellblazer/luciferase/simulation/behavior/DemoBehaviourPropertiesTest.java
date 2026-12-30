/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.behavior;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.simulation.entity.EntityType;
import com.hellblazer.luciferase.simulation.viz.PredatorPreyGridSimulation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Luciferase-rfxk9: what the demo's prey and hunters do over many ticks, in a small closed world with no bubbles:
 * every animal senses the state as the tick began, decides, and then all move, as the demo's tick does. Every
 * scenario is seeded and every number is a count of ticks or world units, never a time on a clock.
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)  // a hang guard, not a performance bound
class DemoBehaviourPropertiesTest {

    private static final float DT = 0.05f;

    /** The ticks of {@link #DT} in {@code seconds}. */
    private static int ticks(float seconds) {
        return Math.round(seconds / DT);
    }
    private static final float BL = DemoScale.BL;
    private static final WorldBounds WORLD = new WorldBounds(0f, 1024f);
    /** A world with no wall within reach of anything a test does, for what a school does when left alone. */
    private static final WorldBounds OPEN_WATER = new WorldBounds(-100_000f, 100_000f);

    /** One animal of the closed world. */
    private static final class Animal {
        final String id;
        final EntityType type;
        final Point3f at;
        Vector3f velocity;
        BehaviourMemory memory = BehaviourMemory.NONE;

        Animal(String id, EntityType type, Point3f at, Vector3f velocity) {
            this.id = id;
            this.type = type;
            this.at = at;
            this.velocity = velocity;
        }
    }

    /** The demo's two behaviours with the demo's parameters, over one list of animals. */
    private static final class Sea {
        final List<Animal> animals = new ArrayList<>();
        final PreyBehavior prey;
        final PackHuntingBehavior hunter;
        long tick;
        /** The length of a step. */
        float dt = DT;

        Sea() {
            this(WORLD);
        }

        Sea(WorldBounds world) {
            prey = new PreyBehavior(DemoScale.PREY_SENSING / 1.2f, DemoScale.PREY_CRUISE, DemoScale.PREY_BURST,
                                    DemoScale.PREY_THRUST, 1.0f, 1.0f, 1.0f, 1.0f, world, new Random(1));
            hunter = new PackHuntingBehavior(DemoScale.HUNTER_SENSING, DemoScale.HUNTER_CRUISE, DemoScale.HUNTER_BURST,
                                             DemoScale.HUNTER_THRUST, world, new Random(2));
        }

        Animal add(String id, EntityType type, Point3f at, Vector3f velocity) {
            var animal = new Animal(id, type, at, velocity);
            animals.add(animal);
            animals.sort(Comparator.comparing(a -> a.id));
            return animal;
        }

        void step() {
            tick++;
            var records = new ArrayList<EntityRecord>(animals.size());
            for (var a : animals) {
                records.add(new EntityRecord(a.id, new Point3f(a.at), a.type, 0L, new Vector3f(a.velocity), a.type, 150f));
            }
            // The records are in id order already, so no query sorts them again.
            Perception.Source source = new Perception.Source() {
                @Override
                public List<EntityRecord> within(Point3f center, float radius) {
                    return new ArrayList<>(records);
                }

                @Override
                public List<EntityRecord> withinInIdOrder(Point3f center, float radius) {
                    return new ArrayList<>(records);
                }
            };
            var next = new ArrayList<Vector3f>(animals.size());
            var memories = new ArrayList<BehaviourMemory>(animals.size());
            for (var a : animals) {
                EntityBehavior behavior = a.type == EntityType.PREY ? prey : hunter;
                var perception = Perception.of(source, a.id, a.at, behavior.sensingRadius(), tick, 42L, a.memory);
                next.add(behavior.computeVelocity(perception, new Vector3f(a.velocity), dt));
                memories.add(perception.remembered());
            }
            for (int i = 0; i < animals.size(); i++) {
                var a = animals.get(i);
                a.velocity = next.get(i);
                a.memory = memories.get(i);
                a.at.scaleAdd(dt, a.velocity, a.at);
            }
        }

        List<Animal> prey() {
            return animals.stream().filter(a -> a.type == EntityType.PREY).toList();
        }
    }

    /** {@code count} prey in a ball of radius {@code spread} about {@code centre}, each heading its own way. */
    private static Sea school(int count, Point3f centre, float spread, long seed) {
        return school(count, centre, spread, seed, false);
    }

    /** As above, or with {@code underWay} all heading along x, give or take, so that they make one school. */
    private static Sea school(int count, Point3f centre, float spread, long seed, boolean underWay) {
        var sea = new Sea(OPEN_WATER);
        var rng = new Random(seed);
        for (int i = 0; i < count; i++) {
            var p = new Point3f(centre.x + (rng.nextFloat() - 0.5f) * 2 * spread,
                                centre.y + (rng.nextFloat() - 0.5f) * 2 * spread,
                                centre.z + (rng.nextFloat() - 0.5f) * 2 * spread);
            var v = new Vector3f(rng.nextFloat() - 0.5f, rng.nextFloat() - 0.5f, rng.nextFloat() - 0.5f);
            v.normalize();
            if (underWay) {
                v.scale(0.3f);
                v.x += 1;
                v.normalize();
            }
            v.scale(DemoScale.PREY_CRUISE);
            sea.add("prey-%03d".formatted(i), EntityType.PREY, p, v);
        }
        return sea;
    }

    /** How far the headings of each prey and its six nearest agree, from 0 to 1, averaged over the prey. */
    private static double local(List<Animal> prey) {
        double sum = 0;
        for (var a : prey) {
            var near = new ArrayList<>(prey);
            near.sort(Comparator.comparingDouble(b -> a.at.distance(b.at)));
            sum += polarisation(near.subList(0, 7));
        }
        return sum / prey.size();
    }

    /** The length of the mean unit heading: 1 when every animal heads the same way. */
    private static double polarisation(List<Animal> animals) {
        double x = 0, y = 0, z = 0;
        for (var a : animals) {
            double n = a.velocity.length();
            x += a.velocity.x / n;
            y += a.velocity.y / n;
            z += a.velocity.z / n;
        }
        return Math.sqrt(x * x + y * y + z * z) / animals.size();
    }

    /** The share of prey with another prey closer than {@code within}. */
    private static double accompanied(List<Animal> prey, float within) {
        int n = 0;
        for (var a : prey) {
            for (var b : prey) {
                if (a != b && a.at.distance(b.at) < within) {
                    n++;
                    break;
                }
            }
        }
        return (double) n / prey.size();
    }

    @Test
    void anIsolatedGroupTurnsIntoASchoolAndStaysOne() {
        var sea = school(60, new Point3f(512, 512, 512), 40f, 11L);
        assertTrue(local(sea.prey()) < 0.6, "the group starts heading every way: " + local(sea.prey()));
        for (int t = 1; t <= 200; t++) {
            sea.step();
        }
        for (int t = 201; t <= 500; t++) {
            sea.step();
            assertTrue(local(sea.prey()) > 0.9, "tick " + t + ": neighbours' headings agree " + local(sea.prey()));
            assertTrue(accompanied(sea.prey(), 2 * BL) > 0.95, "tick " + t + ": no one is left alone");
        }
        // A school cruises: it does not wind itself up to the fastest it can swim.
        double speed = sea.prey().stream().mapToDouble(a -> a.velocity.length()).average().orElseThrow();
        assertTrue(speed > 0.85 * DemoScale.PREY_CRUISE && speed < 1.2 * DemoScale.PREY_CRUISE,
                   "mean speed of a settled school " + speed + ", cruise is " + DemoScale.PREY_CRUISE);
    }

    @Test
    void headingsInASteadySchoolDoNotSwingLeftAndRightTickToTick() {
        var sea = school(60, new Point3f(512, 512, 512), 40f, 12L, true);
        for (int t = 1; t <= 150; t++) {
            sea.step();
        }
        int n = sea.animals.size();
        var previous = new Vector3f[n];
        var turn = new Vector3f[n];
        // A turn worth seeing: a degree in one tick.
        double seen = Math.sin(Math.toRadians(1));
        int reversals = 0, samples = 0;
        double num = 0, den = 0;
        for (int t = 0; t < 200; t++) {
            for (int i = 0; i < n; i++) {
                previous[i] = new Vector3f(sea.animals.get(i).velocity);
            }
            sea.step();
            for (int i = 0; i < n; i++) {
                var a = new Vector3f(previous[i]);
                a.normalize();
                var b = new Vector3f(sea.animals.get(i).velocity);
                b.normalize();
                var axis = new Vector3f();
                axis.cross(a, b);
                if (turn[i] != null) {
                    samples++;
                    num += axis.dot(turn[i]);
                    den += axis.lengthSquared();
                    if (axis.length() > seen && turn[i].length() > seen && axis.dot(turn[i]) < 0) {
                        reversals++;
                    }
                }
                turn[i] = axis;
            }
        }
        // Jitter is a visible turn to one side undone on the next tick.
        assertTrue(reversals < 0.01 * samples, reversals + " reversals in " + samples + " ticks of swimming");
    }

    /** A school of {@code count} under way, after {@code ticks} of settling. */
    private static Sea settled(int count, long seed, int ticks) {
        var sea = school(count, new Point3f(400, 512, 512), 40f, seed, true);
        for (int t = 1; t <= ticks; t++) {
            sea.step();
        }
        return sea;
    }

    private static Point3f middle(List<Animal> animals) {
        var middle = new Point3f();
        for (var a : animals) {
            middle.add(a.at);
        }
        middle.scale(1f / animals.size());
        return middle;
    }

    private static Vector3f heading(List<Animal> animals) {
        var heading = new Vector3f();
        for (var a : animals) {
            heading.add(a.velocity);
        }
        heading.normalize();
        return heading;
    }

    @Test
    void aSchoolOpensAroundAHunterThatSwimsThroughItAndClosesBehind() {
        var sea = settled(80, 13L, 200);
        var way = heading(sea.prey());
        var from = middle(sea.prey());
        from.scaleAdd(-8 * BL, way, from);
        // The test swims the hunter: straight through the school, at a hunter's burst.
        var velocity = new Vector3f(way);
        velocity.scale(DemoScale.HUNTER_BURST);
        var shark = sea.add("zz-shark", EntityType.PREDATOR, from, velocity);
        shark.memory = new BehaviourMemory(null, 0, 0, 100_000);
        var at = new Point3f(from);
        double closest = Double.MAX_VALUE, fastest = 0;
        for (int t = 1; t <= 60; t++) {
            at.scaleAdd(DT, velocity, at);
            sea.step();
            shark.at.set(at);
            shark.velocity.set(velocity);
            for (var a : sea.prey()) {
                closest = Math.min(closest, a.at.distance(at));
                fastest = Math.max(fastest, a.velocity.length());
            }
        }
        assertTrue(closest > 0.5 * BL, "no prey let the hunter come within half a body length: " + closest);
        assertTrue(fastest > 0.9 * DemoScale.PREY_BURST, "the flash: fastest " + fastest);
        sea.animals.remove(shark);
        for (int t = 1; t <= 300; t++) {
            sea.step();
        }
        assertTrue(accompanied(sea.prey(), 2 * BL) > 0.9, "closed again: " + accompanied(sea.prey(), 2 * BL));
        double speed = sea.prey().stream().mapToDouble(a -> a.velocity.length()).max().orElseThrow();
        assertTrue(speed < DemoScale.PREY_CRUISE + 0.45 * (DemoScale.PREY_BURST - DemoScale.PREY_CRUISE),
                   "the burst is over: fastest " + speed);
    }

    /** The mean distance from a prey to its {@code k} nearest, averaged over the school. */
    private static double reach(List<Animal> prey, int k) {
        double sum = 0;
        var distances = new double[prey.size()];
        for (var a : prey) {
            for (int i = 0; i < distances.length; i++) {
                distances[i] = a.at.distance(prey.get(i).at);
            }
            Arrays.sort(distances);
            for (int i = 1; i <= k; i++) {
                sum += distances[i];
            }
        }
        return sum / (prey.size() * k);
    }

    @Test
    void aSchoolAHunterShadowsDrawsTighter() {
        var calm = settled(60, 17L, 200);
        var shadowed = settled(60, 17L, 200);
        var shark = shadowed.add("zz-shark", EntityType.PREDATOR, new Point3f(), new Vector3f());
        shark.memory = new BehaviourMemory(null, 0, 0, 100_000);
        double calmly = 0, threatened = 0;
        for (int t = 1; t <= 150; t++) {
            // Four body lengths off the flank, keeping pace: seen, and not attacking.
            var way = heading(shadowed.prey());
            shark.at.set(middle(shadowed.prey()));
            shark.at.y += 4 * BL;
            shark.velocity.set(way);
            shark.velocity.scale(DemoScale.PREY_CRUISE);
            shadowed.step();
            calm.step();
            if (t > 50) {
                calmly += reach(calm.prey(), 6);
                threatened += reach(shadowed.prey(), 6);
            }
        }
        assertTrue(threatened < 0.8 * calmly, "six nearest, shadowed " + threatened / 100 + " against " + calmly / 100);
    }

    /** A hunter, and the prey it first takes, ahead of it. */
    private static Sea hunt() {
        var sea = new Sea();
        sea.add("hunter", EntityType.PREDATOR, new Point3f(500, 512, 512), new Vector3f(36, 0, 0));
        sea.add("first", EntityType.PREY, new Point3f(580, 512, 512), new Vector3f(31, 0, 0));
        return sea;
    }

    private static Animal named(Sea sea, String id) {
        return sea.animals.stream().filter(a -> a.id.equals(id)).findFirst().orElseThrow();
    }

    /** One tick with {@code animal} held at {@code offset} from the hunter. */
    private static void stepKeeping(Sea sea, Animal hunter, String id, float x, float y, float z) {
        named(sea, id).at.set(hunter.at.x + x, hunter.at.y + y, hunter.at.z + z);
        sea.step();
    }

    @Test
    void aHunterKeepsItsTargetWhenAnotherPreyComesCloser() {
        var sea = hunt();
        var hunter = named(sea, "hunter");
        sea.step();
        assertEquals("first", hunter.memory.target());
        sea.add("second", EntityType.PREY, new Point3f(), new Vector3f(31, 0, 0));
        for (int t = 2; t <= 100; t++) {
            // The newcomer stays far closer than the target, without ever within a strike.
            named(sea, "second").at.set(hunter.at.x + 25, hunter.at.y + 20, hunter.at.z);
            stepKeeping(sea, hunter, "first", 90, 0, 0);
            assertEquals("first", hunter.memory.target(), "tick " + t + ": committed");
        }
    }

    @Test
    void aHunterGivesUpATargetItCannotSee() {
        var sea = hunt();
        var hunter = named(sea, "hunter");
        sea.add("other", EntityType.PREY, new Point3f(540, 570, 512), new Vector3f(31, 0, 0));
        sea.step();
        var held = hunter.memory.target();
        var gone = named(sea, held);
        gone.at.set(hunter.at.x + 400, gone.at.y, gone.at.z);
        sea.step();
        assertNotEquals(held, hunter.memory.target(), "out of sight is a reason to break off at once");
    }

    @Test
    void aStrikeSatesAHunterAndOnlyHungerSetsItHuntingAgain() {
        var sea = hunt();
        var hunter = named(sea, "hunter");
        sea.step();
        stepKeeping(sea, hunter, "first", 8, 0, 0);
        assertNull(hunter.memory.target(), "struck: it breaks off");
        int sated = ticks(PackHuntingBehavior.SATED_SECONDS * PackHuntingBehavior.appetite("hunter"));
        assertEquals(sated, hunter.memory.recovery());
        assertEquals(2, sea.animals.size(), "a strike removes nothing");
        for (int t = 1; t <= sated; t++) {
            stepKeeping(sea, hunter, "first", 60, 0, 0);
            assertNull(hunter.memory.target(), "sated, tick " + t + ": a prey in front of it is left alone");
        }
        assertTrue(hunter.velocity.length() <= DemoScale.HUNTER_CRUISE + 1e-3f,
                   "a sated hunter only cruises: " + hunter.velocity.length());
        stepKeeping(sea, hunter, "first", 60, 0, 0);
        assertEquals("first", hunter.memory.target(), "hungry again");
    }

    @Test
    void aHunterUsesUpAFullHuntersEnergyInItsDrainTime() {
        var sea = new Sea(OPEN_WATER);
        var shark = sea.add("hunter", EntityType.PREDATOR, new Point3f(500, 512, 512), new Vector3f(36, 0, 0));
        // Fed to the full, it leaves the prey beside it be, so the prey stays in its sight and nothing is eaten.
        int start = Ecology.DEFAULT.maxEnergy();
        shark.memory = new BehaviourMemory(null, 0, 0, 0, 0, start);
        sea.add("prey", EntityType.PREY, new Point3f(580, 512, 512), new Vector3f(31, 0, 0));
        int steps = ticks(2.0f);
        for (int t = 1; t <= steps; t++) {
            stepKeeping(sea, shark, "prey", 80, 0, 0);
        }
        int used = start - shark.memory.energy();
        assertEquals(steps * Ecology.DEFAULT.drain(DT), used);
        assertEquals(Ecology.FULL_ENERGY, used * Ecology.DEFAULT.drainSeconds() / 2.0, Ecology.FULL_ENERGY / 500.0,
                     "a full hunter's in its drain time");
    }

    /** With no prey in sight a hunter lies low and uses half. */
    @Test
    void aHunterThatSensesNoPreyUsesHalfAsMuch() {
        var sea = new Sea(OPEN_WATER);
        var shark = sea.add("hunter", EntityType.PREDATOR, new Point3f(500, 512, 512), new Vector3f(36, 0, 0));
        int start = Ecology.DEFAULT.maxEnergy();
        shark.memory = new BehaviourMemory(null, 0, 0, 0, 0, start);
        int steps = ticks(2.0f);
        for (int t = 1; t <= steps; t++) {
            sea.step();
        }
        assertEquals(steps * Math.round(Ecology.DEFAULT.drain(DT) * 0.5f), start - shark.memory.energy());
    }

    /** With enough to live on it neither heads for prey, nor chooses one, nor strikes one under its nose. */
    @Test
    void aHunterWithEnoughEnergyLeavesPreyBeUntilItHasUsedSomeUp() {
        var sea = hunt();
        var hunter = named(sea, "hunter");
        var alone = hunt();
        alone.animals.removeIf(a -> a.id.equals("first"));
        int full = 10;
        var memory = new BehaviourMemory(null, 0, 0, 0, 0,
                                         Ecology.DEFAULT.satiatedEnergy() + full * Ecology.DEFAULT.drain(DT));
        hunter.memory = memory;
        named(alone, "hunter").memory = memory;
        for (int t = 1; t <= full; t++) {
            // A prey under its nose and off to one side, well within a strike.
            stepKeeping(sea, hunter, "first", 8, 6, 0);
            alone.step();
            assertNull(hunter.memory.target(), "full, tick " + t);
            assertEquals(0, hunter.memory.recovery(), "and it did not strike, tick " + t);
            assertEquals(named(alone, "hunter").velocity, hunter.velocity,
                         "it moves as if the prey were not there, tick " + t);
        }
        stepKeeping(sea, hunter, "first", 90, 0, 0);
        assertEquals("first", hunter.memory.target(), "hungry: it takes up the prey");
    }

    @Test
    void aHunterThatCannotCatchItsTargetGivesUpAndDrawsBreath() {
        var chase = hunt();
        var hunter = named(chase, "hunter");
        int chasing = 0;
        for (int t = 1; t <= ticks(PackHuntingBehavior.GIVE_UP_SECONDS) + 1; t++) {
            // In sight and out of reach.
            stepKeeping(chase, hunter, "first", 90, 0, 0);
            chasing += hunter.memory.target() != null ? 1 : 0;
        }
        assertEquals(ticks(PackHuntingBehavior.GIVE_UP_SECONDS), chasing);
        assertEquals(ticks(PackHuntingBehavior.BREATHER_SECONDS * PackHuntingBehavior.appetite("hunter")),
                     hunter.memory.recovery());
    }

    @Test
    void aHunterSprintsOnlyCloseInAndOnlyWhileItHasStamina() {
        var sea = hunt();
        var hunter = named(sea, "hunter");
        double far = 0;
        for (int t = 1; t <= 40; t++) {
            stepKeeping(sea, hunter, "first", 120, 0, 0);
            far = hunter.velocity.length();
        }
        assertTrue(far < 0.6 * DemoScale.HUNTER_BURST, "closing at a chase speed: " + far);
        double fastest = 0;
        for (int t = 1; t <= 100; t++) {
            stepKeeping(sea, hunter, "first", 40, 0, 0);
            fastest = Math.max(fastest, hunter.velocity.length());
        }
        assertTrue(fastest > 0.95 * DemoScale.HUNTER_BURST, "sprinting: " + fastest);
        assertTrue(hunter.velocity.length() < 0.6 * DemoScale.HUNTER_BURST, "winded: " + hunter.velocity.length());
    }

    /** Six prey about {@code at}: two on each axis through it, or all on one side. */
    private static void crowd(Sea sea, Point3f at, boolean allRound) {
        float d = 0.9f * BL;
        float[][] round = { { d, 0, 0 }, { -d, 0, 0 }, { 0, d, 0 }, { 0, -d, 0 }, { 0, 0, d }, { 0, 0, -d } };
        float[][] side = { { d, 0, 0 }, { d, 6, 0 }, { d, -6, 0 }, { d, 0, 6 }, { d, 0, -6 }, { d, 6, 6 } };
        var offsets = allRound ? round : side;
        for (int i = 0; i < offsets.length; i++) {
            var id = "crowd-" + i;
            var p = new Point3f(at.x + offsets[i][0], at.y + offsets[i][1], at.z + offsets[i][2]);
            sea.animals.removeIf(a -> a.id.equals(id));
            sea.add(id, EntityType.PREY, p, new Vector3f(31, 0, 0));
        }
    }

    @Test
    void aTargetSwallowedByASchoolIsLostAndOneAtItsEdgeIsNot() {
        for (boolean allRound : new boolean[] { true, false }) {
            var sea = hunt();
            var hunter = named(sea, "hunter");
            for (int t = 1; t <= ticks(PackHuntingBehavior.COMMIT_SECONDS) + 1; t++) {
                stepKeeping(sea, hunter, "first", 90, 0, 0);
            }
            var first = named(sea, "first");
            first.at.set(hunter.at.x + 90, hunter.at.y, hunter.at.z);
            crowd(sea, first.at, allRound);
            sea.step();
            if (allRound) {
                assertNull(hunter.memory.target(), "surrounded: it cannot be picked out, and the chase is over");
                assertTrue(hunter.memory.recovery() > 0, "it draws breath before it picks another");
            } else {
                assertEquals("first", hunter.memory.target(), "company on one side hides nothing");
            }
        }
    }

    @Test
    void aHunterTakesTheStragglerOverAPreyInTheSchool() {
        var sea = new Sea();
        sea.add("hunter", EntityType.PREDATOR, new Point3f(500, 512, 512), new Vector3f(36, 0, 0));
        sea.add("middle", EntityType.PREY, new Point3f(580, 532, 512), new Vector3f(31, 0, 0));
        crowd(sea, named(sea, "middle").at, true);
        sea.add("straggler", EntityType.PREY, new Point3f(590, 462, 512), new Vector3f(31, 0, 0));
        sea.step();
        assertEquals("straggler", named(sea, "hunter").memory.target());
    }

    @Test
    void aHunterLeavesItsQuarryForTheOneAnotherIsRunningDown() {
        var sea = new Sea();
        var follower = sea.add("hunter-b", EntityType.PREDATOR, new Point3f(500, 512, 512), new Vector3f(36, 0, 0));
        sea.add("own", EntityType.PREY, new Point3f(590, 530, 512), new Vector3f(31, 0, 0));
        for (int t = 1; t <= ticks(PackHuntingBehavior.SWITCH_SECONDS) + 1; t++) {
            stepKeeping(sea, follower, "own", 90, 20, 0);
        }
        assertEquals("own", follower.memory.target());
        // Another hunter comes by in full chase of a prey as near as the one it is after.
        var at = follower.at;
        sea.add("shared", EntityType.PREY, new Point3f(at.x + 90, at.y - 30, at.z), new Vector3f(31, 0, 0));
        var leader = sea.add("hunter-a", EntityType.PREDATOR, new Point3f(at.x + 20, at.y - 30, at.z),
                             new Vector3f(DemoScale.HUNTER_BURST, 0, 0));
        leader.memory = new BehaviourMemory("shared", ticks(PackHuntingBehavior.COMMIT_SECONDS), 0, 0);
        sea.step();
        assertEquals("shared", follower.memory.target());
    }

    /** Leaving one prey for another goes on with the same chase: it does not start the give-up time again. */
    @Test
    void aHunterThatChangesQuarryStillGivesUpWhenItsChaseHasRunItsTime() {
        var sea = new Sea();
        var follower = sea.add("hunter-b", EntityType.PREDATOR, new Point3f(500, 512, 512), new Vector3f(36, 0, 0));
        sea.add("own", EntityType.PREY, new Point3f(590, 530, 512), new Vector3f(31, 0, 0));
        int chasing = 0;
        for (int t = 1; t <= ticks(PackHuntingBehavior.SWITCH_SECONDS) + 1; t++) {
            stepKeeping(sea, follower, "own", 90, 20, 0);
            chasing += follower.memory.target() != null ? 1 : 0;
        }
        var at = follower.at;
        sea.add("shared", EntityType.PREY, new Point3f(at.x + 90, at.y - 30, at.z), new Vector3f(31, 0, 0));
        var leader = sea.add("hunter-a", EntityType.PREDATOR, new Point3f(at.x + 20, at.y - 30, at.z),
                             new Vector3f(DemoScale.HUNTER_BURST, 0, 0));
        leader.memory = new BehaviourMemory("shared", ticks(PackHuntingBehavior.COMMIT_SECONDS), 0, 0);
        sea.step();
        assertEquals("shared", follower.memory.target(), "it has changed quarry");
        chasing++;
        sea.animals.remove(leader);
        sea.animals.removeIf(a -> a.id.equals("own"));
        int limit = ticks(PackHuntingBehavior.GIVE_UP_SECONDS);
        for (int t = 1; t <= limit && follower.memory.target() != null; t++) {
            stepKeeping(sea, follower, "shared", 90, -30, 0);
            chasing += follower.memory.target() != null ? 1 : 0;
        }
        assertNull(follower.memory.target(), "it gave up");
        assertEquals(limit, chasing, "after the time of one chase, counted over both quarries");
        assertTrue(follower.memory.recovery() > 0, "and draws breath");
    }

    @Test
    void aHunterAimsAheadOfAPreyCrossingItsPath() {
        var sea = new Sea();
        var hunter = sea.add("hunter", EntityType.PREDATOR, new Point3f(500, 512, 512), new Vector3f(36, 0, 0));
        sea.add("first", EntityType.PREY, new Point3f(580, 512, 512), new Vector3f(0, 31, 0));
        for (int t = 1; t <= 3; t++) {
            sea.step();
        }
        var prey = named(sea, "first");
        var toPrey = new Vector3f(prey.at.x - hunter.at.x, prey.at.y - hunter.at.y, prey.at.z - hunter.at.z);
        toPrey.normalize();
        var heading = new Vector3f(hunter.velocity);
        heading.normalize();
        assertTrue(heading.y > toPrey.y + 0.05f, "it turns ahead of the prey, not at it: heading " + heading
                                                 + " against the line of sight " + toPrey);
    }

    @Test
    void nothingLeavesTheWorldOrPilesUpOnAWall() {
        var sea = new Sea();
        var rng = new Random(14L);
        // Prey and the hunters behind them, all going hard into one corner and into one face.
        for (int i = 0; i < 40; i++) {
            float spread = 10f;
            sea.add("prey-%03d".formatted(i), EntityType.PREY,
                    new Point3f(40 + rng.nextFloat() * spread, 40 + rng.nextFloat() * spread, 40 + rng.nextFloat() * spread),
                    new Vector3f(-10, -10, -10));
            sea.add("face-%03d".formatted(i), EntityType.PREY,
                    new Point3f(990 - rng.nextFloat() * spread, 500 + rng.nextFloat() * spread,
                                500 + rng.nextFloat() * spread), new Vector3f(16, 0, 0));
        }
        sea.add("shark-a", EntityType.PREDATOR, new Point3f(65, 65, 65), new Vector3f(-7, -7, -7));
        sea.add("shark-b", EntityType.PREDATOR, new Point3f(960, 505, 505), new Vector3f(12, 0, 0));
        int near = 0, samples = 0;
        for (int t = 1; t <= 600; t++) {
            sea.step();
            for (var a : sea.animals) {
                var p = a.at;
                float wall = Math.min(Math.min(Math.min(p.x, p.y), p.z), 1024 - Math.max(Math.max(p.x, p.y), p.z));
                assertTrue(wall > 1f, "tick " + t + ": " + a.id + " reached a wall at " + p);
                if (t > 300) {
                    samples++;
                    near += wall < 10f ? 1 : 0;
                }
            }
        }
        assertTrue(near < samples * 0.01, "no one loiters at a wall: " + near + " of " + samples + " within 10 units");
    }

    @Test
    void aPreyBurstingAtAWallWithAHunterBehindItBrakesAndTurnsOff() {
        var sea = new Sea();
        // Flat out at the wall, the hunter right behind driving it on: at a burst it could not turn in the room it has.
        var prey = sea.add("prey", EntityType.PREY, new Point3f(20, 512, 512),
                           new Vector3f(-DemoScale.PREY_BURST, 0, 0));
        prey.memory = BehaviourMemory.of(null, 0, 30, 0);
        sea.add("shark", EntityType.PREDATOR, new Point3f(64, 512, 512), new Vector3f(-DemoScale.HUNTER_CRUISE, 0, 0));
        float nearest = prey.at.x;
        for (int t = 1; t <= 20; t++) {
            sea.step();
            nearest = Math.min(nearest, prey.at.x);
        }
        assertTrue(nearest > 4f, "came within " + nearest + " of the wall");
    }

    /** Neighbours of each prey within {@code radius}, averaged. */
    private static double crowding(List<Animal> prey, float radius) {
        int n = 0;
        for (var a : prey) {
            for (var b : prey) {
                if (a != b && a.at.distance(b.at) < radius) {
                    n++;
                }
            }
        }
        return (double) n / prey.size();
    }

    /** The median, over the prey, of the distance to the nearest other one. */
    // ---- the step ---------------------------------------------------------------------------------------------

    /** The share of prey-ticks spent bursting, in one scene run for 20 seconds in steps of {@code dt}. */
    private static double burstingShare(float dt) {
        var sea = school(300, new Point3f(512, 512, 512), 150f, 21L, true);
        var rng = new Random(22);
        for (int i = 0; i < 10; i++) {
            var at = new Point3f(512 + (rng.nextFloat() - 0.5f) * 500, 512 + (rng.nextFloat() - 0.5f) * 500,
                                 512 + (rng.nextFloat() - 0.5f) * 500);
            var toward = new Vector3f(512 - at.x, 512 - at.y, 512 - at.z);
            toward.normalize();
            toward.scale(DemoScale.HUNTER_CRUISE);
            sea.add("shark-" + i, EntityType.PREDATOR, at, toward);
        }
        sea.dt = dt;
        var prey = sea.prey();
        int steps = Math.round(20 / dt);
        long bursting = 0;
        for (int t = 1; t <= steps; t++) {
            sea.step();
            for (var a : prey) {
                bursting += a.memory.effort() > 0 ? 1 : 0;
            }
        }
        return bursting / (double) ((long) steps * prey.size());
    }

    /** Every length of time is kept in seconds, so the tank is as calm at one step as at another. */
    @Test
    void theShareOfPreyBurstingDoesNotDependOnTheStep() {
        double coarse = burstingShare(0.05f), middle = burstingShare(0.016f), fine = burstingShare(0.01f);
        assertTrue(coarse > 0.01, "the hunters do set them off: " + coarse);
        assertEquals(coarse, middle, 0.35 * coarse, "at 16 ms as at 50 ms");
        assertEquals(coarse, fine, 0.35 * coarse, "at 10 ms as at 50 ms");
    }

    /** The behaviour is tested at steps up to the nominal tick and not above it, so the demo does not step further. */
    @Test
    void theDemosStepIsNoLongerThanTheBehaviourHoldsAt() {
        assertTrue(PredatorPreyGridSimulation.TICK_MS / 1000.0f <= PreyBehavior.NOMINAL_TICK,
                   "the demo steps " + PredatorPreyGridSimulation.TICK_MS + " ms, past the nominal tick of "
                   + PreyBehavior.NOMINAL_TICK + " s");
    }

    // ---- making room ------------------------------------------------------------------------------------------

    private static final Point3f MIDDLE = new Point3f(512, 512, 512);

    private static Animal preyAt(Sea sea, String id, float dx, float dy, float dz, float vx, float vy, float vz) {
        return sea.add(id, EntityType.PREY, new Point3f(MIDDLE.x + dx, MIDDLE.y + dy, MIDDLE.z + dz),
                       new Vector3f(vx, vy, vz));
    }

    @Test
    void twoPreyClosingHeadOnSteerApartBeforeTheyMeet() {
        var sea = new Sea(OPEN_WATER);
        float c = DemoScale.PREY_CRUISE;
        // A body length apart and closing at twice a cruise: matching headings alone lets them within a quarter of one.
        var a = preyAt(sea, "prey-a", -0.5f * BL, 0, 0, c, 0, 0);
        var b = preyAt(sea, "prey-b", 0.5f * BL, 0.05f * BL, 0, -c, 0, 0);
        float nearest = Float.MAX_VALUE;
        for (int t = 1; t <= 40; t++) {
            sea.step();
            nearest = Math.min(nearest, a.at.distance(b.at));
        }
        assertTrue(nearest > 0.35f * BL, "they came within " + nearest);
    }

    /** One neighbour too close on the side the school is on: making room comes before closing up. */
    @Test
    void aPreyCrowdedFromTheSideTheSchoolIsOnTurnsAwayFromItFirst() {
        var sea = new Sea(OPEN_WATER);
        float c = DemoScale.PREY_CRUISE;
        var subject = preyAt(sea, "prey-0", 0, 0, 0, 0, c, 0);
        preyAt(sea, "prey-close", 9.3f, 0, 0, c, 0, 0);
        for (int i = -1; i <= 1; i++) {
            preyAt(sea, "prey-line" + (i + 1), 1.4f * BL, i * 12f, 0, c, 0, 0);
            preyAt(sea, "prey-far" + (i + 1), 3 * BL, i * 12f, 0, c, 0, 0);
        }
        sea.step();
        assertTrue(subject.velocity.x < 0, "it turns from the neighbour at its side: " + subject.velocity);
    }

    /** Room that cannot be made by turning is made by changing speed. */
    @Test
    void aPreyCrowdedFromBehindSpeedsUpAndOneCrowdedFromAheadSlows() {
        float c = DemoScale.PREY_CRUISE;
        for (float side : new float[] { -1, 1 }) {
            var sea = new Sea(OPEN_WATER);
            var subject = preyAt(sea, "prey-0", 0, 0, 0, c, 0, 0);
            preyAt(sea, "prey-1", side * 9, 0, 0, c, 0, 0);
            sea.step();
            assertTrue(side < 0 ? subject.velocity.length() > c + 1 : subject.velocity.length() < c - 1,
                       "neighbour " + (side < 0 ? "behind" : "ahead") + ": " + subject.velocity.length());
        }
    }

    /** A hunter only passing is made way for: the prey goes aside from its course, not merely off ahead of it. */
    @Test
    void aPreyInTheWayOfAPassingHunterGoesAsideFromItsCourse() {
        var sea = new Sea(OPEN_WATER);
        float c = DemoScale.PREY_CRUISE;
        var subject = preyAt(sea, "prey-0", 0, 0, 0, c, 0, 0);
        var shark = sea.add("zz-shark", EntityType.PREDATOR, new Point3f(MIDDLE.x - 2 * BL, MIDDLE.y - 6, MIDDLE.z),
                            new Vector3f(c, 0, 0));
        shark.memory = new BehaviourMemory(null, 0, 0, 100_000);
        for (int t = 1; t <= 20; t++) {
            sea.step();
        }
        assertEquals(0, subject.memory.effort(), "nothing to flee");
        assertTrue(subject.at.y - MIDDLE.y > 5, "it has gone aside: " + (subject.at.y - MIDDLE.y));
    }

    /** A prey with a hunter coming at it from below, and one neighbour at {@code x}, after one step. */
    private static Vector3f charged(float x) {
        var sea = new Sea(OPEN_WATER);
        float c = DemoScale.PREY_CRUISE;
        var subject = preyAt(sea, "prey-0", 0, 0, 0, 0, c, 0);
        preyAt(sea, "prey-1", x, 0, 0, 0, c, 0);
        var shark = sea.add("zz-shark", EntityType.PREDATOR, new Point3f(MIDDLE.x, MIDDLE.y - 30, MIDDLE.z),
                            new Vector3f(0, DemoScale.HUNTER_CRUISE + 14, 0));
        shark.memory = new BehaviourMemory(null, 0, 0, 100_000);
        sea.step();
        return subject.velocity;
    }

    @Test
    void aFrightenedPreyLetsItsNeighboursCloser() {
        var velocity = charged(12.5f);
        assertTrue(velocity.x >= 0, "a neighbour a calm prey would draw off from is not drawn off from: " + velocity);
    }

    @Test
    void aFrightenedPreyClosesUpHarder() {
        var velocity = charged(2.5f * BL);
        assertTrue(Math.atan2(velocity.x, velocity.y) > 0.17, "it turns in toward its neighbour at once: " + velocity);
    }

    /** A prey beside a fast neighbour, with a hunter lying still behind them; its burst ticks after one step. */
    private static int heardFromNeighbourHeading(float vx, float vy) {
        var sea = new Sea(OPEN_WATER);
        var lead = sea.add("prey-a", EntityType.PREY, new Point3f(BL, 0, 0), new Vector3f(vx, vy, 0));
        var hearer = sea.add("prey-b", EntityType.PREY, new Point3f(), new Vector3f(DemoScale.PREY_CRUISE, 0, 0));
        var shark = sea.add("zz-shark", EntityType.PREDATOR, new Point3f(-3 * BL, 0, 0), new Vector3f());
        shark.memory = new BehaviourMemory(null, 0, 0, 100_000);
        lead.memory = new BehaviourMemory(null, 0, ticks(PreyBehavior.BURST_SECONDS), 0);
        sea.step();
        return hearer.memory.effort();
    }

    /** Only a neighbour fleeing the hunter passes an alarm on: one going toward it, or across, does not. */
    @Test
    void aFastNeighbourThatIsNotFleeingTheHunterPassesNothingOn() {
        assertTrue(heardFromNeighbourHeading(DemoScale.PREY_BURST, 0) > 0, "fleeing: it is heard");
        assertEquals(0, heardFromNeighbourHeading(-DemoScale.PREY_BURST, 0), "toward the hunter");
        assertEquals(0, heardFromNeighbourHeading(0, DemoScale.PREY_BURST), "across the line from the hunter");
    }

    /**
     * A prey's burst ticks after one step with a hunter 30 units off, swimming at a hunter's burst at {@code degrees}
     * from the line to it.
     */
    private static int chargedAt(double degrees) {
        var sea = new Sea(OPEN_WATER);
        var prey = sea.add("prey", EntityType.PREY, new Point3f(), new Vector3f(0, DemoScale.PREY_CRUISE, 0));
        var velocity = new Vector3f((float) Math.cos(Math.toRadians(degrees)) * DemoScale.HUNTER_BURST,
                                    (float) Math.sin(Math.toRadians(degrees)) * DemoScale.HUNTER_BURST, 0);
        var shark = sea.add("zz-shark", EntityType.PREDATOR, new Point3f(-30, 0, 0), velocity);
        shark.memory = new BehaviourMemory(null, 0, 0, 100_000);
        sea.step();
        return prey.memory.effort();
    }

    /**
     * A charge is a hunter coming at the prey: more than 60 degrees off the line to it is not one, although it still
     * closes on the prey faster than the charge speed.
     */
    @Test
    void aHunterFastButNotHeadingAtAPreySetsOffNoBurst() {
        float closing = (float) Math.cos(Math.toRadians(65)) * DemoScale.HUNTER_BURST;
        assertTrue(closing > new Sea().prey.getChargeSpeed(), "the scene closes faster than a charge: " + closing);
        assertTrue(chargedAt(40) > 0, "40 degrees off is a charge");
        assertEquals(0, chargedAt(65), "65 degrees off is not");
    }

    /** Each hunter's appetite is its own, from half to one and a half, and it sets how long a strike sates it. */
    @Test
    void huntersAreSatedForTimesSetByTheirOwnAppetites() {
        float least = Float.MAX_VALUE, most = 0;
        for (int i = 0; i < 200; i++) {
            float appetite = PackHuntingBehavior.appetite("hunter-" + i);
            least = Math.min(least, appetite);
            most = Math.max(most, appetite);
        }
        assertTrue(least >= 0.5f && least < 0.6f, "the least of 200: " + least);
        assertTrue(most <= 1.5f && most > 1.4f, "the most of 200: " + most);

        var sated = new HashSet<Integer>();
        for (var id : new String[] { "hunter-a", "hunter-b", "hunter-c", "hunter-d" }) {
            var sea = new Sea();
            var hunter = sea.add(id, EntityType.PREDATOR, new Point3f(500, 512, 512), new Vector3f(36, 0, 0));
            sea.add("first", EntityType.PREY, new Point3f(580, 512, 512), new Vector3f(31, 0, 0));
            sea.step();
            stepKeeping(sea, hunter, "first", 8, 0, 0);
            sated.add(hunter.memory.recovery());
        }
        assertEquals(4, sated.size(), "four hunters, four times: " + sated);
    }

    /** The turn a step takes toward the wanted heading is set by its length, so a second turns as much at any step. */
    @Test
    void aSecondTakesOutAsMuchOfAHeadingErrorAtAnyStep() {
        assertEquals(Steering.TURN_GAIN, Steering.turnGain(0.05f), 1e-6f);
        assertEquals(1 - 0.75f * 0.75f, Steering.turnGain(0.1f), 1e-6f);
        float coarse = errorAfter(0.2f, 0.05f), fine = errorAfter(0.2f, 0.01f);
        assertTrue(coarse < 0.05f, "it does turn: " + coarse);
        assertEquals(coarse, fine, 0.2f * coarse, "in 0.2 s, at 10 ms steps as at 50 ms steps");
    }

    /** The heading error in radians {@code seconds} after starting 0.1 rad off, steered at steps of {@code dt}. */
    private static float errorAfter(float seconds, float dt) {
        var velocity = new Vector3f(10, 0, 0);
        var want = new Vector3f((float) Math.cos(0.1), (float) Math.sin(0.1), 0);
        for (int t = 0; t < Math.round(seconds / dt); t++) {
            velocity = Steering.steer(velocity, want, 10, 1f, Steering.turnGain(dt), 1, 10);
        }
        return velocity.angle(want);
    }

    private static double spacing(List<Animal> prey) {
        var nearest = new double[prey.size()];
        for (int i = 0; i < nearest.length; i++) {
            nearest[i] = Double.MAX_VALUE;
            for (var b : prey) {
                if (prey.get(i) != b) {
                    nearest[i] = Math.min(nearest[i], prey.get(i).at.distance(b.at));
                }
            }
        }
        Arrays.sort(nearest);
        return nearest[nearest.length / 2];
    }

    @Test
    void aSteadySchoolKeepsItsDistance() {
        var sea = school(60, new Point3f(512, 512, 512), 40f, 15L, true);
        for (int t = 1; t <= 300; t++) {
            sea.step();
        }
        for (int t = 301; t <= 500; t++) {
            sea.step();
            double crowd = crowding(sea.prey(), 0.5f * BL);
            double apart = spacing(sea.prey());
            assertTrue(crowd < 0.2, "tick " + t + ": neighbours within half a body length of a prey: " + crowd);
            assertTrue(apart > 0.6 * BL, "tick " + t + ": median distance to the nearest neighbour: " + apart / BL);
        }
    }

    /**
     * One prey in a school bolts beside a hunter that is only lying there: the others have no threat of their own, so
     * what they do they have from each other. The start passes to those about it, faster than a hunter cruises, and dies.
     */
    @Test
    void alarmPassesToThoseAboutItFasterThanAHunterCruisesAndDiesOut() {
        var sea = school(120, new Point3f(512, 512, 512), 55f, 16L, true);
        for (int t = 1; t <= 300; t++) {
            sea.step();
        }
        assertEquals(0, sea.prey().stream().filter(a -> a.memory.effort() > 0).count(), "a calm school");
        var way = heading(sea.prey());
        var first = sea.prey().stream().min(Comparator.comparingDouble(a -> a.at.x * way.x + a.at.y * way.y
                                                                            + a.at.z * way.z)).orElseThrow();
        first.memory = new BehaviourMemory(null, 0, ticks(PreyBehavior.BURST_SECONDS), 0);
        first.velocity.scale(DemoScale.PREY_BURST / first.velocity.length());
        // Behind the one that bolts, going nowhere, sated.
        var lair = new Point3f(way);
        lair.scaleAdd(-2 * BL, way, first.at);
        var shark = sea.add("zz-shark", EntityType.PREDATOR, lair, new Vector3f());
        shark.memory = new BehaviourMemory(null, 0, 0, 100_000);
        var offset = new HashMap<String, Float>();
        for (var a : sea.prey()) {
            offset.put(a.id, a.at.distance(first.at));
        }
        var bursts = new HashMap<String, Integer>();
        var bursting = new HashSet<String>();
        bursting.add(first.id);
        // How many hand-ons it took each prey to hear of it: none for the one that bolted, one for those it was heard by.
        var hops = new HashMap<String, Integer>();
        hops.put(first.id, 0);
        double front = 0, furthest = 0, speedToFurthest = 0;
        int mostHops = 0;
        for (int t = 1; t <= 200; t++) {
            shark.at.set(lair);
            shark.velocity.set(0, 0, 0);
            // Who could be heard as the step began: those that had the alarm and were fast enough to pass it on.
            var audible = sea.prey().stream()
                             .filter(a -> hops.containsKey(a.id) && a.velocity.length() > sea.prey.getAlarmSpeed())
                             .map(a -> Map.entry(a.id, new Point3f(a.at))).toList();
            var was = new HashMap<String, Point3f>();
            sea.prey().forEach(a -> was.put(a.id, new Point3f(a.at)));
            sea.step();
            int now = 0;
            for (var a : sea.prey()) {
                if (a.memory.effort() > 0) {
                    now++;
                    if (bursting.add(a.id)) {
                        bursts.merge(a.id, 1, Integer::sum);
                        double travelled = offset.get(a.id) / (t * DT);
                        front = Math.max(front, travelled);
                        if (offset.get(a.id) > furthest) {
                            furthest = offset.get(a.id);
                            speedToFurthest = travelled;
                        }
                        int hop = audible.stream()
                                           .filter(n -> n.getValue().distance(was.get(a.id)) <= sea.prey.getAlarmRadius())
                                           .mapToInt(n -> hops.get(n.getKey()) + 1).min().orElseThrow();
                        hops.put(a.id, hop);
                        mostHops = Math.max(mostHops, hop);
                    }
                } else {
                    bursting.remove(a.id);
                }
            }
            if (t > 60) {
                assertEquals(0, now, "tick " + t + ": the wave has died out");
            }
        }
        assertTrue(bursts.size() >= 4, "prey the alarm reached: " + bursts.size());
        assertTrue(front > DemoScale.HUNTER_CRUISE, "units per second the alarm travelled: " + front);
        // Past what the one that bolted could tell by itself: handed on by one that had it from another, to a prey
        // further off than one hand-on reaches, and faster than a hunter cruises all the way there.
        assertTrue(mostHops >= 2, "hand-ons to the last that heard: " + mostHops + " " + hops);
        assertTrue(furthest > 1.5 * sea.prey.getAlarmRadius(), "the furthest prey reached was " + furthest + " off");
        assertTrue(speedToFurthest > DemoScale.HUNTER_CRUISE,
                   "units per second to the furthest prey reached: " + speedToFurthest);
        assertTrue(bursts.values().stream().allMatch(n -> n == 1), "none burst twice: " + bursts);
    }

    /**
     * A long file of prey with sated hunters lying alongside all the way, so that every one of them can see a hunter
     * its neighbour is fleeing: only the weakening of each hand-on stops the wave.
     */
    @Test
    void aSecondHandWaveDiesOutWithinAFewPreyInALongFile() {
        var sea = new Sea(OPEN_WATER);
        int length = 60;
        for (int i = 0; i < length; i++) {
            sea.add("prey-%03d".formatted(i), EntityType.PREY, new Point3f(i * BL, 0, 0),
                    new Vector3f(DemoScale.PREY_CRUISE, 0, 0));
        }
        var lairs = new ArrayList<Point3f>();
        var sharks = new ArrayList<Animal>();
        for (int i = 0; i * 80 < length * BL + 80; i++) {
            var lair = new Point3f(i * 80 - 40, 45, 0);
            lairs.add(lair);
            var shark = sea.add("zz-shark-%02d".formatted(i), EntityType.PREDATOR, new Point3f(lair), new Vector3f());
            shark.memory = new BehaviourMemory(null, 0, 0, 100_000);
            sharks.add(shark);
        }
        var first = named(sea, "prey-000");
        first.memory = new BehaviourMemory(null, 0, ticks(PreyBehavior.BURST_SECONDS), 0);
        first.velocity.set(DemoScale.PREY_BURST, 0, 0);
        var reached = new HashSet<String>();
        int last = 0;
        for (int t = 1; t <= 200; t++) {
            // The file swims on past the hunters; each is put back as far along as the file has come.
            float along = DemoScale.PREY_CRUISE * DT * t;
            for (int i = 0; i < sharks.size(); i++) {
                sharks.get(i).at.set(lairs.get(i).x + along, lairs.get(i).y, lairs.get(i).z);
                sharks.get(i).velocity.set(0, 0, 0);
            }
            sea.step();
            for (var a : sea.prey()) {
                if (a != first && a.memory.effort() > 0) {
                    reached.add(a.id);
                    last = t;
                }
            }
        }
        assertTrue(reached.size() >= 2, "it does pass on: " + reached);
        assertTrue(reached.size() <= 9, "and not along the whole file: " + reached.size() + " " + reached);
        assertTrue(last <= 80, "over within a few seconds: tick " + last);
    }

    /** What a prey has from a neighbour is shorter and slower than what the neighbour was doing. */
    @Test
    void aSecondHandStartIsWeakerThanTheOneItCameFrom() {
        var sea = new Sea(OPEN_WATER);
        var lead = sea.add("prey-a", EntityType.PREY, new Point3f(BL, 0, 0), new Vector3f(DemoScale.PREY_BURST, 0, 0));
        var hearer = sea.add("prey-b", EntityType.PREY, new Point3f(), new Vector3f(DemoScale.PREY_CRUISE, 0, 0));
        // Behind them both and going nowhere: what the one in front flees.
        var shark = sea.add("zz-shark", EntityType.PREDATOR, new Point3f(-3 * BL, 0, 0), new Vector3f());
        shark.memory = new BehaviourMemory(null, 0, 0, 100_000);
        lead.memory = new BehaviourMemory(null, 0, ticks(PreyBehavior.BURST_SECONDS), 0);
        sea.step();
        assertEquals(ticks(PreyBehavior.ALARM_SECONDS) - 1, hearer.memory.effort(), "a shorter start than its own would be");
        int makingFor = Math.round(DemoScale.PREY_CRUISE
                                   + PreyBehavior.ALARM_HAND_ON * (DemoScale.PREY_BURST - DemoScale.PREY_CRUISE));
        assertEquals(makingFor, hearer.memory.held(), "and for less speed than the one it saw");
        assertTrue(makingFor < 0.9f * DemoScale.PREY_BURST, "well short of a full start: " + makingFor);
        assertTrue(hearer.velocity.length() < DemoScale.PREY_CRUISE + 4 * DemoScale.PREY_THRUST * 2,
                   "which it gets up to gently: " + hearer.velocity.length());
    }

    /** Until it has stayed with its prey a while, a hunter does not leave it for the one another is running down. */
    @Test
    void aHunterNewToItsQuarryDoesNotYetLeaveItForAnothers() {
        var sea = new Sea();
        var follower = sea.add("hunter-b", EntityType.PREDATOR, new Point3f(500, 512, 512), new Vector3f(36, 0, 0));
        sea.add("own", EntityType.PREY, new Point3f(590, 530, 512), new Vector3f(31, 0, 0));
        for (int t = 1; t <= ticks(PackHuntingBehavior.COMMIT_SECONDS) + 1; t++) {
            stepKeeping(sea, follower, "own", 90, 20, 0);
        }
        var at = follower.at;
        sea.add("shared", EntityType.PREY, new Point3f(at.x + 90, at.y - 30, at.z), new Vector3f(31, 0, 0));
        var leader = sea.add("hunter-a", EntityType.PREDATOR, new Point3f(at.x + 20, at.y - 30, at.z),
                             new Vector3f(DemoScale.HUNTER_BURST, 0, 0));
        leader.memory = new BehaviourMemory("shared", ticks(PackHuntingBehavior.COMMIT_SECONDS), 0, 0);
        sea.step();
        assertEquals("own", follower.memory.target());
    }

    /** A start is passed on by prey fleeing something, not by prey that are only fast. */
    @Test
    void aFastNeighbourWithNoHunterAboutPassesNothingOn() {
        var sea = new Sea(OPEN_WATER);
        for (int i = 0; i < 12; i++) {
            sea.add("prey-%03d".formatted(i), EntityType.PREY, new Point3f(i * BL, 0, 0),
                    new Vector3f(DemoScale.PREY_CRUISE, 0, 0));
        }
        var first = named(sea, "prey-000");
        first.memory = new BehaviourMemory(null, 0, ticks(PreyBehavior.BURST_SECONDS), 0);
        first.velocity.set(DemoScale.PREY_BURST, 0, 0);
        for (int t = 1; t <= 40; t++) {
            sea.step();
            for (var a : sea.prey()) {
                assertTrue(a == first || a.memory.effort() == 0, "tick " + t + ": " + a.id + " bolted at nothing");
            }
        }
    }

    /** A hunter cruising through a school is a thing to make way for, not to flee. */
    @Test
    void aHunterCruisingThroughASchoolStartsNoBurst() {
        var sea = settled(80, 13L, 200);
        var way = heading(sea.prey());
        var from = middle(sea.prey());
        // Head on, the most a passing hunter can seem to be coming at anyone.
        from.scaleAdd(8 * BL, way, from);
        var velocity = new Vector3f(way);
        velocity.scale(-DemoScale.HUNTER_CRUISE);
        var shark = sea.add("zz-shark", EntityType.PREDATOR, from, velocity);
        shark.memory = new BehaviourMemory(null, 0, 0, 100_000);
        var at = new Point3f(from);
        double fastest = 0;
        int nearBy = 0;
        for (int t = 1; t <= 120; t++) {
            at.scaleAdd(DT, velocity, at);
            sea.step();
            shark.at.set(at);
            shark.velocity.set(velocity);
            for (var a : sea.prey()) {
                assertEquals(0, a.memory.effort(), "tick " + t + ": " + a.id + " bolted from a hunter only passing");
                fastest = Math.max(fastest, a.velocity.length());
                nearBy += a.at.distance(at) < 3 * BL ? 1 : 0;
            }
        }
        assertTrue(nearBy > 100, "the hunter did pass among them: " + nearBy);
        assertTrue(fastest < DemoScale.PREY_CRUISE + 0.45 * (DemoScale.PREY_BURST - DemoScale.PREY_CRUISE),
                   "no one hurried: fastest " + fastest);
    }

    @Test
    void aStrikeFlingsAPreyThatHasNotRecoveredAndItBreaksAside() {
        var sea = new Sea();
        var prey = sea.add("prey", EntityType.PREY, new Point3f(512, 512, 512), new Vector3f(31, 0, 0));
        prey.memory = new BehaviourMemory(null, 0, 0, 80);
        var hunter = sea.add("zz-shark", EntityType.PREDATOR, new Point3f(498, 508, 512), new Vector3f(60, 0, 0));
        for (int t = 1; t <= 10; t++) {
            hunter.at.set(prey.at.x - 14, hunter.at.y, hunter.at.z);
            hunter.velocity.set(60, 0, 0);
            sea.step();
            if (t == 1) {
                assertEquals(ticks(PreyBehavior.BURST_SECONDS) - 1, prey.memory.effort(), "struck: it bursts, recovered or not");
                assertTrue(prey.velocity.length() > 0.95 * DemoScale.PREY_BURST, "flung: " + prey.velocity.length());
            }
        }
        // The hunter is coming from behind and a little to one side: the prey goes off across its course.
        assertTrue(prey.velocity.y > 0.5f * prey.velocity.x, "it breaks aside, not only away: " + prey.velocity);
    }

    @Test
    void noStepTurnsAnAnimalFromWhereItWantsToGoHoweverLongTheStepIs() {
        for (float dt : new float[] { 0.05f, 0.4f, 0.66f, 5f }) {
            var prey = oneStep(new Sea().prey, EntityType.PREY, EntityType.PREDATOR, -10f, dt);
            assertTrue(prey.y > 0, "dt " + dt + ": the predator is below, so up: " + prey);
            assertTrue(prey.angle(new Vector3f(1, 0, 0)) <= Math.min(PreyBehavior.TURN_RATE * dt, 1.5f) + 1e-3f,
                       "dt " + dt + ": turned " + prey.angle(new Vector3f(1, 0, 0)));
            var hunter = oneStep(new Sea().hunter, EntityType.PREDATOR, EntityType.PREY, 10f, dt);
            assertTrue(hunter.y > 0, "dt " + dt + ": the prey is above, so up: " + hunter);
            assertTrue(hunter.angle(new Vector3f(1, 0, 0)) <= Math.min(PackHuntingBehavior.TURN_RATE * dt, 1.5f) + 1e-3f,
                       "dt " + dt + ": turned " + hunter.angle(new Vector3f(1, 0, 0)));
        }
    }

    /**
     * The velocity one step of {@code dt} gives an animal in the middle of the world that swims along x, with one
     * still animal of {@code other} straight above ({@code dy} positive) or below it.
     */
    private static Vector3f oneStep(EntityBehavior behavior, EntityType self, EntityType other, float dy, float dt) {
        var at = new Point3f(512, 512, 512);
        var records = List.of(new EntityRecord("a", at, self, 0L, new Vector3f(10, 0, 0), self, 45f),
                              new EntityRecord("b", new Point3f(512, 512 + dy, 512), other, 0L, new Vector3f(), other,
                                               45f));
        Perception.Source source = (center, radius) -> new ArrayList<>(records);
        var perception = Perception.of(source, "a", at, behavior.sensingRadius(), 1L, 42L, BehaviourMemory.NONE);
        return behavior.computeVelocity(perception, new Vector3f(10, 0, 0), dt);
    }

    private static EnhancedBubble bubble() {
        return new EnhancedBubble(new UUID(0L, 1L), (byte) 10, 16L);
    }

    @Test
    void theFiveArgumentPathKeepsWhatAnAnimalRemembersInItsRecord() {
        var bubble = bubble();
        var at = new Point3f(512, 512, 512);
        bubble.addEntity("prey", at, EntityType.PREY);
        // Right beside it and coming at it.
        bubble.putRecord(new EntityRecord("hunter", new Point3f(502, 512, 512), EntityType.PREDATOR, 0L,
                                          new Vector3f(DemoScale.HUNTER_BURST, 0, 0), EntityType.PREDATOR, 147f));
        var sea = new Sea();

        var velocity = sea.prey.computeVelocity("prey", at, new Vector3f(10, 0, 0), bubble, DT);
        assertEquals(ticks(PreyBehavior.BURST_SECONDS) - 1, bubble.behaviourMemory("prey").effort(), "a burst has begun");
        sea.hunter.computeVelocity("hunter", new Point3f(502, 512, 512), new Vector3f(12, 0, 0), bubble, DT);
        assertEquals("prey", bubble.behaviourMemory("hunter").target(), "and the hunter holds its target");

        bubble.takeRecord("hunter");
        for (int i = 1; i < ticks(PreyBehavior.BURST_SECONDS); i++) {
            velocity = sea.prey.computeVelocity("prey", at, velocity, bubble, DT);
        }
        assertEquals(0, bubble.behaviourMemory("prey").effort(), "the burst ends");
        assertTrue(bubble.behaviourMemory("prey").recovery() > 0, "and the prey tires");
    }

    @Test
    void anAnimalWithNowhereToRememberStartsNothingThatOnlyALaterTickCouldEnd() {
        // The bubble does not hold the one asking, so there is nowhere to keep a burst or a target.
        var bubble = bubble();
        var at = new Point3f(512, 512, 512);
        bubble.addEntity("hunter", new Point3f(502, 512, 512), EntityType.PREDATOR);
        var sea = new Sea();
        var velocity = new Vector3f(10, 0, 0);
        for (int i = 0; i < 100; i++) {
            velocity = sea.prey.computeVelocity("visitor", at, velocity, bubble, DT);
            assertTrue(velocity.length() < DemoScale.PREY_CRUISE + 0.45f * (DemoScale.PREY_BURST - DemoScale.PREY_CRUISE),
                       "call " + i + ": no burst, " + velocity.length());
        }

        var hunted = bubble();
        hunted.addEntity("far", new Point3f(512, 540, 512), EntityType.PREY);
        hunted.addEntity("near", new Point3f(512, 492, 512), EntityType.PREY);
        var hunter = sea.hunter.computeVelocity("visitor", at, new Vector3f(10, 0, 0), hunted, DT);
        assertTrue(hunter.y < 0, "it goes for the nearer prey: " + hunter);

        // Nowhere to count its stamina, so no sprint: it closes at a chase's speed and no more.
        float chase = DemoScale.HUNTER_CRUISE + 0.25f * (DemoScale.HUNTER_BURST - DemoScale.HUNTER_CRUISE);
        for (int i = 0; i < 100; i++) {
            hunter = sea.hunter.computeVelocity("visitor", at, hunter, hunted, DT);
            assertTrue(hunter.length() <= chase + 0.01f, "call " + i + ": it sprints, " + hunter.length());
        }
        assertEquals(chase, hunter.length(), 0.5f, "and it does close at that");
    }

    @Test
    void aLonePreyWithNoSeedFliesStraight() {
        var bubble = bubble();
        var at = new Point3f(512, 512, 512);
        bubble.addEntity("lone", at, EntityType.PREY);
        var sea = new Sea();
        var velocity = new Vector3f(10, 0, 0);
        for (int i = 0; i < 100; i++) {
            velocity = sea.prey.computeVelocity("lone", at, velocity, bubble, DT);
        }
        assertTrue(velocity.angle(new Vector3f(1, 0, 0)) < 1e-3f, "no wandering: " + velocity);
    }

    @Test
    void aLonePreyIsPulledTowardNoFixedPoint() {
        // From the middle of the world, along each axis each way, with the drift of a seeded run.
        var headings = new Vector3f[] { new Vector3f(1, 0, 0), new Vector3f(-1, 0, 0), new Vector3f(0, 1, 0),
                                        new Vector3f(0, -1, 0), new Vector3f(0, 0, 1), new Vector3f(0, 0, -1) };
        double sum = 0;
        int n = 0;
        for (int k = 0; k < 4; k++) {
            for (var heading : headings) {
                var sea = new Sea();
                var v = new Vector3f(heading);
                v.scale(DemoScale.PREY_CRUISE);
                var prey = sea.add("lone-" + k, EntityType.PREY, new Point3f(512, 512, 512), v);
                for (int t = 0; t < 200; t++) {
                    sea.step();
                }
                var moved = new Vector3f(prey.at.x - 512, prey.at.y - 512, prey.at.z - 512);
                double along = moved.dot(heading) / moved.length();
                sum += along;
                n++;
            }
        }
        // 1 is straight on; a pull toward any one point turns some of the six back.
        assertTrue(sum / n > 0.8, "mean cosine of the displacement with the first heading: " + sum / n);
    }

    @Test
    void twoHuntersOnOnePreySwingOutToTheirOwnSides() {
        var sea = new Sea();
        // Either side of the prey's course, too far apart to jostle: straight at it, each would turn inward.
        var a = sea.add("hunter-a", EntityType.PREDATOR, new Point3f(500, 488, 512), new Vector3f(36, 0, 0));
        var b = sea.add("hunter-b", EntityType.PREDATOR, new Point3f(500, 536, 512), new Vector3f(36, 0, 0));
        sea.add("prey", EntityType.PREY, new Point3f(620, 512, 512), new Vector3f(31, 0, 0));
        for (int t = 1; t <= 20; t++) {
            sea.step();
        }
        assertEquals("prey", a.memory.target());
        assertEquals("prey", b.memory.target());
        assertTrue(a.velocity.y < -0.5f, "the one below swings further below: " + a.velocity);
        assertTrue(b.velocity.y > 0.5f, "the one above swings further above: " + b.velocity);
    }
}
