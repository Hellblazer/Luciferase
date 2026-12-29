/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.Objects;

/** The sender keeps the backup of this name, of the receiver's run. */
public record BackupKept(long run, BackupName name) implements NodeMessage {

    public BackupKept {
        Objects.requireNonNull(name, "name");
    }
}
