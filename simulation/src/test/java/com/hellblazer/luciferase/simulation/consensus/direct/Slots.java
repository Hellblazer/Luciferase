/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.direct;

import java.util.Collection;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * Which slots of one stream are done with, on the side of the receiver. A stream belongs to an ordered pair of regions and
 * an epoch of the sending one, and its slots are given from 1 on. Done with are all up to {@code upTo}, and those in
 * {@code beyond}.
 *
 * @author hal.hildebrand
 */
record Slots(long epoch, long upTo, SortedSet<Long> beyond) {

    static Slots none(long epoch) {
        return new Slots(epoch, 0, new TreeSet<>());
    }

    boolean covers(long slot) {
        return slot <= upTo || beyond.contains(slot);
    }

    Slots with(long slot) {
        var more = new TreeSet<>(beyond);
        more.add(slot);
        return joined(epoch, upTo, more);
    }

    /**
     * The sender's confirmed backup had given {@code given} slots and still owed those in {@code owed}. All the others up to
     * there are done with, also those that never came.
     */
    Slots closed(long given, Collection<Long> owed) {
        var more = new TreeSet<>(beyond);
        for (var slot = upTo + 1; slot <= given; slot++) {
            if (!owed.contains(slot)) {
                more.add(slot);
            }
        }
        return joined(epoch, upTo, more);
    }

    private static Slots joined(long epoch, long upTo, TreeSet<Long> beyond) {
        while (!beyond.isEmpty() && beyond.first() <= upTo + 1) {
            upTo = Math.max(upTo, beyond.pollFirst());
        }
        return new Slots(epoch, upTo, beyond);
    }
}
