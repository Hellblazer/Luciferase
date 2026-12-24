/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.luciferase.lucien.entity.UUIDGenerator;

import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Identifiers that are random UUIDs, as RDR-025 D18 chooses. A restart takes nothing from the node's earlier life, so
 * nothing has to be read back.
 * <p>
 * A plain counter under the node's member digest is not used, because the maps keep no highest identifier: an entity
 * that never moved is in no map, and of a removed one nothing is left once its tombstone is dropped. The maps do keep
 * each node's closed runs, which could qualify a counter.
 */
final class RandomEntityIdMinter implements EntityIdMinter {

    private final Supplier<UUID> source;

    /** UUIDs from lucien's {@link UUIDGenerator}. */
    RandomEntityIdMinter() {
        this(() -> new UUIDGenerator().generateID().getValue());
    }

    /** @param source gives a UUID that it has not given before: a seeded one in a test */
    RandomEntityIdMinter(Supplier<UUID> source) {
        this.source = Objects.requireNonNull(source, "source");
    }

    @Override
    public String mint() {
        return source.get().toString();
    }
}
