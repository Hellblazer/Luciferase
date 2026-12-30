/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.time.Duration;

/**
 * The times of the lease (RDR-025, "Taking over a dead node's entities"). Every member of a world uses the same ones:
 * that no entity runs twice depends on one node's {@code silence} being longer than another's {@code lease}.
 *
 * @param beat      a node submits a batch at least this often, an empty one if it has nothing to say
 * @param lease     how long a node runs its entities after it first submitted the last batch that renewed its lease
 * @param silence   how long a member hears nothing of a node before it says so in the log
 * @param tolerance how far the monotonic clock and the wall clock may drift apart during a lease before the node stops
 */
public record LeaseTimes(Duration beat, Duration lease, Duration silence, Duration tolerance) {

    public static final LeaseTimes DEFAULT = new LeaseTimes(Duration.ofSeconds(2), Duration.ofSeconds(20),
                                                            Duration.ofSeconds(22), Duration.ofSeconds(1));

    public LeaseTimes {
        if (!beat.isPositive() || tolerance.isNegative()) {
            throw new IllegalArgumentException("beat " + beat + ", tolerance " + tolerance);
        }
        if (lease.compareTo(beat) <= 0) {
            throw new IllegalArgumentException("a lease of " + lease + " ends before the next beat, after " + beat);
        }
        if (silence.compareTo(lease.plus(tolerance)) <= 0) {
            throw new IllegalArgumentException(
            "a member would give up a node after " + silence + ", and the node may run for " + lease.plus(tolerance));
        }
    }
}
