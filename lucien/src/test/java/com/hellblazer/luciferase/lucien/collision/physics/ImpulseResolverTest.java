/**
 * Copyright (C) 2025 Hal Hildebrand. All rights reserved.
 */
package com.hellblazer.luciferase.lucien.collision.physics;

import com.hellblazer.luciferase.lucien.collision.BoxShape;
import com.hellblazer.luciferase.lucien.collision.CapsuleShape;
import com.hellblazer.luciferase.lucien.collision.CollisionShape.CollisionResult;
import com.hellblazer.luciferase.lucien.collision.CollisionShape;
import com.hellblazer.luciferase.lucien.collision.ConvexHullShape;
import com.hellblazer.luciferase.lucien.collision.HeightmapShape;
import com.hellblazer.luciferase.lucien.collision.MeshShape;
import com.hellblazer.luciferase.lucien.collision.OrientedBoxShape;
import com.hellblazer.luciferase.lucien.collision.SphereShape;
import com.hellblazer.luciferase.lucien.collision.TriangleMeshData;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.vecmath.AxisAngle4f;
import javax.vecmath.Matrix3f;
import javax.vecmath.Point3f;
import javax.vecmath.Vector3f;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for impulse-based collision resolution.
 *
 * @author hal.hildebrand
 */
public class ImpulseResolverTest {
    
    private RigidBody bodyA;
    private RigidBody bodyB;
    
    @BeforeEach
    void setUp() {
        var inertia = InertiaTensor.sphere(10.0f, 1.0f);
        bodyA = new RigidBody(10.0f, inertia);
        bodyB = new RigidBody(10.0f, inertia);
    }
    
    @Test
    void testHeadOnCollision() {
        // Two bodies moving toward each other
        bodyA.setPosition(new Point3f(-1, 0, 0));
        bodyA.setLinearVelocity(new Vector3f(10, 0, 0));
        
        bodyB.setPosition(new Point3f(1, 0, 0));
        bodyB.setLinearVelocity(new Vector3f(-10, 0, 0));
        
        // Perfect elastic collision (restitution = 1)
        bodyA.setMaterial(new PhysicsMaterial(0.5f, 1.0f, 1000f));
        bodyB.setMaterial(new PhysicsMaterial(0.5f, 1.0f, 1000f));
        
        var collision = new CollisionResult(
            true,
            new Point3f(0, 0, 0),
            new Vector3f(1, 0, 0), // Normal points from A to B
            0.1f
        );
        
        ImpulseResolver.resolveCollision(bodyA, bodyB, collision);
        
        // Bodies should bounce off each other
        var velA = bodyA.getLinearVelocity();
        var velB = bodyB.getLinearVelocity();
        
        // Bodies should have separated (velocities should have changed)
        assertTrue(velA.x < 10.0f); // A was moving right, should slow/reverse
        assertTrue(velB.x > -10.0f); // B was moving left, should slow/reverse
    }
    
    @Test
    void testInelasticCollision() {
        // Two bodies, one moving
        bodyA.setPosition(new Point3f(-1, 0, 0));
        bodyA.setLinearVelocity(new Vector3f(10, 0, 0));
        
        bodyB.setPosition(new Point3f(1, 0, 0));
        bodyB.setLinearVelocity(new Vector3f(0, 0, 0));
        
        // Perfectly inelastic (restitution = 0)
        bodyA.setMaterial(new PhysicsMaterial(0.5f, 0.0f, 1000f));
        bodyB.setMaterial(new PhysicsMaterial(0.5f, 0.0f, 1000f));
        
        var collision = new CollisionResult(
            true,
            new Point3f(0, 0, 0),
            new Vector3f(1, 0, 0),
            0.1f
        );
        
        ImpulseResolver.resolveCollision(bodyA, bodyB, collision);
        
        // Bodies should stick together (same velocity)
        var velA = bodyA.getLinearVelocity();
        var velB = bodyB.getLinearVelocity();
        
        // With zero restitution, relative velocity should be zero
        // Both bodies should be moving in same direction
        float relVel = velA.x - velB.x;
        assertEquals(0.0f, relVel, 0.5f); // Allow some tolerance
    }
    
    @Test
    void testStaticCollision() {
        // One body hitting a static body
        bodyA.setLinearVelocity(new Vector3f(10, 0, 0));
        
        var staticBody = RigidBody.createStatic();
        staticBody.setPosition(new Point3f(2, 0, 0));
        
        var collision = new CollisionResult(
            true,
            new Point3f(1, 0, 0),
            new Vector3f(1, 0, 0),
            0.05f
        );
        
        // Half restitution
        bodyA.setMaterial(new PhysicsMaterial(0.5f, 0.5f, 1000f));
        staticBody.setMaterial(new PhysicsMaterial(0.5f, 0.5f, 1000f));
        
        ImpulseResolver.resolveCollision(bodyA, staticBody, collision);
        
        // Body should bounce back with reduced speed (0.5 restitution)
        var velA = bodyA.getLinearVelocity();
        assertTrue(velA.x < 0); // Should reverse direction
        assertTrue(Math.abs(velA.x) < 10.0f); // Should be slower than initial
        
        // Static body shouldn't move
        var velStatic = staticBody.getLinearVelocity();
        assertEquals(0, velStatic.x);
    }
    
    @Test
    void manifoldDistributesAngularArmsVsSinglePoint() {
        // Luciferase-nm9dj/zz8xp: a 4-point contact manifold distributes the impulse across the true contact polygon
        // so the angular arms reflect the corners, not a single representative point. A body spinning about x and
        // descending onto a kinematic floor sees asymmetric per-corner approach speeds (z=+1 corners approach fast,
        // z=-1 slow), so the manifold induces a change in spin about x that a single centroid contact (zero x-arm)
        // cannot.
        var inertia = InertiaTensor.sphere(10.0f, 1.0f);
        var normal = new Vector3f(0, -1, 0); // from the descender to the floor under it
        var frictionless = new PhysicsMaterial(0.0f, 0.0f, 1000f);
        var manifold = java.util.List.of(new Point3f(1, 0, 1), new Point3f(1, 0, -1),
                                         new Point3f(-1, 0, -1), new Point3f(-1, 0, 1));

        var aManifold = spinningDescender(inertia, frictionless);
        ImpulseResolver.resolveCollision(aManifold, kinematicFloor(inertia, frictionless),
                                         new CollisionResult(true, new Point3f(0, 0, 0), normal, 0.05f, manifold));

        var aCentroid = spinningDescender(inertia, frictionless);
        ImpulseResolver.resolveCollision(aCentroid, kinematicFloor(inertia, frictionless),
                                         new CollisionResult(true, new Point3f(0, 0, 0), normal, 0.05f));

        float manifoldSpinX = aManifold.getAngularVelocity().x;
        float centroidSpinX = aCentroid.getAngularVelocity().x;

        assertEquals(5.0f, centroidSpinX, 1e-3f, "a single centroid contact has zero x-arm -> spin about x unchanged");
        assertTrue(Math.abs(manifoldSpinX - centroidSpinX) > 1e-2f,
                   "the manifold's offset corners must change the spin about x (distributed arms, Luciferase-nm9dj); "
                   + "manifold=" + manifoldSpinX + " centroid=" + centroidSpinX);
    }

    private static RigidBody spinningDescender(Matrix3f inertia, PhysicsMaterial m) {
        var a = new RigidBody(10.0f, inertia);
        a.setPosition(new Point3f(0, 1, 0));
        a.setLinearVelocity(new Vector3f(0, -5, 0));
        a.setAngularVelocity(new Vector3f(5, 0, 0));
        a.setMaterial(m);
        return a;
    }

    private static RigidBody kinematicFloor(Matrix3f inertia, PhysicsMaterial m) {
        var b = new RigidBody(10.0f, inertia);
        b.setPosition(new Point3f(0, -1, 0));
        b.setKinematic(true);
        b.setMaterial(m);
        return b;
    }

