/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.Objects;

/** A removal (RDR-025): the owner submits it when an entity that is in the map leaves the world. */
public record Removal(String entityId, long version) {

    public Removal {
        Objects.requireNonNull(entityId, "entityId");
        if (version < 0) {
            throw new IllegalArgumentException("version must not be negative: " + version);
        }
    }
}
