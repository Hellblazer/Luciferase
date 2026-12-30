/*
 * Copyright (c) 2025, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.viz;

import com.hellblazer.luciferase.lucien.tetree.Tet;
import com.hellblazer.luciferase.lucien.tetree.TetreeKey;
import com.hellblazer.luciferase.simulation.behavior.EntityBehavior;
import com.hellblazer.luciferase.simulation.behavior.Perception;
import com.hellblazer.luciferase.simulation.bubble.EnhancedBubble;
import com.hellblazer.luciferase.simulation.entity.EntityType;

import javax.vecmath.Point3f;
import javax.vecmath.Point3i;
import javax.vecmath.Vector3f;
import com.hellblazer.luciferase.simulation.ghost.Advert;
import com.hellblazer.luciferase.simulation.ghost.BubbleExchange;
import com.hellblazer.luciferase.simulation.ghost.GhostBatch;
import com.hellblazer.luciferase.simulation.ghost.InProcessBubbleExchange;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Test scaffolding for RDR-024 step 3b: a simulation of the demo's grid with no entities, entities placed where a
 * test wants them, and a behaviour that holds still (or moves at a fixed velocity) and writes down what it senses.
 */
final class GhostWorld {

    /** The demo's world of 512 (six leaves, clearance 295 against R_max 45) with no entity and no topology change. */
    static final PredatorPreyGridSimulation.Config EMPTY =
        new PredatorPreyGridSimulation.Config(1L, 512f, 0, 0, 0.05f, 0, 0, 100_000, 10, 10, 20, 1);

    /** The sensing radius of prey in the demo: 1.2 x 35. */
    static final float PREY_RADIUS = 42f;

    /** Ids are numbered per simulation, so two runs that place the same entities in the same order give them the same ids. */
    private static final Map<PredatorPreyGridSimulation, AtomicLong> IDS =
        java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    private GhostWorld() {
    }

    /** A simulation whose bubbles exchange ghosts, as bubbles in different processes do; the demo's share one index. */
    static PredatorPreyGridSimulation exchanging(PredatorPreyGridSimulation.Config config) {
        var sim = new PredatorPreyGridSimulation(config);
        sim.setSensing(PredatorPreyGridSimulation.Sensing.EXCHANGED);
        return sim;
    }

    static Tet tet(TetreeKey<?> key) {
        return Tet.tetrahedron(key);
    }

    /** The leaf bubble that owns {@code p}. */
    static EnhancedBubble leafAt(PredatorPreyGridSimulation sim, Point3f p) {
        var key = sim.grid().resolveLeafKey(sim.grid().getSpatialIndex(), p);
        return sim.grid().getBubble(key);
    }

    /** Puts a new entity into the leaf that owns {@code p}, registered with the accountant; returns its id. */
    static String place(PredatorPreyGridSimulation sim, Point3f p, EntityType type, float radius, Vector3f velocity) {
        return placeIn(sim, leafAt(sim, p), p, type, radius, velocity);
    }

    /** As {@link #place}, into {@code bubble} whatever leaf owns {@code p}: for an entity outside its owner's leaf. */
    static String placeIn(PredatorPreyGridSimulation sim, EnhancedBubble bubble, Point3f p, EntityType type,
                          float radius, Vector3f velocity) {
        var uuid = new UUID(0xFACEL, IDS.computeIfAbsent(sim, k -> new AtomicLong()).incrementAndGet());
        bubble.putRecord(new EnhancedBubble.EntityRecord(uuid.toString(), new Point3f(p), type, 0L, new Vector3f(velocity),
                                                         type, radius));
        sim.accountant().register(bubble.id(), uuid);
        return uuid.toString();
    }

    /** As {@link #placeIn}, with the id given: for a test that holds one id in two bubbles. Not registered with the accountant. */
    static void placeWithId(EnhancedBubble bubble, String id, Point3f p, EntityType type, float radius, Vector3f velocity) {
        bubble.putRecord(new EnhancedBubble.EntityRecord(id, new Point3f(p), type, 0L, new Vector3f(velocity), type, radius));
    }

