/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.direct;

import java.util.Comparator;

/**
 * One change of region of one entity. An entity is born with number 1, and each change of region adds one.
 *
 * @author hal.hildebrand
 */
record Crossing(EntityKey entity, long number) implements Comparable<Crossing> {
    private static final Comparator<Crossing> ORDER = Comparator.comparing(Crossing::entity).thenComparingLong(Crossing::number);

    @Override
    public int compareTo(Crossing other) {
        return ORDER.compare(this, other);
    }
}
