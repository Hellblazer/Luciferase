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
import java.util.Comparator;
import java.util.List;
import java.util.Random;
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
    private static final WorldBounds WORLD = new WorldBounds(0f, 1024f);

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
        final PreyBehavior prey = new PreyBehavior(35.0f, 16.0f, 30.0f, 0.6f, 1.5f, 1.0f, 1.0f, 3.0f, WORLD,
                                                   new Random(1));
        final PackHuntingBehavior hunter = new PackHuntingBehavior(45.0f, 12.0f, 26.0f, 0.8f, WORLD, new Random(2));
        long tick;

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
                records.add(new EntityRecord(a.id, new Point3f(a.at), a.type, 0L, new Vector3f(a.velocity), a.type, 45f));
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
        var sea = new Sea();
        var rng = new Random(seed);
        for (int i = 0; i < count; i++) {
            var p = new Point3f(centre.x + (rng.nextFloat() - 0.5f) * 2 * spread,
                                centre.y + (rng.nextFloat() - 0.5f) * 2 * spread,
                                centre.z + (rng.nextFloat() - 0.5f) * 2 * spread);
            var v = new Vector3f(rng.nextFloat() - 0.5f, rng.nextFloat() - 0.5f, rng.nextFloat() - 0.5f);
            v.normalize();
            v.scale(12f);
            sea.add("prey-%03d".formatted(i), EntityType.PREY, p, v);
        }
        return sea;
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
        var sea = school(60, new Point3f(512, 512, 512), 20f, 11L);
        assertTrue(polarisation(sea.prey()) < 0.4, "the group starts heading every way: " + polarisation(sea.prey()));
        for (int t = 1; t <= 100; t++) {
            sea.step();
        }
        for (int t = 101; t <= 500; t++) {
            sea.step();
            assertTrue(polarisation(sea.prey()) > 0.9, "tick " + t + ": polarisation " + polarisation(sea.prey()));
            assertTrue(accompanied(sea.prey(), 15f) > 0.95, "tick " + t + ": the school held together");
        }
        // A school cruises: it does not wind itself up to the fastest it can swim.
        double speed = sea.prey().stream().mapToDouble(a -> a.velocity.length()).average().orElseThrow();
        assertTrue(speed > 13 && speed < 17.5, "mean speed of a settled school " + speed + ", cruise is 16");
    }

    @Test
    void headingsInASteadySchoolDoNotSwingLeftAndRightTickToTick() {
        var sea = school(60, new Point3f(512, 512, 512), 20f, 12L);
        for (int t = 1; t <= 150; t++) {
            sea.step();
        }
        int n = sea.animals.size();
        var previous = new Vector3f[n];
        var turn = new Vector3f[n];
        var change = new Vector3f[n];
        double turnNum = 0, turnDen = 0, changeNum = 0, changeDen = 0;
        for (int t = 0; t < 200; t++) {
            for (int i = 0; i < n; i++) {
                previous[i] = new Vector3f(sea.animals.get(i).velocity);
            }
            sea.step();
            for (int i = 0; i < n; i++) {
                var now = sea.animals.get(i).velocity;
                var a = new Vector3f(previous[i]);
                a.normalize();
                var b = new Vector3f(now);
                b.normalize();
                var axis = new Vector3f();
                axis.cross(a, b);
                var dv = new Vector3f(now);
                dv.sub(previous[i]);
                if (turn[i] != null) {
                    turnNum += axis.dot(turn[i]);
                    turnDen += axis.lengthSquared();
                    changeNum += dv.dot(change[i]);
                    changeDen += dv.lengthSquared();
                }
                turn[i] = axis;
                change[i] = dv;
            }
        }
        // Jitter is a turn to one side undone on the next tick: a lag-1 autocorrelation near or below zero.
        assertTrue(turnNum / turnDen > 0.85, "lag-1 autocorrelation of the turns " + turnNum / turnDen);
        assertTrue(changeNum / changeDen > 0.85, "lag-1 autocorrelation of the velocity changes " + changeNum / changeDen);
    }

    @Test
    void preyBurstAwayFromAPredatorAndRegroupWhenItHasGone() {
        var centre = new Point3f(512, 512, 512);
        var sea = school(40, centre, 14f, 13L);
        for (int t = 1; t <= 100; t++) {
            sea.step();
        }
        // A hunter appears in the middle of the school, going the school's way.
        var mean = new Vector3f();
        var middle = new Point3f();
        for (var a : sea.prey()) {
            mean.add(a.velocity);
            middle.add(a.at);
        }
        mean.normalize();
        middle.scale(1f / sea.prey().size());
        var at = new Point3f(middle);
        at.scaleAdd(-6f, mean, middle);
        var heading = new Vector3f(mean);
        heading.scale(20f);
        var shark = sea.add("zz-shark", EntityType.PREDATOR, at, heading);

        var flees = new ArrayList<Animal>();
        var before = new ArrayList<Float>();
        for (var a : sea.prey()) {
            if (a.at.distance(shark.at) < 20f) {
                flees.add(a);
                before.add(a.at.distance(shark.at));
            }
        }
        assertTrue(flees.size() >= 5, "prey near the hunter: " + flees.size());
        var start = new Point3f(shark.at);
        double fastest = 0;
        for (int t = 1; t <= 15; t++) {
            sea.step();
            for (var a : sea.prey()) {
                fastest = Math.max(fastest, a.velocity.length());
            }
        }
        assertTrue(fastest > 26, "a startle burst near the sprint speed of 30, cruise is 16: " + fastest);
        int further = 0;
        for (int i = 0; i < flees.size(); i++) {
            // Measured from where the hunter appeared, so the hunter's own pursuit does not count against the flight.
            if (flees.get(i).at.distance(start) > before.get(i) + 5f) {
                further++;
            }
        }
        assertTrue(further >= flees.size() * 0.9, further + " of " + flees.size() + " made off");

        // The hunter leaves. The school comes back together and settles to cruising.
        sea.animals.remove(shark);
        for (int t = 1; t <= 200; t++) {
            sea.step();
        }
        assertTrue(accompanied(sea.prey(), 15f) > 0.9, "regrouped: " + accompanied(sea.prey(), 15f));
        double speed = sea.prey().stream().mapToDouble(a -> a.velocity.length()).max().orElseThrow();
        assertTrue(speed < 19, "the burst is over: fastest " + speed);
    }

    /** A hunter, the prey it first takes ahead of it, and prey of the test's choosing added later. */
    private static Sea hunt() {
        var sea = new Sea();
        sea.add("hunter", EntityType.PREDATOR, new Point3f(500, 512, 512), new Vector3f(12, 0, 0));
        sea.add("first", EntityType.PREY, new Point3f(535, 512, 512), new Vector3f(16, 0, 0));
        return sea;
    }

    private static Animal named(Sea sea, String id) {
        return sea.animals.stream().filter(a -> a.id.equals(id)).findFirst().orElseThrow();
    }

    @Test
    void aHunterKeepsItsTargetWhenAnotherPreyComesCloser() {
        var sea = hunt();
        var hunter = named(sea, "hunter");
        for (int t = 1; t <= 3; t++) {
            sea.step();
        }
        assertEquals("first", hunter.memory.target());
        var near = new Point3f(hunter.at);
        near.add(new Vector3f(5, 8, 0));
        sea.add("second", EntityType.PREY, near, new Vector3f(16, 0, 0));
        for (int t = 4; t <= PackHuntingBehavior.MIN_HOLD_TICKS; t++) {
            // Keep the newcomer far closer than the target, without ever within a strike.
            var second = named(sea, "second");
            second.at.set(hunter.at.x + 4, hunter.at.y + 7, hunter.at.z);
            sea.step();
            assertEquals("first", hunter.memory.target(), "tick " + t + ": held for at least the minimum");
        }
        for (int t = 0; t < 3; t++) {
            var second = named(sea, "second");
            second.at.set(hunter.at.x + 4, hunter.at.y + 7, hunter.at.z);
            sea.step();
        }
        assertEquals("second", hunter.memory.target(), "held long enough, the far closer prey is worth the change");
    }

    @Test
    void aHunterGivesUpATargetItCannotSee() {
        var sea = hunt();
        var hunter = named(sea, "hunter");
        sea.add("other", EntityType.PREY, new Point3f(520, 540, 512), new Vector3f(16, 0, 0));
        sea.step();
        var held = hunter.memory.target();
        var gone = named(sea, held);
        gone.at.set(hunter.at.x + 200, gone.at.y, gone.at.z);
        sea.step();
        assertNotEquals(held, hunter.memory.target(), "out of sight is a reason to break off at once");
    }

    @Test
    void aStrikeAndTirednessEachSendTheHunterToRest() {
        var sea = hunt();
        var hunter = named(sea, "hunter");
        sea.step();
        var first = named(sea, "first");
        first.at.set(hunter.at.x + 2, hunter.at.y, hunter.at.z);
        sea.step();
        assertNull(hunter.memory.target(), "struck: it breaks off");
        assertEquals(PackHuntingBehavior.STRIKE_REST_TICKS, hunter.memory.recovery());
        assertEquals(2, sea.animals.size(), "a strike removes nothing");

        var chase = hunt();
        var tired = named(chase, "hunter");
        var prey = named(chase, "first");
        int chasing = 0;
        for (int t = 1; t <= PackHuntingBehavior.MAX_CHASE_TICKS + 1; t++) {
            // The prey stays in sight and out of reach.
            prey.at.set(tired.at.x + 30, tired.at.y, tired.at.z);
            chase.step();
            if (tired.memory.target() != null) {
                chasing++;
            }
        }
        assertEquals(PackHuntingBehavior.MAX_CHASE_TICKS, chasing);
        assertNull(tired.memory.target());
        assertEquals(PackHuntingBehavior.REST_TICKS, tired.memory.recovery());
        float speed = 0;
        for (int t = 1; t <= 60; t++) {
            prey.at.set(tired.at.x + 30, tired.at.y, tired.at.z);
            chase.step();
            assertNull(tired.memory.target(), "resting, tick " + t);
            speed = tired.velocity.length();
        }
        assertTrue(speed < 12f, "a resting hunter swims below its cruise: " + speed);
    }

    @Test
    void aHunterAimsAheadOfAPreyCrossingItsPath() {
        var sea = new Sea();
        var hunter = sea.add("hunter", EntityType.PREDATOR, new Point3f(500, 512, 512), new Vector3f(12, 0, 0));
        sea.add("first", EntityType.PREY, new Point3f(530, 512, 512), new Vector3f(0, 16, 0));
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
}