    /**
     * The contacts of one collision are solved together: a body that lands level on two or four of them lands level,
     * with no spin, and friction takes off what Coulomb's law allows for the whole of the impulse that stops it.
     */
    @Test
    void aBodyLandingLevelOnSeveralContactsGetsNoSpin() {
        var down = new Vector3f(0, -1, 0); // from the body to the floor under it
        var inertia = InertiaTensor.box(10, new Vector3f(2, 0.5f, 0.5f));
        var ends = List.of(new Point3f(-2, 0, 0), new Point3f(2, 0, 0));
        var corners = List.of(new Point3f(-2, 0, -0.5f), new Point3f(2, 0, -0.5f), new Point3f(2, 0, 0.5f),
                              new Point3f(-2, 0, 0.5f));
        for (var contacts : List.of(ends, corners)) {
            for (var bounce : new float[] { 0, 0.5f }) {
                for (var slide : new float[] { 0, 5 }) {
                    var material = new PhysicsMaterial(0.5f, bounce, 1000f);
                    var body = new RigidBody(10, inertia);
                    body.setPosition(new Point3f(0, 0.5f, 0));
                    body.setLinearVelocity(new Vector3f(slide, -3, 0));
                    body.setMaterial(material);
                    var floor = RigidBody.createStatic();
                    floor.setMaterial(material);

                    ImpulseResolver.resolveCollision(body, floor,
                                                     new CollisionResult(true, new Point3f(), down, 0.005f, contacts));

                    var at = contacts.size() + " contacts, restitution " + bounce + ", sliding " + slide + ": "
                             + body.getLinearVelocity() + " spinning " + body.getAngularVelocity();
                    assertTrue(body.getAngularVelocity().length() < 1e-3f, at);
                    assertEquals(3 * bounce, body.getLinearVelocity().y, 1e-3f, at);
                    // friction of 0.5 against a change of 3 (1 + restitution) in the speed into the floor
                    var slid = slide == 0 ? 0 : slide - 0.5f * 3 * (1 + bounce);
                    assertEquals(slid, body.getLinearVelocity().x, 1e-3f, at);
                }
            }
        }
    }

    /**
     * A capsule resting on a box is held at both ends of where it lies on it, so a load that would tip one end into the
     * box is stopped.
     */
    @Test
    void aRestingCapsuleHoldsAgainstALoadOffItsMiddle() {
        var material = new PhysicsMaterial(0, 0, 1000f);
        var floor = new BoxShape(new Point3f(0, -1, 0), new Vector3f(5, 1, 5));
        var capsule = new CapsuleShape(new Point3f(-2, 0.45f, 0), new Point3f(2, 0.45f, 0), 0.5f);
        for (var spin : new float[] { -1, 1 }) {
            var body = new RigidBody(10, InertiaTensor.box(10, new Vector3f(2.5f, 0.5f, 0.5f)));
            body.setPosition(capsule.getPosition());
            body.setLinearVelocity(new Vector3f(0, -0.1f, 0));
            body.setAngularVelocity(new Vector3f(0, 0, spin)); // what a load at one end gives it
            body.setMaterial(material);
            var ground = RigidBody.createStatic();
            ground.setPosition(floor.getPosition());
            ground.setMaterial(material);

            ImpulseResolver.resolveCollision(body, ground, capsule.collidesWith(floor));

            for (var x : new float[] { -2, 2 }) {
                var falling = body.getVelocityAtPoint(new Point3f(x, 0, 0)).y;
                assertTrue(falling > -1e-3f, "spin " + spin + ": the end at " + x + " still falls at " + falling);
            }
        }
    }

    /**
     * A flat box that lands turning: the corners at one end close on the floor and those at the other leave it. Bouncing
     * the first while the others are stopped dead would make energy.
     */
    @Test
    void aSpinningBoxStruckAtOneEndGainsNoEnergy() {
        var floor = new BoxShape(new Point3f(0, -1, 0), new Vector3f(10, 1, 10));
        var half = new Vector3f(2, 0.25f, 0.5f);
        var level = new Matrix3f();
        level.setIdentity();
        var box = new OrientedBoxShape(new Point3f(0, 0.245f, 0), half, level);
        var contacts = box.collidesWith(floor);
        assertTrue(contacts.contactManifold.size() > 1, "several contacts: " + contacts.contactManifold);
        for (var bounce : new float[] { 1, 0.9f }) {
            var material = new PhysicsMaterial(0, bounce, 1000f);
            var body = body(1, InertiaTensor.box(1, half), box.getPosition(), new Vector3f(0, -1, 0),
                            new Vector3f(0, 0, 0.9f), material);
            var before = energy(body);

            ImpulseResolver.resolveCollision(body, floorBody(floor.getPosition(), material), contacts);

            assertTrue(energy(body) <= before * (1 + 1e-5),
                       "restitution " + bounce + ": energy " + energy(body) + " from " + before);
            assertTrue(body.getVelocityAtPoint(new Point3f(-2, 0, 0)).y > 0, "the end that struck bounces");
        }
    }

    /**
     * Over boxes lying all but flat on a floor, moving and turning every way, several contacts add no energy. Then over
     * contacts that are slow to settle, some not settling at all: a thin box, a box barely over the edge of a floor, and
     * two points close together, all but elastic.
     */
    @Test
    void severalContactsNeverAddEnergy() {
        var random = new Random(5);
        var floor = new BoxShape(new Point3f(0, -1, 0), new Vector3f(20, 1, 20));
        var gained = new ArrayList<String>();
        var manifolds = 0;
        for (var i = 0; i < 600; i++) {
            var half = new Vector3f(between(random, 0.3f, 1.5f), between(random, 0.3f, 1.5f),
                                    between(random, 0.3f, 1.5f));
            var turn = new Matrix3f();
            turn.rotY(between(random, 0, 6.28f));
            var tip = new Matrix3f();
            tip.rotX(i % 3 == 0 ? 0 : between(random, -0.02f, 0.02f));
            turn.mul(tip);
            tip.rotZ(i % 3 == 0 ? 0 : between(random, -0.02f, 0.02f));
            turn.mul(tip);
            var at = new Point3f(0, half.y - between(random, 0.005f, 0.04f), 0);
            var contacts = new OrientedBoxShape(at, half, turn).collidesWith(floor);
            var velocity = new Vector3f(between(random, -2, 2), between(random, -3, 0.5f), between(random, -2, 2));
            var spin = new Vector3f(between(random, -4, 4), between(random, -4, 4), between(random, -4, 4));
            if (!contacts.collides || contacts.contactManifold.size() < 2) {
                continue;
            }
            manifolds++;
            strikes("box " + i, InertiaTensor.box(1, half), at, velocity, spin, contacts, floor.getPosition(),
                    new float[] { 0, 0.5f, 0.8f, 0.9f, 1 }, gained);
        }
        assertTrue(manifolds > 300, "manifolds tried: " + manifolds);

        var narrow = new BoxShape(new Point3f(0, -1, 0), new Vector3f(1, 1, 1));
        var level = new Matrix3f();
        level.setIdentity();
        var down = new Vector3f(0, -1, 0);
        var elastic = new float[] { 0.95f, 1 };
        int thin = 0, overhanging = 0, close = 0;
        for (var i = 0; i < 400; i++) {
            var velocity = new Vector3f(between(random, -2, 2), between(random, -3, 0.5f), between(random, -2, 2));
            var spin = new Vector3f(between(random, -4, 4), between(random, -4, 4), between(random, -4, 4));

            var slender = new Vector3f(1.6f, 0.07f, 0.13f);
            var turn = new Matrix3f();
            turn.rotY(between(random, 0, 6.28f));
            var tip = new Matrix3f();
            tip.rotX(i % 3 == 0 ? 0 : between(random, -0.003f, 0.003f));
            turn.mul(tip);
            tip.rotZ(i % 3 == 0 ? 0 : between(random, -0.003f, 0.003f));
            turn.mul(tip);
            var at = new Point3f(0, slender.y - between(random, 0.005f, 0.03f), 0);
            var contacts = new OrientedBoxShape(at, slender, turn).collidesWith(floor);
            if (contacts.collides && contacts.contactManifold.size() > 1) {
                thin++;
                strikes("thin box " + i, InertiaTensor.box(1, slender), at, velocity, spin, contacts,
                        floor.getPosition(), elastic, gained);
            }

            var half = new Vector3f(between(random, 0.3f, 2), logBetween(random, 0.05f, 1),
                                    between(random, 0.3f, 1));
            var over = logBetween(random, 0.002f, 0.3f); // the share of its length that is over the floor box
            at = new Point3f(1 + half.x - 2 * over * half.x, half.y - between(random, 0.002f, 0.02f), 0);
            contacts = new OrientedBoxShape(at, half, level).collidesWith(narrow);
            if (contacts.collides && contacts.contactManifold.size() > 1) {
                overhanging++;
                strikes("overhanging box " + i, InertiaTensor.box(1, half), at, velocity, spin, contacts,
                        narrow.getPosition(), elastic, gained);
            }

            var x = between(random, -half.x, half.x);
            var pair = List.of(new Point3f(x, 0, between(random, -0.01f, 0.01f)),
                               new Point3f(x + logBetween(random, 0.002f, 0.2f), 0, between(random, -0.01f, 0.01f)));
            close++;
            strikes("close pair " + i, InertiaTensor.box(1, half), new Point3f(0, half.y, 0), velocity, spin,
                    new CollisionResult(true, new Point3f(), down, 0.005f, pair), narrow.getPosition(), elastic,
                    gained);
        }
        assertTrue(thin > 200 && overhanging > 200 && close > 200,
                   "thin " + thin + ", overhanging " + overhanging + ", close " + close);
        assertEquals(0, gained.size(), () -> gained.size() + " gained: " + gained.subList(0, Math.min(5, gained.size())));
    }

