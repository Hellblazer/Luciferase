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
import java.util.List;
import java.util.Random;

/**
 * Pack hunting behavior for coordinated predator attacks (Luciferase-rfxk9).
 * <p>
 * A hunter <b>commits to one prey</b> and keeps it in its {@link BehaviourMemory}, so the choice moves with it from
 * bubble to bubble. It takes a prey within the chase range, preferring one near, one ahead of it, a straggler, and,
 * with a pack, one near the pack. It gives a target up only when one of these holds:
 * <ul>
 *   <li><b>lost</b>: the prey is out of the hunter's area of interest;</li>
 *   <li><b>caught</b>: the hunter is within {@link #getStrikeDistance()} of it. Nothing is removed: the hunter
 *       breaks off and rests {@link #STRIKE_REST_TICKS} ticks;</li>
 *   <li><b>tired</b>: it has chased {@link #MAX_CHASE_TICKS} ticks without rest; it breaks off and rests
 *       {@link #REST_TICKS} ticks;</li>
 *   <li><b>a far better one</b>: after {@link #MIN_HOLD_TICKS} ticks, another prey is closer than
 *       {@link #SWITCH_FRACTION} of the target's distance.</li>
 * </ul>
 * A hunter <b>leads</b> its prey, aiming where the prey will be. Hunters within the pack radius of each other work
 * together: the one closest to the target leads and goes straight for the intercept, the others keep to the side
 * they are already on and close in from there. A hunter with no prey meanders and drifts toward its pack.
 * <p>
 * Every change of velocity is bounded by {@link #TURN_RATE} and by the thrust, and a wall turns the hunter before
 * it gets there ({@link Steering}). Prey turn tighter than hunters and sprint faster, and hunters keep a chase up
 * longer than a prey's burst lasts.
 *
 * @author hal.hildebrand
 */
public class PackHuntingBehavior implements EntityBehavior {

    // Default parameters
    private static final float DEFAULT_AOI_RADIUS = 45.0f;
    private static final float DEFAULT_MAX_SPEED = 12.0f;      // Cruising speed
    private static final float DEFAULT_PURSUIT_SPEED = 25.0f;  // Sprint during attack
    private static final float DEFAULT_MAX_FORCE = 0.8f;

    /**
     * Fixed seed used by the no-arg constructor so that callers that do not supply a
     * {@link Random} still get fully reproducible, deterministic behaviour.
     * Documented here so that any regression in wander output can be traced back to
     * this constant.
     */
    static final long DEFAULT_SEED = 0L;

    /** The fastest a hunter turns, in radians per second: wider turns than its prey. */
    public static final float TURN_RATE = 2.4f;

    /** Thrust in a chase, as a multiple of the cruising thrust. */
    public static final float CHASE_THRUST = 2.0f;

    /** Ticks a hunter holds a target before it will trade it for a much closer one. */
    public static final int MIN_HOLD_TICKS = 30;

    /** A prey closer than this fraction of the target's distance is worth trading for. */
    public static final float SWITCH_FRACTION = 0.4f;

    /** Ticks of chasing after which a hunter is spent. */
    public static final int MAX_CHASE_TICKS = 160;

    /** Ticks a spent hunter rests. */
    public static final int REST_TICKS = 100;

    /** Ticks a hunter rests after a strike. */
    public static final int STRIKE_REST_TICKS = 80;

    /**
     * Pack formation radius (fraction of AOI).
     * Predators within this distance coordinate as a pack.
     */
    private static final float PACK_RADIUS_FACTOR = 0.4f;

    /** A new target must be this close (fraction of AOI); a target already held is kept out to the whole AOI. */
    private static final float CHASE_RANGE_FACTOR = 0.95f;

    /** A hunter this close to its target (fraction of AOI) has struck. */
    private static final float STRIKE_FACTOR = 0.09f;

