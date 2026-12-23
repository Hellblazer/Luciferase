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
            Perception.Source source = (center, radius) -> new ArrayList<>(records);
            var next = new ArrayList<Vector3f>(animals.size());
            var memories = new ArrayList<BehaviourMemory>(animals.size());
            for (var a : animals) {
                EntityBehavior behavior = a.type == EntityType.PREY ? prey : hunter;
                var perception = Perception.of(source, a.id, a.at, behavior.sensingRadius(), tick, 42L, a.memory);
                next.add(behavior.computeVelocity(perception, new Vector3f(a.velocity), DT));
                memories.add(perception.remembered());
            }
            for (int i = 0; i < animals.size(); i++) {
                var a = animals.get(i);
                a.velocity = next.get(i);
                a.memory = memories.get(i);
                a.at.scaleAdd(DT, a.velocity, a.at);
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
        assertEquals(PackHuntingBehavior.SATED_TICKS, hunter.memory.recovery());
        assertEquals(2, sea.animals.size(), "a strike removes nothing");
        for (int t = 1; t <= PackHuntingBehavior.SATED_TICKS; t++) {
            stepKeeping(sea, hunter, "first", 60, 0, 0);
            assertNull(hunter.memory.target(), "sated, tick " + t + ": a prey in front of it is left alone");
        }
        assertTrue(hunter.velocity.length() < DemoScale.PREY_CRUISE,
                   "a sated hunter idles, slower than its prey cruises: " + hunter.velocity.length());
        stepKeeping(sea, hunter, "first", 60, 0, 0);
        assertEquals("first", hunter.memory.target(), "hungry again");
    }

    @Test
    void aHunterThatCannotCatchItsTargetGivesUpAndDrawsBreath() {
        var chase = hunt();
        var hunter = named(chase, "hunter");
        int chasing = 0;
        for (int t = 1; t <= PackHuntingBehavior.GIVE_UP_TICKS + 1; t++) {
            // In sight and out of reach.
            stepKeeping(chase, hunter, "first", 90, 0, 0);
            chasing += hunter.memory.target() != null ? 1 : 0;
        }
        assertEquals(PackHuntingBehavior.GIVE_UP_TICKS, chasing);
        assertEquals(PackHuntingBehavior.BREATHER_TICKS, hunter.memory.recovery());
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
            for (int t = 1; t <= PackHuntingBehavior.COMMIT_TICKS + 1; t++) {
                stepKeeping(sea, hunter, "first", 90, 0, 0);
            }
            var first = named(sea, "first");
            first.at.set(hunter.at.x + 90, hunter.at.y, hunter.at.z);
            crowd(sea, first.at, allRound);
            sea.step();
            if (allRound) {
                assertNotEquals("first", hunter.memory.target(), "surrounded: it cannot be picked out");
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
        for (int t = 1; t <= PackHuntingBehavior.COMMIT_TICKS + 1; t++) {
            stepKeeping(sea, follower, "own", 90, 20, 0);
        }
        assertEquals("own", follower.memory.target());
        // Another hunter comes by in full chase of a prey as near as the one it is after.
        var at = follower.at;
        sea.add("shared", EntityType.PREY, new Point3f(at.x + 90, at.y - 30, at.z), new Vector3f(31, 0, 0));
        var leader = sea.add("hunter-a", EntityType.PREDATOR, new Point3f(at.x + 20, at.y - 30, at.z),
                             new Vector3f(DemoScale.HUNTER_BURST, 0, 0));
        leader.memory = new BehaviourMemory("shared", PackHuntingBehavior.COMMIT_TICKS, 0, 0);
        sea.step();
        assertEquals("shared", follower.memory.target());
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

    @Test
    void alarmCrossesASchoolFasterThanAHunterSwimsAndDiesOut() {
        var sea = school(120, new Point3f(512, 512, 512), 55f, 16L, true);
        for (int t = 1; t <= 300; t++) {
            sea.step();
        }
        assertEquals(0, sea.prey().stream().filter(a -> a.memory.effort() > 0).count(), "a calm school");
        // One prey at the back bolts. No predator anywhere: the others can only have it from each other.
        var way = heading(sea.prey());
        var first = sea.prey().stream().min(Comparator.comparingDouble(a -> a.at.x * way.x + a.at.y * way.y
                                                                            + a.at.z * way.z)).orElseThrow();
        first.memory = new BehaviourMemory(null, 0, PreyBehavior.BURST_TICKS, 0);
        first.velocity.scale(DemoScale.PREY_BURST / first.velocity.length());
        var offset = new HashMap<String, Float>();
        for (var a : sea.prey()) {
            offset.put(a.id, a.at.distance(first.at));
        }
        var bursts = new HashMap<String, Integer>();
        var bursting = new HashSet<String>();
        bursting.add(first.id);
        double front = 0;
        for (int t = 1; t <= 300; t++) {
            sea.step();
            int now = 0;
            for (var a : sea.prey()) {
                if (a.memory.effort() > 0) {
                    now++;
                    if (bursting.add(a.id)) {
                        bursts.merge(a.id, 1, Integer::sum);
                        front = Math.max(front, offset.get(a.id) / (t * DT));
                    }
                } else {
                    bursting.remove(a.id);
                }
            }
            if (t > 200) {
                assertEquals(0, now, "tick " + t + ": the wave has died out");
            }
        }
        assertTrue(bursts.size() >= 20, "prey the alarm reached: " + bursts.size());
        assertTrue(front > DemoScale.HUNTER_BURST, "units per second the alarm travelled: " + front);
        assertTrue(bursts.values().stream().allMatch(n -> n == 1), "none burst twice: " + bursts);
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
                assertEquals(PreyBehavior.BURST_TICKS - 1, prey.memory.effort(), "struck: it bursts, recovered or not");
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
        bubble.addEntity("hunter", new Point3f(502, 512, 512), EntityType.PREDATOR);
        var sea = new Sea();

        var velocity = sea.prey.computeVelocity("prey", at, new Vector3f(10, 0, 0), bubble, DT);
        assertEquals(PreyBehavior.BURST_TICKS - 1, bubble.behaviourMemory("prey").effort(), "a burst has begun");
        sea.hunter.computeVelocity("hunter", new Point3f(502, 512, 512), new Vector3f(12, 0, 0), bubble, DT);
        assertEquals("prey", bubble.behaviourMemory("hunter").target(), "and the hunter holds its target");

        bubble.takeRecord("hunter");
        for (int i = 1; i < PreyBehavior.BURST_TICKS; i++) {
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
