/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.simulation.behavior.BehaviourMemory;
import com.hellblazer.luciferase.simulation.behavior.DemoScale;
import com.hellblazer.luciferase.simulation.behavior.EntityBehavior;
import com.hellblazer.luciferase.simulation.behavior.Intent;
import com.hellblazer.luciferase.simulation.behavior.Offspring;
import com.hellblazer.luciferase.simulation.behavior.PackHuntingBehavior;
import com.hellblazer.luciferase.simulation.behavior.Perception;
import com.hellblazer.luciferase.simulation.behavior.PreyBehavior;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble.EntityRecord;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.simulation.entity.EntityType;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * The unpartitioned oracle of RDR-024 step 3c (Luciferase-rfxk9.8): the demo's behaviours, run over ONE store that holds
 * every entity, compared tick by tick with the grid run of {@link PredatorPreyGridSimulation}.
 * <p>
 * <b>What the oracle is.</b> A flat list of every entity's state, with no bubble, no leaf, no snapshot index, no
 * exchange, no ghost and no topology change. Each tick every entity senses the state as the tick began through a
 * {@link Perception} over a one-dimensional sweep of the whole store, decides its velocity with a fresh instance of the
 * same behaviour the demo binds; each struck prey then goes to the lowest hunter id that struck it and leaves the list,
 * the hunters that were after it lose their target, the hunters with no energy left leave too, every remaining decision
 * is applied, and then the young ones are added, in id order with the rest. The oracle writes the taking of prey, the
 * meal, the starving, the sharing of a parent's energy, the integration and the wall reflection itself, from the demo's
 * specification; it does not call the simulation's. Neither run steers a prey toward a point:
 * a pull added to the simulation alone is a trajectory difference.
 * <p>
 * <b>What it shares with the run under test, and why that cannot hide a defect.</b>
 * <ul>
 *   <li>The behaviour classes ({@link PreyBehavior}, {@link PackHuntingBehavior}) with the demo's parameters, as fresh
 *       instances: they are what is being run, not what is being checked. A defect in them gives both runs the same
 *       wrong velocity from the same inputs and is not what this checks.</li>
 *   <li>{@link Perception}: the radius filter, the id order of results, the tie-break of {@code nearest} and the
 *       per-entity random stream. It is the semantics both runs must agree on; it has its own tests. The harness
 *       checks {@code nearest(6, R)} against a computation of its own from the sensed set, so a bug in {@code nearest}
 *       is caught here, not only a difference between runs.</li>
 *   <li>The initial state (ids, positions, velocities, types and radii), read from the
 *       grid run before its first tick. Spawning is not under test: it is the same input to both runs.</li>
 *   <li>{@link Offspring}, what a young one is born with (its id, place, velocity and memory) from its parent: it has
 *       its own test ({@code PopulationRulesTest}).</li>
 *   <li>The data types {@code EntityRecord}, {@code EntityType}, {@code WorldBounds} and {@code Ecology}.</li>
 * </ul>
 * It shares none of {@code TetreeBubbleGrid}, {@code BubbleSnapshot}, {@code GhostMergedSource}, {@code BubbleExchange},
 * {@code GhostRule}, {@code GhostStore}, {@code TopologyExecutor} or the tick itself. The candidate source is a sorted
 * array and a binary search on one axis, padded; the exact distance test is Perception's, applied to both runs.
 * <p>
 * <b>What is compared, in this order, so the first difference names its cause:</b> for every entity, the entities its
 * perception returns (ids, then each one's position and velocity as bits, then {@code nearest(6, R)}, then a query of
 * {@code R/2}); then the ids each run still holds; then every entity's velocity; then every entity's position; then what
 * it remembers, its energy included; then the number of prey taken, of contested strikes, of young born and of hunters
 * starved. Floats are compared by their
 * bits.
 * A difference is a defect to find, never a tolerance: there is none here.
 * <p>
 * <b>What it cannot see, and where that is covered.</b> {@code Perception} is shared, so a defect in the radius filter, the
 * id order or the random stream is common to both runs ({@code PerceptionTest}); the harness recomputes {@code nearest(6, R)}
 * from the sensed set itself. An entity at exactly R, a tie at the {@code nearest(6)} cutoff and a hit on the world wall are
 * rare or absent in the runs (a reviewer counted 0 and 0 in 113,800 decisions, and 2 wall hits): {@code GhostRuleTest},
 * {@code PerceptionTest} and the wall test in {@code PredatorPreyGridSimulationTest} rest them. A grid that sends too many ghosts
 * changes cost, not results (the perception filters them out), so this does not see it. A neighbour's sensing radius, content
 * and time stamp are not compared; the demo's behaviours read a neighbour's id, position, velocity and type only.
 */
final class OracleHarness {

