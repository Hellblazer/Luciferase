/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.Objects;
import java.util.UUID;

/**
 * An entity goes from region {@code from} to region {@code to} of a direct world (RDR-027, "Direct handover"). Its source
 * sends it again until a confirmed backup of the receiver has it, unchanged for as long as {@code from} keeps its epoch.
 *
 * @param epoch the epoch of {@code from} under which it left
 * @param slot  its slot in the stream from {@code from} to {@code to} of that epoch
 * @param state what the entity was when it left, and null if it has died since
 * @param dead  whether it had died where it had got to
 */
public record Handover(UUID from, long epoch, UUID to, long slot, Crossing crossing, EntityState state, boolean dead) {

    public Handover {
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        Objects.requireNonNull(crossing, "crossing");
        if (slot < 1) {
            throw new IllegalArgumentException("a stream has slots from 1 on: " + slot);
        }
        if (dead != (state == null)) {
            throw new IllegalArgumentException(dead ? "a state of one that has died" : "no state of one that lives");
        }
    }
}
