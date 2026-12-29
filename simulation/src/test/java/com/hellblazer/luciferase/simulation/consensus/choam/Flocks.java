/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.choam;

import com.hellblazer.luciferase.common.time.Clock;

import javax.vecmath.Point3d;
import javax.vecmath.Vector3d;
import javax.vecmath.Vector3f;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/**
 * Entities that move in flocks, so that many of them cross a border between nodes within a short time. The centre of a
 * flock goes in straight lines between the faces of the world, and each member circles around a point near it.
 * <p>
 * Where a flock is follows from the time alone, and which flock an entity is in from its identifier. So the nodes agree
 * without telling each other, as far as their clocks do. This is a load for the ownership protocol and no flocking
 * behaviour: the members do not look at each other.
 *
 * @author hal.hildebrand
 */
final class Flocks implements OwnershipNode.Steering {

    /** A member that was held up, waiting for the log, gets back to its flock at up to this many times the speed. */
    private static final double CATCHING_UP = 2;
    /** The most of the flock's speed that a member adds by circling. */
    private static final double CIRCLING    = 0.5;

    private record Flock(Point3d start, Vector3d velocity) {
    }

    private record Member(int flock, Vector3d phase, Vector3d turns) {
    }

    private final Flock[]             flocks;
    private final double              radius;
    private final double              speed;
    private final Clock               clock;
    private final Map<String, Member> members = new HashMap<>();

    /**
     * @param radius the most a member that keeps up is away from the centre, as a part of the world's edge
     * @param speed  that of a centre, as a part of the world's edge in a second
     */
    Flocks(int count, double radius, double speed, Clock clock) {
        if (count < 1 || !(radius > 0 && radius < 0.5) || !(speed > 0)) {
            throw new IllegalArgumentException("flocks=%d radius=%s speed=%s".formatted(count, radius, speed));
        }
        this.radius = radius * OwnershipSpace.EDGE;
        this.speed = speed * OwnershipSpace.EDGE;
        this.clock = clock;
        this.flocks = new Flock[count];
        var random = new Random(11);
        for (int i = 0; i < count; i++) {
            var start = new Point3d(random.nextDouble(), random.nextDouble(), random.nextDouble());
            start.scale(2 * room()); // there and back
            var velocity = new Vector3d(random.nextGaussian(), random.nextGaussian(), random.nextGaussian());
            velocity.normalize();
            velocity.scale(this.speed);
            flocks[i] = new Flock(start, velocity);
        }
    }

    /** How much of an axis the centres have, so that no member has to leave the world. */
    private double room() {
        return OwnershipSpace.EDGE - 1 - 2 * radius;
    }

    int flockOf(String entityId) {
        return member(entityId).flock;
    }

    private Member member(String entityId) {
        return members.computeIfAbsent(entityId, id -> {
            var random = new Random(id.hashCode());
            var phase = new Vector3d(random.nextDouble(), random.nextDouble(), random.nextDouble());
            phase.scale(2 * Math.PI);
            var turns = new Vector3d(random.nextDouble(), random.nextDouble(), random.nextDouble());
            turns.scale(CIRCLING * speed / radius);
            return new Member(random.nextInt(flocks.length), phase, turns);
        });
    }

    Point3d centre(int flock, double seconds) {
        var it = flocks[flock];
        return new Point3d(back(it.start.x + it.velocity.x * seconds), back(it.start.y + it.velocity.y * seconds),
                           back(it.start.z + it.velocity.z * seconds));
    }

    private double back(double along) {
        var there = Math.abs(along) % (2 * room());
        return radius + (there > room() ? 2 * room() - there : there);
    }

    /** Where the entity is to be at that time. */
    private Point3d place(String entityId, double seconds) {
        var member = member(entityId);
        var place = centre(member.flock, seconds);
        var most = radius / Math.sqrt(3);
        place.x += most * Math.sin(member.phase.x + member.turns.x * seconds);
        place.y += most * Math.sin(member.phase.y + member.turns.y * seconds);
        place.z += most * Math.sin(member.phase.z + member.turns.z * seconds);
        return place;
    }

    @Override
    public Vector3f velocity(String entityId, Point3d at, Vector3f current, double seconds) {
        if (seconds <= 0) {
            return current;
        }
        var towards = new Vector3d();
        towards.sub(place(entityId, clock.currentTimeMillis() / 1e3 + seconds), at);
        towards.scale(1 / seconds);
        var length = towards.length();
        if (length > CATCHING_UP * speed) {
            towards.scale(CATCHING_UP * speed / length);
        }
        return new Vector3f(towards);
    }
}