    /** The demo's tick, 50 ms. */
    private static final float DELTA_TIME = PredatorPreyGridSimulation.TICK_MS / 1000.0f;
    private static final float POSITION_EPSILON = 0.01f;

    private OracleHarness() {
    }

    /** {@link PredatorPreyGridSimulationTest#SMALL} with another seed and refinement depth: 186 entities in a world of 512. */
    static PredatorPreyGridSimulation.Config small(long seed, int refinementLevels) {
        return new PredatorPreyGridSimulation.Config(seed, 512f, 2, 80, 0.05f, 20, 6, 40, 16, 10, 20, refinementLevels);
    }

    /** The coverage every full run must show: it split, it collapsed, and entities sensed across leaf faces. */
    static void assertCoverage(Result r) {
        org.junit.jupiter.api.Assertions.assertTrue(r.splits() > 0, r.name() + ": the run split: " + r);
        org.junit.jupiter.api.Assertions.assertTrue(r.collapses() > 0, r.name() + ": the run collapsed: " + r);
        org.junit.jupiter.api.Assertions.assertTrue(r.ticksAfterEvent() >= 2, r.name() + ": ticks after a leaf-set change: " + r);
        org.junit.jupiter.api.Assertions.assertTrue(r.crossLeafObservations() > 1000, r.name() + ": entities sensed across leaf faces: " + r);
        org.junit.jupiter.api.Assertions.assertTrue(r.neighbourObservations() > 10_000, r.name() + ": neighbours were compared: " + r);
    }

    /** What a perception returned for one entity on one tick, as bits, so it can be compared without holding the records. */
    record Sensed(String[] ids, int[] bits, String[] nearestIds, String[] halfIds) {
        int crossLeaf(java.util.function.Function<String, Object> ownerOf, Object ownOwner) {
            int n = 0;
            for (var id : ids) {
                if (!ownerOf.apply(id).equals(ownOwner)) {
                    n++;
                }
            }
            return n;
        }
    }

    /**
     * A behaviour that delegates to a real one and, before it does, writes down what the perception returns for
     * the radius the entity declares (the demo's behaviours query within it), for {@code nearest(6, R)} and for {@code R/2}.
     * Those queries read the perception and nothing else, so they change nothing the real behaviour then reads.
     */
    static final class Recorder implements EntityBehavior {
        private final EntityBehavior real;
        final Map<String, Sensed> sensed = new HashMap<>();
        long neighbourObservations;
        long queries;

        Recorder(EntityBehavior real) {
            this.real = real;
        }

        @Override
        public Vector3f computeVelocity(Perception perception, Vector3f velocity, float deltaTime) {
            float radius = perception.sensingRadius();
            if (!(radius > 0f)) {
                throw new AssertionError("the oracle has no bubble to give a zero-radius entity: " + perception.entityId());
            }
            var within = perception.withinRadius(radius);
            var near = perception.nearest(6, radius);
            var half = perception.withinRadius(radius * 0.5f);
            checkNearest(perception, within, near);
            var ids = new String[within.size()];
            var bits = new int[within.size() * 7];
            for (int i = 0; i < ids.length; i++) {
                var r = within.get(i);
                ids[i] = r.id();
                bits[7 * i] = Float.floatToRawIntBits(r.position().x);
                bits[7 * i + 1] = Float.floatToRawIntBits(r.position().y);
                bits[7 * i + 2] = Float.floatToRawIntBits(r.position().z);
                bits[7 * i + 3] = Float.floatToRawIntBits(r.velocity().x);
                bits[7 * i + 4] = Float.floatToRawIntBits(r.velocity().y);
                bits[7 * i + 5] = Float.floatToRawIntBits(r.velocity().z);
                bits[7 * i + 6] = r.type() == null ? -1 : r.type().ordinal();
            }
            var previous = sensed.put(perception.entityId(), new Sensed(ids, bits, idsOf(near), idsOf(half)));
            if (previous != null) {
                throw new AssertionError("entity " + perception.entityId() + " was decided twice in one tick");
            }
            neighbourObservations += ids.length;
            queries += 3;
            return real.computeVelocity(perception, velocity, deltaTime);
        }

        /** {@code nearest(6, R)} is the six nearest of what {@code withinRadius(R)} returned, ties on the id, in id order. */
        private static void checkNearest(Perception p, List<EntityRecord> within, List<EntityRecord> near) {
            var at = p.position();
            var sorted = new ArrayList<>(within);
            sorted.sort(Comparator.<EntityRecord>comparingDouble(r -> d2(r, at)).thenComparing(EntityRecord::id));
            var want = new ArrayList<>(sorted.subList(0, Math.min(6, sorted.size())));
            want.sort(Comparator.comparing(EntityRecord::id));
            if (!Arrays.equals(idsOf(want), idsOf(near))) {
                throw new AssertionError("entity " + p.entityId() + ": nearest(6) returned " + Arrays.toString(idsOf(near))
                                         + " but the six nearest of the " + within.size() + " it senses are "
                                         + Arrays.toString(idsOf(want)));
            }
        }

