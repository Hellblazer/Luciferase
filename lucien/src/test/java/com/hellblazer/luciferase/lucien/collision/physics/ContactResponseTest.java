// SPDX-License-Identifier: AGPL-3.0-or-later
package com.hellblazer.luciferase.lucien.collision.physics;

import com.hellblazer.luciferase.lucien.collision.BoxShape;
import com.hellblazer.luciferase.lucien.collision.CapsuleShape;
import com.hellblazer.luciferase.lucien.collision.CollisionShape.CollisionResult;
import com.hellblazer.luciferase.lucien.collision.OrientedBoxShape;
import com.hellblazer.luciferase.lucien.collision.physics.constraints.ContactConstraint;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import javax.vecmath.AxisAngle4f;
import javax.vecmath.Matrix3f;
import javax.vecmath.Point3f;
import javax.vecmath.Quat4f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * How bodies answer their contacts: only their velocity against one another comes into it, a turned body turns about its
 * turned inertia, a kinematic body stays where it is put, and a capsule lying on a floor comes to rest.
 *
 * @author hal.hildebrand
 */
@Timeout(60)
class ContactResponseTest {

    private static final Vector3f SHIFT    = new Vector3f(3, 7, -5);
    private static final float[]  BOUNCES  = { 0, 0.5f, 0.8f, 1 };
    private static final Point3f  FLOOR_AT = new Point3f(0, -1, 0);

    /** A tilted box striking a floor by one corner, as the detector finds it. */
    private record Strike(Matrix3f inertia, Point3f at, Vector3f velocity, Vector3f spin, CollisionResult contacts) {
    }

    private static float between(Random random, float low, float high) {
        return low + random.nextFloat() * (high - low);
    }

    private static Vector3f vector(Random random, float x, float y, float z) {
        return new Vector3f(between(random, -x, x), between(random, -y, y), between(random, -z, z));
    }

    private static RigidBody body(Strike strike, PhysicsMaterial material, Vector3f shift) {
        var body = new RigidBody(1, strike.inertia());
        body.setPosition(strike.at());
        var velocity = new Vector3f(strike.velocity());
        velocity.add(shift);
        body.setLinearVelocity(velocity);
        body.setAngularVelocity(strike.spin());
        body.setMaterial(material);
        return body;
    }

    private static RigidBody floor(PhysicsMaterial material, Vector3f velocity) {
        var floor = RigidBody.createStatic();
        floor.setPosition(FLOOR_AT);
        floor.setLinearVelocity(velocity);
        floor.setMaterial(material);
        return floor;
    }

    /** Corners of tilted boxes going into a floor: the first {@code count} of seed 41. */
    private static List<Strike> corners(int count) {
        var floor = new BoxShape(new Point3f(FLOOR_AT), new Vector3f(20, 1, 20));
        var random = new Random(41);
        var strikes = new ArrayList<Strike>();
        for (var i = 0; i < 8 * count && strikes.size() < count; i++) {
            var half = new Vector3f(between(random, 0.2f, 1.5f), between(random, 0.2f, 1.5f),
                                    between(random, 0.2f, 1.5f));
            var turn = new Matrix3f();
            turn.set(new AxisAngle4f(between(random, -1, 1), between(random, -1, 1), between(random, -1, 1),
                                     between(random, -1.2f, 1.2f)));
            var reach = Math.abs(turn.m10) * half.x + Math.abs(turn.m11) * half.y + Math.abs(turn.m12) * half.z;
            var at = new Point3f(0, reach - between(random, 0.005f, 0.04f), 0);
            var velocity = new Vector3f(between(random, -2, 2), between(random, -3, 0.5f), between(random, -2, 2));
            var spin = vector(random, 4, 4, 4);
            var struck = new OrientedBoxShape(at, half, turn).collidesWith(floor);
            if (!struck.collides || struck.contactManifold.size() > 1) {
                continue;
            }
            var strike = new Strike(InertiaTensor.box(1, half), at, velocity, spin, struck);
            if (body(strike, PhysicsMaterial.DEFAULT, new Vector3f()).getVelocityAtPoint(struck.contactPoint)
                                                                     .dot(struck.normalFromFirst()) > 0) {
                strikes.add(strike);
            }
        }
        assertEquals(count, strikes.size());
        return strikes;
    }

