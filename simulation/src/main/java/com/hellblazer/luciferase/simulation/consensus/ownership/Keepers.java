/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * The members that keep a backup, each with the run in which it said that it has it. A node that starts again holds
 * nothing of what it kept, so a keeper counts only in the run named here.
 *
 * @param runs node to run, in {@link OwnershipMap#NODE_ORDER}
 */
public record Keepers(Map<Digest, Long> runs) {

    /** Of a world whose log names no keepers, and of a batch that confirms nothing. */
    public static final Keepers NONE = new Keepers(Map.of());

    public Keepers {
        var sorted = new TreeMap<Digest, Long>(OwnershipMap.NODE_ORDER);
        sorted.putAll(Objects.requireNonNull(runs, "runs"));
        runs = Collections.unmodifiableMap(sorted);
    }

    public boolean isEmpty() {
        return runs.isEmpty();
    }
}