        private static float d2(EntityRecord r, Point3f at) {
            float dx = r.position().x - at.x, dy = r.position().y - at.y, dz = r.position().z - at.z;
            return dx * dx + dy * dy + dz * dz;
        }

        private static String[] idsOf(List<EntityRecord> records) {
            var ids = new String[records.size()];
            for (int i = 0; i < ids.length; i++) {
                ids[i] = records.get(i).id();
            }
            return ids;
        }

        @Override
        public float getAoiRadius() {
            return real.getAoiRadius();
        }

        @Override
        public float sensingRadius() {
            return real.sensingRadius();
        }

        @Override
        public float getMaxSpeed() {
            return real.getMaxSpeed();
        }
    }

    /** One entity of the oracle's store. */
    private static final class Entity {
        final String id;
        final EntityType type;
        final float radius;
        Point3f position;
        Vector3f velocity;
        BehaviourMemory memory;
        /** What it would have the world do on this tick, or null. */
        Intent intent;

        Entity(String id, EntityType type, float radius, Point3f position, Vector3f velocity, BehaviourMemory memory) {
            this.id = id;
            this.type = type;
            this.radius = radius;
            this.position = position;
            this.velocity = velocity;
            this.memory = memory;
        }
    }

    /** The unpartitioned run: one array holding every entity. */
    static final class Oracle {
        private final PredatorPreyGridSimulation.Config config;
        private final float worldMax;
        private final PreyBehavior preyBehavior;
        private final PackHuntingBehavior predatorBehavior;
        final Recorder prey;
        final Recorder predator;
        /** In id order. */
        private final List<Entity> entities;
        private long tick;
        long catches;
        long contested;
        long born;
        long starved;

        Oracle(PredatorPreyGridSimulation.Config config, List<EntityRecord> initial,
               UnaryOperator<EntityBehavior> wrap) {
            this.config = config;
            this.worldMax = config.worldSize();
            var world = new WorldBounds(0f, config.worldSize());
            // The demo's parameters (PredatorPreyGridSimulation's constructor), written out again.
            this.preyBehavior = new PreyBehavior(
                PredatorPreyGridSimulation.preySensingRadius(config.worldSize(), config.maxRefinementLevels()) / 1.2f,
                DemoScale.PREY_CRUISE, DemoScale.PREY_BURST, DemoScale.PREY_THRUST, 1.0f, 1.0f, 1.0f, 1.0f, world,
                new Random(config.seed() + 1), config.ecology());
            this.predatorBehavior = new PackHuntingBehavior(
                PredatorPreyGridSimulation.hunterSensingRadius(config.worldSize(), config.maxRefinementLevels()),
                DemoScale.HUNTER_CRUISE, DemoScale.HUNTER_BURST, DemoScale.HUNTER_THRUST, world,
                new Random(config.seed() + 2), config.ecology());
            this.prey = new Recorder(wrap.apply(preyBehavior));
            this.predator = new Recorder(wrap.apply(predatorBehavior));
            var all = new ArrayList<Entity>();
            for (var r : initial) {
                all.add(new Entity(r.id(), r.type(), r.sensingRadius(),
                                   new Point3f(r.position()), new Vector3f(r.velocity()), r.memory()));
            }
            all.sort(Comparator.comparing(e -> e.id));
            this.entities = all;
        }

        long tick() {
            return tick;
        }

        int size() {
            return entities.size();
        }

