/*
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package com.hellblazer.luciferase.simulation.consensus.ownership;

import java.util.Objects;

/**
 * The sender keeps the backup of this name, of the receiver's run.
 *
 * @param keeperRun in a direct world, the sender's run: the backup is gone with that run, and before that once the log
 *                  has confirmed a newer one or the maps name the run of its node no more. Else 0
 */
public record BackupKept(long run, BackupName name, long keeperRun) implements NodeMessage {

    public BackupKept {
        Objects.requireNonNull(name, "name");
    }

    /** Of a world whose log names no keepers. */
    public BackupKept(long run, BackupName name) {
        this(run, name, 0);
    }
}
