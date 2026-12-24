/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.Objects;
import java.util.OptionalLong;

/**
 * The run of a lost node as a reassignment names it (RDR-025, {@code source_run}). An empty {@code run} is a node that
 * never opened one, and matches only as long as the map has no run for that node.
 */
public record SourceRun(OptionalLong run) {

    public SourceRun {
        Objects.requireNonNull(run, "run");
    }

    public static SourceRun none() {
        return new SourceRun(OptionalLong.empty());
    }

    public static SourceRun of(long run) {
        return new SourceRun(OptionalLong.of(run));
    }
}