        /** One tick: every entity senses the state as the tick began, then every decision is settled and applied. */
        void step() {
            tick++;
            prey.sensed.clear();
            predator.sensed.clear();
            // The state as the tick began: immutable records, and the same records sorted by x for the sweep.
            var start = new EntityRecord[entities.size()];
            for (int i = 0; i < start.length; i++) {
                var e = entities.get(i);
                start[i] = new EntityRecord(e.id, new Point3f(e.position), e.type, 0L, new Vector3f(e.velocity), e.type, e.radius,
                                            e.memory);
            }
            var byX = start.clone();
            Arrays.sort(byX, Comparator.<EntityRecord>comparingDouble(r -> r.position().x).thenComparing(EntityRecord::id));
            var xs = new double[byX.length];
            for (int i = 0; i < xs.length; i++) {
                xs[i] = byX[i].position().x;
            }
            Perception.Source everyone = (center, radius) -> {
                // Padded, so that the exact test is Perception's alone; it filters every candidate by its own distance.
                double pad = radius * 1.001 + 0.01;
                int lo = lowerBound(xs, center.x - pad);
                var found = new ArrayList<EntityRecord>();
                for (int i = lo; i < xs.length && xs[i] <= center.x + pad; i++) {
                    var p = byX[i].position();
                    if (Math.abs(p.y - center.y) <= pad && Math.abs(p.z - center.z) <= pad) {
                        found.add(byX[i]);
                    }
                }
                return found;
            };

            var velocities = new HashMap<String, Vector3f>();
            for (var e : entities) {
                var behavior = e.type == EntityType.PREY ? prey : predator;
                var perception = Perception.of(everyone, e.id, e.position, e.radius, tick, config.seed(), e.memory);
                var v = behavior.computeVelocity(perception, new Vector3f(e.velocity), DELTA_TIME);
                velocities.put(e.id, v);
                // No other entity reads it, so it can be written while the rest still decide.
                e.memory = perception.remembered();
                e.intent = perception.intent();
            }
            takePrey();
            var alive = entities.size();
            entities.removeIf(e -> e.type == EntityType.PREDATOR && e.memory.energy() == 0);
            starved += alive - entities.size();
            for (var e : entities) {
                var v = velocities.get(e.id);
                var p = new Point3f(e.position.x + v.x * DELTA_TIME, e.position.y + v.y * DELTA_TIME,
                                    e.position.z + v.z * DELTA_TIME);
                reflect(p, v);
                if (!finite(p.x, p.y, p.z) || !finite(v.x, v.y, v.z)) {
                    throw new AssertionError("oracle: entity " + e.id + " got a non-finite move at tick " + tick);
                }
                e.position = p;
                e.velocity = v;
            }
            bear();
        }

        /** Each animal that had a young one has it; a hunter gives it half its energy. */
        private void bear() {
            var young = new ArrayList<Entity>();
            for (var parent : entities) {
                if (!(parent.intent instanceof Intent.Birth)) {
                    continue;
                }
                int energy = BehaviourMemory.UNSET_ENERGY;
                if (parent.type == EntityType.PREDATOR) {
                    energy = parent.memory.energy() / 2;
                    var m = parent.memory;
                    parent.memory = new BehaviourMemory(m.target(), m.held(), m.effort(), m.recovery(), m.chase(),
                                                        m.energy() - energy);
                }
                var child = Offspring.of(config.seed(), tick, parent.id, parent.position, parent.velocity, energy, 0f,
                                         worldMax);
                float radius = (parent.type == EntityType.PREY ? preyBehavior : predatorBehavior).sensingRadius();
                young.add(new Entity(child.id(), parent.type, radius, child.position(), child.velocity(),
                                     child.memory()));
            }
            born += young.size();
            entities.addAll(young);
            entities.sort(Comparator.comparing(e -> e.id));
        }

        /**
         * Each prey struck goes to the lowest hunter id that struck it, which gets a meal; every other hunter that struck
         * it remembers that it missed; and the prey is gone.
         */
        private void takePrey() {
            var takers = new HashMap<String, Entity>();
            // The list is in id order, so the first hunter met for a prey is the lowest.
            for (var e : entities) {
                if (e.intent instanceof Intent.Strike strike) {
                    if (takers.putIfAbsent(strike.preyId(), e) == null) {
                        var m = e.memory;
                        e.memory = new BehaviourMemory(m.target(), m.held(), m.effort(), m.recovery(), m.chase(),
                                                       Math.min(config.ecology().maxEnergy(),
                                                                m.energy() + config.ecology().mealEnergy()));
                    } else {
                        e.memory = strike.missed();
                        contested++;
                    }
                }
            }
            var before = entities.size();
            entities.removeIf(e -> takers.containsKey(e.id));
            if (before - entities.size() != takers.size()) {
                throw new AssertionError("oracle: " + takers.size() + " prey struck at tick " + tick + " but "
                                         + (before - entities.size()) + " removed");
            }
            catches += takers.size();
            for (var e : entities) {
                var m = e.memory;
                if (e.type == EntityType.PREDATOR && m.target() != null && takers.containsKey(m.target())) {
                    e.memory = new BehaviourMemory(null, 0, m.effort(), m.recovery(), m.chase(), m.energy());
                }
            }
        }

        private static boolean finite(float x, float y, float z) {
            return Float.isFinite(x) && Float.isFinite(y) && Float.isFinite(z);
        }

        private static int lowerBound(double[] sorted, double key) {
            int lo = 0, hi = sorted.length;
            while (lo < hi) {
                int mid = (lo + hi) >>> 1;
                if (sorted[mid] < key) {
                    lo = mid + 1;
                } else {
                    hi = mid;
                }
            }
            return lo;
        }

        private void reflect(Point3f p, Vector3f v) {
            float lo = 0f + POSITION_EPSILON;
            float hi = Math.min(worldMax - POSITION_EPSILON, Math.nextDown(worldMax));
            if (p.x < lo) { p.x = lo; v.x = Math.abs(v.x); } else if (p.x > hi) { p.x = hi; v.x = -Math.abs(v.x); }
            if (p.y < lo) { p.y = lo; v.y = Math.abs(v.y); } else if (p.y > hi) { p.y = hi; v.y = -Math.abs(v.y); }
            if (p.z < lo) { p.z = lo; v.z = Math.abs(v.z); } else if (p.z > hi) { p.z = hi; v.z = -Math.abs(v.z); }
        }

