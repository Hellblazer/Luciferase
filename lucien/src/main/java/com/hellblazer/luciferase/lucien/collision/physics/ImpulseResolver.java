/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 */
package com.hellblazer.luciferase.lucien.collision.physics;

import com.hellblazer.luciferase.lucien.collision.CollisionShape.CollisionResult;
import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;

/**
 * Resolves collisions using impulse-based methods.
 * Implements conservation of momentum and energy for realistic physics.
 *
 * @author hal.hildebrand
 */
public class ImpulseResolver {
    
    private static final float PENETRATION_SLOP = 0.01f;
    private static final float POSITION_CORRECTION_PERCENT = 0.8f;
    /**
     * The most passes over the contacts, in each of the two phases. The passes stop sooner once one changes the speed of
     * no point by more than {@link #SETTLED} of the fastest there was. Some collisions do not get there, and are left as
     * the last pass had them: contacts that hold much the same motion (close together and far from the middle, or on a
     * thin or barely supported shape) trade their impulse by very little a pass, and friction can work one contact
     * against another, or against the normal at its own.
     */
    private static final int   PASSES                      = 256;
    private static final float SETTLED                     = 1e-5f;
    
    /**
     * Resolve a collision between two rigid bodies, {@code bodyA} of the first shape of the test and {@code bodyB} of
     * the second. A result built by hand names its normal from {@code bodyA} toward {@code bodyB}.
     */
    public static void resolveCollision(RigidBody bodyA, RigidBody bodyB, CollisionResult collision) {
        if (!collision.collides) {
            return;
        }
        
        // Skip if both bodies are static/kinematic
        if ((bodyA.isKinematic() || bodyA.getInverseMass() == 0) && 
            (bodyB.isKinematic() || bodyB.getInverseMass() == 0)) {
            return;
        }
        
        // Combine materials
        var combinedMaterial = PhysicsMaterial.combine(bodyA.getMaterial(), bodyB.getMaterial());

        // The impulse is applied at the points of the contact manifold, so that the angular arms are those of the true
        // contact polygon (Luciferase-nm9dj/zz8xp). Falls back to the single contactPoint when no manifold is present.
        var points = (collision.contactManifold != null && !collision.contactManifold.isEmpty())
                     ? collision.contactManifold
                     : java.util.List.of(collision.contactPoint);

        // From A to B, whichever way the pair's contact normal points: the velocity of A against B along it is positive
        // while the two close on each other
        var normal = collision.normalFromFirst();

        solveTogether(bodyA, bodyB, points, normal, combinedMaterial);

        // Position correction to resolve penetration (once, along the contact normal).
        if (collision.penetrationDepth > PENETRATION_SLOP) {
            applyPositionCorrection(bodyA, bodyB, normal, collision.penetrationDepth);
        }
    }
    
    /**
     * The impulses of the contacts of one collision, one or several, found by passing over them again and again. One pass
     * is not enough: what stops one point moves the others, and a body landing level on two points would be left
     * spinning; and at a point off the middle, friction moves the point along the normal.
     * <p>
     * Restitution is Poisson's: the points are first stopped, then each gives back the restitution's share of the impulse
     * that took, and they are passed over again with that sum the least it may be. Asking each point to leave at its own
     * speed times the restitution instead makes energy, because a point that was leaving already would have to be stopped.
     * <p>
     * The share given back is the restitution, cut down where the first passes did not settle so that it gives no energy.
     * With W the sum of each point's impulse times the speed it was closing at to begin with, and S the sum of each
     * impulse times how much of that speed is gone, stopping and then giving back e of the impulses changes the energy,
     * without friction, by (1 + e) / 2 * ((1 + e) S - 2 W): not upward while e is at most 2 W / S - 1. Settled passes
     * have S equal to W and give back all of the restitution. The passes after it only take energy out. With friction
     * neither is proven.
     */
    private static void solveTogether(RigidBody bodyA, RigidBody bodyB, java.util.List<Point3f> points, Vector3f normal,
                                      PhysicsMaterial material) {
        var count = points.size();
        var floor = new float[count]; // the least total impulse along the normal at each point
        var pushed = new float[count];
        var struck = new float[count]; // the speed each point was closing at to begin with
        var held = new Vector3f[count];
        var fastest = 0f;
        for (var i = 0; i < count; i++) {
            held[i] = new Vector3f();
            var velocity = closing(bodyA, bodyB, points.get(i));
            struck[i] = velocity.dot(normal);
            fastest = Math.max(fastest, velocity.length());
        }
        var settled = SETTLED * fastest;
        settle(bodyA, bodyB, points, normal, material.friction(), floor, pushed, held, settled);
        var work = 0f;
        var taken = 0f;
        for (var i = 0; i < count; i++) {
            work += pushed[i] * struck[i];
            taken += pushed[i] * (struck[i] - closing(bodyA, bodyB, points.get(i)).dot(normal));
        }
        var share = taken > 0 ? Math.max(0, Math.min(material.restitution(), 2 * work / taken - 1)) : 0;
        for (var i = 0; i < count; i++) {
            var back = share * pushed[i];
            apply(bodyA, bodyB, points.get(i), normal, back);
            pushed[i] += back;
            floor[i] = pushed[i];
        }
        settle(bodyA, bodyB, points, normal, material.friction(), floor, pushed, held, settled);
    }

