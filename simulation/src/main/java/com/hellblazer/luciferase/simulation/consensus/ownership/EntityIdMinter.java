/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

/**
 * Where the identifiers of the entities that a node of a cluster creates come from (RDR-025, "Entity identifiers"): the
 * node mints them, and no caller, saved world or seed supplies one. An implementation never gives an identifier twice,
 * also not after the node restarts, and no two nodes give the same one. {@link CreatedEntities} is the one user.
 * <p>
 * A simulation in a single process has no log and does not use this: it keeps the identifiers it has.
 */
@FunctionalInterface
public interface EntityIdMinter {

    /** @return an identifier that no node has used */
    String mint();
}
