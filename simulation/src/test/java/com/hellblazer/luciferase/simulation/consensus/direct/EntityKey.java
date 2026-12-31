/*
 * Copyright (C) 2026 Hal Hildebrand. All rights reserved.
 *
 * This file is part of the Luciferase.
 *
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.direct;

/**
 * An entity, named by the region that it was born in and its number there. A region gives its numbers in order.
 *
 * @author hal.hildebrand
 */
record EntityKey(int birthRegion, long ordinal) implements Comparable<EntityKey> {
    @Override
    public int compareTo(EntityKey other) {
        var byRegion = Integer.compare(birthRegion, other.birthRegion);
        return byRegion != 0 ? byRegion : Long.compare(ordinal, other.ordinal);
    }
}