    private static final Vector3f PLANK    = new Vector3f(1.6f, 0.07f, 0.13f);
    private static final Point3f  PLANK_ON = new Point3f(0, -1, 0);

    /** A {@link #PLANK} coming down on a floor, at two points of it or more. */
    private record Landing(Point3f at, Vector3f velocity, Vector3f spin, CollisionResult contacts) {
    }

    /** Long thin boxes landing flat or all but flat. */
    private static List<Landing> plankLandings(long seed, int count) {
        var random = new Random(seed);
        var floor = new BoxShape(PLANK_ON, new Vector3f(20, 1, 20));
        var landings = new ArrayList<Landing>();
        while (landings.size() < count) {
            var turn = new Matrix3f();
            turn.rotY(between(random, 0, 6.28f));
            var tip = new Matrix3f();
            tip.rotX(landings.size() % 3 == 0 ? 0 : between(random, -0.003f, 0.003f));
            turn.mul(tip);
            tip.rotZ(landings.size() % 3 == 0 ? 0 : between(random, -0.003f, 0.003f));
            turn.mul(tip);
            var at = new Point3f(0, PLANK.y - between(random, 0.005f, 0.03f), 0);
            var contacts = new OrientedBoxShape(at, PLANK, turn).collidesWith(floor);
            var velocity = new Vector3f(between(random, -2, 2), between(random, -3, -0.5f), between(random, -2, 2));
            var spin = new Vector3f(between(random, -4, 4), between(random, -4, 4), between(random, -4, 4));
            if (contacts.collides && contacts.contactManifold.size() >= 2) {
                landings.add(new Landing(at, velocity, spin, contacts));
            }
        }
        return landings;
    }

    /** How fast the body still closes on the other at each point of the contacts. */
    private static float[] closing(RigidBody body, RigidBody other, CollisionResult contacts) {
        var closing = new float[contacts.contactManifold.size()];
        for (var i = 0; i < closing.length; i++) {
            var velocity = body.getVelocityAtPoint(contacts.contactManifold.get(i));
            velocity.sub(other.getVelocityAtPoint(contacts.contactManifold.get(i)));
            closing[i] = velocity.dot(contacts.normalFromFirst());
        }
        return closing;
    }

    /**
     * Without friction every pass goes over the points the same way, so the passes never leave the last point of a
     * manifold closing; what they do not finish is solved all at once. The passes are asked alone for the first, since
     * solving all at once hides what order they took.
     */
    @Test
    void aFrictionlessPlankLandingIsSolvedInOneOrderToTheEnd() {
        var material = new PhysicsMaterial(0, 0, 1000f);
        var lastPointClosing = new ArrayList<String>();
        var leftClosing = 0;
        var stillClosing = 0;
        var landing = 0;
        for (var it : plankLandings(13, 6000)) {
            var body = body(1, InertiaTensor.box(1, PLANK), it.at(), it.velocity(), it.spin(), material);
            var ground = floorBody(PLANK_ON, material);

            ImpulseResolver.resolveCollision(body, ground, it.contacts(), 0);

            var closing = closing(body, ground, it.contacts());
            if (most(closing) > 0.02f) {
                leftClosing++;
            }
            if (closing[closing.length - 1] > 1e-4f) {
                lastPointClosing.add("landing " + landing + " at " + closing[closing.length - 1]);
            }

            var solved = body(1, InertiaTensor.box(1, PLANK), it.at(), it.velocity(), it.spin(), material);
            ImpulseResolver.resolveCollision(solved, ground, it.contacts());
            if (most(closing(solved, ground, it.contacts())) > 0.02f) {
                stillClosing++;
            }
            landing++;
        }
        assertEquals(0, lastPointClosing.size(),
                     () -> lastPointClosing.subList(0, Math.min(5, lastPointClosing.size())).toString());
        var left = leftClosing;
        assertTrue(left <= 30, "left closing by the passes: " + left);
        assertEquals(0, stillClosing, "left closing");
    }

    private static float most(float[] speeds) {
        var most = 0f;
        for (var speed : speeds) {
            most = Math.max(most, speed);
        }
        return most;
    }

    /**
     * The friction of two materials is the root of their product, which taken in floats is infinite for two of the
     * greatest friction there is. Infinite friction times a push of nothing is not a number, which the contact solve
     * takes for no friction at all, and such strikes were left with more energy than they had.
     */
    @Test
    void theGreatestFrictionStaysFiniteAndGivesNoEnergy() {
        var material = new PhysicsMaterial(Float.MAX_VALUE, 1, 1000f);
        var endless = new PhysicsMaterial(Float.POSITIVE_INFINITY, 1, 1000f);
        assertEquals(Float.MAX_VALUE, PhysicsMaterial.combine(material, material).friction());
        assertEquals(Float.MAX_VALUE, PhysicsMaterial.combine(endless, endless).friction());

        var random = new Random(3);
        var gained = new ArrayList<String>();
        for (var i = 0; i < 400; i++) {
            var points = new ArrayList<Point3f>();
            for (var k = 0; k < 8; k++) {
                points.add(new Point3f(between(random, -1, 1), 0, between(random, -1, 1)));
            }
            var inertia = new Matrix3f();
            inertia.m00 = between(random, 0.05f, 1);
            inertia.m11 = between(random, 0.05f, 1);
            inertia.m22 = between(random, 0.05f, 1);
            var at = new Point3f(between(random, -0.3f, 0.3f), between(random, 0.1f, 1.5f),
                                 between(random, -0.3f, 0.3f));
            var velocity = new Vector3f(between(random, -3, 3), between(random, -3, -0.5f), between(random, -3, 3));
            var spin = new Vector3f(between(random, -4, 4), between(random, -4, 4), between(random, -4, 4));
            var body = body(1, inertia, at, velocity, spin, material);
            var before = energy(body);

            ImpulseResolver.resolveCollision(body, floorBody(new Point3f(0, -1, 0), material),
                                             CollisionResult.collision(points.getFirst(), new Vector3f(0, -1, 0),
                                                                       0.005f, points));

            if (energy(body) > before + 1e-4 * Math.max(before, 0.1)) {
                gained.add("strike " + i + ": " + energy(body) + " from " + before);
            }
        }
        assertEquals(List.of(), gained);
    }

