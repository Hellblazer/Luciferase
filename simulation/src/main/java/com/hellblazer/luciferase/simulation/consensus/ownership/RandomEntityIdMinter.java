/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.luciferase.lucien.entity.UUIDGenerator;

import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Identifiers that are random UUIDs. A restart takes nothing from the node's earlier life, so nothing has to be read
 * back.
 * <p>
 * A counter under the node's member digest is not used, because the node could not take it up again. The two maps hold
 * the only trace of an identifier that outlives the process, and they do not keep the highest one: an entity that never
 * moved is in no map, and of a removed one nothing is left once its tombstone is dropped.
 */
public final class RandomEntityIdMinter implements EntityIdMinter {

    private final Supplier<UUID> source;

    /** UUIDs from lucien's {@link UUIDGenerator}. */
    public RandomEntityIdMinter() {
        this(() -> new UUIDGenerator().generateID().getValue());
    }

    /** @param source gives a UUID that it has not given before: a seeded one in a test */
    public RandomEntityIdMinter(Supplier<UUID> source) {
        this.source = Objects.requireNonNull(source, "source");
    }

    @Override
    public String mint() {
        return source.get().toString();
    }
}