        /** What each entity remembers after the last tick, by id. */
        Map<String, BehaviourMemory> memories() {
            var out = new TreeMap<String, BehaviourMemory>();
            for (var e : entities) {
                out.put(e.id, e.memory);
            }
            return out;
        }

        /** The ids in id order and each one's {@code [px, py, pz, vx, vy, vz]} as bits. */
        Map<String, int[]> state() {
            var out = new TreeMap<String, int[]>();
            for (var e : entities) {
                out.put(e.id, bitsOf(e.position, e.velocity));
            }
            return out;
        }
    }

    static int[] bitsOf(Point3f p, Vector3f v) {
        return new int[] {Float.floatToRawIntBits(v.x), Float.floatToRawIntBits(v.y), Float.floatToRawIntBits(v.z),
                          Float.floatToRawIntBits(p.x), Float.floatToRawIntBits(p.y), Float.floatToRawIntBits(p.z)};
    }

    private static final String[] AXES = {"velocity.x", "velocity.y", "velocity.z", "position.x", "position.y", "position.z"};

    /**
     * One change of the leaf set, by the tick whose topology phase made it: {@code kind} is "split", "collapse" or "split+collapse",
     * and {@code crossLeafNextTick} is what the entities sensed on the following tick across a face of a leaf that change created
     * (the sensing entity's bubble or the sensed entity's bubble is a new leaf, and they are different bubbles); -1 when the run
     * ended with the change.
     */
    record EventCheck(long tick, String kind, long crossLeafNextTick) {
    }

    /** What a run covered, for the test to assert it was not vacuous and for the report. */
    record Result(String name, long ticks, int entities, int splits, int collapses, int minBubbles, int maxBubbles,
                  int maxLevel, long sensingQueries, long neighbourObservations, long crossLeafObservations,
                  long ticksAfterEventWithCrossLeaf, long ticksAfterEvent, int maxGhostsHeld, long ghostsSent,
                  double maxLeafSlack, long slackBeyondClearance, long firstSplitTick, long firstCollapseTick,
                  List<Long> eventTicks, java.util.Set<Long> crossLeafTicks, List<EventCheck> events, long catches,
                  long contestedStrikes, long preyBirths, long hunterBirths, long starved) {
        @Override
        public String toString() {
            return name + ": ticks=" + ticks + " entities=" + entities + " splits=" + splits + " collapses=" + collapses
                   + " bubbles=" + minBubbles + ".." + maxBubbles + " maxLevel=" + maxLevel + " queries=" + sensingQueries
                   + " neighbours=" + neighbourObservations + " crossLeaf=" + crossLeafObservations
                   + " ticksAfterEvent=" + ticksAfterEvent + " (with cross-leaf sensing " + ticksAfterEventWithCrossLeaf + ")"
                   + " maxGhostsHeld=" + maxGhostsHeld + " ghostsSent=" + ghostsSent + " maxLeafSlack=" + maxLeafSlack
                   + " slackBeyondClearance=" + slackBeyondClearance + " firstSplit=" + firstSplitTick
                   + " firstCollapse=" + firstCollapseTick + " catches=" + catches + " contested=" + contestedStrikes
                   + " preyBirths=" + preyBirths + " hunterBirths=" + hunterBirths + " starved=" + starved;
        }
    }

    /** Runs {@code config} for {@code ticks} on the grid and on the oracle in step and compares them every tick. */
    static Result compare(String name, PredatorPreyGridSimulation.Config config, int ticks) {
        try (var sim = new PredatorPreyGridSimulation(config)) {
            return compare(name, sim, ticks);
        }
    }

    /**
     * As {@link #compare(String, PredatorPreyGridSimulation.Config, int)}, showing {@code eachTick} the grid run as it
     * starts and after each of its ticks.
     */
    static Result compare(String name, PredatorPreyGridSimulation.Config config, int ticks,
                          Consumer<PredatorPreyGridSimulation> eachTick) {
        try (var sim = new PredatorPreyGridSimulation(config)) {
            return compare(name, sim, ticks, UnaryOperator.identity(), UnaryOperator.identity(), eachTick);
        }
    }

    /** As {@link #compare(String, PredatorPreyGridSimulation.Config, int)} over a simulation the caller built (and closes). */
    static Result compare(String name, PredatorPreyGridSimulation sim, int ticks) {
        return compare(name, sim, ticks, UnaryOperator.identity());
    }