    /**
     * A point that must be given three times what stops it leaves twice as fast as it came: every condition of the
     * contact holds, and the body has more energy than it was struck with. Such an answer is not taken. The least a
     * point may be given comes from the restitution after the first passes; no whole collision is known here whose
     * answer gains, so the floors are given by hand.
     */
    @Test
    void anAnswerThatWouldGiveEnergyIsNotTaken() {
        for (var friction : new float[] { 0, 0.5f }) {
            var each = friction > 0 ? 3 : 1;
            var w = new double[each][each];
            for (var i = 0; i < each; i++) {
                w[i][i] = 1;
            }
            var free = new double[each];
            free[0] = 1; // closing at a metre a second with nothing given
            var struckWith = new double[] { 1, 0, 0 };
            var given = new double[each];

            var stopped = ImpulseResolver.answer(w, free, new double[] { 0 }, friction, given, given, 1e-9f,
                                                 struckWith);
            assertEquals(1, stopped[0], 1e-6, "stopped");
            var sentBack = ImpulseResolver.answer(w, free, new double[] { 2 }, friction, given, given, 1e-9f,
                                                  struckWith);
            assertEquals(2, sentBack[0], 1e-6, "sent back as fast as it came");

            var thrown = new double[] { 3 };
            assertEquals(3, ContactNewton.solve(w, free, thrown, friction, given, 1e-9)[0], 1e-6, "the conditions hold");
            assertNull(ImpulseResolver.answer(w, free, thrown, friction, given, given, 1e-9f, struckWith),
                       "friction " + friction);
        }
    }

    /**
     * With friction the passes do not finish on a long thin box either. They turn back and forth near the end, and swing
     * between leaving one end of it closing and leaving the other; what stands is then the solution for all the points at
     * once.
     */
    @Test
    void aPlankLandingWithFrictionIsNotLeftClosingAndGivesNoEnergy() {
        var leftClosing = new ArrayList<String>();
        var gained = new ArrayList<String>();
        var landing = 0;
        for (var it : plankLandings(12, 1500)) {
            for (var friction : new float[] { 0.0001f, 0.1f, 0.3f }) {
                for (var bounce : new float[] { 0, 1 }) {
                    var material = new PhysicsMaterial(friction, bounce, 1000f);
                    var body = body(1, InertiaTensor.box(1, PLANK), it.at(), it.velocity(), it.spin(), material);
                    var ground = floorBody(PLANK_ON, material);
                    var before = energy(body);

                    ImpulseResolver.resolveCollision(body, ground, it.contacts());

                    var what = "landing " + landing + ", friction " + friction + ", restitution " + bounce;
                    for (var speed : closing(body, ground, it.contacts())) {
                        if (speed > 0.02f) {
                            leftClosing.add(what + " at " + speed);
                            break;
                        }
                    }
                    if (energy(body) > before + 1e-4 * Math.max(before, 0.1)) {
                        gained.add(what + ": " + energy(body) + " from " + before);
                    }
                }
            }
            landing++;
        }
        assertTrue(leftClosing.isEmpty() && gained.isEmpty(),
                   () -> leftClosing.size() + " left closing " + leftClosing.stream().limit(3).toList() + ", "
                         + gained.size() + " gained " + gained.stream().limit(3).toList());
    }

    /**
     * Four points, or two, anywhere in a square under a body of any inertia, with much friction: many such collisions are
     * not finished by 256 passes, and one point of them was left closing at most of a metre a second.
     */
    @Test
    void severalContactsAreSolvedAllAtOnceWhereThePassesRunOut() {
        var random = new Random(808);
        var leftClosing = new ArrayList<String>();
        var gained = new ArrayList<String>();
        var worst = 0f;
        for (var i = 0; i < 5000; i++) {
            var points = new ArrayList<Point3f>();
            for (var k = i % 3 == 0 ? 2 : 4; k > 0; k--) {
                points.add(new Point3f(between(random, -1, 1), 0, between(random, -1, 1)));
            }
            var at = new Point3f(between(random, -0.3f, 0.3f), between(random, 0.1f, 1.5f),
                                 between(random, -0.3f, 0.3f));
            var inertia = new Matrix3f();
            inertia.m00 = between(random, 0.05f, 1);
            inertia.m11 = between(random, 0.05f, 1);
            inertia.m22 = between(random, 0.05f, 1);
            var velocity = new Vector3f(between(random, -3, 3), between(random, -3, -0.5f), between(random, -3, 3));
            var spin = new Vector3f(between(random, -4, 4), between(random, -4, 4), between(random, -4, 4));
            var below = new Point3f(between(random, -0.3f, 0.3f), -between(random, 0.1f, 1.5f),
                                    between(random, -0.3f, 0.3f));
            var contacts = CollisionResult.collision(points.getFirst(), new Vector3f(0, -1, 0), 0.005f, points);
            for (var friction : new float[] { 3, 5 }) {
                for (var bounce : new float[] { 0, 0.5f, 1 }) {
                    var material = new PhysicsMaterial(friction, bounce, 1000f);
                    var body = body(1, inertia, at, velocity, spin, material);
                    var ground = floorBody(below, material);
                    var before = energy(body);

                    ImpulseResolver.resolveCollision(body, ground, contacts);

                    var what = "strike " + i + ", friction " + friction + ", restitution " + bounce;
                    var most = 0f;
                    for (var speed : closing(body, ground, contacts)) {
                        most = Math.max(most, speed);
                    }
                    worst = Math.max(worst, most);
                    if (most > 0.02f) {
                        leftClosing.add(what + " at " + most);
                    }
                    if (energy(body) > before + 1e-4 * Math.max(before, 0.1)) {
                        gained.add(what + ": " + energy(body) + " from " + before);
                    }
                }
            }
        }
        var most = worst;
        assertTrue(leftClosing.size() <= 8 && most <= 0.3f && gained.isEmpty(),
                   () -> leftClosing.size() + " left closing, the worst at " + most + " " + leftClosing.stream().limit(3)
                                                                                                   .toList() + ", "
                         + gained.size() + " gained " + gained.stream().limit(3).toList());
    }

    /** Resolve the contacts against a floor at each friction and restitution, noting any that gives the body energy. */
    private static void strikes(String what, Matrix3f inertia, Point3f at, Vector3f velocity, Vector3f spin,
                                CollisionResult contacts, Point3f floorAt, float[] bounces, List<String> gained) {
        for (var friction : new float[] { 0, 0.5f, 1.5f }) {
            for (var bounce : bounces) {
                var material = new PhysicsMaterial(friction, bounce, 1000f);
                var body = body(1, inertia, at, velocity, spin, material);
                var before = energy(body);

                ImpulseResolver.resolveCollision(body, floorBody(floorAt, material), contacts);

                if (energy(body) > before + 1e-4 * Math.max(before, 0.1)) {
                    gained.add(what + ", friction " + friction + ", restitution " + bounce + ": " + energy(body)
                               + " from " + before);
                }
            }
        }
    }

    /**
     * A capsule reaching a fiftieth of its length onto a box is held at two points close together and far out from its
     * middle, where one pass moves the impulse from one to the other by next to nothing. The point nearer the middle takes
     * the whole blow and, the bounce being elastic, leaves as fast as it came; passes stopped short leave the other one
     * pushed as well, and it does not.
     */
    @Test
    void contactsCloseTogetherFarFromTheMiddleArePassedUntilSettled() {
        var floor = new BoxShape(new Point3f(0, -1, 0), new Vector3f(1, 1, 1));
        var material = new PhysicsMaterial(0, 1, 1000f);
        for (var share : new float[] { 0.02f, 0.005f }) {
            var middle = 2 - 2 * share; // the box ends at 1, the capsule is 2 long
            var capsule = new CapsuleShape(new Point3f(middle - 1, 0.24f, 0), new Point3f(middle + 1, 0.24f, 0), 0.25f);
            var contacts = capsule.collidesWith(floor);
            assertEquals(2, contacts.contactManifold.size(), "share " + share);
            var body = body(1, InertiaTensor.box(1, new Vector3f(1.25f, 0.25f, 0.25f)), capsule.getPosition(),
                            new Vector3f(0, -3, 0), new Vector3f(), material);
            var before = energy(body);

            ImpulseResolver.resolveCollision(body, floorBody(floor.getPosition(), material), contacts);

            var nearer = contacts.contactManifold.stream().max((a, b) -> Float.compare(a.x, b.x)).orElseThrow();
            assertEquals(3, body.getVelocityAtPoint(nearer).y, 0.005f, "share " + share + ", leaving at " + nearer);
            assertTrue(energy(body) <= before * (1 + 1e-4), "share " + share + ": " + energy(body) + " from " + before);
        }
    }