    /** Level boxes, some long and thin, going into a floor, met at several points. */
    private static List<Strike> faces() {
        var floor = new BoxShape(new Point3f(FLOOR_AT), new Vector3f(20, 1, 20));
        var random = new Random(5);
        var strikes = new ArrayList<Strike>();
        for (var i = 0; i < 200; i++) {
            var half = i % 2 == 0 ? new Vector3f(between(random, 0.2f, 1.5f), between(random, 0.2f, 1.5f),
                                                 between(random, 0.2f, 1.5f))
                                  : new Vector3f(between(random, 1, 2), between(random, 0.05f, 0.2f),
                                                 between(random, 0.05f, 0.2f));
            var turn = new Matrix3f();
            turn.rotY(between(random, -3, 3));
            var at = new Point3f(0, half.y - between(random, 0.002f, 0.02f), 0);
            var velocity = new Vector3f(between(random, -2, 2), between(random, -3, -0.5f), between(random, -2, 2));
            var contacts = new OrientedBoxShape(at, half, turn).collidesWith(floor);
            if (contacts.collides && contacts.contactManifold.size() > 1) {
                strikes.add(new Strike(InertiaTensor.box(1, half), at, velocity, vector(random, 4, 4, 4), contacts));
            }
        }
        assertTrue(strikes.size() > 150, "strikes: " + strikes.size());
        return strikes;
    }

    /**
     * Resolve each strike as it is and with one velocity added to the body and the floor, and list those where a contact
     * is left with another velocity of the one against the other.
     */
    private static List<String> changedByMovingBoth(List<Strike> strikes) {
        var changed = new ArrayList<String>();
        var worst = 0f;
        for (var i = 0; i < strikes.size(); i++) {
            var strike = strikes.get(i);
            for (var friction : new float[] { 0.5f, 1.5f }) {
                for (var bounce : BOUNCES) {
                    var material = new PhysicsMaterial(friction, bounce, 1000f);
                    var still = body(strike, material, new Vector3f());
                    ImpulseResolver.resolveCollision(still, floor(material, new Vector3f()), strike.contacts());
                    var moving = body(strike, material, SHIFT);
                    ImpulseResolver.resolveCollision(moving, floor(material, SHIFT), strike.contacts());
                    var apart = 0f;
                    for (var point : strike.contacts().contactManifold) {
                        var difference = moving.getVelocityAtPoint(point);
                        difference.sub(SHIFT);
                        difference.sub(still.getVelocityAtPoint(point));
                        apart = Math.max(apart, difference.length());
                    }
                    worst = Math.max(worst, apart);
                    if (apart > 2e-3f) {
                        changed.add("strike " + i + ", friction " + friction + ", restitution " + bounce + ": " + apart);
                    }
                }
            }
        }
        if (!changed.isEmpty()) {
            changed.addFirst("worst " + worst);
        }
        return changed;
    }

    @Test
    void addingOneVelocityToBothBodiesChangesNothingAtASingleContact() {
        // the passes that never came to an answer were about one corner strike in two thousand
        var changed = changedByMovingBoth(corners(2500));
        assertEquals(0, changed.size(),
                     () -> changed.size() - 1 + " changed: " + changed.subList(0, Math.min(6, changed.size())));
    }

    @Test
    void addingOneVelocityToBothBodiesChangesNothingAtSeveralContacts() {
        var changed = changedByMovingBoth(faces());
        assertEquals(0, changed.size(),
                     () -> changed.size() - 1 + " changed: " + changed.subList(0, Math.min(6, changed.size())));
    }

    @Test
    void aCornerStrikeWithMuchFrictionIsStoppedAndGivesNoEnergy() {
        var wrong = new ArrayList<String>();
        var strikes = corners(500);
        for (var i = 0; i < strikes.size(); i++) {
            var strike = strikes.get(i);
            var point = strike.contacts().contactPoint;
            var normal = strike.contacts().normalFromFirst();
            for (var friction : new float[] { 0.5f, 1.5f }) {
                for (var bounce : BOUNCES) {
                    var material = new PhysicsMaterial(friction, bounce, 1000f);
                    var box = body(strike, material, new Vector3f());
                    var before = energy(box);
                    ImpulseResolver.resolveCollision(box, floor(material, new Vector3f()), strike.contacts());
                    var closing = box.getVelocityAtPoint(point).dot(normal);
                    if (closing > 0.01f || energy(box) > before + 1e-4 * Math.max(before, 0.1)) {
                        wrong.add("corner " + i + ", friction " + friction + ", restitution " + bounce + ": closing "
                                  + closing + ", energy " + energy(box) + " from " + before);
                    }
                }
            }
        }
        assertEquals(0, wrong.size(), () -> wrong.size() + " wrong: " + wrong.subList(0, Math.min(5, wrong.size())));
    }

