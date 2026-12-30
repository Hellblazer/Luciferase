/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.time.Duration;

/**
 * When a running world is saved by itself (RDR-025, "Saving a world").
 *
 * @param interval the time from one save mark to the next
 * @param grace    how much longer each further node of the view waits before it asks for the mark in the place of those
 *                 before it
 */
public record SaveTimes(Duration interval, Duration grace) {

    public static final SaveTimes DEFAULT = new SaveTimes(Duration.ofMinutes(5), Duration.ofSeconds(10));

    public SaveTimes {
        if (!interval.isPositive() || !grace.isPositive()) {
            throw new IllegalArgumentException("interval " + interval + ", grace " + grace);
        }
    }
}
