/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.Collections;
import java.util.Objects;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.UUID;

/**
 * What a confirmed backup of region {@code from} says of its dealings with region {@code to}: what it has given and still
 * owes, and what it has got. It counts once the receiver has come to the entry of the log that makes {@code image} the base
 * of {@code from}, and also when a later backup of that node and run is the base by then, under the same epoch.
 *
 * @param image      the backup that this is of
 * @param epoch      the epoch of {@code from} in it
 * @param given      how many slots {@code from} had given to {@code to}
 * @param owedSlots  which of these it still owed
 * @param owed       the crossings that it still owed
 * @param got        which slots of the stream from {@code to} it was done with, null if it had got none
 * @param accepted   what it had accepted from {@code to} under an earlier epoch of that region than the present one
 */
public record Summary(BaseName image, UUID from, long epoch, UUID to, long given, SortedSet<Long> owedSlots,
                      SortedSet<Crossing> owed, Slots got, SortedSet<Crossing> accepted) {

    public Summary {
        Objects.requireNonNull(image, "image");
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        owedSlots = Collections.unmodifiableSortedSet(new TreeSet<>(owedSlots));
        owed = Collections.unmodifiableSortedSet(new TreeSet<>(owed));
        accepted = Collections.unmodifiableSortedSet(new TreeSet<>(accepted));
    }
}