    /** A contact only pushes: a point already leaving is not held to the floor while another is stopped. */
    @Test
    void aContactPointThatIsLeavingIsNotPulled() {
        var down = new Vector3f(0, -1, 0); // from the body to the floor under it
        var inertia = new Matrix3f();
        inertia.setIdentity();
        inertia.mul(1.0f / 3);
        var ends = List.of(new Point3f(-1, 0, 0), new Point3f(1, 0, 0));
        for (var bounce : new float[] { 0, 0.5f }) {
            var material = new PhysicsMaterial(0, bounce, 1000f);
            // the left end comes down at 1 and the right end goes up at 2
            var body = body(1, inertia, new Point3f(), new Vector3f(0, 0.5f, 0), new Vector3f(0, 0, 1.5f), material);

            ImpulseResolver.resolveCollision(body, floorBody(new Point3f(), material),
                                             new CollisionResult(true, new Point3f(), down, 0.005f, ends));

            assertEquals(bounce, body.getVelocityAtPoint(ends.get(0)).y, 1e-4f, "the end that struck");
            assertEquals(1.5f - bounce / 2, body.getVelocityAtPoint(ends.get(1)).y, 1e-4f, "the end already leaving");
        }
    }

    /**
     * Friction at a single contact works against how the point slides once the normal impulse has struck, not how it slid
     * before: a blow off the middle turns the body, which can turn the sliding about, and friction set the old way would
     * then drive it on.
     */
    @Test
    void frictionNeverAddsEnergyAtASingleContact() {
        var down = new Vector3f(0, -1, 0);
        var inertia = new Matrix3f();
        inertia.setIdentity();
        var material = new PhysicsMaterial(0.5f, 1, 1000f); // the blow itself takes no energy
        var contact = new Point3f(1, -1, 0);
        // sliding at -0.2 before the blow and at 1.8 after it
        var body = body(1, inertia, new Point3f(), new Vector3f(-0.2f, -2, 0), new Vector3f(), material);
        var before = energy(body);
        ImpulseResolver.resolveCollision(body, floorBody(new Point3f(0, -2, 0), material),
                                         new CollisionResult(true, contact, down, 0.005f));
        assertTrue(energy(body) <= before, "energy " + energy(body) + " from " + before);
        assertEquals(0, body.getVelocityAtPoint(contact).x, 1e-4f, "friction enough to stop the sliding");

        var random = new Random(9);
        var gained = new ArrayList<String>();
        var struck = 0;
        for (var i = 0; i < 500; i++) {
            var at = new Point3f(between(random, -2, 2), -1, between(random, -2, 2));
            var velocity = new Vector3f(between(random, -3, 3), between(random, -3, 0.5f), between(random, -3, 3));
            var spin = new Vector3f(between(random, -3, 3), between(random, -3, 3), between(random, -3, 3));
            for (var friction : new float[] { 0.5f, 1.5f }) {
                for (var bounce : new float[] { 0, 0.8f, 1 }) {
                    var rubbing = new PhysicsMaterial(friction, bounce, 1000f);
                    var struckBody = body(1, inertia, new Point3f(), velocity, spin, rubbing);
                    if (struckBody.getVelocityAtPoint(at).y >= 0) {
                        continue; // leaving: nothing to resolve
                    }
                    struck++;
                    var had = energy(struckBody);
                    ImpulseResolver.resolveCollision(struckBody, floorBody(new Point3f(0, -2, 0), rubbing),
                                                     new CollisionResult(true, at, down, 0.005f));
                    if (energy(struckBody) > had + 1e-4 * Math.max(had, 0.1)) {
                        gained.add("contact " + i + ", friction " + friction + ", restitution " + bounce + ": "
                                   + energy(struckBody) + " from " + had);
                    }
                }
            }
        }
        assertTrue(struck > 1000, "blows struck: " + struck);
        assertEquals(0, gained.size(), () -> gained.size() + " gained: " + gained.subList(0, Math.min(5, gained.size())));
    }

    /**
     * One contact is passed over like several: friction off the middle drives the point back in, and the normal impulse
     * has to answer it.
     */
    @Test
    void aSingleContactIsNotLeftClosingByItsFriction() {
        var down = new Vector3f(0, -1, 0);
        var inertia = new Matrix3f();
        inertia.setIdentity();
        var material = new PhysicsMaterial(0.5f, 0, 1000f);
        var contact = new Point3f(1, -1, 0);
        var body = body(1, inertia, new Point3f(), new Vector3f(-0.2f, -2, 0), new Vector3f(), material);
        ImpulseResolver.resolveCollision(body, floorBody(new Point3f(0, -2, 0), material),
                                         new CollisionResult(true, contact, down, 0.005f));
        var after = body.getVelocityAtPoint(contact);
        assertEquals(0, after.y, 1e-4f, "the point neither goes on in nor leaves: " + after);
        assertEquals(0, after.x, 1e-4f, "nor slides: " + after);

        // corners of tilted boxes striking a floor, as the detector finds them
        var floor = new BoxShape(new Point3f(0, -1, 0), new Vector3f(20, 1, 20));
        var random = new Random(41);
        var closing = new ArrayList<String>();
        var gained = new ArrayList<String>();
        var corners = 0;
        for (var i = 0; i < 4000 && corners < 500; i++) {
            var half = new Vector3f(between(random, 0.2f, 1.5f), between(random, 0.2f, 1.5f),
                                    between(random, 0.2f, 1.5f));
            var turn = new Matrix3f();
            turn.set(new AxisAngle4f(between(random, -1, 1), between(random, -1, 1), between(random, -1, 1),
                                     between(random, -1.2f, 1.2f)));
            var reach = Math.abs(turn.m10) * half.x + Math.abs(turn.m11) * half.y + Math.abs(turn.m12) * half.z;
            var at = new Point3f(0, reach - between(random, 0.005f, 0.04f), 0);
            var velocity = new Vector3f(between(random, -2, 2), between(random, -3, 0.5f), between(random, -2, 2));
            var spin = new Vector3f(between(random, -4, 4), between(random, -4, 4), between(random, -4, 4));
            var struck = new OrientedBoxShape(at, half, turn).collidesWith(floor);
            if (!struck.collides || struck.contactManifold.size() > 1) {
                continue;
            }
            var point = struck.contactPoint;
            var normal = struck.normalFromFirst();
            var moving = body(1, InertiaTensor.box(1, half), at, velocity, spin, material);
            if (moving.getVelocityAtPoint(point).dot(normal) <= 0) {
                continue; // leaving: nothing to resolve
            }
            corners++;
            for (var friction : new float[] { 0.5f, 1.5f }) {
                for (var bounce : new float[] { 0, 0.5f, 1 }) {
                    var rubbing = new PhysicsMaterial(friction, bounce, 1000f);
                    var box = body(1, InertiaTensor.box(1, half), at, velocity, spin, rubbing);
                    var before = energy(box);

                    ImpulseResolver.resolveCollision(box, floorBody(floor.getPosition(), rubbing), struck);

                    var what = "corner " + i + ", friction " + friction + ", restitution " + bounce + ": ";
                    if (energy(box) > before + 1e-4 * Math.max(before, 0.1)) {
                        gained.add(what + energy(box) + " from " + before);
                    }
                    // without a bounce, or with more friction, a few strikes jam and end closing
                    if (friction == 0.5f && bounce > 0 && box.getVelocityAtPoint(point).dot(normal) > 0.01f) {
                        closing.add(what + box.getVelocityAtPoint(point).dot(normal));
                    }
                }
            }
        }
        assertEquals(500, corners);
        assertEquals(0, closing.size(),
                     () -> closing.size() + " closing: " + closing.subList(0, Math.min(5, closing.size())));
        assertEquals(0, gained.size(), () -> gained.size() + " gained: " + gained.subList(0, Math.min(5, gained.size())));
    }