    /**
     * Two and four places on a flat face under a body of any inertia, with much friction. Some of these passes do not
     * settle, and stopped where they were, gone over always the same way, they left a point closing three times as often.
     * The bound says that the passes turn and not from which pass: turning from any pass up to 248 meets it.
     */
    @Test
    void severalContactsWithMuchFrictionAreSeldomLeftClosingAndGiveNoEnergy() {
        var random = new Random(808);
        var closing = 0;
        var gained = new ArrayList<String>();
        for (var i = 0; i < 5000; i++) {
            var points = new ArrayList<Point3f>();
            for (var k = i % 3 == 0 ? 2 : 4; k > 0; k--) {
                points.add(new Point3f(between(random, -1, 1), 0, between(random, -1, 1)));
            }
            var inertia = new Matrix3f(between(random, 0.05f, 1), 0, 0, 0, between(random, 0.05f, 1), 0, 0, 0,
                                       between(random, 0.05f, 1));
            var at = new Point3f(between(random, -0.3f, 0.3f), between(random, 0.1f, 1.5f),
                                 between(random, -0.3f, 0.3f));
            var velocity = new Vector3f(between(random, -3, 3), between(random, -3, -0.5f), between(random, -3, 3));
            var strike = new Strike(inertia, at, velocity, vector(random, 4, 4, 4),
                                    CollisionResult.collision(points.getFirst(), new Vector3f(0, -1, 0), 0.005f,
                                                              points));
            for (var friction : new float[] { 3, 5 }) {
                for (var bounce : new float[] { 0, 0.8f, 1 }) {
                    var material = new PhysicsMaterial(friction, bounce, 1000f);
                    var body = body(strike, material, new Vector3f());
                    var before = energy(body);
                    ImpulseResolver.resolveCollision(body, floor(material, new Vector3f()), strike.contacts());
                    if (points.stream().anyMatch(
                    p -> body.getVelocityAtPoint(p).dot(strike.contacts().normalFromFirst()) > 0.02f)) {
                        closing++;
                    }
                    if (energy(body) > before + 1e-4 * Math.max(before, 0.1)) {
                        gained.add("strike " + i + ", friction " + friction + ", restitution " + bounce + ": "
                                   + energy(body) + " from " + before);
                    }
                }
            }
        }
        var left = closing;
        assertTrue(gained.isEmpty() && left < 60,
                   () -> left + " left closing, " + gained.size() + " gained: "
                         + gained.subList(0, Math.min(3, gained.size())));
    }

    private static double energy(RigidBody body) {
        var velocity = body.getLinearVelocity();
        var spin = body.getAngularVelocity();
        var turned = new Vector3f();
        body.getInertiaTensor().transform(spin, turned); // the body's own frame: none of these is turned
        return 0.5 * body.getMass() * velocity.lengthSquared() + 0.5 * spin.dot(turned);
    }

    /** Inertia 1, 4 and 9 about the body's x, y and z, turned a quarter about z: 4, 1 and 9 about the world's. */
    @Test
    void aTurnedBodyTurnsAboutItsTurnedInertia() {
        var inertia = new Matrix3f(1, 0, 0, 0, 4, 0, 0, 0, 9);
        var quarter = new Quat4f(0, 0, (float) Math.sin(Math.PI / 4), (float) Math.cos(Math.PI / 4));

        // an impulse along y at (1, 0, 1) turns about x and z
        var body = new RigidBody(1, inertia);
        body.setOrientation(quarter);
        body.applyImpulse(new Vector3f(0, 1, 0), new Point3f(1, 0, 1));
        assertVector(new Vector3f(-0.25f, 0, 1 / 9f), body.getAngularVelocity(), "after an impulse");

        // a contact there: the push that stops the point is 2 / (1 + 1/4 + 1/9)
        var material = new PhysicsMaterial(0, 0, 1000f);
        var struck = new RigidBody(1, inertia);
        struck.setOrientation(quarter);
        struck.setLinearVelocity(new Vector3f(0, -2, 0));
        struck.setMaterial(material);
        var support = RigidBody.createStatic();
        support.setMaterial(material);
        var point = new Point3f(1, 0, 1);
        ImpulseResolver.resolveCollision(struck, support,
                                         new CollisionResult(true, point, new Vector3f(0, -1, 0), 0.005f));
        var push = 2 / (1 + 0.25f + 1 / 9f);
        assertVector(new Vector3f(-0.25f * push, 0, push / 9), struck.getAngularVelocity(), "after a contact");
        assertEquals(0, struck.getVelocityAtPoint(point).y, 1e-5f);

        // a contact constraint weighs and applies its impulse with the same turned inertia
        var constrained = new RigidBody(1, inertia);
        constrained.setOrientation(quarter);
        constrained.setLinearVelocity(new Vector3f(0, -2, 0));
        var constraint = new ContactConstraint(constrained, RigidBody.createStatic(), point, new Vector3f(0, 1, 0), 0);
        constraint.prepare(1 / 60f);
        constraint.solve();
        assertVector(new Vector3f(-0.25f * push, 0, push / 9), constrained.getAngularVelocity(), "after a constraint");

        // turning the body again turns the inertia with it
        body.setAngularVelocity(new Vector3f());
        body.setOrientation(new Quat4f(0, 0, 0, 1));
        body.applyImpulse(new Vector3f(0, 1, 0), new Point3f(1, 0, 1));
        assertVector(new Vector3f(-1, 0, 1 / 9f), body.getAngularVelocity(), "turned back");
    }