    /**
     * As above, with every behaviour of both runs wrapped by {@code wrap} (the same function on the grid's behaviours and on
     * the oracle's), for a run whose entities move differently from the demo's. The wrapper must hold no state.
     */
    static Result compare(String name, PredatorPreyGridSimulation sim, int ticks, UnaryOperator<EntityBehavior> wrap) {
        return compare(name, sim, ticks, wrap, wrap);
    }

    /**
     * As above with a different wrapper on each side. Only a negative control gives them different functions: the runs must
     * then differ, and the comparison must say where.
     */
    static Result compare(String name, PredatorPreyGridSimulation sim, int ticks, UnaryOperator<EntityBehavior> gridWrap,
                          UnaryOperator<EntityBehavior> oracleWrap) {
        return compare(name, sim, ticks, gridWrap, oracleWrap, grid -> {});
    }

    private static Result compare(String name, PredatorPreyGridSimulation sim, int ticks,
                                  UnaryOperator<EntityBehavior> gridWrap, UnaryOperator<EntityBehavior> oracleWrap,
                                  Consumer<PredatorPreyGridSimulation> eachTick) {
        var config = sim.config();
        var initial = new ArrayList<EntityRecord>();
        for (var bubble : sim.grid().getAllBubbles()) {
            initial.addAll(bubble.getAllEntityRecords());
        }
        var oracle = new Oracle(config, initial, oracleWrap);
        var spawned = oracle.size();
        var gridPrey = new Recorder(gridWrap.apply(sim.behaviorFor(EntityType.PREY)));
        var gridPredator = new Recorder(gridWrap.apply(sim.behaviorFor(EntityType.PREDATOR)));
        sim.bindBehavior(EntityType.PREY, gridPrey);
        sim.bindBehavior(EntityType.PREDATOR, gridPredator);
        // After every phase of every tick, no bubble holds an id as owned and as a ghost.
        sim.setPhaseListener(new PredatorPreyGridSimulation.PhaseListener() {
            @Override
            public void finished(PredatorPreyGridSimulation.Phase p) {
                GhostWorld.assertNoIdOwnedAndGhost(sim, "after " + p + " of tick " + sim.currentTick());
            }
        });
        var slack = new double[1];
        var recording = new GhostWorld.RecordingExchange();
        sim.setExchange(recording);

        int minBubbles = sim.grid().getBubbleCount(), maxBubbles = minBubbles, maxLevel = 0, maxGhostsHeld = 0;
        long ghostsSent = 0, observations = 0, crossLeaf = 0, ticksAfterEvent = 0, ticksAfterEventCross = 0;
        long lastChange = -1, firstSplit = -1, firstCollapse = -1;
        var eventTicks = new ArrayList<Long>();
        var crossLeafTicks = new java.util.TreeSet<Long>();
        var events = new ArrayList<EventCheck>();
        java.util.Set<UUID> newLeaves = java.util.Set.of();
        int pendingEvent = -1;
        int splits = 0, collapses = 0, leafCount = sim.grid().getBubbleCount();

        eachTick.accept(sim);
        for (int t = 1; t <= ticks; t++) {
            // Who owns what as the tick begins: the grid run's own start-of-tick state, for counting cross-leaf sensing.
            var ownerAtStart = new HashMap<String, UUID>();
            for (var bubble : sim.grid().getAllBubbles()) {
                for (var id : bubble.getEntities()) {
                    ownerAtStart.put(id, bubble.id());
                }
            }
            var leavesAtStart = new java.util.HashSet<UUID>();
            for (var bubble : sim.grid().getAllBubbles()) {
                leavesAtStart.add(bubble.id());
            }
            sim.tick();
            oracle.step();
            eachTick.accept(sim);

            long tickNow = t;
            if (sim.currentTick() != oracle.tick()) {
                throw new AssertionError("the runs are on different ticks: " + sim.currentTick() + " and " + oracle.tick());
            }
            // 1. What each entity senses.
            var gridSensed = new HashMap<String, Sensed>(gridPrey.sensed);
            gridSensed.putAll(gridPredator.sensed);
            var oracleSensed = new HashMap<String, Sensed>(oracle.prey.sensed);
            oracleSensed.putAll(oracle.predator.sensed);
            compareSensed(tickNow, gridSensed, oracleSensed);
            long crossThisTick = 0;
            for (var entry : gridSensed.entrySet()) {
                var own = ownerAtStart.get(entry.getKey());
                crossThisTick += entry.getValue().crossLeaf(ownerAtStart::get, own);
                observations += entry.getValue().ids().length;
            }
            crossLeaf += crossThisTick;
            if (pendingEvent >= 0) {
                // The tick after a change of the leaf set: what crossed a face of a leaf the change made.
                long viaNewLeaf = 0;
                for (var entry : gridSensed.entrySet()) {
                    var own = ownerAtStart.get(entry.getKey());
                    for (var id : entry.getValue().ids()) {
                        var other = ownerAtStart.get(id);
                        if (!other.equals(own) && (newLeaves.contains(own) || newLeaves.contains(other))) {
                            viaNewLeaf++;
                        }
                    }
                }
                var e = events.get(pendingEvent);
                events.set(pendingEvent, new EventCheck(e.tick(), e.kind(), viaNewLeaf));
                pendingEvent = -1;
            }
            if (crossThisTick > 0) {
                crossLeafTicks.add(tickNow);
            }
            gridPrey.sensed.clear();
            gridPredator.sensed.clear();
            // 2 and 3. Velocity of every entity, then position of every entity.
            var gridState = new TreeMap<String, int[]>();
            var gridMemories = new TreeMap<String, BehaviourMemory>();
            for (var bubble : sim.grid().getAllBubbles()) {
                for (var r : bubble.getAllEntityRecords()) {
                    gridState.put(r.id(), bitsOf(r.position(), r.velocity()));
                    gridMemories.put(r.id(), r.memory());
                }
            }
            compareState(tickNow, gridState, oracle.state());
            if (sim.catches() != oracle.catches || sim.contestedStrikes() != oracle.contested) {
                throw new AssertionError("tick " + tickNow + ": prey taken differ. grid " + sim.catches() + " (contested "
                                         + sim.contestedStrikes() + "), oracle " + oracle.catches + " (contested "
                                         + oracle.contested + ")");
            }
            if (sim.births() != oracle.born || sim.starved() != oracle.starved) {
                throw new AssertionError("tick " + tickNow + ": young born and hunters starved differ. grid " + sim.births()
                                         + " and " + sim.starved() + ", oracle " + oracle.born + " and " + oracle.starved);
            }
            // What an entity remembers moved with it through every change of owner.
            var oracleMemories = oracle.memories();
            for (var entry : gridMemories.entrySet()) {
                if (!entry.getValue().equals(oracleMemories.get(entry.getKey()))) {
                    throw new AssertionError("tick " + tickNow + ": entity " + entry.getKey() + " remembers "
                                             + entry.getValue() + " on the grid and " + oracleMemories.get(entry.getKey())
                                             + " in the oracle");
                }
            }

            // Coverage.
            if (lastChange >= 0 && tickNow == lastChange + 1) {
                ticksAfterEvent++;
                if (crossThisTick > 0) {
                    ticksAfterEventCross++;
                }
            }
            if (sim.splitsSucceeded() != splits || sim.collapsesSucceeded() != collapses
                || sim.grid().getBubbleCount() != leafCount) {
                lastChange = tickNow;
                eventTicks.add(tickNow);
                newLeaves = new java.util.HashSet<>();
                for (var bubble : sim.grid().getAllBubbles()) {
                    if (!leavesAtStart.contains(bubble.id())) {
                        newLeaves.add(bubble.id());
                    }
                }
                boolean split = sim.splitsSucceeded() != splits, collapse = sim.collapsesSucceeded() != collapses;
                events.add(new EventCheck(tickNow, split && collapse ? "split+collapse" : split ? "split" : "collapse", -1L));
                pendingEvent = events.size() - 1;
                if (firstSplit < 0 && sim.splitsSucceeded() > 0) {
                    firstSplit = tickNow;
                }
                if (firstCollapse < 0 && sim.collapsesSucceeded() > 0) {
                    firstCollapse = tickNow;
                }
                splits = sim.splitsSucceeded();
                collapses = sim.collapsesSucceeded();
                leafCount = sim.grid().getBubbleCount();
            }
            minBubbles = Math.min(minBubbles, leafCount);
            maxBubbles = Math.max(maxBubbles, leafCount);
            for (var entry : sim.grid().getBubblesWithKeys().entrySet()) {
                maxLevel = Math.max(maxLevel, entry.getKey().getLevel());
                maxGhostsHeld = Math.max(maxGhostsHeld, sim.ghostsHeld(entry.getValue().id()));
                ghostsSent += sim.ghostsSent(entry.getValue().id());
            }
            for (var s : recording.log) {
                if (s.message() instanceof com.hellblazer.luciferase.simulation.ghost.Advert a) {
                    slack[0] = Math.max(slack[0], a.leafSlack());
                }
            }
            recording.log.clear();
        }
        var probe = sim.probe();
        if (!probe.consistent() || probe.accountantTotal() != oracle.size()
            || spawned + sim.births() - sim.catches() - sim.starved() != oracle.size()) {
            throw new AssertionError("the grid run lost or duplicated an entity: " + probe + ", the oracle holds " + oracle.size());
        }
        if (sim.movesRefusedNonFinite() != 0 || sim.splitsFailed() != 0 || sim.collapsesFailed() != 0
            || sim.advertsFromNonCandidates() != 0) {
            throw new AssertionError("the grid run refused or failed something: non-finite moves " + sim.movesRefusedNonFinite()
                                     + ", failed splits " + sim.splitsFailed() + ", failed collapses " + sim.collapsesFailed()
                                     + ", adverts from non-candidates " + sim.advertsFromNonCandidates());
        }
        return new Result(name, ticks, spawned, sim.splitsSucceeded(), sim.collapsesSucceeded(), minBubbles, maxBubbles,
                          maxLevel, gridPrey.queries + gridPredator.queries, gridPrey.neighbourObservations
                                                                             + gridPredator.neighbourObservations,
                          crossLeaf, ticksAfterEventCross, ticksAfterEvent, maxGhostsHeld, ghostsSent, slack[0],
                          sim.slackBeyondClearance(), firstSplit, firstCollapse, eventTicks, crossLeafTicks, events,
                          sim.catches(), sim.contestedStrikes(), sim.preyBirths(), sim.hunterBirths(), sim.starved());
    }

