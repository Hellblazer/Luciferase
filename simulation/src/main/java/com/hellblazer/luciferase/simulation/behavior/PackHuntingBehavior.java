/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.behavior;

import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.config.WorldBounds;
import com.hellblazer.luciferase.simulation.entity.EntityType;

import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Pack hunting behavior (Luciferase-rfxk9): each hunter decides for itself, from what it senses and remembers.
 * <p>
 * A hunter is faster in a straight line than its prey and turns far worse ({@link #TURN_RATE}). Distances are measured
 * in prey body lengths ({@link DemoScale}).
 * <ul>
 *   <li><b>Energy</b> is state, and its amounts are the run's {@link Ecology}. A hunter uses it up as time passes,
 *       more slowly in torpor, which is while it senses no prey, and gets a meal's worth back for each prey it takes. A
 *       satiated one does not hunt. One with none left starves (the run removes it).</li>
 *   <li><b>Breeding</b>: a hunter fed well enough, that senses few enough other hunters and does not strike, records an
 *       {@link Intent.Birth}; the young one takes half its energy.</li>
 *   <li><b>Striking</b>, a hunter close enough to its prey records a {@link Intent.Strike}. It takes the prey unless a
 *       hunter with a lower id struck it on the same tick.</li>
 *   <li><b>Hunger</b> is state. A hunter that strikes is sated for {@link #SATED_SECONDS} seconds and cruises; a hungry one
 *       hunts. A hunter that chases for {@link #GIVE_UP_SECONDS} seconds without a strike gives up, however often it has
 *       changed quarry in that time, and one whose target
 *       slips away gives up too; either draws breath for {@link #BREATHER_SECONDS} seconds. Each hunter's appetite, from its id,
 *       makes these from half to one and a half times as long, so they do not all chase at once
 *       ({@link #appetite(String)}).</li>
 *   <li><b>Searching</b>, it heads for where the prey it senses are thickest, or holds its heading when it senses none,
 *       and turns toward another hunter it sees giving chase.</li>
 *   <li><b>Choosing</b>, it prefers a near prey with few others around it, the straggler and the edge of a school over
 *       the middle, a little ahead of it, and one another hunter is already swimming at.</li>
 *   <li><b>Committed</b>, it keeps that prey until it strikes, gives up, loses sight of it, or loses it in a school: a
 *       target with {@link #CONFUSING_CROWD} others close around it cannot be picked out. After
 *       {@link #SWITCH_SECONDS} seconds it may leave it for the clearly better one another hunter is running down.</li>
 *   <li><b>Flanking</b>: it aims to the side of the prey away from any other hunter making for the same one. No hunter
 *       has a role; two on one prey each take their own side.</li>
 *   <li><b>Burst</b>: it closes at a chase speed and sprints only within {@link #getBurstRange()}, on a stamina of
 *       {@link #STAMINA_SECONDS} seconds that comes back slowly.</li>
 * </ul>
 * A hunter whose perception has no memory goes for the nearest prey within the chase range each tick: it has nothing
 * to hold a target, hunger or stamina in.
 * <p>
 * It remembers ({@link BehaviourMemory}) its target, how long it has held it, how long the chase has run, the stamina
 * it has spent (in thirds of a tick), the ticks before it is hungry or rested again, and its energy.
 *
 * @author hal.hildebrand
 */
public class PackHuntingBehavior implements EntityBehavior {

    // Default parameters
    private static final float DEFAULT_AOI_RADIUS = 45.0f;
    private static final float DEFAULT_MAX_SPEED = 13.0f;      // Cruising speed
    private static final float DEFAULT_PURSUIT_SPEED = 18.0f;  // Sprint during attack
    private static final float DEFAULT_MAX_FORCE = 0.8f;

    /**
     * Fixed seed used by the no-arg constructor so that callers that do not supply a
     * {@link Random} still get fully reproducible, deterministic behaviour.
     * Documented here so that any regression in wander output can be traced back to
     * this constant.
     */
    static final long DEFAULT_SEED = 0L;

    /** The fastest a hunter turns, in radians per second: far wider than its prey. */
    public static final float TURN_RATE = 1.6f;

    /** Thrust in a chase, as a multiple of the cruising thrust. */
    public static final float CHASE_THRUST = 4.0f;

    /** Seconds a hunter stays with one prey before it can be lost in a school. */
    public static final float COMMIT_SECONDS = 1.0f;

    /** Seconds a hunter stays with one prey before it can leave it for one another hunter is running down. */
    public static final float SWITCH_SECONDS = 3.0f;

    /** Seconds of one chase, whatever prey it has been after, at which a hunter gives it up. */
    public static final float GIVE_UP_SECONDS = 10.0f;

    /** Seconds a hunter that gave up draws breath. */
    public static final float BREATHER_SECONDS = 10.0f;

    /** Seconds a hunter that has struck is sated. */
    public static final float SATED_SECONDS = 30.0f;

    /** Seconds of sprint a fresh hunter has; time not sprinting gives it back at a third of the rate. */
    public static final float STAMINA_SECONDS = 2.0f;

    /** A target with at least this many other prey close around it, on all sides, is lost in them. */
    public static final int CONFUSING_CROWD = 5;

    /**
     * How one-sided a prey's company must be for it to be at the edge: the length of the mean direction to its
     * companions. Under this they are on all sides of it.
     */
    private static final float SURROUNDED = 0.3f;

    /** What being surrounded adds to a candidate's distance in the choice. */
    private static final float SURROUNDED_PENALTY = 2.0f * DemoScale.BL;

    /** How close to a candidate another prey must be to count as its company. */
    private static final float COMPANY_RADIUS = 1.5f * DemoScale.BL;

    /** What each of a candidate's companions adds to its distance in the choice, and how many count. */
    private static final float COMPANY_PENALTY = 0.5f * DemoScale.BL;
    private static final int COMPANY_CAP = 8;

    /** A hunter chooses among this many of the nearest prey. */
    private static final int CANDIDATES = 24;

    /** What being dead ahead takes off a candidate's distance, and being swum at by another hunter. */
    private static final float AHEAD_BONUS = 0.5f * DemoScale.BL;
    private static final float JOIN_BONUS = 4.0f * DemoScale.BL;

    /**
     * How much better another hunter's quarry must be before a hunter leaves its own for it: the difference of the two
     * choices' distances, everything counted.
     */
    private static final float JOIN_MARGIN = 2.5f * DemoScale.BL;

    /** A new target must be this close (fraction of AOI); one already held is kept out to the whole AOI. */
    private static final float CHASE_RANGE_FACTOR = 0.95f;

    /** A hunter this close to its target has struck (and no more than this fraction of what it senses). */
    private static final float STRIKE_DISTANCE = 0.75f * DemoScale.BL;
    private static final float STRIKE_FRACTION = 0.3f;

    /** A hunter within this of its target sprints (and no more than this fraction of what it senses). */
    private static final float BURST_RANGE = 3.0f * DemoScale.BL;
    private static final float BURST_FRACTION = 0.5f;

    /** The furthest a flanker stands off to its side. */
    private static final float FLANKING_DISTANCE = 1.5f * DemoScale.BL;

    /** Hunters closer than this push apart (a hunter is two body lengths long). */
    private static final float SEPARATION_DISTANCE = 2.0f * DemoScale.BL;
    private static final float SEPARATION_FRACTION = 0.25f;

    /** Other hunters within this (fraction of AOI) count as the pack. */
    private static final float PACK_RADIUS_FACTOR = 1.0f;

    /** A hunter closing on a prey goes this far up from cruise toward its sprint. */
    private static final float CHASE_SPEED_FRACTION = 0.25f;

    /** Speed of a sated or winded hunter, as a fraction of its cruising speed. */
    private static final float REST_SPEED_FRACTION = 1.0f;

    /** The furthest ahead, in seconds, a hunter aims. */
    private static final float MAX_LEAD_SECONDS = 0.6f;

    /** Seconds over which a hunter's idle meander changes. */
    private static final float DRIFT_PERIOD_SECONDS = 4.0f;

    /** Weights of a searching hunter's wanted heading, against 1 for the heading it has. */
    private static final float SEARCH_DRIFT_WEIGHT = 0.15f;
    private static final float PREY_PULL = 1.0f;
    private static final float CHASER_PULL = 1.0f;

    /** The weak pull toward the other hunters in sight of a hunter that is not chasing, and how near it stops. */
    private static final float PACK_PULL = 0.4f;
    private static final float PACK_SPACING = 4.0f * DemoScale.BL;

    /** A hunter swimming this many times faster than a cruise is chasing, and worth following. */
    private static final float CHASING_SPEED_FACTOR = 1.2f;

    /** How squarely a hunter must be swimming at a prey to count as making for it. */
    private static final float MAKING_FOR = 0.5f;

    /** Distance from a wall at which a hunter starts to turn away. */
    private static final float WALL_MARGIN = 140.0f;

    /**
     * Facing a wall, a hunter swims no faster than covers its room in {@code 1 / (TURN_RATE * WALL_TURN_SHARE)}
     * seconds, and no slower than this fraction of its cruise.
     */
    private static final float WALL_TURN_SHARE = 0.6f;
    private static final float WALL_SPEED_FRACTION = 0.4f;

    private final float aoiRadius;
    private final float maxSpeed;
    private final float pursuitSpeed;
    private final float maxForce;
    private final float packRadius;
    private final float chaseRange;
    private final float strikeDistance;
    private final float burstRange;
    private final float separationRadius;
    private final WorldBounds worldBounds;
    private final Random random;
    private final Ecology ecology;

    /**
     * Create pack hunting behavior with default parameters.
     *
     * <p>Uses {@link #DEFAULT_SEED} so results are reproducible across runs.
     * Prefer the full constructor with an explicit {@link Random} when you need
     * a different seed or to share a single RNG across multiple behaviors.
     *
     * @deprecated Callers should supply an explicit {@link Random} with a chosen
     *             seed via the full constructor so that the seed is visible at the
     *             call-site. This constructor's fixed {@link #DEFAULT_SEED} is
     *             retained only for backwards compatibility.
     */
    @Deprecated(since = "0.0.5")
    public PackHuntingBehavior() {
        this(DEFAULT_AOI_RADIUS, DEFAULT_MAX_SPEED, DEFAULT_PURSUIT_SPEED,
             DEFAULT_MAX_FORCE, WorldBounds.DEFAULT, new Random(DEFAULT_SEED));
    }

    /**
     * Create pack hunting behavior with custom parameters.
     *
     * @param aoiRadius     Area of interest radius for prey/pack detection
     * @param maxSpeed      Maximum cruising/patrol speed
     * @param pursuitSpeed  Maximum speed during active chase
     * @param maxForce      Largest change of speed per 50 ms tick while cruising
     * @param worldBounds   World boundary configuration
     * @param random        Random number generator
     */
    public PackHuntingBehavior(float aoiRadius, float maxSpeed, float pursuitSpeed,
                               float maxForce, WorldBounds worldBounds, Random random) {
        this(aoiRadius, maxSpeed, pursuitSpeed, maxForce, worldBounds, random, Ecology.DEFAULT);
    }

    /** As above, living and breeding by {@code ecology}'s rules. */
    public PackHuntingBehavior(float aoiRadius, float maxSpeed, float pursuitSpeed,
                               float maxForce, WorldBounds worldBounds, Random random, Ecology ecology) {
        if (aoiRadius <= 0) throw new IllegalArgumentException("AOI radius must be positive");
        if (maxSpeed <= 0) throw new IllegalArgumentException("Max speed must be positive");
        if (pursuitSpeed < maxSpeed) throw new IllegalArgumentException("Pursuit speed must be >= max speed");
        if (maxForce <= 0) throw new IllegalArgumentException("Max force must be positive");
        if (worldBounds == null) throw new IllegalArgumentException("World bounds cannot be null");
        if (random == null) throw new IllegalArgumentException("Random cannot be null");

        this.aoiRadius = aoiRadius;
        this.maxSpeed = maxSpeed;
        this.pursuitSpeed = pursuitSpeed;
        this.maxForce = maxForce;
        this.packRadius = aoiRadius * PACK_RADIUS_FACTOR;
        this.chaseRange = aoiRadius * CHASE_RANGE_FACTOR;
        this.strikeDistance = Math.min(STRIKE_DISTANCE, STRIKE_FRACTION * aoiRadius);
        this.burstRange = Math.min(BURST_RANGE, BURST_FRACTION * aoiRadius);
        this.separationRadius = Math.min(SEPARATION_DISTANCE, SEPARATION_FRACTION * aoiRadius);
        this.worldBounds = worldBounds;
        this.random = random;
        this.ecology = java.util.Objects.requireNonNull(ecology, "ecology");
    }

    /**
     * The five-argument path: the bubble's own entities, with no run seed and no tick, so an idle animal does not
     * meander and the only random draws are from this behaviour's own {@link Random}. What the animal remembers is
     * read from and written back to its record in {@code bubble}; for an entity the bubble does not hold there is
     * no memory, and the behaviour does only what needs none.
     */
    @Override
    public Vector3f computeVelocity(String entityId, Point3f position, Vector3f velocity,
                                    EnhancedBubble bubble, float deltaTime) {
        var memory = bubble.behaviourMemory(entityId);
        var perception = Perception.ownBubble(bubble, entityId, position, sensingRadius(), random, memory);
        var next = computeVelocity(perception, velocity, deltaTime);
        if (memory != null && !perception.remembered().equals(memory)) {
            bubble.rememberBehaviour(entityId, perception.remembered());
        }
        return next;
    }

    /** The energy a hunter starts with: from half a full hunter's to all of it, set by its id. */
    public static int initialEnergy(String entityId) {
        // A second number from the id, apart from the one that sets the appetite.
        return Ecology.FULL_ENERGY / 2
               + Math.round(Perception.temperament(entityId + "#energy") * (Ecology.FULL_ENERGY / 2));
    }

    @Override
    public Vector3f computeVelocity(Perception perception, Vector3f velocity, float deltaTime) {
        var entityId = perception.entityId();
        var position = perception.position();
        var memory = perception.memory();

        // Everything sensed, in id order: a sum over it and a tie within it do not depend on the store.
        var neighbors = perception.withinRadius(aoiRadius);

        float sepX = 0, sepY = 0, sepZ = 0;
        float towardPreyX = 0, towardPreyY = 0, towardPreyZ = 0;
        float chaseX = 0, chaseY = 0, chaseZ = 0;
        float packX = 0, packY = 0, packZ = 0;
        float chasingSq = CHASING_SPEED_FACTOR * maxSpeed * CHASING_SPEED_FACTOR * maxSpeed;
        var prey = new ArrayList<EnhancedBubble.EntityRecord>(neighbors.size());
        var chasers = new ArrayList<EnhancedBubble.EntityRecord>(4);
        int others = 0;
        float nearestSq = Float.MAX_VALUE;
        EnhancedBubble.EntityRecord nearest = null;
        EnhancedBubble.EntityRecord held = null;
        for (int i = 0, n = neighbors.size(); i < n; i++) {
            var other = neighbors.get(i);
            var content = other.content();
            var at = other.position();
            if (content == EntityType.PREY) {
                prey.add(other);
                float distSq = position.distanceSquared(at);
                if (distSq < nearestSq) {
                    nearestSq = distSq;
                    nearest = other;
                }
                if (distSq > 0) {
                    float dist = (float) Math.sqrt(distSq);
                    towardPreyX += (at.x - position.x) / dist;
                    towardPreyY += (at.y - position.y) / dist;
                    towardPreyZ += (at.z - position.z) / dist;
                }
                if (memory.target() != null && memory.target().equals(other.id())) {
                    held = other;
                }
            } else if (content == EntityType.PREDATOR && !other.id().equals(entityId)) {
                others++;
                float dx = position.x - at.x, dy = position.y - at.y, dz = position.z - at.z;
                float distSq = dx * dx + dy * dy + dz * dz;
                if (distSq > 0 && distSq < separationRadius * separationRadius) {
                    float dist = (float) Math.sqrt(distSq);
                    float push = (separationRadius - dist) / (separationRadius * dist);
                    sepX += dx * push;
                    sepY += dy * push;
                    sepZ += dz * push;
                }
                if (distSq > PACK_SPACING * PACK_SPACING) {
                    float k = 1.0f / (float) Math.sqrt(distSq);
                    packX -= dx * k;
                    packY -= dy * k;
                    packZ -= dz * k;
                }
                var theirs = other.velocity();
                if (distSq > 0 && distSq < packRadius * packRadius && theirs.lengthSquared() > chasingSq) {
                    chasers.add(other);
                    // Toward where the chasing hunter will be in a second.
                    float tx = theirs.x - dx, ty = theirs.y - dy, tz = theirs.z - dz;
                    float to = (float) Math.sqrt(tx * tx + ty * ty + tz * tz);
                    if (to > 0) {
                        chaseX += tx / to;
                        chaseY += ty / to;
                        chaseZ += tz / to;
                    }
                }
            }
        }

        float speed = velocity.length();
        float headingX = 0, headingY = 0, headingZ = 0;
        if (speed > 1e-4f) {
            headingX = velocity.x / speed;
            headingY = velocity.y / speed;
            headingZ = velocity.z / speed;
        }

        // Which prey, if any.
        int spent = memory.effort();
        int recovery = memory.recovery();
        int heldTicks = memory.held();
        int chaseTicks = memory.chase();
        int energy = memory.energy();
        if (perception.hasMemory()) {
            if (energy == BehaviourMemory.UNSET_ENERGY) {
                energy = initialEnergy(entityId);
            }
            // With no prey in sight it lies low and uses less.
            int used = ecology.drain(deltaTime);
            energy = Math.max(0, energy - (prey.isEmpty() ? Math.round(used * ecology.torporDrain()) : used));
        }
        EnhancedBubble.EntityRecord struck = null;
        EnhancedBubble.EntityRecord target = null;
        if (!perception.hasMemory()) {
            if (nearestSq < chaseRange * chaseRange) {
                target = nearest;
            }
        } else if (recovery > 0) {
            recovery--;
        } else if (energy >= ecology.satiatedEnergy()) {
            // Fed: it leaves the prey be until it has used some of that up.
        } else if (held != null && position.distanceSquared(held.position()) < strikeDistance * strikeDistance) {
            recovery = BehaviourMemory.ticks(SATED_SECONDS * appetite(entityId), deltaTime);
            struck = held;
        } else if (held != null && chaseTicks >= BehaviourMemory.ticks(GIVE_UP_SECONDS, deltaTime)) {
            recovery = BehaviourMemory.ticks(BREATHER_SECONDS * appetite(entityId), deltaTime);
        } else if (memory.target() != null
                   && (held == null || heldTicks >= BehaviourMemory.ticks(COMMIT_SECONDS, deltaTime)
                                       && lostInTheCrowd(prey, position, held))) {
            // It slipped away, out of sight or into the school: the chase is over.
            recovery = BehaviourMemory.ticks(BREATHER_SECONDS * appetite(entityId), deltaTime);
        } else if (held != null) {
            target = held;
            if (heldTicks >= BehaviourMemory.ticks(SWITCH_SECONDS, deltaTime) && !chasers.isEmpty()) {
                // Another hunter in full chase: its quarry may now be the better one.
                var other = choose(prey, position, headingX, headingY, headingZ, chasers, held);
                if (other != null && headedFor(chasers, other.position()) > MAKING_FOR
                    && score(prey, other, position, headingX, headingY, headingZ, chasers) + JOIN_MARGIN
                       < score(prey, held, position, headingX, headingY, headingZ, chasers)) {
                    target = other;
                }
            }
        } else {
            target = choose(prey, position, headingX, headingY, headingZ, chasers, held);
        }
        float range = target == null ? Float.MAX_VALUE : position.distance(target.position());
        // A hunter with nowhere to count its stamina has none to spend.
        boolean sprinting = target != null && range < burstRange && perception.hasMemory()
                            && spent + 3 <= 3 * BehaviourMemory.ticks(STAMINA_SECONDS, deltaTime);
        if (target != null) {
            heldTicks = target.id().equals(memory.target()) ? heldTicks + 1 : 1;
            chaseTicks++;
        } else {
            heldTicks = 0;
            chaseTicks = 0;
        }
        spent = sprinting ? spent + 3 : Math.max(0, spent - 1);
        perception.remember(BehaviourMemory.of(target == null ? null : target.id(), heldTicks, spent, recovery,
                                               chaseTicks, energy));
        if (struck != null) {
            perception.intend(new Intent.Strike(struck.id(),
                                                BehaviourMemory.of(struck.id(), memory.held() + 1, spent, 0,
                                                                   memory.chase() + 1, energy)));
        } else if (perception.hasMemory() && energy >= ecology.birthEnergy() && others <= ecology.birthCompany()) {
            perception.intend(new Intent.Birth());
        }
        // Not hunting, whether it is drawing breath, digesting or full. On the tick it strikes it still swims as a hunter:
        // whether it has the prey is settled after every hunter has decided.
        boolean sated = (recovery > 0 && struck == null) || energy >= ecology.satiatedEnergy();

        Vector3f want;
        float wantSpeed;
        float thrust = maxForce * (deltaTime / PreyBehavior.NOMINAL_TICK);
        if (target != null) {
            want = aim(chasers, entityId, position, target);
            wantSpeed = sprinting ? pursuitSpeed : maxSpeed + CHASE_SPEED_FRACTION * (pursuitSpeed - maxSpeed);
            thrust *= CHASE_THRUST;
        } else {
            want = perception.drift(BehaviourMemory.ticks(DRIFT_PERIOD_SECONDS, deltaTime));
            want.scale(SEARCH_DRIFT_WEIGHT);
            want.x += headingX;
            want.y += headingY;
            want.z += headingZ;
            if (!sated) {
                add(want, towardPreyX, towardPreyY, towardPreyZ, PREY_PULL);
                add(want, chaseX, chaseY, chaseZ, CHASER_PULL);
            }
            add(want, packX, packY, packZ, PACK_PULL);
            wantSpeed = sated ? maxSpeed * REST_SPEED_FRACTION : maxSpeed;
        }
        want.x += sepX;
        want.y += sepY;
        want.z += sepZ;

        Steering.avoidWalls(want, position, velocity, worldBounds, WALL_MARGIN);
        // It turns too wide to meet a wall at speed, so it goes no faster than it can still turn in the room it has.
        float inRoom = Math.max(WALL_SPEED_FRACTION * maxSpeed,
                                Steering.roomAhead(position, velocity, worldBounds) * TURN_RATE * WALL_TURN_SHARE);
        if (inRoom < wantSpeed) {
            // And brakes as hard as it chases.
            wantSpeed = inRoom;
            thrust = Math.max(thrust, maxForce * (deltaTime / PreyBehavior.NOMINAL_TICK) * CHASE_THRUST);
        }

        if (speed <= 1e-4f && want.lengthSquared() < 1e-12f) {
            // At rest with nothing to go by: any direction.
            var stream = perception.random();
            want.set(stream.nextFloat() - 0.5f, stream.nextFloat() - 0.5f, stream.nextFloat() - 0.5f);
        }

        return Steering.steer(velocity, want, wantSpeed, TURN_RATE * deltaTime, Steering.turnGain(deltaTime), thrust,
                              pursuitSpeed);
    }

    /** Set in what {@link #company} returns when the company is on all sides. */
    private static final int SURROUNDING = 1 << 16;

    /**
     * The other prey within {@link #COMPANY_RADIUS} of {@code of}: their number, counting no more than
     * {@link #COMPANY_CAP}, with {@link #SURROUNDING} added when they are on all sides of it.
     */
    private static int company(List<EnhancedBubble.EntityRecord> prey, EnhancedBubble.EntityRecord of) {
        var at = of.position();
        float radiusSq = COMPANY_RADIUS * COMPANY_RADIUS;
        float x = 0, y = 0, z = 0;
        int n = 0;
        for (int i = 0, size = prey.size(); i < size && n < COMPANY_CAP; i++) {
            var other = prey.get(i);
            float distSq = at.distanceSquared(other.position());
            if (other != of && distSq < radiusSq && distSq > 0) {
                float k = 1.0f / (float) Math.sqrt(distSq);
                x += (other.position().x - at.x) * k;
                y += (other.position().y - at.y) * k;
                z += (other.position().z - at.z) * k;
                n++;
            }
        }
        boolean surrounding = n >= CONFUSING_CROWD && x * x + y * y + z * z < SURROUNDED * SURROUNDED * n * n;
        return surrounding ? n | SURROUNDING : n;
    }

    /** A target surrounded by others cannot be picked out, unless the hunter is nearly on it. */
    private boolean lostInTheCrowd(List<EnhancedBubble.EntityRecord> prey, Point3f position,
                                   EnhancedBubble.EntityRecord held) {
        return position.distanceSquared(held.position()) > 4 * strikeDistance * strikeDistance
               && (company(prey, held) & SURROUNDING) != 0;
    }

    /**
     * The prey to go after, or {@code null}: of the nearest {@link #CANDIDATES} within the chase range, the one with the
     * least distance after its company, its bearing and other hunters are counted. {@code lost} is not chosen again this
     * tick.
     */
    private EnhancedBubble.EntityRecord choose(List<EnhancedBubble.EntityRecord> prey, Point3f position, float headingX,
                                               float headingY, float headingZ,
                                               List<EnhancedBubble.EntityRecord> chasers,
                                               EnhancedBubble.EntityRecord lost) {
        var candidates = new EnhancedBubble.EntityRecord[CANDIDATES];
        var distances = new float[CANDIDATES];
        int count = 0;
        float reachSq = chaseRange * chaseRange;
        for (int i = 0, n = prey.size(); i < n; i++) {
            var other = prey.get(i);
            float distSq = position.distanceSquared(other.position());
            if (other == lost || distSq >= reachSq || (count == CANDIDATES && distSq >= distances[count - 1])) {
                continue;
            }
            int slot = count < CANDIDATES ? count++ : count - 1;
            while (slot > 0 && distances[slot - 1] > distSq) {
                candidates[slot] = candidates[slot - 1];
                distances[slot] = distances[slot - 1];
                slot--;
            }
            candidates[slot] = other;
            distances[slot] = distSq;
        }
        EnhancedBubble.EntityRecord best = null;
        float least = Float.MAX_VALUE;
        for (int i = 0; i < count; i++) {
            var other = candidates[i];
            float score = score(prey, other, position, headingX, headingY, headingZ, chasers);
            if (score < least) {
                least = score;
                best = other;
            }
        }
        return best;
    }

    /**
     * How a hunter rates {@code of} as quarry, lower the better: its distance, plus its company and more if that
     * company is all round it, less if it is ahead, less if another hunter is swimming at it.
     */
    private static float score(List<EnhancedBubble.EntityRecord> prey, EnhancedBubble.EntityRecord of, Point3f position,
                               float headingX, float headingY, float headingZ,
                               List<EnhancedBubble.EntityRecord> chasers) {
        var at = of.position();
        float dist = position.distance(at);
        var company = company(prey, of);
        float score = dist + COMPANY_PENALTY * (company & (SURROUNDING - 1))
                      + ((company & SURROUNDING) != 0 ? SURROUNDED_PENALTY : 0)
                      - JOIN_BONUS * headedFor(chasers, at);
        if (dist > 0) {
            score -= AHEAD_BONUS * ((at.x - position.x) * headingX + (at.y - position.y) * headingY
                                    + (at.z - position.z) * headingZ) / dist;
        }
        return score;
    }

    /**
     * The unit heading a hunter takes after {@code target}: to where the prey will be when the hunter could reach it,
     * and to the side of that point away from any other hunter making for the same prey, by an offset that shrinks as it
     * closes. So two hunters on one prey come at it from different sides without either being told to.
     */
    private Vector3f aim(List<EnhancedBubble.EntityRecord> chasers, String entityId, Point3f position,
                         EnhancedBubble.EntityRecord target) {
        var at = target.position();
        var theirs = target.velocity();
        float range = position.distance(at);
        float lead = Math.min(MAX_LEAD_SECONDS, range / pursuitSpeed);
        var aim = new Point3f(at.x + theirs.x * lead, at.y + theirs.y * lead, at.z + theirs.z * lead);

        var axis = new Vector3f(at.x - position.x, at.y - position.y, at.z - position.z);
        if (range > 0 && !chasers.isEmpty()) {
            axis.scale(1.0f / range);
            var side = new Vector3f();
            for (int i = 0, n = chasers.size(); i < n; i++) {
                var other = chasers.get(i);
                if (headedFor(other, at) < MAKING_FOR) {
                    continue;
                }
                var from = other.position();
                float x = position.x - from.x, y = position.y - from.y, z = position.z - from.z;
                float along = x * axis.x + y * axis.y + z * axis.z;
                x -= along * axis.x;
                y -= along * axis.y;
                z -= along * axis.z;
                float length = (float) Math.sqrt(x * x + y * y + z * z);
                if (length > 1e-3f) {
                    side.x += x / length;
                    side.y += y / length;
                    side.z += z / length;
                } else {
                    // Dead ahead or astern of the other: neither side is the far one, so the ids settle it.
                    side.add(flankDirection(axis, entityId.compareTo(other.id()) < 0, (float) (Math.PI / 2)));
                }
            }
            float length = side.length();
            if (length > 1e-3f) {
                aim.scaleAdd(Math.min(FLANKING_DISTANCE, 0.5f * range) / length, side, aim);
            }
        }

        var want = new Vector3f(aim.x - position.x, aim.y - position.y, aim.z - position.z);
        float length = want.length();
        if (length > 0) {
            want.scale(1.0f / length);
        }
        return want;
    }

    /**
     * How squarely {@code hunter} is swimming at {@code at}, from 0 to 1. A hunter cannot know what another is after;
     * it can see where it is going.
     */
    private static float headedFor(EnhancedBubble.EntityRecord hunter, Point3f at) {
        var from = hunter.position();
        var v = hunter.velocity();
        float dx = at.x - from.x, dy = at.y - from.y, dz = at.z - from.z;
        float dot = dx * v.x + dy * v.y + dz * v.z;
        if (dot <= 0) {
            return 0;
        }
        float cosSq = dot * dot / ((dx * dx + dy * dy + dz * dz) * v.lengthSquared());
        float fourth = cosSq * cosSq;
        return fourth * fourth;
    }

    /** The most squarely any of {@code chasers} is swimming at {@code at}. */
    private static float headedFor(List<EnhancedBubble.EntityRecord> chasers, Point3f at) {
        float most = 0;
        for (int i = 0, n = chasers.size(); i < n; i++) {
            most = Math.max(most, headedFor(chasers.get(i), at));
        }
        return most;
    }

    /**
     * Compute a unit flanking direction by rotating the (already-normalized)
     * pursuit axis by {@code angleRad} toward a 3D-perpendicular axis.
     * <p>
     * Builds an orthonormal perpendicular {@code perp} to {@code axis} in 3D
     * (axis × ref, ref chosen not parallel to axis), then returns
     * {@code cos(angle)*axis ± sin(angle)*perp}. The result is a unit vector
     * orthogonality-correct in 3D for any axis orientation, including vertical
     * pursuit vectors that the old XZ-only rotation handled incorrectly
     * (Luciferase-0frcy.77). Left/right flankers use opposite signs.
     *
     * @param axis     normalized pursuit axis (leader → prey)
     * @param left     true for the left flanker, false for the right
     * @param angleRad rotation magnitude in radians
     * @return unit flanking direction
     */
    static Vector3f flankDirection(Vector3f axis, boolean left, float angleRad) {
        var ref = Math.abs(axis.y) < 0.99f ? new Vector3f(0f, 1f, 0f) : new Vector3f(1f, 0f, 0f);
        var perp = new Vector3f();
        perp.cross(axis, ref);
        if (perp.length() < 1e-6f) {
            perp.cross(axis, new Vector3f(1f, 0f, 0f));
        }
        perp.normalize();

        float sign = left ? 1f : -1f;
        float cos = (float) StrictMath.cos(angleRad);
        float sin = (float) StrictMath.sin(angleRad) * sign;
        return new Vector3f(
            axis.x * cos + perp.x * sin,
            axis.y * cos + perp.y * sin,
            axis.z * cos + perp.z * sin
        );
    }

    /** Adds the direction of {@code (x, y, z)} to {@code want} at {@code weight}; nothing for a zero sum. */
    private static void add(Vector3f want, float x, float y, float z, float weight) {
        float length = (float) Math.sqrt(x * x + y * y + z * z);
        if (length > 1e-4f) {
            float k = weight / length;
            want.x += x * k;
            want.y += y * k;
            want.z += z * k;
        }
    }

    /**
     * How long this hunter takes to be hungry again, or to get its breath back, as a multiple of the usual time: from a
     * half to one and a half, its own for as long as it lives.
     */
    public static float appetite(String entityId) {
        return 0.5f + Perception.temperament(entityId);
    }

    @Override
    public float getAoiRadius() {
        return aoiRadius;
    }

    /** Pack hunters sense out to their area of interest. */
    @Override
    public float sensingRadius() {
        return aoiRadius;
    }

    @Override
    public float getMaxSpeed() {
        return maxSpeed;
    }

    /**
     * Get pursuit speed (used when hunting).
     */
    public float getPursuitSpeed() {
        return pursuitSpeed;
    }

    /** A hunter this close to its target has struck it. */
    public float getStrikeDistance() {
        return strikeDistance;
    }

    /** A hunter within this of its target sprints. */
    public float getBurstRange() {
        return burstRange;
    }
    /**
     * Get pack formation radius.
     */
    public float getPackRadius() {
        return packRadius;
    }
}
