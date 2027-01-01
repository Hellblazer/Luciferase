/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.Collection;
import java.util.Collections;
import java.util.NavigableMap;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Which slots of one stream of handovers are done with, on the side of the receiver. A stream belongs to an ordered pair
 * of regions and an epoch of the sending one, and its slots are given from 1 on. Done with are all up to {@code upTo},
 * and the runs in {@code beyond}, each from its first slot (the key) to its last (the value). A run has at least one open
 * slot below it, so there are no more runs than open slots among them, and what this takes does not grow with the numbers
 * of the slots, which a message may choose at will.
 */
public record Slots(long epoch, long upTo, NavigableMap<Long, Long> beyond) {

    public Slots {
        var runs = new TreeMap<Long, Long>();
        runs.putAll(beyond);
        beyond = Collections.unmodifiableNavigableMap(runs);
        if (upTo < 0) {
            throw new IllegalArgumentException("slots done with up to " + upTo);
        }
        var done = upTo;
        for (var run : beyond.entrySet()) {
            // No sum: a slot may be the highest long there is.
            if (run.getKey() <= done || run.getKey() - done < 2 || run.getValue() < run.getKey()) {
                throw new IllegalArgumentException("slots done with up to " + upTo + " and beyond that " + beyond);
            }
            done = run.getValue();
        }
    }

    static Slots none(long epoch) {
        return new Slots(epoch, 0, new TreeMap<>());
    }

    boolean isEmpty() {
        return upTo == 0 && beyond.isEmpty();
    }

    boolean covers(long slot) {
        if (slot <= upTo) {
            return true;
        }
        var run = beyond.floorEntry(slot);
        return run != null && slot <= run.getValue();
    }

    Slots with(long slot) {
        if (covers(slot)) {
            return this;
        }
        var runs = new TreeMap<>(beyond);
        runs.put(slot, slot);
        return joined(epoch, upTo, runs);
    }

    /**
     * The sender's confirmed backup had given {@code given} slots and still owed those in {@code owed}. All the others up
     * to there are done with, also those that never came. It costs by the slots owed, not by the number given.
     */
    Slots closed(long given, Collection<Long> owed) {
        if (given <= upTo) {
            return this;
        }
        var runs = new TreeMap<>(beyond);
        var first = upTo + 1;
        for (long open : new TreeSet<>(owed).subSet(first, true, given, true)) {
            if (open > first) {
                runs.merge(first, open - 1, Math::max);
            }
            if (open == given) {
                return joined(epoch, upTo, runs);
            }
            first = open + 1;
        }
        runs.merge(first, given, Math::max);
        return joined(epoch, upTo, runs);
    }

    /** Of runs that may touch each other, or what is done already, and all of which start above {@code upTo}. */
    private static Slots joined(long epoch, long upTo, TreeMap<Long, Long> runs) {
        var beyond = new TreeMap<Long, Long>();
        for (var run : runs.entrySet()) {
            long first = run.getKey();
            long last = run.getValue();
            if (first - 1 <= upTo) {
                upTo = Math.max(upTo, last);
            } else if (!beyond.isEmpty() && first - 1 <= beyond.lastEntry().getValue()) {
                beyond.merge(beyond.lastKey(), last, Math::max);
            } else {
                beyond.put(first, last);
            }
        }
        return new Slots(epoch, upTo, beyond);
    }
}