    private static void compareSensed(long tick, Map<String, Sensed> grid, Map<String, Sensed> oracle) {
        if (!grid.keySet().equals(oracle.keySet())) {
            throw new AssertionError("tick " + tick + ": the runs decided different entities: grid " + grid.size() + ", oracle "
                                     + oracle.size());
        }
        for (var id : new java.util.TreeSet<>(grid.keySet())) {
            var g = grid.get(id);
            var o = oracle.get(id);
            if (!Arrays.equals(g.ids(), o.ids())) {
                throw new AssertionError("tick " + tick + ", entity " + id + ": sensed set differs. grid " + g.ids().length
                                         + " " + Arrays.toString(g.ids()) + " oracle " + o.ids().length + " "
                                         + Arrays.toString(o.ids()) + " (only in grid " + minus(g.ids(), o.ids())
                                         + ", only in oracle " + minus(o.ids(), g.ids()) + ")");
            }
            if (!Arrays.equals(g.bits(), o.bits())) {
                int i = 0;
                while (g.bits()[i] == o.bits()[i]) {
                    i++;
                }
                int field = i % 7;
                String[] names = {"position.x", "position.y", "position.z", "velocity.x", "velocity.y", "velocity.z", "type"};
                String gridValue = field == 6 ? typeName(g.bits()[i]) : String.valueOf(Float.intBitsToFloat(g.bits()[i]));
                String oracleValue = field == 6 ? typeName(o.bits()[i]) : String.valueOf(Float.intBitsToFloat(o.bits()[i]));
                throw new AssertionError("tick " + tick + ", entity " + id + ": neighbour " + g.ids()[i / 7] + " is sensed with "
                                         + "different state (" + names[field] + "): grid " + gridValue + " oracle " + oracleValue);
            }
            if (!Arrays.equals(g.nearestIds(), o.nearestIds())) {
                throw new AssertionError("tick " + tick + ", entity " + id + ": nearest(6) differs. grid "
                                         + Arrays.toString(g.nearestIds()) + " oracle " + Arrays.toString(o.nearestIds()));
            }
            if (!Arrays.equals(g.halfIds(), o.halfIds())) {
                throw new AssertionError("tick " + tick + ", entity " + id + ": half-radius query differs. grid "
                                         + Arrays.toString(g.halfIds()) + " oracle " + Arrays.toString(o.halfIds()));
            }
        }
    }