    /** The furthest a flanker stands off to its side (fraction of AOI). */
    private static final float FLANKING_DISTANCE_FACTOR = 0.25f;

    /**
     * Separation distance from pack members (fraction of AOI).
     */
    private static final float SEPARATION_RADIUS_FACTOR = 0.25f;

    /** The fraction of a chase after which a tiring hunter starts to slow. */
    private static final float TIRING_FROM = 0.75f;

    /** Speed of a resting hunter, as a fraction of its cruising speed. */
    private static final float REST_SPEED_FRACTION = 0.7f;

    /** The furthest ahead, in seconds, a hunter aims. */
    private static final float MAX_LEAD_SECONDS = 1.0f;

    /** Ticks over which a hunter's idle meander changes. */
    private static final int DRIFT_PERIOD_TICKS = 60;

    /** Distance from a wall at which a hunter starts to turn away. */
    private static final float WALL_MARGIN = 80.0f;

    // How a candidate prey is scored, in world units: less is better
    private static final float AHEAD_BONUS = 8.0f;
    private static final float STRAGGLER_BONUS = 0.35f;
    private static final float PACK_DISTANCE_WEIGHT = 0.5f;

    private final float aoiRadius;
    private final float maxSpeed;
    private final float pursuitSpeed;
    private final float maxForce;
    private final float packRadius;
    private final float chaseRange;
    private final float strikeDistance;
    private final float separationRadius;
    private final float flankingDistance;
    private final WorldBounds worldBounds;
    private final Random random;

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
        this.strikeDistance = aoiRadius * STRIKE_FACTOR;
        this.separationRadius = aoiRadius * SEPARATION_RADIUS_FACTOR;
        this.flankingDistance = aoiRadius * FLANKING_DISTANCE_FACTOR;
        this.worldBounds = worldBounds;
        this.random = random;
    }

    /**
     * The five-argument path: the bubble's own entities, drawing from this behaviour's own {@link Random}, as it
     * always did. The demo calls the perception overload instead.
     */
    @Override
    public Vector3f computeVelocity(String entityId, Point3f position, Vector3f velocity,
                                    EnhancedBubble bubble, float deltaTime) {
        return computeVelocity(Perception.ownBubble(bubble, entityId, position, sensingRadius(), random), velocity,
                               deltaTime);
    }

    @Override
    public Vector3f computeVelocity(Perception perception, Vector3f velocity, float deltaTime) {
        var entityId = perception.entityId();
        var position = perception.position();
        var memory = perception.memory();

        // Everything within the area of interest, in id order: a sum over it and a tie within it do not depend on
        // the store. A hunter has to see all of it, or a target in a thick school would drop out of sight.
        var neighbors = perception.withinRadius(aoiRadius);

        float packX = 0, packY = 0, packZ = 0;
        float sepX = 0, sepY = 0, sepZ = 0;
        float preyX = 0, preyY = 0, preyZ = 0;
        int pack = 0, prey = 0;
        float nearestSq = Float.MAX_VALUE;
        EnhancedBubble.EntityRecord nearest = null;
        EnhancedBubble.EntityRecord held = null;
        for (int i = 0, n = neighbors.size(); i < n; i++) {
            var other = neighbors.get(i);
            var content = other.content();
            var at = other.position();
            if (content == EntityType.PREY) {
                prey++;
                preyX += at.x;
                preyY += at.y;
                preyZ += at.z;
                float distSq = position.distanceSquared(at);
                if (distSq < nearestSq) {
                    nearestSq = distSq;
                    nearest = other;
                }
                if (memory.target() != null && memory.target().equals(other.id())) {
                    held = other;
                }
            } else if (content == EntityType.PREDATOR && !other.id().equals(entityId)) {
                float dx = position.x - at.x, dy = position.y - at.y, dz = position.z - at.z;
                float distSq = dx * dx + dy * dy + dz * dz;
                if (distSq < packRadius * packRadius) {
                    pack++;
                    packX += at.x;
                    packY += at.y;
                    packZ += at.z;
                    if (distSq > 0 && distSq < separationRadius * separationRadius) {
                        float dist = (float) Math.sqrt(distSq);
                        float push = (separationRadius - dist) / (separationRadius * dist);
                        sepX += dx * push;
                        sepY += dy * push;
                        sepZ += dz * push;
                    }
                }
            }
        }
        if (pack > 0) {
            packX /= pack;
            packY /= pack;
            packZ /= pack;
        }

        float speed = velocity.length();
        float headingX = 0, headingY = 0, headingZ = 0;
        if (speed > 1e-4f) {
            headingX = velocity.x / speed;
            headingY = velocity.y / speed;
            headingZ = velocity.z / speed;
        }

        // Which prey, if any.
        int effort = memory.effort();
        int recovery = memory.recovery();
        int heldTicks = memory.held();
        EnhancedBubble.EntityRecord target = null;
        if (recovery > 0) {
            recovery--;
        } else if (effort >= MAX_CHASE_TICKS) {
            recovery = REST_TICKS;
            effort = 0;
        } else if (held != null && position.distanceSquared(held.position()) < strikeDistance * strikeDistance) {
            recovery = STRIKE_REST_TICKS;
            effort = 0;
        } else {
            if (held != null) {
                target = held;
                float heldSq = position.distanceSquared(held.position());
                if (heldTicks >= MIN_HOLD_TICKS && nearest != held
                    && nearestSq < SWITCH_FRACTION * SWITCH_FRACTION * heldSq) {
                    target = nearest;
                }
            } else if (prey > 0) {
                preyX /= prey;
                preyY /= prey;
                preyZ /= prey;
                float best = Float.MAX_VALUE;
                for (int i = 0, n = neighbors.size(); i < n; i++) {
                    var other = neighbors.get(i);
                    if (other.content() != EntityType.PREY) {
                        continue;
                    }
                    var at = other.position();
                    float dist = position.distance(at);
                    if (dist >= chaseRange) {
                        continue;
                    }
                    float score = dist - STRAGGLER_BONUS * distance(at, preyX, preyY, preyZ);
                    if (dist > 0) {
                        score -= AHEAD_BONUS * ((at.x - position.x) * headingX + (at.y - position.y) * headingY
                                                + (at.z - position.z) * headingZ) / dist;
                    }
                    if (pack > 0) {
                        score += PACK_DISTANCE_WEIGHT * distance(at, packX, packY, packZ);
                    }
                    if (score < best) {
                        best = score;
                        target = other;
                    }
                }
            }
        }
        if (target != null) {
            heldTicks = target.id().equals(memory.target()) ? heldTicks + 1 : 1;
            effort++;
        } else {
            heldTicks = 0;
            effort = Math.max(0, effort - 1);
        }
        perception.remember(BehaviourMemory.of(target == null ? null : target.id(), heldTicks, effort, recovery));

        var want = new Vector3f();
        float wantSpeed;
        float thrust = maxForce * (deltaTime / PreyBehavior.NOMINAL_TICK);
        if (target != null) {
            want = aim(neighbors, entityId, position, target, pack);
            want.scale(3.0f);
            wantSpeed = pursuitSpeed;
            float spent = (effort - TIRING_FROM * MAX_CHASE_TICKS) / ((1.0f - TIRING_FROM) * MAX_CHASE_TICKS);
            if (spent > 0) {
                wantSpeed -= Math.min(1.0f, spent) * (pursuitSpeed - maxSpeed);
            }
            thrust *= CHASE_THRUST;
        } else {
            want = perception.drift(DRIFT_PERIOD_TICKS);
            want.scale(recovery > 0 ? 0.3f : 0.6f);
            want.x += headingX;
            want.y += headingY;
            want.z += headingZ;
            if (pack > 0) {
                float k = 0.5f / packRadius;
                want.x += (packX - position.x) * k;
                want.y += (packY - position.y) * k;
                want.z += (packZ - position.z) * k;
            }
            wantSpeed = recovery > 0 ? maxSpeed * REST_SPEED_FRACTION : maxSpeed;
        }
        want.x += sepX;
        want.y += sepY;
        want.z += sepZ;

        Steering.avoidWalls(want, position, velocity, worldBounds, WALL_MARGIN);

        if (speed <= 1e-4f && want.lengthSquared() < 1e-12f) {
            // At rest with nothing to go by: any direction.
            var stream = perception.random();
            want.set(stream.nextFloat() - 0.5f, stream.nextFloat() - 0.5f, stream.nextFloat() - 0.5f);
        }

        return Steering.steer(velocity, want, wantSpeed, (float) StrictMath.tan(TURN_RATE * deltaTime), thrust,
                              pursuitSpeed);
    }

    /**
     * The unit heading a hunter takes after {@code target}: to where the prey will be when the hunter could reach it.
     * A hunter that is not the closest of its pack to the target aims to the side of that point it is already on, by
     * an offset that shrinks as it closes, so the pack comes in from several sides and still arrives.
     */
    private Vector3f aim(List<EnhancedBubble.EntityRecord> neighbors, String entityId, Point3f position,
                         EnhancedBubble.EntityRecord target, int pack) {
        var at = target.position();
        var theirs = target.velocity();
        float range = position.distance(at);
        float lead = Math.min(MAX_LEAD_SECONDS, range / pursuitSpeed);
        float aimX = at.x + theirs.x * lead;
        float aimY = at.y + theirs.y * lead;
        float aimZ = at.z + theirs.z * lead;

        if (pack > 0) {
            // The leader is the member closest to the target; an exact tie goes to the lower id, so two hunters at
            // the same distance cannot each rank the other as leader.
            float best = position.distanceSquared(at);
            String leaderId = entityId;
            Point3f leader = null;
            for (int i = 0, n = neighbors.size(); i < n; i++) {
                var other = neighbors.get(i);
                if (other.content() != EntityType.PREDATOR || other.id().equals(entityId)
                    || position.distanceSquared(other.position()) >= packRadius * packRadius) {
                    continue;
                }
                float theirRange = other.position().distanceSquared(at);
                if (theirRange < best || (theirRange == best && other.id().compareTo(leaderId) < 0)) {
                    best = theirRange;
                    leaderId = other.id();
                    leader = other.position();
                }
            }
            if (leader != null) {
                var axis = new Vector3f(at.x - leader.x, at.y - leader.y, at.z - leader.z);
                if (axis.lengthSquared() > 0) {
                    axis.normalize();
                    // This hunter's side of the leader's line of attack.
                    var side = new Vector3f(position.x - leader.x, position.y - leader.y, position.z - leader.z);
                    float along = side.dot(axis);
                    side.x -= axis.x * along;
                    side.y -= axis.y * along;
                    side.z -= axis.z * along;
                    if (side.lengthSquared() > 1e-6f) {
                        side.normalize();
                    } else {
                        side = flankDirection(axis, true, (float) (Math.PI / 2));
                    }
                    float offset = Math.min(flankingDistance, 0.5f * range);
                    aimX += side.x * offset;
                    aimY += side.y * offset;
                    aimZ += side.z * offset;
                }
            }
        }

        var want = new Vector3f(aimX - position.x, aimY - position.y, aimZ - position.z);
        float length = want.length();
        if (length > 0) {
            want.scale(1.0f / length);
        }
        return want;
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

    private static float distance(Point3f a, float x, float y, float z) {
        float dx = a.x - x, dy = a.y - y, dz = a.z - z;
        return (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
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

    /**
     * Get pack formation radius.
     */
    public float getPackRadius() {
        return packRadius;
    }
}
