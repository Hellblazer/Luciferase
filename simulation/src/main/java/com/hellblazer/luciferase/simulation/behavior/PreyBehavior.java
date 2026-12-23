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
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Prey behavior: a schooling fish in the manner of Couzin, with flight from hunters (Luciferase-rfxk9).
 * <p>
 * Every tick a prey adds up a wanted heading from what it senses, and {@link Steering} bends its velocity toward it:
 * no faster than {@link #TURN_RATE} and no faster a change of speed than its thrust, so a heading never snaps. It
 * attends to the nearest {@link DemoScale#NEIGHBOURS} prey only, in three zones measured in body lengths
 * ({@link DemoScale}), none wider than it senses:
 * <ul>
 *   <li><b>Repulsion</b> inside {@link #getSeparationRadius()} comes before anything else: while any neighbour is that
 *       close the prey only makes room, turning aside and speeding up or slowing down, the harder the closer.</li>
 *   <li><b>Alignment</b> with the headings and speed of the neighbours further out.</li>
 *   <li><b>Attraction</b> toward the furthest.</li>
 *   <li><b>Flight</b> from hunters it can see, graded by how near they are: far off it turns to keep its distance and
 *       stays with the school; near, it turns hard, partly away and partly aside from the line the hunter is swimming,
 *       so a school opens around it. A frightened prey draws closer to its neighbours, so an attacked school tightens.</li>
 *   <li><b>Startle burst</b>: a hunter close and closing sets off a sprint of {@link #BURST_TICKS} ticks, after which
 *       the prey tires for {@link #BURST_RECOVERY_TICKS} ticks.</li>
 *   <li><b>Alarm</b>: a prey that sees a neighbour within {@link #getAlarmRadius()} faster than
 *       {@link #getAlarmSpeed()} bursts too and takes that neighbour's heading, so a startle runs through a school as a
 *       wave. No prey that is not bursting wants to go that fast, and one that has burst cannot again until it has
 *       recovered, so a wave dies out.</li>
 *   <li><b>Struck</b>: a hunter within {@link #getStruckRadius()} flings it into a fresh burst whether or not it has
 *       recovered.</li>
 *   <li><b>Walls</b> turn it away before it reaches them, and it slows to a speed it can turn at.</li>
 * </ul>
 * The burst is the only thing a prey remembers ({@link BehaviourMemory}). A prey whose perception has no memory
 * starts none, since nothing would end it.
 *
 * @author hal.hildebrand
 */
public class PreyBehavior implements EntityBehavior {

    // Default parameters
    private static final float DEFAULT_AOI_RADIUS = 35.0f;
    private static final float DEFAULT_MAX_SPEED = 18.0f;      // Cruising
    private static final float DEFAULT_PANIC_SPEED = 25.0f;    // Startle burst
    private static final float DEFAULT_MAX_FORCE = 0.6f;

    /** The tick the maximum force is given for: a force of 0.6 is a change of 0.6 units per second every 50 ms. */
    static final float NOMINAL_TICK = 0.05f;

    /** The fastest a prey turns, in radians per second: far tighter than a hunter, which is how it gets away. */
    public static final float TURN_RATE = 4.5f;

    /** Thrust of a startle burst, as a multiple of the cruising thrust. */
    public static final float BURST_THRUST = 6.0f;

    /** Ticks a startle burst lasts. */
    public static final int BURST_TICKS = 30;

    /** Ticks after a burst before a prey can burst again. */
    public static final int BURST_RECOVERY_TICKS = 100;

    /** A hunter this close and closing sets off a burst (and no more than this fraction of what the prey senses). */
    private static final float STARTLE_RADIUS = 2.5f * DemoScale.BL;
    private static final float STARTLE_FRACTION = 0.5f;

    /** A hunter closing faster than this fraction of the prey's cruise is coming for it. */
    private static final float CLOSING_FRACTION = 0.8f;

    /** A hunter closer than this has struck; more than the hunter's own strike distance. */
    private static final float STRUCK_RADIUS = 1.0f * DemoScale.BL;
    private static final float STRUCK_FRACTION = 0.35f;

    /** A neighbour within this and faster than the alarm speed passes its alarm on. */
    private static final float ALARM_RADIUS = 1.5f * DemoScale.BL;

    /** How far up from cruise to sprint a neighbour must be to read as alarmed. */
    private static final float ALARM_SPEED_FRACTION = 0.6f;

    /** How far up from cruise to sprint a prey that is not bursting ever wants to go; below the alarm speed. */
    private static final float CALM_SPEED_FRACTION = 0.4f;

    /** How much heavier an alarmed neighbour's heading counts. */
    private static final float ALARM_ALIGNMENT = 3.0f;

    /** How much of the repulsion radius a frightened prey gives up, and how much more it wants to close up. */
    private static final float COMPRESSION = 0.3f;
    private static final float CROWDING_GAIN = 2.0f;

    /**
     * Predator detection radius (fraction of AOI): what the prey senses.
     */
    private static final float PREDATOR_DETECTION_FACTOR = 1.2f;

    /** The slowest a prey swims, as a fraction of its cruising speed. */
    private static final float MIN_SPEED_FRACTION = 0.4f;

    /** Ticks over which a prey's idle meander changes. */
    private static final int DRIFT_PERIOD_TICKS = 40;

    /** Seconds ahead a predator is looked for when fleeing from it. */
    private static final float PREDATOR_LEAD_SECONDS = 0.3f;

    /** Distance from a wall at which a prey starts to turn away. */
    private static final float WALL_MARGIN = 80.0f;

    /** Facing a wall, a prey swims no faster than covers its room in {@code 1 / (TURN_RATE * WALL_TURN_SHARE)} seconds. */
    private static final float WALL_TURN_SHARE = 0.6f;

    // Weights of the wanted heading; the constructor's weights scale the school's and the flight's
    private static final float HEADING_WEIGHT = 1.0f;
    private static final float DRIFT_WEIGHT = 0.05f;
    private static final float REPULSION_GAIN = 3.0f;
    private static final float REPULSION_PRECEDENCE = 3.0f;
    /** A neighbour inside this fraction of the repulsion radius is an intrusion. */
    private static final float INTRUSION = 0.75f;
    private static final float SPEED_MATCHING = 0.3f;
    private static final float ALIGNMENT_GAIN = 1.5f;
    private static final float ATTRACTION_GAIN = 0.8f;
    private static final float FLEE_FAR = 0.15f;
    private static final float FLEE_NEAR = 2.0f;
    private static final float PARTING_WEIGHT = 1.0f;

    // Behavior weights
    private final float separationWeight;
    private final float alignmentWeight;
    private final float cohesionWeight;
    private final float fleeWeight;

    private final float aoiRadius;
    private final float maxSpeed;
    private final float panicSpeed;
    private final float maxForce;
    private final float repulsionRadius;
    private final float alignmentRadius;
    private final float attractionRadius;
    private final float predatorDetectionRadius;
    private final float startleRadius;
    private final float alarmRadius;
    private final float struckRadius;
    private final float alarmSpeed;
    private final WorldBounds worldBounds;
    private final Random random;

    // Double-buffered velocity cache for alignment. Both maps live behind a single volatile
    // reference so the tick-boundary swap is one atomic write — no aliasing window where
    // previous and current transiently point at the same map (Luciferase-0frcy.2).
    private record VelocityBuffers(Map<String, Vector3f> previous, Map<String, Vector3f> current) {}

    private volatile VelocityBuffers buffers =
        new VelocityBuffers(new ConcurrentHashMap<>(), new ConcurrentHashMap<>());

    /**
     * Create prey behavior with default parameters.
     *
     * @deprecated Uses an unseeded {@link Random}; simulation results are not reproducible
     *             across runs. Use the constructor that accepts an explicit {@code Random}
     *             with a seed for deterministic / replayable behavior.
     */
    @Deprecated(since = "0.0.5")
    public PreyBehavior() {
        this(DEFAULT_AOI_RADIUS, DEFAULT_MAX_SPEED, DEFAULT_PANIC_SPEED, DEFAULT_MAX_FORCE,
             1.5f, 1.0f, 1.0f, 3.0f, WorldBounds.DEFAULT, new Random());
    }

    /**
     * Create prey behavior with custom parameters.
     *
     * @param aoiRadius        Area of interest radius
     * @param maxSpeed         Maximum cruising speed
     * @param panicSpeed       Maximum speed when fleeing
     * @param maxForce         Largest change of speed per 50 ms tick while cruising
     * @param separationWeight Weight for separation from other prey
     * @param alignmentWeight  Weight for alignment with other prey
     * @param cohesionWeight   Weight for cohesion with other prey
     * @param fleeWeight       Weight for fleeing from predators (should be highest)
     * @param worldBounds      World boundary configuration
     * @param random           Random number generator
     */
    public PreyBehavior(float aoiRadius, float maxSpeed, float panicSpeed, float maxForce,
                        float separationWeight, float alignmentWeight, float cohesionWeight,
                        float fleeWeight, WorldBounds worldBounds, Random random) {
        if (aoiRadius <= 0) throw new IllegalArgumentException("AOI radius must be positive");
        if (maxSpeed <= 0) throw new IllegalArgumentException("Max speed must be positive");
        if (panicSpeed < maxSpeed) throw new IllegalArgumentException("Panic speed must be >= max speed");
        if (maxForce <= 0) throw new IllegalArgumentException("Max force must be positive");
        if (worldBounds == null) throw new IllegalArgumentException("World bounds cannot be null");
        if (random == null) throw new IllegalArgumentException("Random cannot be null");

        this.aoiRadius = aoiRadius;
        this.maxSpeed = maxSpeed;
        this.panicSpeed = panicSpeed;
        this.maxForce = maxForce;
        this.separationWeight = separationWeight;
        this.alignmentWeight = alignmentWeight;
        this.cohesionWeight = cohesionWeight;
        this.fleeWeight = fleeWeight;
        this.predatorDetectionRadius = aoiRadius * PREDATOR_DETECTION_FACTOR;
        this.repulsionRadius = Math.min(DemoScale.REPULSION, predatorDetectionRadius);
        this.alignmentRadius = Math.min(DemoScale.ALIGNMENT, predatorDetectionRadius);
        this.attractionRadius = Math.min(DemoScale.ATTRACTION, predatorDetectionRadius);
        this.startleRadius = Math.min(STARTLE_RADIUS, STARTLE_FRACTION * predatorDetectionRadius);
        this.alarmRadius = Math.min(ALARM_RADIUS, predatorDetectionRadius);
        this.struckRadius = Math.min(STRUCK_RADIUS, STRUCK_FRACTION * predatorDetectionRadius);
        this.alarmSpeed = maxSpeed + ALARM_SPEED_FRACTION * (panicSpeed - maxSpeed);
        this.worldBounds = worldBounds;
        this.random = random;
    }

    /**
     * Swap velocity buffers at tick start. Only the five-argument path uses them: a perception over a snapshot
     * ({@link Perception#sensesRecordVelocities()}) reads neighbour velocities from the snapshot's records and
     * writes no cache, so the demo, which does that, does not call this.
     */
    public void swapVelocityBuffers() {
        var completed = buffers.current();
        buffers = new VelocityBuffers(completed, new ConcurrentHashMap<>());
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

    @Override
    public Vector3f computeVelocity(Perception perception, Vector3f velocity, float deltaTime) {
        var entityId = perception.entityId();
        var position = perception.position();

        // The five-argument path keeps its own velocity cache for the next tick's alignment. A perception over a
        // snapshot carries every neighbour's velocity in its record, so that path writes nothing and reads no cache.
        boolean fromRecords = perception.sensesRecordVelocities();
        if (!fromRecords) {
            buffers.current().put(entityId, new Vector3f(velocity));
        }

        // Everything sensed, in id order: every sum below runs in an order that does not depend on the store.
        var neighbors = perception.withinRadius(predatorDetectionRadius);

        float attractionSq = attractionRadius * attractionRadius;
        float sensingSq = predatorDetectionRadius * predatorDetectionRadius;
        var nearest = new EnhancedBubble.EntityRecord[DemoScale.NEIGHBOURS];
        var nearestSq = new float[DemoScale.NEIGHBOURS];
        int count = 0;

        float fleeX = 0, fleeY = 0, fleeZ = 0, threat = 0;
        float predatorSq = Float.MAX_VALUE;
        boolean hunted = false;

        for (int i = 0, n = neighbors.size(); i < n; i++) {
            var other = neighbors.get(i);
            var content = other.content();
            var at = other.position();
            float dx = position.x - at.x;
            float dy = position.y - at.y;
            float dz = position.z - at.z;
            float distSq = dx * dx + dy * dy + dz * dz;
            if (content == EntityType.PREY) {
                if (distSq >= attractionSq || other.id().equals(entityId)
                    || (count == nearest.length && distSq >= nearestSq[count - 1])) {
                    continue;
                }
                // Kept nearest first; at an equal distance the lower id, which came first, stays ahead.
                int slot = count < nearest.length ? count++ : count - 1;
                while (slot > 0 && nearestSq[slot - 1] > distSq) {
                    nearest[slot] = nearest[slot - 1];
                    nearestSq[slot] = nearestSq[slot - 1];
                    slot--;
                }
                nearest[slot] = other;
                nearestSq[slot] = distSq;
            } else if (content == EntityType.PREDATOR && distSq < sensingSq) {
                predatorSq = Math.min(predatorSq, distSq);
                var theirs = other.velocity();
                float dist = (float) Math.sqrt(distSq);
                if (dist < startleRadius && dist > 0
                    && (theirs.x * dx + theirs.y * dy + theirs.z * dz) / dist > CLOSING_FRACTION * maxSpeed) {
                    hunted = true;
                }
                // Away from where the predator is about to be, more urgently the closer it is now.
                float ax = dx - theirs.x * PREDATOR_LEAD_SECONDS;
                float ay = dy - theirs.y * PREDATOR_LEAD_SECONDS;
                float az = dz - theirs.z * PREDATOR_LEAD_SECONDS;
                float away = (float) Math.sqrt(ax * ax + ay * ay + az * az);
                if (away > 1e-4f) {
                    float urgency = 1.0f - dist / predatorDetectionRadius;
                    float magnitude = FLEE_FAR * urgency + FLEE_NEAR * urgency * urgency * urgency;
                    float weight = magnitude / away;
                    fleeX += ax * weight;
                    fleeY += ay * weight;
                    fleeZ += az * weight;
                    // And aside: the part of where it stands that lies across the predator's course.
                    float courseSq = theirs.x * theirs.x + theirs.y * theirs.y + theirs.z * theirs.z;
                    if (courseSq > 1e-4f) {
                        float along = (dx * theirs.x + dy * theirs.y + dz * theirs.z) / courseSq;
                        float px = dx - theirs.x * along, py = dy - theirs.y * along, pz = dz - theirs.z * along;
                        float across = (float) Math.sqrt(px * px + py * py + pz * pz);
                        if (across > 1e-4f) {
                            float aside = PARTING_WEIGHT * magnitude * urgency / across;
                            fleeX += px * aside;
                            fleeY += py * aside;
                            fleeZ += pz * aside;
                        }
                    }
                    threat = Math.max(threat, urgency);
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

        // The three zones. A frightened prey lets its neighbours closer.
        float repulsion = repulsionRadius * (1.0f - COMPRESSION * threat);
        float alarmSq = alarmRadius * alarmRadius;
        float alarmSpeedSq = alarmSpeed * alarmSpeed;
        boolean alarmed = false;
        float sepX = 0, sepY = 0, sepZ = 0;
        float aliX = 0, aliY = 0, aliZ = 0, aliSpeed = 0, aliWeight = 0;
        float pressure = 0, intrusion = 0;
        float attX = 0, attY = 0, attZ = 0;
        for (int i = 0; i < count; i++) {
            var other = nearest[i];
            var at = other.position();
            float distSq = nearestSq[i];
            if (distSq <= 0) {
                continue;
            }
            float dist = (float) Math.sqrt(distSq);
            // From a snapshot: the velocity the neighbour had when the tick began. Otherwise the one cached last tick.
            var theirs = fromRecords ? other.velocity() : buffers.previous().get(other.id());
            float theirSpeedSq = theirs == null ? 0 : theirs.lengthSquared();
            boolean fast = distSq < alarmSq && theirSpeedSq > alarmSpeedSq;
            alarmed |= fast;
            if (dist < repulsion) {
                // The unit direction away, weighted by radius over distance less one: nothing at the radius, one at
                // half of it, without limit at contact.
                float push = (repulsion - dist) / (dist * dist);
                pressure += repulsion / dist - 1.0f;
                intrusion += Math.max(0.0f, INTRUSION * repulsion / dist - 1.0f);
                sepX += (position.x - at.x) * push;
                sepY += (position.y - at.y) * push;
                sepZ += (position.z - at.z) * push;
            }
            if (theirSpeedSq > 1e-6f && (dist < alignmentRadius || fast)) {
                float weight = fast ? ALARM_ALIGNMENT : 1.0f;
                float k = weight / (float) Math.sqrt(theirSpeedSq);
                aliX += theirs.x * k;
                aliY += theirs.y * k;
                aliZ += theirs.z * k;
                aliSpeed += (float) Math.sqrt(theirSpeedSq) * weight;
                aliWeight += weight;
            }
            if (dist < repulsion) {
                continue;
            }
            if (dist >= alignmentRadius) {
                attX += (at.x - position.x) / dist;
                attY += (at.y - position.y) / dist;
                attZ += (at.z - position.z) / dist;
            } else if (dist > repulsion) {
                // Inside the alignment zone a weaker pull closes the gaps, stronger in a frightened school.
                float k = threat * (dist - repulsion) / (alignmentRadius * dist);
                attX += (at.x - position.x) * k;
                attY += (at.y - position.y) * k;
                attZ += (at.z - position.z) * k;
            }
        }

        var want = perception.drift(DRIFT_PERIOD_TICKS);
        want.scale(DRIFT_WEIGHT);
        want.x += headingX * HEADING_WEIGHT;
        want.y += headingY * HEADING_WEIGHT;
        want.z += headingZ * HEADING_WEIGHT;

        float wantSpeed = maxSpeed;
        // Making room comes first: as a neighbour comes well inside the radius the school's other urges, and flight with
        // them, give way. Nothing changes at any one distance.
        float social = Math.max(0.0f, 1.0f - REPULSION_PRECEDENCE * intrusion);
        float fleeGain = fleeWeight * (0.3f + 0.7f * social);
        float separationLength = (float) Math.sqrt(sepX * sepX + sepY * sepY + sepZ * sepZ);
        if (separationLength > 1e-6f) {
            float k = separationWeight * REPULSION_GAIN * Math.min(1.0f, pressure) / separationLength;
            want.x += sepX * k;
            want.y += sepY * k;
            want.z += sepZ * k;
            // A push from behind speeds it up, one from ahead slows it: turning alone cannot open that gap.
            float along = (sepX * headingX + sepY * headingY + sepZ * headingZ) / separationLength;
            wantSpeed += 0.4f * maxSpeed * Math.min(1.0f, pressure) * along;
        }
        if (aliWeight > 0) {
            // The mean of the unit headings: long when the neighbours agree, short when they do not.
            float k = social * alignmentWeight * ALIGNMENT_GAIN / aliWeight;
            want.x += aliX * k;
            want.y += aliY * k;
            want.z += aliZ * k;
            wantSpeed += SPEED_MATCHING * (aliSpeed / aliWeight - maxSpeed);
        }
        float attraction = (float) Math.sqrt(attX * attX + attY * attY + attZ * attZ);
        if (attraction > 1e-6f) {
            float k = social * cohesionWeight * ATTRACTION_GAIN * (1.0f + CROWDING_GAIN * threat)
                      * Math.min(1.0f, attraction) / attraction;
            want.x += attX * k;
            want.y += attY * k;
            want.z += attZ * k;
            // A straggler puts on speed to catch the school up.
            wantSpeed += 0.3f * maxSpeed * (attX * headingX + attY * headingY + attZ * headingZ) / attraction;
        }
        want.x += fleeX * fleeGain;
        want.y += fleeY * fleeGain;
        want.z += fleeZ * fleeGain;
        wantSpeed += (panicSpeed - maxSpeed) * CALM_SPEED_FRACTION * threat;

        boolean struck = predatorSq < struckRadius * struckRadius;
        var memory = perception.memory();
        int burst = memory.effort();
        int recovery = memory.recovery();
        // Nothing starts a burst that a later tick could not end.
        if (perception.hasMemory()) {
            if (struck) {
                burst = BURST_TICKS;
                recovery = 0;
            } else if (burst == 0 && recovery == 0 && (hunted || alarmed)) {
                burst = BURST_TICKS;
            }
        }
        float thrust = maxForce * (deltaTime / NOMINAL_TICK);
        if (burst > 0) {
            wantSpeed = panicSpeed;
            // A prey that has just been struck is flung: nothing limits how fast it gets up to speed.
            thrust = struck ? panicSpeed : thrust * BURST_THRUST;
            burst--;
            recovery = burst == 0 ? BURST_RECOVERY_TICKS : 0;
        } else {
            wantSpeed = Math.min(wantSpeed, maxSpeed + CALM_SPEED_FRACTION * (panicSpeed - maxSpeed));
            if (recovery > 0) {
                recovery--;
            }
        }
        perception.remember(BehaviourMemory.of(null, 0, burst, recovery));

        Steering.avoidWalls(want, position, velocity, worldBounds, WALL_MARGIN);
        // At a burst it turns too wide to meet a wall, so facing one it goes no faster than it can still turn in the
        // room it has, and brakes as hard as it bursts.
        float inRoom = Steering.roomAhead(position, velocity, worldBounds) * TURN_RATE * WALL_TURN_SHARE;
        if (inRoom < wantSpeed) {
            wantSpeed = inRoom;
            thrust = Math.max(thrust, maxForce * (deltaTime / NOMINAL_TICK) * BURST_THRUST);
        }
        wantSpeed = Math.max(MIN_SPEED_FRACTION * maxSpeed, Math.min(panicSpeed, wantSpeed));

        if (speed <= 1e-4f && want.lengthSquared() < 1e-12f) {
            // At rest with nothing to go by: any direction.
            var stream = perception.random();
            want.set(stream.nextFloat() - 0.5f, stream.nextFloat() - 0.5f, stream.nextFloat() - 0.5f);
        }

        return Steering.steer(velocity, want, wantSpeed, TURN_RATE * deltaTime, thrust, panicSpeed);
    }

    @Override
    public float getAoiRadius() {
        return aoiRadius;
    }

    /** Prey closer than this push each other apart. */
    public float getSeparationRadius() {
        return repulsionRadius;
    }

    /** A predator closer than this and closing on the prey sets off a startle burst. */
    public float getStartleRadius() {
        return startleRadius;
    }

    /** A neighbour within this and faster than {@link #getAlarmSpeed()} sets off a burst. */
    public float getAlarmRadius() {
        return alarmRadius;
    }

    /** The speed above which a neighbour reads as alarmed. */
    public float getAlarmSpeed() {
        return alarmSpeed;
    }

    /** A predator closer than this sets off a fresh burst even in a prey that has not recovered. */
    public float getStruckRadius() {
        return struckRadius;
    }

    /**
     * How far from a wall of the world a prey cruising straight at it starts to turn away: the margin, or a fifth of a
     * narrow world, plus the distance it looks ahead.
     */
    public float wallZone() {
        return Math.min(WALL_MARGIN, (worldBounds.max() - worldBounds.min()) * Steering.MARGIN_WORLD_FRACTION)
               + Steering.WALL_LOOK_AHEAD * maxSpeed;
    }

    /** The radius prey query with: {@code 1.2 x aoi} (42 for an area of interest of 35), not the area of interest. */
    @Override
    public float sensingRadius() {
        return predatorDetectionRadius;
    }

    @Override
    public float getMaxSpeed() {
        return maxSpeed;
    }

    /**
     * Get panic speed (used when fleeing).
     */
    public float getPanicSpeed() {
        return panicSpeed;
    }

    /**
     * Clear velocity caches.
     */
    public void clearCache() {
        var snapshot = buffers;
        snapshot.previous().clear();
        snapshot.current().clear();
    }
}
