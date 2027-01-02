/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.direct;

import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * What nodes tell each other. Each message may get lost, come twice, late, or in another order. {@code world} is the id of
 * the log, which each load of a world begins with a new one, so that nothing of an earlier load counts.
 *
 * @author hal.hildebrand
 */
sealed interface Message<S> {

    UUID world();

    /** The region that it is for. */
    int to();

    /** An entity goes from region {@code from} to {@code to}. Sent until the receiver's confirmed backup has it. */
    record Handover<S>(UUID world, int from, long epoch, int to, long slot, Crossing crossing, S state, boolean dead)
    implements Message<S> {
    }

    /**
     * What a confirmed backup of region {@code from} says of its dealings with region {@code to}: what it has given and still
     * owes, and what it has got. It counts once the receiver has come to the entry of the log that confirms {@code image},
     * and also when a later backup of that node and run is confirmed by then, under the same epoch.
     *
     * @param accepted what it had accepted from {@code to} under an earlier epoch of that region than the present one
     */
    record Summary<S>(UUID world, ImageName image, int from, long epoch, int to, long given, Set<Long> owedSlots,
                      Set<Crossing> owed, Slots got, Set<Crossing> accepted) implements Message<S> {
    }

    /**
     * What region {@code from} has accepted, for the new host of region {@code to}, which was taken over under {@code epoch}.
     * It is made once and then repeated as it is.
     *
     * @param fromEpoch the epoch of the region that reports. It names one run of one host
     * @param arrivals  what came from {@code to}
     * @param all       what came from anywhere
     */
    record Report<S>(UUID world, int from, long fromEpoch, int to, long epoch, List<Arrival<S>> arrivals, Set<Crossing> all)
    implements Message<S> {
    }

    /** {@code confirmed}: a confirmed backup has it. If not, the state goes along, or that it died. */
    record Arrival<S>(Crossing crossing, boolean confirmed, S state, boolean dead) {
    }
}
