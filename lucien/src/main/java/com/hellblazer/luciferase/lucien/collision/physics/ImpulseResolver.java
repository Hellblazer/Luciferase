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
    
    private static final float  PENETRATION_SLOP            = 0.01f;
    private static final float  POSITION_CORRECTION_PERCENT = 0.8f;
    /**
     * The most passes over the contacts, in each of the two phases. The passes stop sooner once one finds no point's
     * speed to be changed by more than {@link #SETTLED} of the fastest there was. Some collisions of several contacts do
     * not get there: contacts that hold much the same motion (close together and far from the middle, or on a thin or
     * barely supported shape) trade their impulse by very little a pass. Those are solved all at once, by
     * {@link ContactNewton}, and are left as the last pass had them only where that finds no answer either.
     */
    private static final int    PASSES                      = 256;
    private static final float  SETTLED                     = 1e-5f;
    // solving all at once takes the cube of the points: a manifold has 8 at most, and a longer list is left to the passes
    private static final int    MOST_TOGETHER               = 16;
    // the steps in which friction is brought up to its value, when the points are not solved with all of it at once
    private static final int    RAISED                      = 8;
    /*
     * With friction the contacts of one collision can also send one another round in a circle. Once a pass, past the
     * first few, changes far more than the least any pass has, only part of each step is taken from then on.
     */
    private static final int    CIRCLING_AFTER              = 8;
    private static final float  CIRCLING                    = 1.5f;
    private static final double SHORTENED                   = 0.7;
    private static final double SHORTEST                    = 0.1;
    /*
     * With friction, a collision still not settled this near the end is gone over back and forth for the passes left.
     * Solving all at once starts from where the passes end, and finds an answer from there more often than from where
     * passing always the same way ends. Where no answer is found, the turned passes are what stands: on a long thin body
     * they swing, one pass leaving one end closing and the next the other. Without friction the order is the same to the
     * end.
     */
    private static final int    TURNING_AFTER               = 232;
    
    /**
     * Resolve a collision between two rigid bodies, {@code bodyA} of the first shape of the test and {@code bodyB} of
     * the second. A result built by hand names its normal from {@code bodyA} toward {@code bodyB}.
     */
    public static void resolveCollision(RigidBody bodyA, RigidBody bodyB, CollisionResult collision) {
        resolveCollision(bodyA, bodyB, collision, MOST_TOGETHER);
    }

    /** The same, solving no more than {@code most} points all at once: with none, the passes' answer stands. */
    static void resolveCollision(RigidBody bodyA, RigidBody bodyB, CollisionResult collision, int most) {
        if (!collision.collides) {
            return;
        }
        
        // Skip if both bodies are static/kinematic
        if (movingInverseMass(bodyA) == 0 && movingInverseMass(bodyB) == 0) {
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

        solveTogether(bodyA, bodyB, points, normal, combinedMaterial, most);

        // Position correction to resolve penetration (once, along the contact normal).
        if (collision.penetrationDepth > PENETRATION_SLOP) {
            applyPositionCorrection(bodyA, bodyB, normal, collision.penetrationDepth);
        }
    }
    
    /** A contact and what has been given at it so far. */
    private static final class Contact {
        private final Point3f    point;
        /** What an impulse here, by the normal and the two tangents, does to the velocity of A against B here. */
        private final double[][] response = new double[3][3];
        private float            floor; // the least total impulse along the normal
        private float            pushed;
        private float            first; // friction along the two tangents
        private float            second;

        private Contact(RigidBody bodyA, RigidBody bodyB, Point3f point, Vector3f[] frame) {
            this.point = point;
            for (var body : new RigidBody[] { bodyA, bodyB }) {
                if (movingInverseMass(body) == 0) {
                    continue;
                }
                for (var column = 0; column < 3; column++) {
                    var swing = swing(body, point, frame[column]);
                    for (var row = 0; row < 3; row++) {
                        response[row][column] += swing.dot(frame[row]);
                    }
                }
            }
        }
    }

    /**
     * The impulses of the contacts of one collision, one or several, found by passing over them again and again. One pass
     * is not enough where there are several: what stops one point moves the others, and a body landing level on two
     * points would be left spinning.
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
     * neither is proven. An answer for all the points at once is taken only if it gives no energy.
     * <p>
     * Only the velocity of one body against the other at the contacts comes into any of it.
     */
    private static void solveTogether(RigidBody bodyA, RigidBody bodyB, java.util.List<Point3f> points, Vector3f normal,
                                      PhysicsMaterial material, int most) {
        var frame = frame(normal);
        var count = points.size();
        var contacts = new Contact[count];
        var struck = new float[count]; // the speed each point was closing at to begin with
        var fastest = 0f;
        for (var i = 0; i < count; i++) {
            contacts[i] = new Contact(bodyA, bodyB, points.get(i), frame);
            var velocity = closing(bodyA, bodyB, points.get(i));
            struck[i] = velocity.dot(normal);
            fastest = Math.max(fastest, velocity.length());
        }
        var settled = SETTLED * fastest;
        var struckWith = velocities(bodyA, bodyB, points, frame);
        settle(bodyA, bodyB, contacts, frame, material.friction(), settled, struckWith, most);
        var work = 0f;
        var taken = 0f;
        for (var i = 0; i < count; i++) {
            work += contacts[i].pushed * struck[i];
            taken += contacts[i].pushed * (struck[i] - closing(bodyA, bodyB, contacts[i].point).dot(normal));
        }
        var share = taken > 0 ? Math.max(0, Math.min(material.restitution(), 2 * work / taken - 1)) : 0;
        for (var contact : contacts) {
            var back = share * contact.pushed;
            apply(bodyA, bodyB, contact.point, normal, back);
            contact.pushed += back;
            contact.floor = contact.pushed;
        }
        settle(bodyA, bodyB, contacts, frame, material.friction(), settled, struckWith, most);
    }

    /**
     * Pass over the points until a pass changes next to nothing, or {@link #PASSES} times. It is the total impulse
     * given at a point so far that is held to no less than its floor, never below nothing, so a later pass can take back
     * some of what an earlier one gave. With friction, each point is given in turn what {@link CoulombContact} finds it
     * needs while the others stay as they are. Where the passes run out unsettled, the points are solved all at once.
     */
    private static void settle(RigidBody bodyA, RigidBody bodyB, Contact[] contacts, Vector3f[] frame,
                               float friction, float settled, double[] struckWith, int most) {
        var normal = frame[0];
        var part = 1.0; // of each step that is taken
        var least = Float.MAX_VALUE;
        for (var pass = 0; pass < PASSES; pass++) {
            var changed = 0f; // the most any step of this pass would change a speed
            var back = friction > 0 && pass >= TURNING_AFTER && (pass & 1) != 0;
            for (var n = 0; n < contacts.length; n++) {
                var contact = contacts[back ? contacts.length - 1 - n : n];
                var point = contact.point;
                if (friction <= 0) {
                    var excess = closing(bodyA, bodyB, point).dot(normal);
                    var yielding = give(bodyA, point, normal) + give(bodyB, point, normal);
                    var total = Math.max(contact.floor, contact.pushed + excess / yielding);
                    changed = Math.max(changed, Math.abs(total - contact.pushed) * yielding);
                    apply(bodyA, bodyB, point, normal, total - contact.pushed);
                    contact.pushed = total;
                    continue;
                }
                var velocity = closing(bodyA, bodyB, point);
                var given = new double[] { contact.pushed, contact.first, contact.second };
                var free = new double[3]; // the velocity here with nothing given here
                for (var row = 0; row < 3; row++) {
                    free[row] = velocity.dot(frame[row]);
                    for (var column = 0; column < 3; column++) {
                        free[row] += contact.response[row][column] * given[column];
                    }
                }
                var wanted = CoulombContact.impulse(contact.response, free, contact.floor, friction);
                changed = Math.max(changed, (float) (Math.abs(wanted[0] - given[0]) * contact.response[0][0]));
                changed = Math.max(changed, slid(contact.response, wanted[1] - given[1], wanted[2] - given[2]));

                var push = Math.max(contact.floor, (float) (given[0] + part * (wanted[0] - given[0])));
                var one = (float) (given[1] + part * (wanted[1] - given[1]));
                var two = (float) (given[2] + part * (wanted[2] - given[2]));
                apply(bodyA, bodyB, point, normal, push - contact.pushed);
                var change = new Vector3f(frame[1]);
                change.scale(one - contact.first);
                change.scaleAdd(two - contact.second, frame[2], change);
                apply(bodyA, bodyB, point, change, 1);
                contact.pushed = push;
                contact.first = one;
                contact.second = two;
            }
            if (changed <= settled) {
                return;
            }
            if (friction > 0 && pass >= CIRCLING_AFTER && changed > CIRCLING * least) {
                part = Math.max(SHORTEST, part * SHORTENED);
                least = changed;
            }
            least = Math.min(least, changed);
        }
        if (contacts.length <= most) {
            together(bodyA, bodyB, contacts, frame, friction, settled, struckWith);
        }
    }

    /**
     * Solve the points all at once, and give the bodies what that finds; where it finds nothing to be taken, the passes'
     * answer stands.
     */
    private static void together(RigidBody bodyA, RigidBody bodyB, Contact[] contacts, Vector3f[] frame,
                                 float friction, float settled, double[] struckWith) {
        var each = friction <= 0 ? 1 : 3;
        var unknowns = contacts.length * each;
        var w = new double[unknowns][unknowns];
        for (var from = 0; from < contacts.length; from++) {
            for (var column = 0; column < each; column++) {
                for (var body : new RigidBody[] { bodyA, bodyB }) {
                    if (movingInverseMass(body) == 0) {
                        continue;
                    }
                    var arm = new Vector3f(contacts[from].point);
                    arm.sub(body.getPosition());
                    var turn = new Vector3f();
                    turn.cross(arm, frame[column]);
                    body.getWorldInverseInertiaTensor().transform(turn);
                    for (var to = 0; to < contacts.length; to++) {
                        var reach = new Vector3f(contacts[to].point);
                        reach.sub(body.getPosition());
                        var change = new Vector3f();
                        change.cross(turn, reach);
                        change.scaleAdd(body.getInverseMass(), frame[column], change);
                        for (var row = 0; row < each; row++) {
                            w[to * each + row][from * each + column] += change.dot(frame[row]);
                        }
                    }
                }
            }
        }
        var given = new double[unknowns];
        var floor = new double[contacts.length];
        var free = new double[unknowns];
        var least = new double[unknowns];
        for (var k = 0; k < contacts.length; k++) {
            var contact = contacts[k];
            var velocity = closing(bodyA, bodyB, contact.point);
            floor[k] = contact.floor;
            least[k * each] = contact.floor;
            given[k * each] = contact.pushed;
            if (each == 3) {
                given[k * each + 1] = contact.first;
                given[k * each + 2] = contact.second;
            }
            for (var row = 0; row < each; row++) {
                free[k * each + row] = velocity.dot(frame[row]);
            }
        }
        for (var i = 0; i < unknowns; i++) {
            for (var j = 0; j < unknowns; j++) {
                free[i] += w[i][j] * given[j];
            }
        }
        var found = answer(w, free, floor, friction, given, least, settled, struckWith);
        if (found == null) {
            return;
        }
        for (var k = 0; k < contacts.length; k++) {
            var contact = contacts[k];
            var push = (float) found[k * each];
            apply(bodyA, bodyB, contact.point, frame[0], push - contact.pushed);
            contact.pushed = push;
            if (each == 3) {
                var one = (float) found[k * each + 1];
                var two = (float) found[k * each + 2];
                var change = new Vector3f(frame[1]);
                change.scale(one - contact.first);
                change.scaleAdd(two - contact.second, frame[2], change);
                apply(bodyA, bodyB, contact.point, change, 1);
                contact.first = one;
                contact.second = two;
            }
        }
    }

    /**
     * Impulses at which every point's conditions hold and the bodies are left with no more energy than they were struck
     * with, or null. They are looked for from where the passes left the points, then from the least the points may be
     * given, and then with friction brought up to its value by steps, each answer the start of the next.
     */
    static double[] answer(double[][] w, double[] free, double[] floor, float friction, double[] given,
                                   double[] least, float settled, double[] struckWith) {
        var each = free.length / floor.length;
        for (var start : new double[][] { given, least }) {
            var found = ContactNewton.solve(w, free, floor, friction, start, settled);
            if (found != null && !gains(w, free, found, struckWith, each)) {
                return found;
            }
        }
        if (each == 1) {
            return null;
        }
        double[] found = null;
        var start = least;
        for (var step = 0; step <= RAISED; step++) {
            found = ContactNewton.solve(w, free, floor, friction * (double) step / RAISED, start, settled);
            if (found != null) {
                start = found;
            }
        }
        return found == null || gains(w, free, found, struckWith, each) ? null : found;
    }

    /**
     * Whether these impulses, from the collision's start, leave the velocity of the one body against the other with more
     * energy than it had: the change is each impulse times the mean of the speeds along it before and after, taken off.
     */
    private static boolean gains(double[][] w, double[] free, double[] impulse, double[] struckWith, int each) {
        var change = 0.0;
        var size = 0.0;
        for (var i = 0; i < impulse.length; i++) {
            var left = free[i];
            for (var j = 0; j < impulse.length; j++) {
                left -= w[i][j] * impulse[j];
            }
            var before = struckWith[i / each * 3 + i % each];
            change -= impulse[i] * (before + left) / 2;
            size += Math.abs(impulse[i] * before);
        }
        return change > 1e-6 * size;
    }

    /** The velocity of A against B at each point, along the normal and the two tangents. */
    private static double[] velocities(RigidBody bodyA, RigidBody bodyB, java.util.List<Point3f> points,
                                       Vector3f[] frame) {
        var velocities = new double[points.size() * 3];
        for (var k = 0; k < points.size(); k++) {
            var velocity = closing(bodyA, bodyB, points.get(k));
            for (var row = 0; row < 3; row++) {
                velocities[k * 3 + row] = velocity.dot(frame[row]);
            }
        }
        return velocities;
    }

    /** How much a change of friction by these amounts along the two tangents changes the speed along its own way. */
    private static float slid(double[][] response, double one, double two) {
        var size = Math.hypot(one, two);
        return size == 0 ? 0 : (float) ((response[1][1] * one * one + 2 * response[1][2] * one * two
                                         + response[2][2] * two * two) / size);
    }

    /** The unit normal and two unit tangents across it and each other. */
    private static Vector3f[] frame(Vector3f normal) {
        var first = new Vector3f();
        first.cross(normal, Math.abs(normal.x) < 0.6f ? new Vector3f(1, 0, 0) : new Vector3f(0, 1, 0));
        first.normalize();
        var second = new Vector3f();
        second.cross(normal, first);
        second.normalize();
        return new Vector3f[] { new Vector3f(normal), first, second };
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

    /** How much a unit of impulse along {@code way} at the point changes the speed of this body there along it. */
    private static float give(RigidBody body, Point3f point, Vector3f way) {
        return movingInverseMass(body) == 0 ? 0 : swing(body, point, way).dot(way);
    }

    /** What a unit of impulse along {@code way} at the point does to the velocity of this body there. */
    private static Vector3f swing(RigidBody body, Point3f point, Vector3f way) {
        var arm = new Vector3f(point);
        arm.sub(body.getPosition());
        var turn = new Vector3f();
        turn.cross(arm, way);
        body.getWorldInverseInertiaTensor().transform(turn);
        var swing = new Vector3f();
        swing.cross(turn, arm);
        swing.scaleAdd(body.getInverseMass(), way, swing);
        return swing;
    }

    /** The inverse mass an impulse or a push finds: none for a kinematic body, whatever its mass. */
    private static float movingInverseMass(RigidBody body) {
        return body.isKinematic() ? 0 : body.getInverseMass();
    }

    /**
     * Correct position to resolve penetration. A kinematic body is left where it is.
     */
    private static void applyPositionCorrection(
            RigidBody bodyA, RigidBody bodyB, 
            Vector3f normal, float penetrationDepth) {
        
        var inverseA = movingInverseMass(bodyA);
        var inverseB = movingInverseMass(bodyB);
        float totalInverseMass = inverseA + inverseB;
        if (totalInverseMass == 0) {
            return;
        }
        
        float correctionMagnitude = Math.max(penetrationDepth - PENETRATION_SLOP, 0.0f) 
                                   * POSITION_CORRECTION_PERCENT / totalInverseMass;
        
        var correction = new Vector3f(normal);
        correction.scale(correctionMagnitude);
        
        var posA = bodyA.getPosition();
        var deltaA = new Vector3f(correction);
        deltaA.scale(-inverseA); // Move A backward along normal
        posA.add(deltaA);
        bodyA.setPosition(posA);
        
        var posB = bodyB.getPosition();
        var deltaB = new Vector3f(correction);
        deltaB.scale(inverseB); // Move B forward along normal
        posB.add(deltaB);
        bodyB.setPosition(posB);
    }
}