    private static void assertVector(Vector3f expected, Vector3f actual, String what) {
        assertTrue(expected.epsilonEquals(actual, 1e-5f), what + ": " + actual + " not " + expected);
    }

    @Test
    void aKinematicBodyWithAMassIsNotMovedOutOfAPenetration() {
        var inertia = new Matrix3f();
        inertia.setIdentity();
        var moving = new RigidBody(10, inertia);
        var placed = new RigidBody(10, inertia);
        placed.setKinematic(true);
        placed.setPosition(new Point3f(0, -1, 0));

        ImpulseResolver.resolveCollision(moving, placed, new CollisionResult(true, new Point3f(), new Vector3f(0, -1, 0),
                                                                             0.51f));

        assertEquals(new Point3f(0, -1, 0), placed.getPosition());
        assertEquals(0.4f, moving.getPosition().y, 1e-6f); // all of 0.8 of what is past the slop of 0.01

        // whichever way round the two are named
        moving.setPosition(new Point3f());
        ImpulseResolver.resolveCollision(placed, moving, new CollisionResult(true, new Point3f(), new Vector3f(0, 1, 0),
                                                                             0.51f));
        assertEquals(new Point3f(0, -1, 0), placed.getPosition());
        assertEquals(0.4f, moving.getPosition().y, 1e-6f);
    }

    /**
     * A capsule let fall a little off level, by gravity and the resolver alone. Held at one end at a time it goes on
     * rocking from end to end. It is dropped along x, its inertia given that way, so that it is hardly turned at all.
     */
    @Test
    void aCapsuleDroppedAllButLevelComesToRest() {
        var restless = new ArrayList<String>();
        var floor = new BoxShape(new Point3f(FLOOR_AT), new Vector3f(20, 1, 20));
        var material = new PhysicsMaterial(0.5f, 0, 1000f);
        float radius = 0.5f, length = 4, mass = 10;
        var round = 0.5f * mass * radius * radius;
        var across = mass / 12 * (3 * radius * radius + length * length);
        var inertia = new Matrix3f(round, 0, 0, 0, across, 0, 0, 0, across); // the capsule's length along x
        for (var tilt : new float[] { 1e-5f, 1e-3f, 0.01f, 0.05f }) {
            var body = new RigidBody(mass, inertia);
            body.setMaterial(material);
            body.setPosition(new Point3f(0, radius + 0.3f + length / 2 * (float) Math.sin(tilt), 0));
            var orientation = new Quat4f();
            orientation.set(new AxisAngle4f(0, 0, 1, tilt));
            body.setOrientation(orientation);
            var ground = floor(material, new Vector3f());
            var energy = 0.0;
            for (var step = 0; step < 480; step++) {
                body.applyForce(new Vector3f(0, -9.81f * mass, 0));
                body.integrate(1 / 120f);
                var half = new Vector3f(length / 2, 0, 0);
                var turned = new Matrix3f();
                turned.set(body.getOrientation());
                turned.transform(half);
                var from = body.getPosition();
                from.sub(half);
                var to = body.getPosition();
                to.add(half);
                var contacts = new CapsuleShape(from, to, radius).collidesWith(floor);
                if (contacts.collides) {
                    ImpulseResolver.resolveCollision(body, ground, contacts);
                }
                if (step >= 360) {
                    var spin = body.getAngularVelocity();
                    // the energy of the spin about the capsule's own axes
                    var back = new Matrix3f();
                    back.set(body.getOrientation());
                    back.transpose();
                    back.transform(spin);
                    var momentum = new Vector3f();
                    inertia.transform(spin, momentum);
                    energy = Math.max(energy, 0.5 * mass * body.getLinearVelocity().lengthSquared()
                                              + 0.5 * spin.dot(momentum));
                }
            }
            if (energy > 1e-3) {
                restless.add("tilt " + tilt + ": " + energy + " J after three seconds");
            }
        }
        assertEquals(List.of(), restless);
    }
}