    /** The bubble that holds {@code id} as an owned entity, or null. */
    static EnhancedBubble ownerOf(PredatorPreyGridSimulation sim, String id) {
        for (var bubble : sim.grid().getAllBubbles()) {
            if (bubble.getEntities().contains(id)) {
                return bubble;
            }
        }
        return null;
    }

    /** The registered leaf keys, in key order. */
    static List<TetreeKey<?>> leafKeys(PredatorPreyGridSimulation sim) {
        var keys = new ArrayList<TetreeKey<?>>(sim.grid().getBubblesWithKeys().keySet());
        keys.sort(Comparator.<TetreeKey<?>>comparingLong(TetreeKey::getHighBits).thenComparingLong(TetreeKey::getLowBits));
        return keys;
    }

    /**
     * Two leaves that share a face, with the centre of the face and the unit normal of its plane, pointing into
     * {@code a}. A point {@code centre + normal * d} lies in {@code a} and {@code centre - normal * d} in {@code b}
     * for a small {@code d}.
     */
    record Face(TetreeKey<?> a, TetreeKey<?> b, Point3f centre, Vector3f normalIntoA) {

        Point3f inA(double distanceFromFace) {
            return along(distanceFromFace);
        }

        Point3f inB(double distanceFromFace) {
            return along(-distanceFromFace);
        }

        private Point3f along(double d) {
            return new Point3f((float) (centre.x + normalIntoA.x * d), (float) (centre.y + normalIntoA.y * d),
                               (float) (centre.z + normalIntoA.z * d));
        }
    }

    /**
     * The same face with its centre moved to the point {@code t} of the way along the face from the middle of the
     * main diagonal (an edge of every leaf of one cube) to the face's third vertex: a point of the face that is at
     * most {@code t} of the way from the diagonal. A mover near it is near every other leaf too.
     */
    static Face nearDiagonal(Face f, double t) {
        var shared = new ArrayList<Point3i>();
        for (var p : tet(f.a()).coordinates()) {
            if (List.of(tet(f.b()).coordinates()).contains(p)) {
                shared.add(p);
            }
        }
        // The longest of the three edges of the face is the cube's diagonal; the vertex opposite it is the third.
        int third = 0;
        double longest = -1;
        for (int i = 0; i < 3; i++) {
            var p = shared.get((i + 1) % 3);
            var q = shared.get((i + 2) % 3);
            double d = Math.pow(p.x - q.x, 2) + Math.pow(p.y - q.y, 2) + Math.pow(p.z - q.z, 2);
            if (d > longest) {
                longest = d;
                third = i;
            }
        }
        var w = shared.get(third);
        var p = shared.get((third + 1) % 3);
        var q = shared.get((third + 2) % 3);
        double mx = (p.x + q.x) / 2.0, my = (p.y + q.y) / 2.0, mz = (p.z + q.z) / 2.0;
        return new Face(f.a(), f.b(), new Point3f((float) (mx + t * (w.x - mx)), (float) (my + t * (w.y - my)),
                                                  (float) (mz + t * (w.z - mz))), f.normalIntoA());
    }

    /** The middle of the main diagonal of the face's cube: a point of every leaf. */
    static Point3f diagonalMiddle(Face f) {
        var shared = new ArrayList<Point3i>();
        for (var p : tet(f.a()).coordinates()) {
            if (List.of(tet(f.b()).coordinates()).contains(p)) {
                shared.add(p);
            }
        }
        double best = -1;
        Point3f mid = null;
        for (int i = 0; i < 3; i++) {
            var p = shared.get(i);
            var q = shared.get((i + 1) % 3);
            double d = Math.pow(p.x - q.x, 2) + Math.pow(p.y - q.y, 2) + Math.pow(p.z - q.z, 2);
            if (d > best) {
                best = d;
                mid = new Point3f((p.x + q.x) / 2f, (p.y + q.y) / 2f, (p.z + q.z) / 2f);
            }
        }
        return mid;
    }

