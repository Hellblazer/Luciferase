/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.Collections;
import java.util.List;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.UUID;

/**
 * The summaries that one node has for another, in one message. What is too much for one message goes in several, cut
 * only between one summary and the next.
 *
 * @param summaries      one for each pair of a region of the sender's and one of the receiver's that has anything to say
 * @param remembered     the regions of the receiver's of which a region of the sender's still remembers something that
 *                       it accepted: the receiver leaves no pair of theirs out of what it sends back, also if it has
 *                       nothing to say of it
 * @param saysRemembered whether this message says what is remembered, all of it: one of those that one call makes does.
 *                       The others leave what the receiver has of it as it is, and their {@code remembered} is empty
 */
public record Summaries(List<Summary> summaries, SortedSet<UUID> remembered,
                        boolean saysRemembered) implements NodeMessage {

    public Summaries {
        summaries = List.copyOf(summaries);
        remembered = Collections.unmodifiableSortedSet(new TreeSet<>(remembered));
        if (!saysRemembered && !remembered.isEmpty()) {
            throw new IllegalArgumentException("a message that says nothing of what is remembered lists it: "
                                               + remembered);
        }
    }

    public Summaries(List<Summary> summaries, SortedSet<UUID> remembered) {
        this(summaries, remembered, true);
    }
}
