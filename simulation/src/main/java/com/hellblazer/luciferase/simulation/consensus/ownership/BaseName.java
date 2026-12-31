/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import com.hellblazer.delos.cryptography.Digest;

import java.util.Objects;

/** Which confirmed backup: the node, its run, and the name of the backup in that run. */
public record BaseName(Digest node, long run, BackupName name) {
    public BaseName {
        Objects.requireNonNull(node, "node");
        Objects.requireNonNull(name, "name");
    }
}