    /** The face shared by {@code a} and {@code b}; null when they share no triangle. */
    static Face face(TetreeKey<?> a, TetreeKey<?> b) {
        var ca = tet(a).coordinates();
        var cb = tet(b).coordinates();
        var shared = new ArrayList<Point3i>();
        Point3i apexA = null;
        for (var p : ca) {
            if (List.of(cb).contains(p)) {
                shared.add(p);
            } else {
                apexA = p;
            }
        }
        if (shared.size() != 3 || apexA == null) {
            return null;
        }
        double cx = (shared.get(0).x + shared.get(1).x + shared.get(2).x) / 3.0;
        double cy = (shared.get(0).y + shared.get(1).y + shared.get(2).y) / 3.0;
        double cz = (shared.get(0).z + shared.get(1).z + shared.get(2).z) / 3.0;
        double ux = shared.get(1).x - shared.get(0).x, uy = shared.get(1).y - shared.get(0).y, uz = shared.get(1).z - shared.get(0).z;
        double vx = shared.get(2).x - shared.get(0).x, vy = shared.get(2).y - shared.get(0).y, vz = shared.get(2).z - shared.get(0).z;
        double nx = uy * vz - uz * vy, ny = uz * vx - ux * vz, nz = ux * vy - uy * vx;
        double len = Math.sqrt(nx * nx + ny * ny + nz * nz);
        nx /= len;
        ny /= len;
        nz /= len;
        if (nx * (apexA.x - cx) + ny * (apexA.y - cy) + nz * (apexA.z - cz) < 0) {
            nx = -nx;
            ny = -ny;
            nz = -nz;
        }
        return new Face(a, b, new Point3f((float) cx, (float) cy, (float) cz), new Vector3f((float) nx, (float) ny, (float) nz));
    }

    /** The first two leaves, in key order, that share a face. */
    static Face firstFace(PredatorPreyGridSimulation sim) {
        var keys = leafKeys(sim);
        for (var a : keys) {
            for (var b : keys) {
                if (a != b && !a.equals(b)) {
                    var f = face(a, b);
                    if (f != null) {
                        return f;
                    }
                }
            }
        }
        throw new AssertionError("no two leaves share a face");
    }

    /** The centroid of the four vertices of a leaf. */
    static Point3f centroid(TetreeKey<?> key) {
        double x = 0, y = 0, z = 0;
        for (var p : tet(key).coordinates()) {
            x += p.x;
            y += p.y;
            z += p.z;
        }
        return new Point3f((float) (x / 4), (float) (y / 4), (float) (z / 4));
    }

    /** A point {@code t} of the way from {@code from} (a point of the leaf) to the leaf's centroid: inside the leaf, by convexity. */
    static Point3f towardCentroid(TetreeKey<?> key, Point3f from, double t) {
        var c = centroid(key);
        return new Point3f((float) (from.x + t * (c.x - from.x)), (float) (from.y + t * (c.y - from.y)),
                           (float) (from.z + t * (c.z - from.z)));
    }

    /**
     * A behaviour that moves its entity at a fixed velocity (zero by default) and, each tick, writes down the ids a
     * query of {@code queryRadius} returns, as the perception returns them (id order, entity itself included).
     */
    static final class Sensing implements EntityBehavior {
        private final float queryRadius;
        private final float declared;
        private final Vector3f velocity;
        /** tick -> entity -> the ids its query returned, in the order returned. */
        final Map<Long, Map<String, List<String>>> seen = new TreeMap<>();

        Sensing(float queryRadius) {
            this(queryRadius, queryRadius, new Vector3f());
        }

        Sensing(float queryRadius, float declared, Vector3f velocity) {
            this.queryRadius = queryRadius;
            this.declared = declared;
            this.velocity = velocity;
        }

