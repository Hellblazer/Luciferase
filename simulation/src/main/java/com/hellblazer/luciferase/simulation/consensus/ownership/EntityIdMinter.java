/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

/**
 * Where the identifiers of the entities that a node of a cluster creates are to come from (RDR-025, "Entity
 * identifiers"): the node mints them. {@link CreatedEntities} is the one user. No node does this yet: the node of a
 * cluster with a log is phase 3.
 * <p>
 * An implementation never gives an identifier twice, also not after the node restarts, and no two nodes give the same
 * one. What it gives is the canonical string of a UUID ({@link java.util.UUID#toString}): the store takes the string,
 * but {@code EntityAccountant} takes an entity as a UUID, and {@code Offspring.of} parses its parent's identifier as
 * one. Nothing here checks the form.
 * <p>
 * Not public: a minter of a caller's choosing could repeat an identifier.
 */
@FunctionalInterface
interface EntityIdMinter {

    /** @return an identifier that no node has used */
    String mint();
}
