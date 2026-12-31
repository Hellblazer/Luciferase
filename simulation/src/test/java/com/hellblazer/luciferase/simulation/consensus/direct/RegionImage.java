/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.direct;

import java.util.Map;
import java.util.Set;

/**
 * All that a region is, as it stood at one instant.
 *
 * @param entities    those that the region runs
 * @param owed        what it has given away and no confirmed backup of the receiver has yet
 * @param accepted    what it got, until the sender can no longer bring it back
 * @param got         by sender, which slots of its stream are done with
 * @param given       by receiver, how many slots this region has given in its present epoch
 * @param births      births that are noted but have not happened
 * @param lastOrdinal the last number given to a birth
 * @param died        those that died here, as long as their acceptance is kept
 * @author hal.hildebrand
 */
record RegionImage<S>(int region, long epoch, Map<EntityKey, Resident<S>> entities, Map<Crossing, Owed<S>> owed,
                      Map<Crossing, Accepted> accepted, Map<Integer, Slots> got, Map<Integer, Long> given, Set<EntityKey> births,
                      long lastOrdinal, Set<EntityKey> died) {

    /** An entity that runs here. {@code number} is that of the crossing with which it came. */
    record Resident<S>(long number, S state) {
    }

    /** {@code dead}: it had come and died there, and the receiver's backup may lack that. Then there is no state. */
    record Owed<S>(int to, long slot, S state, boolean dead) {
    }

    record Accepted(int from, long epoch, long slot) {
    }
}
