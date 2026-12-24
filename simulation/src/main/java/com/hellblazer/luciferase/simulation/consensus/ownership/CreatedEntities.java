/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.Collections;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * The entities that a node of a cluster has created since it started, and the way it creates one (RDR-025, "Entity
 * identifiers"). No method takes an identifier for a new entity: the node asks its {@link EntityIdMinter}. A restarted
 * node starts with a new object, which holds nothing.
 * <p>
 * {@link #ids} is what {@link SubmitRule.Inputs#created} is to hold, and what says whether a node created an entity
 * that it asks {@link RunRule} about. Not thread-safe.
 */
public final class CreatedEntities {

    private final EntityIdMinter  minter;
    private final TreeSet<String> ids = new TreeSet<>();

    public CreatedEntities(EntityIdMinter minter) {
        this.minter = Objects.requireNonNull(minter, "minter");
    }

    /**
     * @param maps the node's maps
     * @return the identifier of a new entity of this node
     * @throws IllegalStateException    the minter gave an identifier that the ownership map holds, a tombstone
     *                                  included, or that this node has for another of its entities. Nothing is created
     * @throws IllegalArgumentException the minter gave an identifier that cannot go on the log
     */
    public String create(OwnershipMaps maps) {
        var id = EntityIds.require(minter.mint());
        if (maps.ownership().creator(id).isPresent()) {
            throw new IllegalStateException("the minter gave an identifier that the ownership map holds: " + id);
        }
        if (!ids.add(id)) {
            throw new IllegalStateException("the minter gave the identifier of another entity created here: " + id);
        }
        return id;
    }

    /** An entity that never moved has left the world: it is in no map, and the node need not remember it. */
    public void forget(String entityId) {
        ids.remove(entityId);
    }

    /** The identifiers of the entities created here, in order; a view that cannot be changed. */
    public Set<String> ids() {
        return Collections.unmodifiableSet(ids);
    }
}