    /**
     * Pass over the points until a pass changes next to nothing, or {@link #PASSES} times. It is the total impulse
     * given at a point so far that is held to no less than its floor, never below nothing, so a later pass can take back
     * some of what an earlier one gave. Friction is held the same way, within its coefficient of the normal impulse at
     * its point.
     */
    private static void settle(RigidBody bodyA, RigidBody bodyB, java.util.List<Point3f> points, Vector3f normal,
                               float coefficient, float[] floor, float[] pushed, Vector3f[] held,
                               float settled) {
        for (var pass = 0; pass < PASSES; pass++) {
            var changed = 0f; // the most any impulse of this pass changed a speed
            for (var i = 0; i < points.size(); i++) {
                var point = points.get(i);
                var excess = closing(bodyA, bodyB, point).dot(normal);
                var yielding = give(bodyA, bodyB, point, normal);
                var total = Math.max(floor[i], pushed[i] + excess / yielding);
                changed = Math.max(changed, Math.abs(total - pushed[i]) * yielding);
                apply(bodyA, bodyB, point, normal, total - pushed[i]);
                pushed[i] = total;

                var sliding = closing(bodyA, bodyB, point);
                var into = new Vector3f(normal);
                into.scale(sliding.dot(normal));
                sliding.sub(into);
                var speed = sliding.length();
                var friction = new Vector3f(held[i]);
                if (speed > 0) {
                    sliding.scale(1 / speed);
                    friction.scaleAdd(speed / give(bodyA, bodyB, point, sliding), sliding, friction);
                }
                var limit = coefficient * pushed[i];
                var size = friction.length();
                if (size > limit) {
                    friction.scale(limit / size);
                }
                var change = new Vector3f(friction);
                change.sub(held[i]);
                var strength = change.length();
                if (strength > 0) {
                    change.scale(1 / strength);
                    changed = Math.max(changed, strength * give(bodyA, bodyB, point, change));
                    apply(bodyA, bodyB, point, change, strength);
                }
                held[i] = friction;
            }
            if (changed <= settled) {
                return;
            }
        }
    }

    /** The velocity of A against B at the point. */
    private static Vector3f closing(RigidBody bodyA, RigidBody bodyB, Point3f point) {
        var velocity = bodyA.getVelocityAtPoint(point);
        velocity.sub(bodyB.getVelocityAtPoint(point));
        return velocity;
    }

    /** Against A and along B, {@code magnitude} of impulse along the unit vector {@code way} at the point. */
    private static void apply(RigidBody bodyA, RigidBody bodyB, Point3f point, Vector3f way, float magnitude) {
        var impulse = new Vector3f(way);
        impulse.scale(-magnitude);
        bodyA.applyImpulse(impulse, point);
        impulse.negate();
        bodyB.applyImpulse(impulse, point);
    }

    /** How much a unit of impulse along {@code way} at the point changes the speed of A against B along it. */
    private static float give(RigidBody bodyA, RigidBody bodyB, Point3f point, Vector3f way) {
        return give(bodyA, point, way) + give(bodyB, point, way);
    }

    private static float give(RigidBody body, Point3f point, Vector3f way) {
        if (body.isKinematic() || body.getInverseMass() == 0) {
            return 0; // no impulse moves it
        }
        var arm = new Vector3f(point);
        arm.sub(body.getPosition());
        var turn = new Vector3f();
        turn.cross(arm, way);
        body.getInverseInertiaTensor().transform(turn);
        var swing = new Vector3f();
        swing.cross(turn, arm);
        return body.getInverseMass() + swing.dot(way);
    }

    /**
     * Correct position to resolve penetration.
     */
    private static void applyPositionCorrection(
            RigidBody bodyA, RigidBody bodyB, 
            Vector3f normal, float penetrationDepth) {
        
        float totalInverseMass = bodyA.getInverseMass() + bodyB.getInverseMass();
        if (totalInverseMass == 0) {
            return;
        }
        
        float correctionMagnitude = Math.max(penetrationDepth - PENETRATION_SLOP, 0.0f) 
                                   * POSITION_CORRECTION_PERCENT / totalInverseMass;
        
        var correction = new Vector3f(normal);
        correction.scale(correctionMagnitude);
        
        var posA = bodyA.getPosition();
        var deltaA = new Vector3f(correction);
        deltaA.scale(-bodyA.getInverseMass()); // Move A backward along normal
        posA.add(deltaA);
        bodyA.setPosition(posA);
        
        var posB = bodyB.getPosition();
        var deltaB = new Vector3f(correction);
        deltaB.scale(bodyB.getInverseMass()); // Move B forward along normal
        posB.add(deltaB);
        bodyB.setPosition(posB);
    }
}