    private static String typeName(int ordinal) {
        return ordinal < 0 ? "none" : EntityType.values()[ordinal].name();
    }

    private static List<String> minus(String[] a, String[] b) {
        var rest = new ArrayList<>(Arrays.asList(a));
        rest.removeAll(Arrays.asList(b));
        return rest;
    }

    /** Velocities of every entity first, then positions of every entity, so a velocity difference is named before its effect on a position. */
    private static void compareState(long tick, Map<String, int[]> grid, Map<String, int[]> oracle) {
        if (!grid.keySet().equals(oracle.keySet())) {
            throw new AssertionError("tick " + tick + ": the runs hold different entities: grid " + grid.size() + ", oracle "
                                     + oracle.size());
        }
        for (int field = 0; field < AXES.length; field++) {
            for (var entry : grid.entrySet()) {
                var g = entry.getValue();
                var o = oracle.get(entry.getKey());
                if (g[field] != o[field]) {
                    throw new AssertionError("tick " + tick + ", entity " + entry.getKey() + ": " + AXES[field] + " differs. grid "
                                             + Float.intBitsToFloat(g[field]) + " (" + Integer.toHexString(g[field]) + ") oracle "
                                             + Float.intBitsToFloat(o[field]) + " (" + Integer.toHexString(o[field]) + "); velocity "
                                             + "grid " + Float.intBitsToFloat(g[0]) + "," + Float.intBitsToFloat(g[1]) + ","
                                             + Float.intBitsToFloat(g[2]) + " oracle " + Float.intBitsToFloat(o[0]) + ","
                                             + Float.intBitsToFloat(o[1]) + "," + Float.intBitsToFloat(o[2]));
                }
            }
        }
    }
}
