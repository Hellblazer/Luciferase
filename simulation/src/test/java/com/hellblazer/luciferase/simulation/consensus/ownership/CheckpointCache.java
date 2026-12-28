/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

/**
 * The checkpoint of the last maps asked about, serialised again only when the maps are others or have taken a batch
 * since: {@link OwnershipMaps#apply} is all that the tests change maps with. The searches ask for the same checkpoint
 * several times at every step. Nobody may write into the array.
 */
final class CheckpointCache {
    private OwnershipMaps maps;
    private long          applications;
    private byte[]        checkpoint;

    byte[] of(OwnershipMaps current) {
        if (current != maps || current.applications() != applications) {
            maps = current;
            applications = current.applications();
            checkpoint = current.checkpoint();
        }
        return checkpoint;
    }
}
