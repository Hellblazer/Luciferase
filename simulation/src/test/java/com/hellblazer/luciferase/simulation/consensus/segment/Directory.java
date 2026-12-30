/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.segment;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * What the control group's log says: which segments there are, and who owns and backs up each. It has nothing of
 * entities or crossings. Every worker applies the same commands in the same order to a directory of its own, and may be
 * late with it.
 * <p>
 * A command that does not fit any more is applied as nothing: each names the epoch it was made for. An epoch is the
 * number of the command that began it, so none is used twice, not even by two segments.
 *
 * @author hal.hildebrand
 */
final class Directory {

    /**
     * That the segment is to be replaced by others. Nobody begins a transfer to or from it any more.
     *
     * @param since     the number of the command
     * @param middle    where it is split
     * @param partner   the neighbour that it is joined with, or -1 for a split
     * @param mustDrain the segments that there were then and still are: each may have a transfer to it on the way
     */
    record Closing(long since, double middle, long partner, Set<Long> mustDrain) {
        boolean isSplit() {
            return partner < 0;
        }
    }

    /**
     * @param epoch   the number of the command that last changed owner or backups
     * @param from    the segment has the places from here
     * @param to      to here, exclusive
     * @param backups at most two
     * @param closing null unless it is to be replaced
     */
    record Segment(long id, long epoch, double from, double to, int owner, Set<Integer> backups, Closing closing) {
        boolean covers(double place) {
            return from <= place && place < to;
        }

        boolean holds(int worker) {
            return owner == worker || backups.contains(worker);
        }
    }

    sealed interface Command {
    }

    /** Begins the world with these segments; their identifiers and epochs are given here. */
    record Found(List<Segment> segments) implements Command {
    }

    /** Another owner, other backups, or the same under a new epoch. */
    record Configure(long segment, long epoch, int owner, Set<Integer> backups) implements Command {
    }

    record CloseToSplit(long segment, double middle) implements Command {
    }

    record CloseToJoin(long left, long right) implements Command {
    }

    /** {@code since} and {@code change} name the copy that is split; every holder has it. */
    record Split(long segment, long epoch, long since, long change) implements Command {
    }

    /** One of the copies of two segments that every holder of both has. */
    record Join(Split left, Split right) implements Command {
    }

    /** What applying a command did: these segments were replaced by those, none if nothing was replaced. */
    record Replaced(List<Split> before, List<Segment> after) {
        static final Replaced NOTHING = new Replaced(List.of(), List.of());
    }

    private final TreeMap<Long, Segment> segments = new TreeMap<>();
    private       long                   applied;

    long applied() {
        return applied;
    }

    Segment get(long id) {
        return segments.get(id);
    }

    List<Segment> segments() {
        return List.copyOf(segments.values());
    }

    Segment covering(double place) {
        return segments.values().stream().filter(s -> s.covers(place)).findFirst().orElse(null);
    }

    Replaced apply(Command command) {
        applied++;
        switch (command) {
            case Found(var founded) -> {
                if (segments.isEmpty()) {
                    for (var s : founded) {
                        var id = name(segments.size());
                        segments.put(id, new Segment(id, applied, s.from(), s.to(), s.owner(), sorted(s.backups()), null));
                    }
                }
            }
            case Configure(var id, var epoch, var owner, var backups) -> at(id, epoch).ifPresent(s -> segments.put(
            id, new Segment(id, applied, s.from(), s.to(), owner, sorted(backups), s.closing())));
            case CloseToSplit(var id, var middle) -> {
                var s = segments.get(id);
                if (s != null && s.closing() == null && s.from() < middle && middle < s.to()) {
                    close(s, middle, -1);
                }
            }
            case CloseToJoin(var left, var right) -> {
                var a = segments.get(left);
                var b = segments.get(right);
                if (a != null && b != null && a.closing() == null && b.closing() == null && a.to() == b.from()) {
                    close(a, a.to(), right);
                    close(b, a.to(), left);
                }
            }
            case Split split -> {
                var s = at(split.segment(), split.epoch()).orElse(null);
                if (s != null && s.closing() != null && s.closing().isSplit()) {
                    return replace(List.of(split), List.of(child(s, name(0), s.from(), s.closing().middle()),
                                                           child(s, name(1), s.closing().middle(), s.to())));
                }
            }
            case Join join -> {
                var a = at(join.left().segment(), join.left().epoch()).orElse(null);
                var b = at(join.right().segment(), join.right().epoch()).orElse(null);
                if (a != null && b != null && a.closing() != null && a.closing().partner() == b.id()
                    && a.owner() == b.owner() && a.backups().equals(b.backups())) {
                    return replace(List.of(join.left(), join.right()), List.of(child(a, name(0), a.from(), b.to())));
                }
            }
        }
        return Replaced.NOTHING;
    }

    /** Never used before: the command's number is in it. */
    private long name(int index) {
        return applied * 1_000 + index;
    }

    /** In an order that is the same in every run. */
    private static Set<Integer> sorted(Set<Integer> workers) {
        return Collections.unmodifiableSortedSet(new TreeSet<>(workers));
    }

    private Optional<Segment> at(long id, long epoch) {
        return Optional.ofNullable(segments.get(id)).filter(s -> s.epoch() == epoch);
    }

    private void close(Segment s, double middle, long partner) {
        var others = new TreeSet<>(segments.keySet());
        others.remove(s.id());
        segments.put(s.id(), new Segment(s.id(), s.epoch(), s.from(), s.to(), s.owner(), s.backups(),
                                         new Closing(applied, middle, partner, others)));
    }

    private Segment child(Segment of, long id, double from, double to) {
        return new Segment(id, applied, from, to, of.owner(), of.backups(), null);
    }

    private Replaced replace(List<Split> before, List<Segment> after) {
        before.forEach(b -> segments.remove(b.segment()));
        after.forEach(a -> segments.put(a.id(), a));
        // one that is gone has nothing on its way to anybody
        segments.replaceAll((id, s) -> {
            if (s.closing() == null) {
                return s;
            }
            var left = new HashSet<>(s.closing().mustDrain());
            before.forEach(b -> left.remove(b.segment()));
            return new Segment(id, s.epoch(), s.from(), s.to(), s.owner(), s.backups(),
                               new Closing(s.closing().since(), s.closing().middle(), s.closing().partner(), left));
        });
        return new Replaced(new ArrayList<>(before), after);
    }
}