        @Override
        public Vector3f computeVelocity(Perception perception, Vector3f v, float deltaTime) {
            var ids = new ArrayList<String>();
            for (var r : perception.withinRadius(queryRadius)) {
                ids.add(r.id());
            }
            seen.computeIfAbsent(perception.tick(), t -> new TreeMap<>()).put(perception.entityId(), ids);
            return new Vector3f(velocity);
        }

        List<String> sensedBy(long tick, String entity) {
            var byEntity = seen.get(tick);
            return byEntity == null ? null : byEntity.get(entity);
        }

        @Override
        public float getAoiRadius() {
            return queryRadius;
        }

        @Override
        public float sensingRadius() {
            return declared;
        }

        @Override
        public float getMaxSpeed() {
            return velocity.length();
        }
    }

    /** What a bubble was sent: the addressee's leaf key and the message. */
    record Sent(TetreeKey<?> to, Object message) {

        long tick() {
            return message instanceof Advert a ? a.tick() : ((GhostBatch) message).tick();
        }

        TetreeKey<?> from() {
            return message instanceof Advert a ? a.leafKey() : ((GhostBatch) message).leafKey();
        }
    }

    /** An exchange that delivers like the in-process one and keeps a log of every message sent, across ticks. */
    static final class RecordingExchange implements BubbleExchange {
        private final InProcessBubbleExchange inner = new InProcessBubbleExchange();
        final List<Sent> log = new ArrayList<>();

        @Override
        public void send(TetreeKey<?> to, Advert advert) {
            log.add(new Sent(to, advert));
            inner.send(to, advert);
        }

        @Override
        public void send(TetreeKey<?> to, GhostBatch batch) {
            log.add(new Sent(to, batch));
            inner.send(to, batch);
        }

        @Override
        public List<Advert> adverts(TetreeKey<?> to) {
            return inner.adverts(to);
        }

        @Override
        public List<GhostBatch> batches(TetreeKey<?> to) {
            return inner.batches(to);
        }

        @Override
        public void clear() {
            inner.clear();
        }

        /** The advert {@code from} sent on {@code tick}: the one value it sent to every candidate; null when it sent none. */
        Advert advertOf(long tick, TetreeKey<?> from) {
            Advert one = null;
            for (var s : log) {
                if (s.message() instanceof Advert a && a.tick() == tick && a.leafKey().equals(from)) {
                    if (one != null && !one.equals(a)) {
                        throw new AssertionError("one bubble sent two different adverts on tick " + tick);
                    }
                    one = a;
                }
            }
            return one;
        }

        /** The leaves {@code from}'s advert of {@code tick} was addressed to. */
        java.util.Set<TetreeKey<?>> advertRecipients(long tick, TetreeKey<?> from) {
            var to = new java.util.HashSet<TetreeKey<?>>();
            for (var s : log) {
                if (s.message() instanceof Advert a && a.tick() == tick && a.leafKey().equals(from)) {
                    to.add(s.to());
                }
            }
            return to;
        }

        List<GhostBatch> batchesTo(long tick, TetreeKey<?> to) {
            var found = new ArrayList<GhostBatch>();
            for (var s : log) {
                if (s.message() instanceof GhostBatch b && b.tick() == tick && s.to().equals(to)) {
                    found.add(b);
                }
            }
            return found;
        }

        List<Sent> sentIn(long tick) {
            var found = new ArrayList<Sent>();
            for (var s : log) {
                if (s.tick() == tick) {
                    found.add(s);
                }
            }
            return found;
        }
    }

    /** Every bubble's owned ids and ghost ids are disjoint; the message names the bubble and the id. */
    static void assertNoIdOwnedAndGhost(PredatorPreyGridSimulation sim, String when) {
        for (var bubble : sim.grid().getAllBubbles()) {
            var owned = bubble.getEntities();
            for (var ghost : bubble.ghostStore().ids()) {
                if (owned.contains(ghost)) {
                    throw new AssertionError(when + ": bubble " + bubble.id() + " holds " + ghost + " as owned and as a ghost");
                }
            }
        }
    }
}
