/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.Objects;

/**
 * Asks a member for a backup of a closed run.
 *
 * @param node the node whose run it was
 * @param run  the run
 * @param name the backup wanted, or null for the newest
 */
public record BackupAsk(Digest node, long run, BackupName name) implements NodeMessage {

    public BackupAsk {
        Objects.requireNonNull(node, "node");
    }
}
