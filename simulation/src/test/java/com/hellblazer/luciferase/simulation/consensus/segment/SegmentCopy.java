/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.segment;

import java.util.List;
import java.util.TreeMap;
import java.util.function.DoublePredicate;

/**
 * The state of a segment as its owner writes it down and its backups have it: a list of numbered changes, and what they
 * come to. Equal {@link #since} and {@link #change} mean equal copies.
 *
 * @author hal.hildebrand
 */
final class SegmentCopy {

    /**
     * An entity.
     *
     * @param hops  how often it has gone from one segment to another
     * @param steps how often it has been run
     */
    record Body(String id, double at, double speed, int hops, long steps) {
        Body gone() {
            return new Body(id, at, speed, hops + 1, steps);
        }
    }

    sealed interface Change {
    }

    /** The entity has left for that segment: it is no longer run here, and is kept until it is safe there. */
    record Departed(long to, long number, Body body) implements Change {
    }

    /** The entity has come from that segment. */
    record Arrived(long from, long number, Body body) implements Change {
    }

    /** What went to that segment is safe there up to this number. */
    record Cleared(long to, long number) implements Change {
    }

    /** Where the entities are by now. */
    record Moved(List<Body> bodies) implements Change {
    }

    /** The epoch in which the owner that writes it became the owner. */
    long since;
    /** The number of the last change. */
    long change;
    final TreeMap<String, Body>          entities = new TreeMap<>();
    /** What has left and is not yet safe elsewhere: by segment and number. */
    final TreeMap<Long, TreeMap<Long, Body>> outbox = new TreeMap<>();
    /** The last number given to a transfer to each segment. */
    final TreeMap<Long, Long>            sent     = new TreeMap<>();
    /** The last number that came from each segment. */
    final TreeMap<Long, Long>            had      = new TreeMap<>();

    SegmentCopy(long since) {
        this.since = since;
    }

    SegmentCopy copy() {
        var copy = new SegmentCopy(since);
        copy.change = change;
        copy.entities.putAll(entities);
        outbox.forEach((to, bodies) -> copy.outbox.put(to, new TreeMap<>(bodies)));
        copy.sent.putAll(sent);
        copy.had.putAll(had);
        return copy;
    }

    boolean isNewerThan(SegmentCopy other) {
        return other == null || since > other.since || since == other.since && change > other.change;
    }

    void apply(Change next) {
        change++;
        switch (next) {
            case Departed(var to, var number, var body) -> {
                require(entities.remove(body.id()) != null, body.id() + " leaves and is not here");
                sent.put(to, number);
                outbox.computeIfAbsent(to, t -> new TreeMap<>()).put(number, body);
            }
            case Arrived(var from, var number, var body) -> {
                had.put(from, number);
                require(entities.put(body.id(), body) == null, body.id() + " comes and is here already");
            }
            case Cleared(var to, var number) -> {
                var waiting = outbox.get(to);
                if (waiting != null) {
                    waiting.headMap(number, true).clear();
                    if (waiting.isEmpty()) {
                        outbox.remove(to);
                    }
                }
            }
            case Moved(var bodies) -> bodies.forEach(b -> require(entities.replace(b.id(), b) != null,
                                                                  b.id() + " moves and is not here"));
        }
    }

    /** Drops the numbers of a segment that is gone. A backup that is behind can still get changes about it. */
    void forget(long segment) {
        sent.remove(segment);
        had.remove(segment);
    }

    /** The part of a segment without transfers whose places are these. */
    SegmentCopy part(long since, DoublePredicate places) {
        require(outbox.isEmpty(), "a segment is replaced with transfers under way");
        var part = new SegmentCopy(since);
        entities.forEach((id, body) -> {
            if (places.test(body.at())) {
                part.entities.put(id, body);
            }
        });
        return part;
    }

    static void require(boolean condition, String what) {
        if (!condition) {
            throw new IllegalStateException(what);
        }
    }

    @Override
    public String toString() {
        return "copy %d/%d of %s, outbox %s, had %s".formatted(since, change, entities.keySet(), outbox, had);
    }
}
