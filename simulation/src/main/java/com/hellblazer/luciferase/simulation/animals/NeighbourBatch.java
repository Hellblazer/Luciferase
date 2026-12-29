/*
 * Copyright (c) 2026, Hal Hildebrand. All rights reserved.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 */
package com.hellblazer.luciferase.simulation.animals;

import com.hellblazer.luciferase.simulation.ghost.GhostRecord;

import javax.vecmath.Point3f;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * What one node tells another after a tick. Only the newest batch of a node counts, so one that is lost, late or comes
 * twice does no harm: whatever has to arrive is in every batch until the other side has shown that it knows it, or for a
 * number of ticks.
 *
 * @param run     the sender's run: higher after each start of it
 * @param tick    the sender's tick. Those of two nodes have nothing to do with each other
 * @param slack   how far outside the sender's own regions the farthest of its animals is
 * @param ghosts  the sender's animals that the receiver's may sense, by id. They are looked at, and never moved
 * @param frozen  the ids of those that the sender may not run at the moment
 * @param left    the ids of those that the sender no longer holds: it gave them to a node that it has not heard them from
 * @param strikes the strikes of the sender's hunters on the receiver's animals that it has no answer to
 * @param answers to the strikes in the newest batch that the sender has had from the receiver
 * @param eaten   the animals of the sender that hunters took of late, so that those after them choose again
 */
public record NeighbourBatch(long run, long tick, double slack, List<GhostRecord> ghosts, Set<String> frozen,
                             Set<String> left, List<Strike> strikes, List<Answer> answers, Set<String> eaten) {

    /**
     * A hunter reached a prey that another node runs.
     *
     * @param number tells the strike from all others of the same run
     * @param at     where the hunter saw the prey
     */
    public record Strike(long number, String hunterId, String preyId, Point3f at) {
        public Strike {
            Objects.requireNonNull(hunterId, "hunterId");
            Objects.requireNonNull(preyId, "preyId");
            if (!Float.isFinite(at.x) || !Float.isFinite(at.y) || !Float.isFinite(at.z)) {
                throw new IllegalArgumentException("a strike on " + preyId + " at " + at);
            }
            at = new Point3f(at);
        }

        @Override
        public Point3f at() {
            return new Point3f(at);
        }
    }

    /** @param run the run that the strike is of */
    public record Answer(long run, long number, boolean caught) {}

    public NeighbourBatch {
        if (!(slack >= 0) || Double.isInfinite(slack)) {
            throw new IllegalArgumentException("slack must be 0 or more and finite, got " + slack);
        }
        ghosts = List.copyOf(ghosts);
        frozen = Set.copyOf(frozen);
        left = Set.copyOf(left);
        strikes = List.copyOf(strikes);
        answers = List.copyOf(answers);
        eaten = Set.copyOf(eaten);
    }

    /** Whether this one takes the place of {@code other}, from the same node. */
    boolean newerThan(NeighbourBatch other) {
        return run > other.run || run == other.run && tick > other.tick;
    }
}