    /** A kinematic body is not moved by an impulse, so its mass takes nothing off the blow on the other. */
    @Test
    void aKinematicBodysMassDoesNotSoftenASingleContact() {
        var material = new PhysicsMaterial(0, 0, 1000f);
        var inertia = new Matrix3f();
        inertia.setIdentity();
        var body = body(1, inertia, new Point3f(), new Vector3f(0, -2, 0), new Vector3f(), material);

        ImpulseResolver.resolveCollision(body, kinematicFloor(inertia, material),
                                         new CollisionResult(true, new Point3f(), new Vector3f(0, -1, 0), 0.005f));

        assertEquals(0, body.getLinearVelocity().y, 1e-5f, "stopped");
    }

    private static float logBetween(Random random, float low, float high) {
        return (float) Math.exp(between(random, (float) Math.log(low), (float) Math.log(high)));
    }

    private static float between(Random random, float low, float high) {
        return low + (high - low) * random.nextFloat();
    }

    private static RigidBody body(float mass, Matrix3f inertia, Point3f at, Vector3f velocity, Vector3f spin,
                                  PhysicsMaterial material) {
        var body = new RigidBody(mass, inertia);
        body.setPosition(at);
        body.setLinearVelocity(velocity);
        body.setAngularVelocity(spin);
        body.setMaterial(material);
        return body;
    }

    private static RigidBody floorBody(Point3f at, PhysicsMaterial material) {
        var floor = RigidBody.createStatic();
        floor.setPosition(at);
        floor.setMaterial(material);
        return floor;
    }

    /** The kinetic energy, with the inertia tensor as the resolver reads it. */
    private static double energy(RigidBody body) {
        var speed = body.getLinearVelocity();
        var spin = body.getAngularVelocity();
        var momentum = new Vector3f(spin);
        body.getInertiaTensor().transform(momentum);
        return 0.5 * body.getMass() * speed.dot(speed) + 0.5 * spin.dot(momentum);
    }

    @Test
    void testFriction() {
        // Body sliding along another
        bodyA.setPosition(new Point3f(0, 1, 0));
        bodyA.setLinearVelocity(new Vector3f(10, -5, 0)); // Moving right and down
        
        bodyB.setPosition(new Point3f(0, -1, 0));
        bodyB.setLinearVelocity(new Vector3f(0, 0, 0)); // Stationary
        
        // High friction materials
        bodyA.setMaterial(PhysicsMaterial.RUBBER);
        bodyB.setMaterial(PhysicsMaterial.RUBBER);
        
        var collision = new CollisionResult(
            true,
            new Point3f(0, 0, 0),
            new Vector3f(0, -1, 0), // Normal points from A, on top, to B
            0.01f
        );
        
        ImpulseResolver.resolveCollision(bodyA, bodyB, collision);
        
        // Friction should reduce tangential velocity
        var velA = bodyA.getLinearVelocity();
        assertTrue(velA.x < 10.0f); // Friction reduces sliding
        assertTrue(velA.y > -5.0f); // Normal impulse stops downward motion
    }
    
    @Test
    void testRotationalResponse() {
        // Off-center collision should create rotation
        bodyA.setLinearVelocity(new Vector3f(10, 0, 0));
        bodyB.setLinearVelocity(new Vector3f(0, 0, 0));
        
        // Collision happens above center of B
        var collision = new CollisionResult(
            true,
            new Point3f(1, 1, 0), // Contact point
            new Vector3f(1, 0, 0),
            0.05f
        );
        
        ImpulseResolver.resolveCollision(bodyA, bodyB, collision);
        
        // Body B should start rotating (off-center impact)
        var angularVelB = bodyB.getAngularVelocity();
        assertTrue(Math.abs(angularVelB.z) > 0.01f); // Should have some rotation
    }
    
    @Test
    void testPositionCorrection() {
        // Deep penetration
        bodyA.setPosition(new Point3f(0, 0, 0));
        bodyB.setPosition(new Point3f(0.5f, 0, 0)); // Overlapping significantly
        
        var collision = new CollisionResult(
            true,
            new Point3f(0.25f, 0, 0),
            new Vector3f(1, 0, 0),
            0.5f // Deep penetration
        );
        
        var posA_before = bodyA.getPosition();
        var posB_before = bodyB.getPosition();
        
        ImpulseResolver.resolveCollision(bodyA, bodyB, collision);
        
        var posA_after = bodyA.getPosition();
        var posB_after = bodyB.getPosition();
        
        // Bodies should be pushed apart (allow for floating point precision)
        float totalSeparation = (posB_after.x - posA_after.x) - (posB_before.x - posA_before.x);
        assertTrue(totalSeparation > 0.1f); // Some separation occurred
        
        // Separation should be proportional to inverse mass
        float separationA = posA_before.x - posA_after.x;
        float separationB = posB_after.x - posB_before.x;
        assertEquals(separationA, separationB, 0.001f); // Equal masses = equal separation
    }

    /**
     * Luciferase-7wzml.7: when velocityAlongNormal < 0 the bodies are already separating
     * (ImpulseResolver sign convention: relVelocity = velA − velB; normal A→B; negative dot
     * product means A is receding from B).  No impulse — normal or friction — must be applied.
     */
    @Test
    void separatingContact_noImpulseApplied() {
        // A at (-1,0,0) moving left (−x), B at (1,0,0) moving right (+x): both fleeing.
        // relVelocity = velA − velB = (−5 − 5, 0, 0) = (−10, 0, 0).
        // velocityAlongNormal = (−10)·1 = −10 < 0 → separating.
        bodyA.setPosition(new Point3f(-1, 0, 0));
        bodyA.setLinearVelocity(new Vector3f(-5, 0, 0));  // fleeing left

        bodyB.setPosition(new Point3f(1, 0, 0));
        bodyB.setLinearVelocity(new Vector3f(5, 0, 0));   // fleeing right

        // velocityAlongNormal = (−5 − 5)·1 = −10 < 0 → separating contact
        var collision = new CollisionResult(
            true,
            new Point3f(0, 0, 0),
            new Vector3f(1, 0, 0),
            0.05f
        );

        var velABefore = new Vector3f(bodyA.getLinearVelocity());
        var velBBefore = new Vector3f(bodyB.getLinearVelocity());

        ImpulseResolver.resolveCollision(bodyA, bodyB, collision);

        var velAAfter = bodyA.getLinearVelocity();
        var velBAfter = bodyB.getLinearVelocity();

        // No attractive pull, no friction — velocities must be unchanged
        assertEquals(velABefore.x, velAAfter.x, 1e-5f,
                     "separating contact: A linear velocity must not change");
        assertEquals(velABefore.y, velAAfter.y, 1e-5f);
        assertEquals(velABefore.z, velAAfter.z, 1e-5f);
        assertEquals(velBBefore.x, velBAfter.x, 1e-5f,
                     "separating contact: B linear velocity must not change");
        assertEquals(velBBefore.y, velBAfter.y, 1e-5f);
        assertEquals(velBBefore.z, velBAfter.z, 1e-5f);

        // Angular velocities must also be zero (no friction kick)
        var angA = bodyA.getAngularVelocity();
        var angB = bodyB.getAngularVelocity();
        assertEquals(0f, angA.x, 1e-5f, "separating contact: no angular impulse on A");
        assertEquals(0f, angA.y, 1e-5f);
        assertEquals(0f, angA.z, 1e-5f);
        assertEquals(0f, angB.x, 1e-5f, "separating contact: no angular impulse on B");
        assertEquals(0f, angB.y, 1e-5f);
        assertEquals(0f, angB.z, 1e-5f);
    }

