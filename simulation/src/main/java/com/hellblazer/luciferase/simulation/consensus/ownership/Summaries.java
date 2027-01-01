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
 * The summaries that one node has for another, in one message.
 *
 * @param summaries  one for each pair of a region of the sender's and one of the receiver's that has anything to say
 * @param remembered the regions of the receiver's of which a region of the sender's still remembers something that it
 *                   accepted: the receiver leaves no pair of theirs out of what it sends back, also if it has nothing to
 *                   say of it
 */
public record Summaries(List<Summary> summaries, SortedSet<UUID> remembered) implements NodeMessage {

    public Summaries {
        summaries = List.copyOf(summaries);
        remembered = Collections.unmodifiableSortedSet(new TreeSet<>(remembered));
    }
}
