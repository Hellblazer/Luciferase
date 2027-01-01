/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.Collections;
import java.util.Objects;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

/**
 * What a region of a direct world has of its handovers, as its backup holds it ({@link RegionHandovers}). The
 * entities' numbers are in the region's residents ({@link RegionState.Resident#version}).
 *
 * @param owed     what it has given away and no confirmed backup of the receiver has yet
 * @param accepted what it got, until the sender can no longer bring it back
 * @param got      by sending region, which slots of its stream are done with
 * @param given    by receiving region, how many slots this region has given in its present epoch
 * @param died     the entities that died here and whose acceptance is kept
 */
public record HandoverRecords(SortedMap<Crossing, Owed> owed, SortedMap<Crossing, Accepted> accepted,
                              SortedMap<UUID, Slots> got, SortedMap<UUID, Long> given, SortedSet<String> died) {

    /** Of a region with nothing of the kind, and of every region of a world whose entities go through the log. */
    public static final HandoverRecords NONE = new HandoverRecords(new TreeMap<>(), new TreeMap<>(), new TreeMap<>(),
                                                                   new TreeMap<>(), new TreeSet<>());

    /**
     * An entity that has left and is not settled.
     *
     * @param to    the region that it goes to
     * @param slot  its slot in the stream to that region
     * @param state what it was when it left, and null if it has died since
     * @param dead  whether it had died where it had got to
     */
    public record Owed(UUID to, long slot, EntityState state, boolean dead) {
        public Owed {
            Objects.requireNonNull(to, "to");
            if (dead != (state == null)) {
                throw new IllegalArgumentException(dead ? "a state of one that has died" : "no state of one that lives");
            }
        }
    }

    /** An arrival: from which region it came, and in which slot of that region's epoch. */
    public record Accepted(UUID from, long epoch, long slot) {
        public Accepted {
            Objects.requireNonNull(from, "from");
        }
    }

    public HandoverRecords {
        owed = Collections.unmodifiableSortedMap(new TreeMap<>(owed));
        accepted = Collections.unmodifiableSortedMap(new TreeMap<>(accepted));
        got = Collections.unmodifiableSortedMap(new TreeMap<>(got));
        given = Collections.unmodifiableSortedMap(new TreeMap<>(given));
        died = Collections.unmodifiableSortedSet(new TreeSet<>(died));
    }

    public boolean isEmpty() {
        return owed.isEmpty() && accepted.isEmpty() && got.isEmpty() && given.isEmpty() && died.isEmpty();
    }
}