    /**
     * Luciferase-7wzml.7: a glancing / resting contact where bodies have zero relative
     * velocity along the normal (vRel·n == 0) must not inject energy.  penetrationDepth=0.05f
     * exceeds PENETRATION_SLOP (0.01f), so the position-correction path fires; restitution=0
     * keeps j=0 so no velocity impulse is applied.  Verify position correction moves bodies
     * apart but velocities remain zero (no energy injection via either path).
     */
    @Test
    void restingContact_noEnergyInjected() {
        // Both bodies at rest, zero restitution material — resting contact, no relative motion.
        // penetration > PENETRATION_SLOP so position correction path actually engages.
        bodyA.setPosition(new Point3f(-1, 0, 0));
        bodyA.setLinearVelocity(new Vector3f(0, 0, 0));

        bodyB.setPosition(new Point3f(1, 0, 0));
        bodyB.setLinearVelocity(new Vector3f(0, 0, 0));

        bodyA.setMaterial(new PhysicsMaterial(0.0f, 0.0f, 1000f));
        bodyB.setMaterial(new PhysicsMaterial(0.0f, 0.0f, 1000f));

        var collision = new CollisionResult(
            true,
            new Point3f(0, 0, 0),
            new Vector3f(1, 0, 0),
            0.05f  // > PENETRATION_SLOP (0.01f): position-correction path fires
        );

        ImpulseResolver.resolveCollision(bodyA, bodyB, collision);

        var velA = bodyA.getLinearVelocity();
        var velB = bodyB.getLinearVelocity();

        // No energy must be injected: both bodies stay at rest in linear velocity
        assertEquals(0f, velA.x, 1e-5f, "resting contact: A must remain at rest");
        assertEquals(0f, velA.y, 1e-5f);
        assertEquals(0f, velA.z, 1e-5f);
        assertEquals(0f, velB.x, 1e-5f, "resting contact: B must remain at rest");
        assertEquals(0f, velB.y, 1e-5f);
        assertEquals(0f, velB.z, 1e-5f);
    }

    /**
     * Luciferase-7wzml.7 B→A convention: a pair of spheres gives its contact normal from B toward A, and two that are
     * already separating get no impulse all the same.
     */
    @Test
    void separatingContact_BtoANormal_noImpulseApplied() {
        bodyA.setPosition(new Point3f(1, 0, 0));
        bodyA.setLinearVelocity(new Vector3f(5, 0, 0));   // fleeing right

        bodyB.setPosition(new Point3f(-1, 0, 0));
        bodyB.setLinearVelocity(new Vector3f(-5, 0, 0));  // fleeing left

        var collision = new SphereShape(bodyA.getPosition(), 1.5f).collidesWith(
        new SphereShape(bodyB.getPosition(), 1.5f));
        assertTrue(collision.contactNormal.x > 0, "the contact normal is from B toward A");

        var velABefore = new Vector3f(bodyA.getLinearVelocity());
        var velBBefore = new Vector3f(bodyB.getLinearVelocity());

        ImpulseResolver.resolveCollision(bodyA, bodyB, collision);

        var velAAfter = bodyA.getLinearVelocity();
        var velBAfter = bodyB.getLinearVelocity();

        // Guard must have fired — no attractive pull, no friction, velocities unchanged
        assertEquals(velABefore.x, velAAfter.x, 1e-5f,
                     "B→A normal separating contact: A linear velocity must not change");
        assertEquals(velABefore.y, velAAfter.y, 1e-5f);
        assertEquals(velABefore.z, velAAfter.z, 1e-5f);
        assertEquals(velBBefore.x, velBAfter.x, 1e-5f,
                     "B→A normal separating contact: B linear velocity must not change");
        assertEquals(velBBefore.y, velBAfter.y, 1e-5f);
        assertEquals(velBBefore.z, velBAfter.z, 1e-5f);

        // Angular velocities must remain zero (no friction kick)
        var angA = bodyA.getAngularVelocity();
        var angB = bodyB.getAngularVelocity();
        assertEquals(0f, angA.x, 1e-5f, "B→A normal separating: no angular impulse on A");
        assertEquals(0f, angA.y, 1e-5f);
        assertEquals(0f, angA.z, 1e-5f);
        assertEquals(0f, angB.x, 1e-5f, "B→A normal separating: no angular impulse on B");
        assertEquals(0f, angB.y, 1e-5f);
        assertEquals(0f, angB.z, 1e-5f);
    }

    /** Two overlapping shapes, the bodies where the shapes are. */
    private record Overlap(String name, CollisionShape first, Point3f firstAt, CollisionShape second,
                           Point3f secondAt) {
    }

    private static List<Overlap> overlaps() {
        var origin = new Point3f();
        var identity = new Matrix3f();
        identity.setIdentity();
        var half = new Vector3f(2, 2, 2);
        var corners = new ArrayList<Point3f>();
        for (var x : new float[] { 0, 4 }) {
            for (var y : new float[] { 0, 4 }) {
                for (var z : new float[] { 0, 4 }) {
                    corners.add(new Point3f(x, y, z));
                }
            }
        }
        var hull = new ConvexHullShape(new Point3f(10, 10, 10), corners);
        var middle = new Point3f(12, 12, 12);
        var inside = new Point3f(13.5f, 12, 12);
        var outside = new Point3f(14.5f, 12, 12);
        var mesh = new TriangleMeshData();
        mesh.addVertex(inside);
        mesh.addVertex(new Point3f(17, 11, 12));
        mesh.addVertex(new Point3f(17, 13, 12));
        mesh.addTriangle(0, 1, 2);
        var heights = new float[5][5];
        for (var row : heights) {
            Arrays.fill(row, 10);
        }
        var ground = new HeightmapShape(new Point3f(), heights, 5);
        var below = new Point3f(10, 0, 10);
        var resting = new Point3f(10, 10.5f, 10);
        var sunk = new TriangleMeshData();
        sunk.addVertex(new Point3f(10, 9.5f, 10));
        sunk.addVertex(new Point3f(9, 12, 10));
        sunk.addVertex(new Point3f(11, 12, 10));
        sunk.addTriangle(0, 1, 2);
        var level = new TriangleMeshData();
        level.addVertex(new Point3f(5, 10, 5));
        level.addVertex(new Point3f(5, 10, 20));
        level.addVertex(new Point3f(20, 10, 5));
        level.addTriangle(0, 1, 2);
        var flat = new MeshShape(new Point3f(), level);
        var under = new TriangleMeshData(); // the same ground, its corners listed the other way about
        under.addVertex(new Point3f(5, 10, 5));
        under.addVertex(new Point3f(20, 10, 5));
        under.addVertex(new Point3f(5, 10, 20));
        under.addTriangle(0, 1, 2);
        var wound = new MeshShape(new Point3f(), under);
        var standing = new CapsuleShape(new Point3f(10, 9.8f, 10), new Point3f(10, 12, 10), 1);
        var unit = new Vector3f(1, 1, 1);
        var post = new CapsuleShape(new Point3f(12, 11, 12), new Point3f(12, 13, 12), 1);
        var block = new BoxShape(middle, half);
        var piercing = new CapsuleShape(new Point3f(13, 10, 12), new Point3f(13, 14, 12), 0.5f);
        // through a corner of the box, its point nearest the box's middle clear of it
        var clipping = new CapsuleShape(new Point3f(15.056f, 11.622f, 12), new Point3f(14.211f, 13.435f, 12), 0.1f);
        var turned = new OrientedBoxShape(middle, half, identity);
        return List.of(
        new Overlap("sphere, ground", new SphereShape(resting, 1), resting, ground, below),
        new Overlap("box, ground", new BoxShape(resting, unit), resting, ground, below),
        new Overlap("oriented box, ground", new OrientedBoxShape(resting, unit, identity), resting, ground, below),
        new Overlap("capsule, ground",
                    new CapsuleShape(new Point3f(9, 10.5f, 10), new Point3f(11, 10.5f, 10), 1), resting, ground, below),
        new Overlap("hull, ground", new ConvexHullShape(new Point3f(8, 9.5f, 8), corners), resting, ground, below),
        new Overlap("mesh, ground", new MeshShape(new Point3f(), sunk), resting, ground, below),
        new Overlap("mesh, mesh", new MeshShape(new Point3f(), sunk.copy()), resting, flat, below),
        new Overlap("sphere, mesh", new SphereShape(resting, 1), resting, flat, below),
        new Overlap("sphere, mesh wound downward", new SphereShape(resting, 1), resting, wound, below),
        new Overlap("capsule, mesh",
                    new CapsuleShape(new Point3f(9, 10.5f, 10), new Point3f(11, 10.5f, 10), 1), resting, flat, below),
        new Overlap("capsule, mesh wound downward",
                    new CapsuleShape(new Point3f(9, 10.5f, 10), new Point3f(11, 10.5f, 10), 1), resting, wound,
                    below),
        new Overlap("capsule standing in a mesh", standing, new Point3f(10, 10.9f, 10), flat, below),
        new Overlap("box, capsule", new BoxShape(inside, unit), inside, post, middle),
        new Overlap("oriented box, capsule", new OrientedBoxShape(inside, unit, identity), inside, post, middle),
        new Overlap("box, capsule through it", new BoxShape(inside, unit), inside, piercing, middle),
        new Overlap("oriented box, capsule through it", new OrientedBoxShape(inside, unit, identity), inside, piercing,
                    middle),
        new Overlap("box, capsule clipping a corner", new BoxShape(inside, unit), inside, clipping,
                    new Point3f(14.633f, 12.528f, 12)),
        new Overlap("oriented box, capsule clipping a corner", new OrientedBoxShape(inside, unit, identity), inside,
                    clipping, new Point3f(14.633f, 12.528f, 12)),
        new Overlap("capsule, capsule",
                    new CapsuleShape(new Point3f(13.5f, 11, 12), new Point3f(13.5f, 13, 12), 1), inside, post, middle),
        new Overlap("box, oriented box", new BoxShape(outside, unit), outside, turned, middle),
        new Overlap("oriented box, oriented box", new OrientedBoxShape(outside, unit, identity), outside, turned,
                    middle),
        new Overlap("box outside a hull", new BoxShape(outside, unit), outside, hull, middle),
        new Overlap("oriented box, hull", new OrientedBoxShape(outside, unit, identity), outside, hull, middle),
        new Overlap("hull, hull", new ConvexHullShape(new Point3f(13, 10, 10), corners), new Point3f(15, 12, 12), hull,
                    middle),
        new Overlap("sphere, sphere", new SphereShape(origin, 5), origin, new SphereShape(new Point3f(8, 0, 0), 5),
                    new Point3f(8, 0, 0)),
        new Overlap("sphere, box", new SphereShape(outside, 1), outside, new BoxShape(middle, half), middle),
        new Overlap("sphere, oriented box", new SphereShape(outside, 1), outside,
                    new OrientedBoxShape(middle, half, identity), middle),
        new Overlap("sphere, capsule", new SphereShape(inside, 1), inside,
                    new CapsuleShape(new Point3f(12, 11, 12), new Point3f(12, 13, 12), 1), middle),
        new Overlap("sphere outside a hull", new SphereShape(outside, 1), outside, hull, middle),
        new Overlap("sphere inside a hull", new SphereShape(inside, 1), inside, hull, middle),
        new Overlap("capsule inside a hull",
                    new CapsuleShape(new Point3f(13.5f, 11.5f, 12), new Point3f(13.5f, 12.5f, 12), 0.5f), inside, hull,
                    middle),
        new Overlap("capsule outside a hull",
                    new CapsuleShape(new Point3f(14.25f, 11.5f, 12), new Point3f(14.25f, 12.5f, 12), 0.5f),
                    new Point3f(14.25f, 12, 12), hull, middle),
        new Overlap("mesh vertex inside a hull", new MeshShape(new Point3f(), mesh), outside, hull, middle),
        new Overlap("box, mesh", new BoxShape(resting, unit), resting, flat, below),
        new Overlap("oriented box, mesh", new OrientedBoxShape(resting, unit, identity), resting, flat, below),
        new Overlap("box, box", new BoxShape(outside, unit), outside, block, middle),
        new Overlap("box inside a hull", new BoxShape(inside, new Vector3f(0.25f, 0.25f, 0.25f)), inside, hull,
                    middle));
    }

    /**
     * Some pairs give the contact normal from the first shape to the second and others from the second to the first:
     * position correction takes the bodies apart for both, whichever shape is named first.
     */
    @Test
    void positionCorrectionTakesEveryPairOfShapesApart() {
        var together = new ArrayList<String>();
        for (var overlap : overlaps()) {
            for (var swapped : new boolean[] { false, true }) {
                setUp();
                bodyA.setPosition(overlap.firstAt());
                bodyB.setPosition(overlap.secondAt());
                var before = overlap.firstAt().distance(overlap.secondAt());
                var at = overlap.name() + (swapped ? ", swapped" : "");

                if (swapped) {
                    ImpulseResolver.resolveCollision(bodyB, bodyA, overlap.second().collidesWith(overlap.first()));
                } else {
                    ImpulseResolver.resolveCollision(bodyA, bodyB, overlap.first().collidesWith(overlap.second()));
                }

                var apart = bodyA.getPosition().distance(bodyB.getPosition());
                if (!(apart > before)) {
                    together.add(at + ": " + apart + " from " + before);
                }
            }
        }
        assertEquals(List.of(), together);
    }

    /** What the Javadoc of {@code CollisionResult.contactNormal} says, for the shapes of a pair in either order. */
    private static boolean fromSecondToFirst(CollisionShape first, CollisionShape second) {
        if (first instanceof SphereShape || second instanceof SphereShape || first instanceof HeightmapShape
            || second instanceof HeightmapShape) {
            return true;
        }
        if (first instanceof MeshShape || second instanceof MeshShape) {
            var other = first instanceof MeshShape ? second : first;
            return other instanceof CapsuleShape || other instanceof ConvexHullShape || other instanceof MeshShape;
        }
        return (first instanceof CapsuleShape && second instanceof ConvexHullShape)
               || (first instanceof ConvexHullShape && second instanceof CapsuleShape);
    }

    @Test
    void theContactNormalRunsTheWayItsJavadocSays() {
        var seen = new HashSet<String>();
        var wrong = new ArrayList<String>();
        for (var overlap : overlaps()) {
            for (var pair : new CollisionShape[][] { { overlap.first(), overlap.second() },
                                                     { overlap.second(), overlap.first() } }) {
                var result = pair[0].collidesWith(pair[1]);
                assertTrue(result.collides, overlap.name());
                var expected = result.normalFromFirst();
                if (fromSecondToFirst(pair[0], pair[1])) {
                    expected.negate();
                }
                if (!expected.epsilonEquals(result.contactNormal, 1e-6f)) {
                    wrong.add(overlap.name() + ": " + result.contactNormal);
                }
                seen.add(pair[0].getClass().getSimpleName() + ", " + pair[1].getClass().getSimpleName());
            }
        }
        assertEquals(List.of(), wrong);
        assertEquals(7 * 7 - 1, seen.size(), "every ordered pair but two heightmaps, which never collide: " + seen);
    }

    @Test
    void aBallBouncesTheSameWhereverTheFloorsBodyIs() {
        var floor = new BoxShape(new Point3f(0, -3, 0), new Vector3f(5, 1, 5));
        var ball = new SphereShape(new Point3f(0, -1.1f, 0), 1);
        var speeds = new ArrayList<Float>();
        for (var floorAt : new float[] { 0, -10 }) { // above the ball, and below it
            setUp();
            bodyA.setPosition(new Point3f(ball.getPosition()));
            bodyA.setLinearVelocity(new Vector3f(0, -10, 0));
            var ground = new RigidBody(0, new Matrix3f()); // a body of no mass stays where it is
            ground.setPosition(new Point3f(0, floorAt, 0));

            ImpulseResolver.resolveCollision(bodyA, ground, ball.collidesWith(floor));

            speeds.add(bodyA.getLinearVelocity().y);
        }
        assertEquals(speeds.get(1), speeds.get(0), 1e-5f, "the same bounce: " + speeds);
        assertTrue(speeds.get(0) > 0, "a bounce: " + speeds);
    }

    @Test
    void aSphereFallingOnASlopeGetsAnImpulse() {
        var heights = new float[30][30];
        for (var x = 0; x < heights.length; x++) {
            Arrays.fill(heights[x], 0.5f * x);
        }
        var slope = new HeightmapShape(new Point3f(), heights, 1);
        var sphere = new SphereShape(new Point3f(10, 5.8f, 10), 1);
        bodyA.setPosition(new Point3f(sphere.getPosition()));
        bodyA.setLinearVelocity(new Vector3f(0, -5, 0));
        bodyB.setPosition(new Point3f(0, 20, 10)); // where a heightmap's body is kept says nothing of the contact
        bodyB.setKinematic(true);

        ImpulseResolver.resolveCollision(bodyA, bodyB, sphere.collidesWith(slope));

        assertTrue(bodyA.getLinearVelocity().y > -5, "pushed up the slope's normal: " + bodyA.getLinearVelocity());
    }

}